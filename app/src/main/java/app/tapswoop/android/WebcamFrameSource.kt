package app.tapswoop.android

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.io.File
import java.util.concurrent.CancellationException

/**
 * Secondary hardware decoder for the webcam overlay track.
 *
 * Deterministic seek/latch driven by [advanceTo]: each call takes one
 * output frame's webcam time (microseconds relative to the webcam track's
 * first presented frame, as stored in `SurfacePlan.webcamTimesUs`; negative
 * means hidden and decodes nothing) and leaves the texture behind
 * [surface] holding the frame covering that instant. Callers must invoke
 * the [latchFrame] callback after each rendered buffer (the transcoder
 * passes `SurfaceCompositor.latchWebcamFrame`, which also refreshes the
 * SurfaceTexture transform the shader consumes).
 *
 * Seek policy:
 * - backward jump (loop/replay), or a forward jump of more than
 *   [FORWARD_SEEK_THRESHOLD_US]: flush the codec and seek the extractor to
 *   `SEEK_TO_PREVIOUS_SYNC`, then decode forward to the target;
 * - otherwise decode forward, rendering each frame up to the target and
 *   stopping when the next pending frame starts after it;
 * - EOF holds the last rendered frame (a tiny trailing gap between the
 *   plan's last webcam time and the file end never crashes), for both the
 *   sequential and the seek-past-EOF paths.
 *
 * Anything exotic (10-bit/HDR/BT.2020 webcam, non AVC/HEVC mime, encrypted
 * or partial samples, no frames at all) throws [UnsupportedOperationException]
 * or [IllegalStateException] at open/first advance so the caller can fall
 * back to the WebCodecs path instead of producing a wrong export.
 *
 * Rotation: [rotationDeg] is the plan header's rotation when non-zero,
 * else the container's `KEY_ROTATION` normalized to 0/90/180/270. The
 * decoder is configured from a copy of the track format with KEY_ROTATION
 * removed, so the container rotation is not baked into the decoded
 * buffers a second time — the compositor shader's `uRotationDeg` (fed
 * from [rotationDeg]) is the single rotation authority.
 */
internal class WebcamFrameSource(
    file: File,
    surface: Surface,
    header: WebcamHeader,
    private val latchFrame: () -> Unit = {},
) : AutoCloseable {

    /** Effective upright rotation (0/90/180/270); see the class doc. */
    val rotationDeg: Int

    private val extractor = MediaExtractor()
    private val codec: MediaCodec

    /** Container PTS (us) of the webcam track's first presented frame. */
    private val originUs: Long

    private var closed = false
    private var inputEosQueued = false
    private var decoderEnded = false
    private var lastDecodedUs = Long.MIN_VALUE
    private var lastProgressMs = SystemClock.elapsedRealtime()
    private var stallTimeoutMs = STALL_TIMEOUT_MS

    /** PTS (absolute container us) of the frame currently in the texture. */
    private var currentPtsUs = Long.MIN_VALUE

    /** Frame held before a seek, restored if the seek lands past EOF. */
    private var heldPtsBeforeSeekUs = Long.MIN_VALUE

    private var pendingIndex = -1
    private var pendingPtsUs = 0L
    private var pendingHasEos = false

    private val decoderInfo = MediaCodec.BufferInfo()

    init {
        require(file.isFile) { "Webcam file is missing: ${file.name}" }
        require(surface.isValid) { "Webcam surface is not valid" }
        try {
            extractor.setDataSource(file.path)
            val track = findWebcamTrack(extractor)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
            val containerRotation = normalizeRotation(formatIntOrNull(format, MediaFormat.KEY_ROTATION) ?: 0)
            rotationDeg = if (header.rotationDeg != 0) header.rotationDeg else containerRotation
            require(rotationDeg in SurfaceTranscoderPolicy.WEBCAM_ROTATION_DEGREES) {
                "Webcam rotation $rotationDeg is not a multiple of 90 degrees"
            }
            validateWebcamFormat(format, mime)
            extractor.selectTrack(track)
            originUs = probeOriginUs(extractor)
            // Probing advanced the extractor; rewind before feeding the codec.
            extractor.seekTo(originUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            codec = createDecoder(format, surface, mime)
        } catch (t: Throwable) {
            runCatching { extractor.release() }
            throw t
        }
    }

    /**
     * Advances the decoder so the bound texture holds the webcam frame
     * covering [relativeUs] (us relative to the track origin; < 0 = hidden,
     * no-op). Throws [CancellationException] when [cancelled] is true.
     */
    fun advanceTo(relativeUs: Double, cancelled: () -> Boolean = { false }) {
        check(!closed) { "WebcamFrameSource is closed" }
        if (relativeUs < 0.0) return
        require(relativeUs.isFinite()) { "Webcam time is not finite: $relativeUs" }
        val targetUs = originUs + relativeUs.toLong()
        if (targetUs == currentPtsUs) return
        val needsSeek = currentPtsUs == Long.MIN_VALUE ||
            targetUs < currentPtsUs ||
            targetUs - currentPtsUs > FORWARD_SEEK_THRESHOLD_US
        if (needsSeek) {
            seekToTarget(targetUs)
        }
        decodeUntilCovering(targetUs, cancelled)
        if (currentPtsUs == Long.MIN_VALUE) {
            // Seek landed past EOF before any frame decoded: treat as hidden
            // rather than aborting the whole export.
            return
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { extractor.release() }
    }

    // ------------------------------------------------------------------ //
    // Seek / decode core
    // ------------------------------------------------------------------ //

    private fun seekToTarget(targetUs: Long) {
        releasePending()
        heldPtsBeforeSeekUs = currentPtsUs
        currentPtsUs = Long.MIN_VALUE
        codec.flush()
        inputEosQueued = false
        decoderEnded = false
        lastDecodedUs = Long.MIN_VALUE
        extractor.seekTo(targetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        markProgress()
    }

    /**
     * Decodes until a frame covering [targetUs] is rendered: rendering
     * every decoded frame with pts <= target and stopping when the next
     * pending frame starts after it (or at EOF, holding the last frame).
     */
    private fun decodeUntilCovering(targetUs: Long, cancelled: () -> Boolean) {
        while (true) {
            if (cancelled()) throw CancellationException("Surface export cancelled")
            if (pendingIndex >= 0) {
                if (pendingPtsUs > targetUs && currentPtsUs != Long.MIN_VALUE) {
                    return
                }
                if (pendingPtsUs > targetUs) {
                    // No frame rendered yet in this stream segment (start or
                    // just after a seek): this earliest frame is the closest
                    // available cover for the target.
                    renderPending()
                    return
                }
                renderPending()
                if (decoderEnded) return
                continue
            }
            if (decoderEnded) {
                if (currentPtsUs == Long.MIN_VALUE && heldPtsBeforeSeekUs != Long.MIN_VALUE) {
                    // Seek landed past EOF: the texture still holds the
                    // pre-seek frame, so report it as current again.
                    currentPtsUs = heldPtsBeforeSeekUs
                    heldPtsBeforeSeekUs = Long.MIN_VALUE
                }
                return
            }
            pumpDecoder(cancelled)
        }
    }

    private fun renderPending() {
        val index = pendingIndex
        val ptsUs = pendingPtsUs
        val eos = pendingHasEos
        pendingIndex = -1
        codec.releaseOutputBuffer(index, true)
        latchFrame()
        currentPtsUs = ptsUs
        heldPtsBeforeSeekUs = Long.MIN_VALUE
        if (eos) decoderEnded = true
        markProgress()
    }

    private fun releasePending() {
        if (pendingIndex >= 0) {
            val index = pendingIndex
            pendingIndex = -1
            runCatching { codec.releaseOutputBuffer(index, false) }
        }
    }

    private fun pumpDecoder(cancelled: () -> Boolean) {
        while (pendingIndex < 0 && !decoderEnded) {
            if (cancelled()) throw CancellationException("Surface export cancelled")
            while (!inputEosQueued && feedInput()) {
                if (cancelled()) throw CancellationException("Surface export cancelled")
            }
            when (val result = codec.dequeueOutputBuffer(decoderInfo, POLL_TIMEOUT_US)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> checkStall()
                LEGACY_OUTPUT_BUFFERS_CHANGED -> Unit
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> markProgress()
                else -> if (result >= 0) {
                    handleOutput(result, decoderInfo)
                } else {
                    throw IllegalStateException("Webcam decoder dequeue result $result")
                }
            }
        }
    }

    private fun feedInput(): Boolean {
        val inputIndex = codec.dequeueInputBuffer(0L)
        if (inputIndex < 0) return false
        val sampleTimeUs = extractor.sampleTime
        if (sampleTimeUs < 0L) {
            codec.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            inputEosQueued = true
            markProgress()
            return false
        }
        val flags = extractor.sampleFlags
        if (flags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED != 0) {
            throw UnsupportedOperationException("Encrypted webcam samples cannot be decoded")
        }
        if (flags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME != 0) {
            throw UnsupportedOperationException("Partial webcam samples cannot be decoded")
        }
        val buffer = codec.getInputBuffer(inputIndex)
            ?: throw IllegalStateException("Webcam decoder input buffer unavailable")
        buffer.clear()
        val size = extractor.readSampleData(buffer, 0)
        if (size < 0) throw IllegalStateException("Could not read webcam sample at $sampleTimeUs")
        codec.queueInputBuffer(inputIndex, 0, size, sampleTimeUs, 0)
        extractor.advance()
        markProgress()
        return true
    }

    private fun handleOutput(index: Int, info: MediaCodec.BufferInfo) {
        val flags = info.flags
        val eos = flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        if (info.size <= 0 || flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
            codec.releaseOutputBuffer(index, false)
            if (eos) decoderEnded = true
            markProgress()
            return
        }
        val ptsUs = info.presentationTimeUs
        if (ptsUs <= lastDecodedUs) {
            codec.releaseOutputBuffer(index, false)
            throw IllegalStateException("Webcam decoder timestamps are not monotonic ($ptsUs <= $lastDecodedUs)")
        }
        lastDecodedUs = ptsUs
        pendingIndex = index
        pendingPtsUs = ptsUs
        pendingHasEos = eos
        markProgress()
    }

    private fun markProgress() {
        lastProgressMs = SystemClock.elapsedRealtime()
    }

    private fun checkStall() {
        if (SystemClock.elapsedRealtime() - lastProgressMs > stallTimeoutMs) {
            throw IllegalStateException("Webcam decoder made no progress for ${stallTimeoutMs / 1000} seconds")
        }
    }

    // ------------------------------------------------------------------ //
    // Open-time validation / codec setup
    // ------------------------------------------------------------------ //

    private fun findWebcamTrack(extractor: MediaExtractor): Int {
        for (index in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/")) return index
        }
        throw UnsupportedOperationException("Webcam file has no video track")
    }

    /** Minimum sample PTS among the first samples (decode order may lead with a B-frame offset). */
    private fun probeOriginUs(extractor: MediaExtractor): Long {
        var minPts = Long.MAX_VALUE
        var seen = 0
        while (seen < 32) {
            val t = extractor.sampleTime
            if (t < 0L) break
            if (t < minPts) minPts = t
            if (!extractor.advance()) break
            seen++
        }
        if (minPts == Long.MAX_VALUE) {
            throw UnsupportedOperationException("Webcam file has no video samples")
        }
        return minPts
    }

    private fun createDecoder(inputFormat: MediaFormat, surface: Surface, mime: String): MediaCodec {
        val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { info ->
                !info.isEncoder &&
                    info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
            }
            .sortedBy { if (it.isHardwareAccelerated) 0 else 1 }
        if (candidates.isEmpty()) {
            throw UnsupportedOperationException("No $mime webcam decoder available")
        }
        var lastError: Throwable? = null
        for (info in candidates) {
            for (withHints in listOf(true, false)) {
                var created: MediaCodec? = null
                try {
                    // Strip the container rotation: the shader applies
                    // rotationDeg itself (see the class doc) and the buffer
                    // must stay in raw orientation.
                    val format = MediaFormat(inputFormat).apply {
                        removeKey(MediaFormat.KEY_ROTATION)
                        setInteger(KEY_ALLOW_FRAME_DROP, 0)
                        if (withHints) {
                            setInteger(MediaFormat.KEY_OPERATING_RATE, 240)
                            setInteger(MediaFormat.KEY_PRIORITY, 0)
                        }
                    }
                    val codec = MediaCodec.createByCodecName(info.name)
                    created = codec
                    codec.configure(format, surface, null, 0)
                    codec.start()
                    stallTimeoutMs = SurfaceTranscoderPolicy.stallTimeoutMs(info.isHardwareAccelerated)
                    return codec
                } catch (error: Throwable) {
                    lastError = error
                    runCatching { created?.stop() }
                    runCatching { created?.release() }
                }
            }
        }
        throw UnsupportedOperationException("No compatible $mime webcam decoder", lastError)
    }

    /**
     * 8-bit SDR gate mirroring the main source rules, except that rotation
     * is allowed (it is handled by the shader): rejects HDR transfers,
     * BT.2020 primaries, HDR10+/Dolby metadata and non-8-bit profiles so an
     * exotic webcam track falls back to WebCodecs instead of exporting
     * washed-out or wrong colours.
     */
    private fun validateWebcamFormat(format: MediaFormat, mime: String) {
        if (!SurfaceTranscoderPolicy.isSupportedSdrMime(mime)) {
            throw UnsupportedOperationException("Webcam mime is $mime (8-bit SDR AVC/HEVC only)")
        }
        val transfer = formatIntOrNull(format, MediaFormat.KEY_COLOR_TRANSFER)
        if (transfer == MediaFormat.COLOR_TRANSFER_ST2084 || transfer == MediaFormat.COLOR_TRANSFER_HLG) {
            throw UnsupportedOperationException("Webcam video has an HDR transfer function")
        }
        val standard = formatIntOrNull(format, MediaFormat.KEY_COLOR_STANDARD)
        if (standard == MediaFormat.COLOR_STANDARD_BT2020) {
            throw UnsupportedOperationException("Webcam video uses BT.2020 color primaries")
        }
        if (format.containsKey(KEY_HDR_STATIC_INFO) ||
            format.containsKey(KEY_HDR10_PLUS_INFO) ||
            format.containsKey("dolby-vision-profile") ||
            format.containsKey("dolby-vision-level")
        ) {
            throw UnsupportedOperationException("Webcam video carries HDR metadata")
        }
        val profile = formatIntOrNull(format, MediaFormat.KEY_PROFILE)
        if (profile != null) {
            val allowed = if (mime.equals(SurfaceTranscoderPolicy.VIDEO_MIME_HEVC, ignoreCase = true)) {
                setOf(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
            } else {
                setOf(
                    MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
                    MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline,
                    MediaCodecInfo.CodecProfileLevel.AVCProfileMain,
                    MediaCodecInfo.CodecProfileLevel.AVCProfileExtended,
                    MediaCodecInfo.CodecProfileLevel.AVCProfileHigh,
                )
            }
            if (profile !in allowed) {
                throw UnsupportedOperationException("Webcam profile $profile is not 8-bit SDR ($mime)")
            }
        }
        val rotation = formatIntOrNull(format, MediaFormat.KEY_ROTATION)
        if (rotation != null && normalizeRotation(rotation) !in SurfaceTranscoderPolicy.WEBCAM_ROTATION_DEGREES) {
            throw UnsupportedOperationException("Webcam rotation $rotation is not a multiple of 90 degrees")
        }
    }

    private fun normalizeRotation(rotationDeg: Int): Int = ((rotationDeg % 360) + 360) % 360

    private fun formatIntOrNull(format: MediaFormat, key: String): Int? =
        if (format.containsKey(key)) format.getInteger(key) else null

    private companion object {
        const val TAG = "WebcamFrameSource"
        const val POLL_TIMEOUT_US = 10_000L
        const val STALL_TIMEOUT_MS = 30_000L
        const val FORWARD_SEEK_THRESHOLD_US = 2_000_000L
        const val LEGACY_OUTPUT_BUFFERS_CHANGED = -3
        const val KEY_ALLOW_FRAME_DROP = "allow-frame-drop"
        const val KEY_HDR_STATIC_INFO = "hdr-static-info"
        const val KEY_HDR10_PLUS_INFO = "hdr10-plus-info"
    }
}
