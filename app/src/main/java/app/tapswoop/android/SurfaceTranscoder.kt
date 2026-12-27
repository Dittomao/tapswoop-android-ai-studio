package app.tapswoop.android

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "SurfaceExport"
private const val VIDEO_MIME = MediaFormat.MIMETYPE_VIDEO_AVC
private const val AUDIO_MIME = MediaFormat.MIMETYPE_AUDIO_AAC
private const val MAX_AUDIO_SAMPLE_BYTES = 16L * 1024 * 1024
private const val MAX_VIDEO_SAMPLE_BYTES = 32 * 1024 * 1024
private const val POLL_TIMEOUT_US = 10_000L
private const val STALL_TIMEOUT_MS = 30_000L
private const val SPOOL_HEADER_BYTES = 16
private const val SPOOL_INITIAL_BODY_BYTES = 512 * 1024
private const val LEGACY_OUTPUT_BUFFERS_CHANGED = -3 // Deprecated MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED
private const val KEY_ALLOW_FRAME_DROP = "allow-frame-drop" // API 29; constant added in API 31
private const val KEY_HDR_STATIC_INFO = "hdr-static-info"
private const val KEY_HDR10_PLUS_INFO = "hdr10-plus-info"
private const val KEY_SAR_WIDTH = "sar-width"
private const val KEY_SAR_HEIGHT = "sar-height"
private const val QTI_LOW_LATENCY_KEY = "vendor.qti-ext-enc-low-latency.enable"
private const val MIN_PARALLEL_FREE_HEADROOM_BYTES = 128L * 1024 * 1024

/** Hardware MediaCodec compositor-to-MP4 export for continuous SDR recordings. */
internal object SurfaceTranscoder {
    /**
     * Transcodes [source] through hardware AVC decoding, [SurfaceCompositor],
     * and hardware AVC encoding into [destination]. Returns the encoder name.
     *
     * On devices with >= 2 concurrent hardware encoder instances and sufficient
     * scratch space, clips >= 12 s encode as 2 GOP-aligned chunks in parallel
     * (measured ~436 fps combined vs ~258 fps single on SM8635 with identical
     * SPS/PPS and visual quality). Any non-cancel parallel error cleanly falls
     * back to a single chunk.
     */
    fun run(
        source: File,
        destination: File,
        plan: SurfacePlan,
        cancelled: () -> Boolean,
        preparedAudio: File? = null,
        chunk0Share: Double = SurfaceTranscoderPolicy.DEFAULT_CHUNK0_SHARE,
        progress: (Int) -> Unit,
    ): String {
        require(source.isFile && source.canonicalFile != destination.canonicalFile)
        require(!plan.hasSourceMap || !plan.audio || preparedAudio != null) {
            "Trimmed surface export with audio requires a prepared audio file"
        }
        ensureNotCancelled(cancelled)

        val encoderSpec = selectEncoderSpec(plan)
        val estimatedBytes = plan.bitrate.toLong() * plan.frameCount / (8L * plan.fps)
        val usableSpace = destination.parentFile?.usableSpace ?: 0L
        val canParallel = encoderSpec.maxConcurrentInstances >= 2 &&
            usableSpace >= estimatedBytes * 2L + MIN_PARALLEL_FREE_HEADROOM_BYTES
        val chunks = SurfaceTranscoderPolicy.computeChunkRanges(
            frameCount = plan.frameCount,
            fps = plan.fps,
            keyIntervalFrames = plan.keyInterval,
            maxChunks = if (canParallel) 2 else 1,
            chunk0Share = chunk0Share,
        )
        if (chunks.size == 2) {
            try {
                return runParallelTwoChunk(
                    source, destination, plan, encoderSpec, chunks, preparedAudio, cancelled, progress,
                )
            } catch (error: CancellationException) {
                // Chunk 1 failures raise siblingFailed, which makes chunk 0 throw
                // CancellationException; only treat it as user cancel if cancelled() is true.
                if (cancelled()) throw error
                Log.w(TAG, "Parallel 2-chunk export aborted internally; retrying single chunk", error)
                if (destination.exists()) destination.delete()
                progress(0)
            } catch (error: Throwable) {
                if (cancelled()) throw CancellationException("Surface export cancelled")
                Log.w(TAG, "Parallel 2-chunk export unavailable; retrying single chunk", error)
                if (destination.exists()) destination.delete()
                progress(0)
            }
        }
        return runSingleChunk(source, destination, plan, encoderSpec, preparedAudio, cancelled, progress)
    }

    private fun openAudio(source: File, plan: SurfacePlan, preparedAudio: File?): EncodedAudioSource? =
        when {
            !plan.audio -> null
            preparedAudio != null -> AudioPassthrough.open(preparedAudio, 0L)
            else -> AudioPassthrough.open(source, plan.audioDelayUs)
        }

    private fun runSingleChunk(
        source: File,
        destination: File,
        plan: SurfacePlan,
        encoderSpec: EncoderSpec,
        preparedAudio: File?,
        cancelled: () -> Boolean,
        progress: (Int) -> Unit,
    ): String {
        val startedMs = SystemClock.elapsedRealtime()
        val originPtsUs = probeOriginPtsUs(source, plan)
        var videoExtractor: MediaExtractor? = null
        var audio: EncodedAudioSource? = null
        var encoder: HardwareEncoder? = null
        var compositor: SurfaceCompositor? = null
        var decoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        try {
            val extractor = MediaExtractor()
            videoExtractor = extractor
            extractor.setDataSource(source.path)
            val videoTrack = findVideoTrack(extractor, plan)
            extractor.selectTrack(videoTrack)
            val inputFormat = extractor.getTrackFormat(videoTrack)
            audio = openAudio(source, plan, preparedAudio)
            ensureNotCancelled(cancelled)

            val createdEncoder = createEncoder(encoderSpec, plan)
            encoder = createdEncoder
            val createdCompositor = SurfaceCompositor(createdEncoder.surface, plan)
            compositor = createdCompositor
            val createdDecoder = createDecoder(inputFormat, createdCompositor.decoderSurface)
            decoder = createdDecoder

            val createdMuxer = MediaMuxer(destination.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = createdMuxer
            createdMuxer.setOrientationHint(0)
            val audioTrack = audio?.let { createdMuxer.addTrack(it.format) } ?: -1

            ensureNotCancelled(cancelled)
            val sink = MuxerSink(createdMuxer, audio, audioTrack, plan.fps)
            val stats = ChunkPipeline(
                label = "single",
                plan = plan,
                range = SurfaceTranscoderPolicy.ChunkRange(0, plan.frameCount),
                originPtsUs = originPtsUs,
                videoExtractor = extractor,
                encoder = createdEncoder.codec,
                decoder = createdDecoder,
                compositor = createdCompositor,
                sink = sink,
                cancelled = cancelled,
                onFrame = { done -> progress(minOf(plan.frameCount - 1, done)) },
            ).execute()
            sink.finish { ensureNotCancelled(cancelled) }
            createdMuxer.stop()
            if (destination.length() <= 0L) {
                throw IOException("Surface export produced an empty file")
            }
            val totalMs = (SystemClock.elapsedRealtime() - startedMs).coerceAtLeast(1L)
            Log.i(
                TAG,
                "single done: ${plan.frameCount}f v${plan.version} pieces=${plan.pieceStarts.size} " +
                    "${plan.width}x${plan.height} ${totalMs}ms " +
                    "(${plan.frameCount * 1000 / totalMs} fps) enc=${createdEncoder.name} " +
                    "ll=${createdEncoder.lowLatency} opRate=${createdEncoder.operatingRate} " +
                    "prio=${createdEncoder.priority} ipf=${createdEncoder.iFrameIntervalSec}s " +
                    "seek=${stats.seekWarmupMs}ms decodeWait=${stats.decodeWaitMs}ms draw=${stats.drawMs}ms " +
                    "drain=${stats.drainMs}ms sink=${stats.sinkMs}ms",
            )
            return createdEncoder.name
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { compositor?.close() }
            runCatching { encoder?.codec?.stop() }
            runCatching { encoder?.codec?.release() }
            runCatching { encoder?.surface?.release() }
            runCatching { videoExtractor?.release() }
            runCatching { audio?.close() }
            runCatching { muxer?.release() }
        }
    }

    private fun runParallelTwoChunk(
        source: File,
        destination: File,
        plan: SurfacePlan,
        encoderSpec: EncoderSpec,
        chunks: List<SurfaceTranscoderPolicy.ChunkRange>,
        preparedAudio: File?,
        cancelled: () -> Boolean,
        progress: (Int) -> Unit,
    ): String {
        val startedMs = SystemClock.elapsedRealtime()
        val chunk0 = chunks[0]
        val chunk1 = chunks[1]
        val spoolFile = File(destination.parentFile ?: error("Missing export temp dir"), "${destination.name}.chunk1.spool")
        val siblingFailed = AtomicBoolean(false)
        val combinedCancelled = { cancelled() || siblingFailed.get() }
        val chunk0Frames = AtomicInteger(0)
        val chunk1Frames = AtomicInteger(0)
        // Keep reported frame below totalFrames until status.done so progress
        // does not appear stalled at 100% during thread join and spool merge.
        val reportCombined = { progress(minOf(plan.frameCount - 1, chunk0Frames.get() + chunk1Frames.get())) }

        // Determine the true first video PTS before seeking either chunk.
        val originPtsUs = probeOriginPtsUs(source, plan)
        var chunk1Error: Throwable? = null
        var chunk1Format: MediaFormat? = null
        var chunk1Stats: ChunkStats? = null
        var chunk1Name = ""
        val chunk1Thread = Thread({
            var videoExtractor: MediaExtractor? = null
            var encoder: HardwareEncoder? = null
            var compositor: SurfaceCompositor? = null
            var decoder: MediaCodec? = null
            var spool: SpoolSink? = null
            try {
                val extractor = MediaExtractor()
                videoExtractor = extractor
                extractor.setDataSource(source.path)
                val videoTrack = findVideoTrack(extractor, plan)
                extractor.selectTrack(videoTrack)
                val inputFormat = extractor.getTrackFormat(videoTrack)
                val createdEncoder = createEncoder(encoderSpec, plan)
                encoder = createdEncoder
                chunk1Name = createdEncoder.name
                val createdCompositor = SurfaceCompositor(createdEncoder.surface, plan)
                compositor = createdCompositor
                compositor.seekToFrame(chunk1.startFrame)
                val createdDecoder = createDecoder(inputFormat, createdCompositor.decoderSurface)
                decoder = createdDecoder
                val createdSpool = SpoolSink(spoolFile, chunk1.startFrame, plan.fps)
                spool = createdSpool
                chunk1Stats = ChunkPipeline(
                    label = "chunk1",
                    plan = plan,
                    range = chunk1,
                    originPtsUs = originPtsUs,
                    videoExtractor = extractor,
                    encoder = createdEncoder.codec,
                    decoder = createdDecoder,
                    compositor = createdCompositor,
                    sink = createdSpool,
                    cancelled = combinedCancelled,
                    onFrame = { done ->
                        chunk1Frames.set(done)
                        reportCombined()
                    },
                ).execute()
                chunk1Format = createdSpool.encoderFormat
                    ?: throw IllegalStateException("Chunk 1 produced no encoder format")
                createdSpool.close()
                spool = null
            } catch (error: Throwable) {
                chunk1Error = error
                siblingFailed.set(true)
                if (!cancelled()) Log.w(TAG, "Chunk 1 failed; aborting parallel pass", error)
            } finally {
                runCatching { spool?.close() }
                runCatching { decoder?.stop() }
                runCatching { decoder?.release() }
                runCatching { compositor?.close() }
                runCatching { encoder?.codec?.stop() }
                runCatching { encoder?.codec?.release() }
                runCatching { encoder?.surface?.release() }
                runCatching { videoExtractor?.release() }
            }
        }, "tapswoop-export-chunk1")

        var videoExtractor: MediaExtractor? = null
        var audio: EncodedAudioSource? = null
        var encoder: HardwareEncoder? = null
        var compositor: SurfaceCompositor? = null
        var decoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var joinStarted = false
        try {
            val extractor = MediaExtractor()
            videoExtractor = extractor
            extractor.setDataSource(source.path)
            val videoTrack = findVideoTrack(extractor, plan)
            extractor.selectTrack(videoTrack)
            val inputFormat = extractor.getTrackFormat(videoTrack)
            audio = openAudio(source, plan, preparedAudio)
            ensureNotCancelled(cancelled)

            val createdEncoder = createEncoder(encoderSpec, plan)
            encoder = createdEncoder
            val createdCompositor = SurfaceCompositor(createdEncoder.surface, plan)
            compositor = createdCompositor
            val createdDecoder = createDecoder(inputFormat, createdCompositor.decoderSurface)
            decoder = createdDecoder

            val createdMuxer = MediaMuxer(destination.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = createdMuxer
            createdMuxer.setOrientationHint(0)
            val audioTrack = audio?.let { createdMuxer.addTrack(it.format) } ?: -1

            chunk1Thread.start()
            joinStarted = true

            val sink = MuxerSink(createdMuxer, audio, audioTrack, plan.fps)
            val chunk0Stats = ChunkPipeline(
                label = "chunk0",
                plan = plan,
                range = chunk0,
                originPtsUs = originPtsUs,
                videoExtractor = extractor,
                encoder = createdEncoder.codec,
                decoder = createdDecoder,
                compositor = createdCompositor,
                sink = sink,
                cancelled = combinedCancelled,
                onFrame = { done ->
                    chunk0Frames.set(done)
                    reportCombined()
                },
            ).execute()

            // Wait for chunk 1 to finish encoding & close its spool before appending.
            try {
                chunk1Thread.join()
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                siblingFailed.set(true)
                throw CancellationException("Surface export interrupted")
            }
            ensureNotCancelled(cancelled)
            chunk1Error?.let { throw it }

            val chunk0Format = sink.encoderFormat ?: throw IllegalStateException("Chunk 0 produced no format")
            val otherFormat = chunk1Format ?: throw IllegalStateException("Chunk 1 produced no format")
            verifyCompatibleFormats(chunk0Format, otherFormat, plan)

            val mergeStartMs = SystemClock.elapsedRealtime()
            val appended = appendSpool(spoolFile, chunk1, plan.fps, sink) {
                ensureNotCancelled(cancelled)
            }
            if (appended != chunk1.endFrame - chunk1.startFrame) {
                throw IllegalStateException("Appended $appended of ${chunk1.endFrame - chunk1.startFrame} chunk 1 frames")
            }
            sink.finish { ensureNotCancelled(cancelled) }
            createdMuxer.stop()
            val mergeMs = SystemClock.elapsedRealtime() - mergeStartMs
            if (destination.length() <= 0L) {
                throw IOException("Surface export produced an empty file")
            }
            val totalMs = (SystemClock.elapsedRealtime() - startedMs).coerceAtLeast(1L)
            Log.i(
                TAG,
                "2-chunk done: ${plan.frameCount}f v${plan.version} pieces=${plan.pieceStarts.size} " +
                    "split=${chunk1.startFrame}/${plan.frameCount} ${plan.width}x${plan.height} " +
                    "${totalMs}ms (${plan.frameCount * 1000 / totalMs} fps) enc=${createdEncoder.name}/$chunk1Name " +
                    "ll=${createdEncoder.lowLatency} opRate=${createdEncoder.operatingRate} " +
                    "prio=${createdEncoder.priority} ipf=${createdEncoder.iFrameIntervalSec}s merge=${mergeMs}ms " +
                    "c0(seek=${chunk0Stats.seekWarmupMs} dec=${chunk0Stats.decodeWaitMs} draw=${chunk0Stats.drawMs} drain=${chunk0Stats.drainMs}) " +
                    "c1(seek=${chunk1Stats?.seekWarmupMs} dec=${chunk1Stats?.decodeWaitMs} draw=${chunk1Stats?.drawMs} drain=${chunk1Stats?.drainMs})",
            )
            return createdEncoder.name
        } finally {
            siblingFailed.set(true)
            if (joinStarted) {
                runCatching { chunk1Thread.join(10_000L) }
            }
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { compositor?.close() }
            runCatching { encoder?.codec?.stop() }
            runCatching { encoder?.codec?.release() }
            runCatching { encoder?.surface?.release() }
            runCatching { videoExtractor?.release() }
            runCatching { audio?.close() }
            runCatching { muxer?.release() }
            runCatching { spoolFile.delete() }
        }
    }

    private fun appendSpool(
        spoolFile: File,
        range: SurfaceTranscoderPolicy.ChunkRange,
        fps: Int,
        sink: MuxerSink,
        checkActive: () -> Unit,
    ): Int {
        val info = MediaCodec.BufferInfo()
        val header = ByteBuffer.allocateDirect(SPOOL_HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
        var body = ByteBuffer.allocateDirect(SPOOL_INITIAL_BODY_BYTES)
        var written = 0
        FileInputStream(spoolFile).channel.use { channel ->
            while (true) {
                header.clear()
                if (!readFully(channel, header, allowEofAtStart = true)) break
                header.flip()
                val size = header.int
                val localPtsUs = header.long
                val flags = header.int
                if (size !in 1..MAX_VIDEO_SAMPLE_BYTES) {
                    throw IllegalStateException("Invalid spooled video sample size $size")
                }
                if (written == 0 && (flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) == 0) {
                    throw IllegalStateException("Chunk 1 did not start on an IDR keyframe")
                }
                if (size > body.capacity()) {
                    var nextCap = body.capacity()
                    while (nextCap < size) nextCap = minOf(MAX_VIDEO_SAMPLE_BYTES, nextCap * 2)
                    body = ByteBuffer.allocateDirect(nextCap)
                }
                body.clear()
                body.limit(size)
                readFully(channel, body, allowEofAtStart = false)
                body.flip()
                val expectedPtsUs = SurfaceTranscoderPolicy.framePtsUs(range.startFrame + written, fps)
                val expectedLocalUs = SurfaceTranscoderPolicy.framePtsUs(written, fps)
                if (kotlin.math.abs(localPtsUs - expectedLocalUs) > 1L) {
                    throw IllegalStateException("Chunk 1 sample $written local PTS $localPtsUs != $expectedLocalUs")
                }
                checkActive()
                info.set(0, size, expectedPtsUs, flags)
                sink.writeSample(body, info, expectedPtsUs, checkActive)
                written++
            }
        }
        return written
    }

    private fun readFully(channel: FileChannel, buffer: ByteBuffer, allowEofAtStart: Boolean): Boolean {
        val startRemaining = buffer.remaining()
        while (buffer.hasRemaining()) {
            val read = channel.read(buffer)
            if (read < 0) {
                if (allowEofAtStart && buffer.remaining() == startRemaining) return false
                throw EOFException("Truncated chunk 1 spool")
            }
        }
        return true
    }

    private fun verifyCompatibleFormats(first: MediaFormat, second: MediaFormat, plan: SurfacePlan) {
        val csd0Match = SurfaceTranscoderPolicy.csdMatches(
            bytesOf(first, "csd-0"),
            bytesOf(first, "csd-1"),
            bytesOf(second, "csd-0"),
            bytesOf(second, "csd-1"),
        )
        if (!csd0Match) {
            throw IllegalStateException("Chunk encoders emitted mismatched SPS/PPS")
        }
        val (w2, h2) = visibleSize(second)
        if (w2 != plan.width || h2 != plan.height) {
            throw IllegalStateException("Chunk 1 output size ${w2}x$h2 != ${plan.width}x${plan.height}")
        }
        for (key in listOf(
            MediaFormat.KEY_COLOR_STANDARD,
            MediaFormat.KEY_COLOR_RANGE,
            MediaFormat.KEY_COLOR_TRANSFER,
        )) {
            if (formatIntOrNull(first, key) != formatIntOrNull(second, key)) {
                throw IllegalStateException("Chunk encoders emitted mismatched $key")
            }
        }
    }

    private fun bytesOf(format: MediaFormat, key: String): ByteArray? {
        val buffer = format.getByteBuffer(key) ?: return null
        val dup = buffer.duplicate()
        val bytes = ByteArray(dup.remaining())
        dup.get(bytes)
        return bytes
    }

    private fun probeOriginPtsUs(source: File, plan: SurfacePlan): Long {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(source.path)
            val track = findVideoTrack(extractor, plan)
            extractor.selectTrack(track)
            var minPts = Long.MAX_VALUE
            var seen = 0
            while (seen < 32) {
                val t = extractor.sampleTime
                if (t < 0L) break
                if (t < minPts) minPts = t
                if (!extractor.advance()) break
                seen++
            }
            if (minPts == Long.MAX_VALUE) throw IllegalStateException("Source video has no samples")
            minPts
        } finally {
            extractor.release()
        }
    }

    private fun ensureNotCancelled(cancelled: () -> Boolean) {
        if (cancelled()) throw CancellationException("Surface export cancelled")
    }

    private fun findVideoTrack(extractor: MediaExtractor, plan: SurfacePlan): Int {
        var videoTrack = -1
        var videoFormat: MediaFormat? = null
        for (index in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(index)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/")) {
                videoTrack = index
                videoFormat = format
                break
            }
        }
        if (videoTrack < 0 || videoFormat == null) {
            throw UnsupportedOperationException("Source has no video track")
        }
        val mime = videoFormat.getString(MediaFormat.KEY_MIME)
        if (!mime.equals(VIDEO_MIME, ignoreCase = true)) {
            throw UnsupportedOperationException("Source video is $mime, not H.264 AVC")
        }
        validateSdrAndOrientation(videoFormat)
        val (width, height) = visibleSize(videoFormat)
        if (width != plan.sourceWidth || height != plan.sourceHeight) {
            throw UnsupportedOperationException(
                "Source is ${width}x$height, expected ${plan.sourceWidth}x${plan.sourceHeight}",
            )
        }
        val sarWidth = formatIntOrNull(videoFormat, KEY_SAR_WIDTH)
        val sarHeight = formatIntOrNull(videoFormat, KEY_SAR_HEIGHT)
        if (sarWidth != null && sarHeight != null &&
            sarWidth > 0 && sarHeight > 0 && sarWidth != sarHeight
        ) {
            throw UnsupportedOperationException("Source has non-square pixels ($sarWidth:$sarHeight)")
        }
        return videoTrack
    }

    private data class EncoderSpec(
        val name: String,
        val level: Int,
        val maxSupportedRate: Double?,
        val maxConcurrentInstances: Int,
    )

    private fun selectEncoderSpec(plan: SurfacePlan): EncoderSpec {
        val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
            info.isEncoder && info.isHardwareAccelerated &&
                info.supportedTypes.any { it.equals(VIDEO_MIME, ignoreCase = true) }
        }
        if (candidates.isEmpty()) {
            throw UnsupportedOperationException("No hardware H.264 encoder available")
        }
        var lastError: Throwable? = null
        for (info in candidates) {
            val capabilities = try {
                info.getCapabilitiesForType(VIDEO_MIME)
            } catch (error: Throwable) {
                lastError = error
                continue
            }
            val videoCapabilities = capabilities.videoCapabilities ?: continue
            val encoderCapabilities = capabilities.encoderCapabilities ?: continue
            if (!encoderCapabilities.isBitrateModeSupported(
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                )
            ) {
                lastError = UnsupportedOperationException("${info.name} has no VBR mode")
                continue
            }
            if (plan.bitrate !in videoCapabilities.bitrateRange ||
                !videoCapabilities.areSizeAndRateSupported(plan.width, plan.height, plan.fps.toDouble())
            ) continue
            val highLevels = capabilities.profileLevels
                .filter { it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh }
                .map { it.level }
            val level = SurfaceTranscoderPolicy.selectAvcHighLevel(
                highLevels,
                plan.width,
                plan.height,
                plan.fps,
                plan.bitrate,
            )
            if (level == null) {
                lastError = UnsupportedOperationException(
                    "${info.name} has no AVC High level covering ${plan.width}x${plan.height}@${plan.fps} ${plan.bitrate}bps",
                )
                continue
            }
            val maxRate = runCatching {
                videoCapabilities.getSupportedFrameRatesFor(plan.width, plan.height).upper
            }.getOrNull()
            return EncoderSpec(
                name = info.name,
                level = level,
                maxSupportedRate = maxRate,
                maxConcurrentInstances = capabilities.maxSupportedInstances,
            )
        }
        throw UnsupportedOperationException(
            "No compatible hardware H.264 High/VBR encoder",
            lastError,
        )
    }

    private fun createEncoder(spec: EncoderSpec, plan: SurfacePlan): HardwareEncoder {
        val iFrameSec = SurfaceTranscoderPolicy.iFrameIntervalSeconds(plan.keyInterval, plan.fps)
        val safeOpRate = SurfaceTranscoderPolicy.safeOperatingRate(plan.fps, spec.maxSupportedRate)
        val supportsVendorLowLatency = spec.name.startsWith("c2.qti.") &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            runCatching {
                val probe = MediaCodec.createByCodecName(spec.name)
                try {
                    QTI_LOW_LATENCY_KEY in probe.supportedVendorParameters
                } finally {
                    probe.release()
                }
            }.getOrDefault(false)

        // Try fastest quality-neutral QTI config first (verified 0.9996 SSIM /
        // 56.4 dB vs default on SM8635, ~1.9x single and ~3.2x 2-chunk speedup),
        // then relax optional hints cleanly on drivers that reject them.
        data class Attempt(
            val lowLatency: Boolean,
            val opRate: Int?,
            val priority: Int?,
            val maxBFrames: Boolean,
            val noFrameDrop: Boolean,
        )
        val attempts = buildList {
            if (supportsVendorLowLatency) {
                add(Attempt(lowLatency = true, opRate = safeOpRate, priority = 0, maxBFrames = true, noFrameDrop = true))
            }
            add(Attempt(lowLatency = false, opRate = safeOpRate, priority = 0, maxBFrames = true, noFrameDrop = true))
            add(Attempt(lowLatency = false, opRate = safeOpRate, priority = 0, maxBFrames = true, noFrameDrop = false))
            add(Attempt(lowLatency = false, opRate = null, priority = 1, maxBFrames = true, noFrameDrop = false))
            add(Attempt(lowLatency = false, opRate = null, priority = null, maxBFrames = false, noFrameDrop = false))
        }
        var lastError: Throwable? = null
        for (attempt in attempts) {
            var codec: MediaCodec? = null
            var surface: Surface? = null
            try {
                val format = MediaFormat.createVideoFormat(VIDEO_MIME, plan.width, plan.height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, plan.bitrate)
                    // Editor renders full-range RGB with Rec.709 primaries.
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                    setInteger(MediaFormat.KEY_FRAME_RATE, plan.fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameSec)
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                    setInteger(MediaFormat.KEY_LEVEL, spec.level)
                    if (attempt.noFrameDrop) setInteger(KEY_ALLOW_FRAME_DROP, 0)
                    if (attempt.maxBFrames) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    attempt.opRate?.let { setInteger(MediaFormat.KEY_OPERATING_RATE, it) }
                    attempt.priority?.let { setInteger(MediaFormat.KEY_PRIORITY, it) }
                    if (attempt.lowLatency) setInteger(QTI_LOW_LATENCY_KEY, 1)
                }
                val created = MediaCodec.createByCodecName(spec.name)
                codec = created
                created.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val createdSurface = created.createInputSurface()
                surface = createdSurface
                created.start()
                return HardwareEncoder(
                    codec = created,
                    surface = createdSurface,
                    name = spec.name,
                    lowLatency = attempt.lowLatency,
                    operatingRate = attempt.opRate,
                    priority = attempt.priority,
                    iFrameIntervalSec = iFrameSec,
                )
            } catch (error: Throwable) {
                lastError = error
                runCatching { codec?.stop() }
                runCatching { codec?.release() }
                runCatching { surface?.release() }
            }
        }
        throw UnsupportedOperationException("Could not configure ${spec.name}", lastError)
    }

    private fun createDecoder(inputFormat: MediaFormat, surface: Surface): MediaCodec {
        val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
            !info.isEncoder && info.isHardwareAccelerated &&
                info.supportedTypes.any { it.equals(VIDEO_MIME, ignoreCase = true) }
        }
        if (candidates.isEmpty()) {
            throw UnsupportedOperationException("No hardware H.264 decoder available")
        }
        val maxRate = maxOf(60, 240)
        var lastError: Throwable? = null
        for (info in candidates) {
            for (withHints in listOf(true, false)) {
                var codec: MediaCodec? = null
                try {
                    val format = MediaFormat(inputFormat).apply {
                        setInteger(KEY_ALLOW_FRAME_DROP, 0)
                        if (withHints) {
                            setInteger(MediaFormat.KEY_OPERATING_RATE, maxRate)
                            setInteger(MediaFormat.KEY_PRIORITY, 0)
                        }
                    }
                    val created = MediaCodec.createByCodecName(info.name)
                    codec = created
                    created.configure(format, surface, null, 0)
                    created.start()
                    return created
                } catch (error: Throwable) {
                    lastError = error
                    runCatching { codec?.stop() }
                    runCatching { codec?.release() }
                }
            }
        }
        throw UnsupportedOperationException("No compatible hardware H.264 decoder", lastError)
    }
}

private class HardwareEncoder(
    val codec: MediaCodec,
    val surface: Surface,
    val name: String,
    val lowLatency: Boolean,
    val operatingRate: Int?,
    val priority: Int?,
    val iFrameIntervalSec: Int,
)

private interface EncodedVideoSink {
    fun onFormat(format: MediaFormat)
    fun writeSample(buffer: ByteBuffer, info: MediaCodec.BufferInfo, expectedPtsUs: Long, checkActive: () -> Unit)
}

private interface EncodedAudioSource : AutoCloseable {
    val format: MediaFormat
    fun writeDue(muxer: MediaMuxer, track: Int, throughUs: Long, checkActive: () -> Unit)
}

private class MuxerSink(
    private val muxer: MediaMuxer,
    private val audio: EncodedAudioSource?,
    private val audioTrack: Int,
    private val fps: Int,
) : EncodedVideoSink {
    var encoderFormat: MediaFormat? = null
        private set
    private var videoTrack = -1
    private var muxerStarted = false

    override fun onFormat(format: MediaFormat) {
        if (videoTrack >= 0) throw IllegalStateException("Encoder output format changed twice")
        encoderFormat = format
        videoTrack = muxer.addTrack(format)
        if (!muxerStarted) {
            muxer.start()
            muxerStarted = true
        }
    }

    override fun writeSample(
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo,
        expectedPtsUs: Long,
        checkActive: () -> Unit,
    ) {
        if (!muxerStarted || videoTrack < 0) {
            throw IllegalStateException("Encoder produced a sample before its format")
        }
        audio?.writeDue(muxer, audioTrack, expectedPtsUs, checkActive)
        muxer.writeSampleData(videoTrack, buffer, info)
    }

    fun finish(checkActive: () -> Unit) {
        if (!muxerStarted) throw IllegalStateException("Encoder produced no video samples")
        audio?.writeDue(muxer, audioTrack, Long.MAX_VALUE, checkActive)
    }
}

private class SpoolSink(
    file: File,
    private val startFrame: Int,
    private val fps: Int,
) : EncodedVideoSink, AutoCloseable {
    var encoderFormat: MediaFormat? = null
        private set
    private var channel: FileChannel? = FileOutputStream(file).channel
    private val header = ByteBuffer.allocateDirect(SPOOL_HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)

    override fun onFormat(format: MediaFormat) {
        if (encoderFormat != null) throw IllegalStateException("Chunk 1 encoder format changed twice")
        encoderFormat = format
    }

    override fun writeSample(
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo,
        expectedPtsUs: Long,
        checkActive: () -> Unit,
    ) {
        val out = channel ?: throw IllegalStateException("Spool sink closed")
        val size = info.size
        if (size !in 1..MAX_VIDEO_SAMPLE_BYTES) {
            throw IllegalStateException("Invalid encoded video sample size $size")
        }
        val localPtsUs = expectedPtsUs - SurfaceTranscoderPolicy.framePtsUs(startFrame, fps)
        header.clear()
        header.putInt(size)
        header.putLong(localPtsUs)
        header.putInt(info.flags)
        header.flip()
        writeFully(out, header)
        writeFully(out, buffer)
    }

    private fun writeFully(out: FileChannel, buffer: ByteBuffer) {
        while (buffer.hasRemaining()) {
            out.write(buffer)
        }
    }

    override fun close() {
        val out = channel ?: return
        channel = null
        out.close()
    }
}

private class ChunkStats(
    val seekWarmupMs: Long,
    val decodeWaitMs: Long,
    val drawMs: Long,
    val drainMs: Long,
    val sinkMs: Long,
)

private class ChunkPipeline(
    private val label: String,
    private val plan: SurfacePlan,
    private val range: SurfaceTranscoderPolicy.ChunkRange,
    private val originPtsUs: Long,
    private val videoExtractor: MediaExtractor,
    private val encoder: MediaCodec,
    private val decoder: MediaCodec,
    private val compositor: SurfaceCompositor,
    private val sink: EncodedVideoSink,
    private val cancelled: () -> Boolean,
    private val onFrame: (Int) -> Unit,
) {
    private val encoderInfo = MediaCodec.BufferInfo()
    private val decoderInfo = MediaCodec.BufferInfo()
    private val totalFrames = range.endFrame - range.startFrame
    private var encodedFrames = 0
    private var outputIndex = range.startFrame
    private var encoderEos = false

    private var inputEosQueued = false
    private var decoderEnded = false
    private var lastDecodedPtsUs = Long.MIN_VALUE
    private var checkedChunk0Origin = false
    private var requireOriginMatch = false

    // Unrendered current buffer is only held while seeking to a piece/chunk start.
    private var currentPtsUs: Long? = null
    private var heldCurrentIndex = -1
    private var pendingIndex = -1
    private var pendingPtsUs = 0L
    private var pendingHasEos = false

    private var lastProgressMs = SystemClock.elapsedRealtime()
    private var seekWarmupNs = 0L
    private var decodeWaitNs = 0L
    private var drawNs = 0L
    private var drainNs = 0L
    private var sinkNs = 0L

    fun execute(): ChunkStats {
        try {
            val subRanges = SurfaceTranscoderPolicy.subRangesForPieces(range, plan.pieceStarts)
            for ((subIdx, sub) in subRanges.withIndex()) {
                val targetUs = plan.sourceTimeUs(sub.startFrame)
                val needsSeek = subIdx > 0 || sub.startFrame > 0 || (plan.hasSourceMap && targetUs > 0.0)
                if (subIdx > 0) {
                    releaseBuffers()
                    decoder.flush()
                    resetDecoderState()
                }
                if (needsSeek) {
                    val seekStart = System.nanoTime()
                    seekExtractorTo(targetUs)
                    seekToTargetFrame(targetUs)
                    seekWarmupNs += System.nanoTime() - seekStart
                }
                requireOriginMatch = subIdx == 0 && !needsSeek
                encodeFramesUntil(sub.endFrame)
            }
            releaseBuffers()
            if (outputIndex != range.endFrame) {
                throw IllegalStateException("$label rendered ${outputIndex - range.startFrame} of $totalFrames frames")
            }
            ensureActive()
            finishEncoder()
            return ChunkStats(
                seekWarmupMs = seekWarmupNs / 1_000_000L,
                decodeWaitMs = decodeWaitNs / 1_000_000L,
                drawMs = drawNs / 1_000_000L,
                drainMs = drainNs / 1_000_000L,
                sinkMs = sinkNs / 1_000_000L,
            )
        } finally {
            releaseBuffers()
        }
    }

    private fun resetDecoderState() {
        inputEosQueued = false
        decoderEnded = false
        lastDecodedPtsUs = Long.MIN_VALUE
        currentPtsUs = null
        heldCurrentIndex = -1
        pendingIndex = -1
        pendingPtsUs = 0L
        pendingHasEos = false
    }

    private fun seekExtractorTo(targetUs: Double) {
        val seekUs = originPtsUs + targetUs.toLong()
        videoExtractor.seekTo(seekUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val landedUs = videoExtractor.sampleTime
        if (landedUs < 0L || landedUs > seekUs + 500_000L / plan.fps) {
            throw IllegalStateException("$label seek landed past target ($landedUs > $seekUs)")
        }
    }

    private fun seekToTargetFrame(targetUs: Double) {
        while (true) {
            ensureActive()
            val current = currentPtsUs
            if (current == null) {
                if (pendingIndex < 0) {
                    if (decoderEnded) throw IllegalStateException("$label seek produced no frames")
                    pumpDecoder()
                    continue
                }
                // Hold the decoded frame without rendering until we know whether
                // it covers targetUs.
                heldCurrentIndex = pendingIndex
                currentPtsUs = pendingPtsUs
                pendingIndex = -1
                if (pendingHasEos) decoderEnded = true
                markProgress()
                continue
            }
            if (pendingIndex >= 0) {
                val next = pendingPtsUs
                if (next <= current) throw IllegalStateException("$label decoder timestamps are not monotonic")
                val boundaryUs = SurfaceTranscoderPolicy.frameBoundaryUs(current, next, plan.fps)
                if (targetUs <= boundaryUs) {
                    // This held frame covers targetUs; render it to GPU.
                    val renderIndex = heldCurrentIndex
                    heldCurrentIndex = -1
                    decoder.releaseOutputBuffer(renderIndex, true)
                    compositor.latchFrame(cancelled)
                    markProgress()
                    return
                }
                // Still before targetUs; discard without GPU render.
                val dropIndex = heldCurrentIndex
                heldCurrentIndex = -1
                decoder.releaseOutputBuffer(dropIndex, false)
                heldCurrentIndex = pendingIndex
                currentPtsUs = pendingPtsUs
                pendingIndex = -1
                if (pendingHasEos) decoderEnded = true
                markProgress()
                continue
            }
            if (decoderEnded) {
                val renderIndex = heldCurrentIndex
                heldCurrentIndex = -1
                decoder.releaseOutputBuffer(renderIndex, true)
                compositor.latchFrame(cancelled)
                markProgress()
                return
            }
            pumpDecoder()
        }
    }

    private fun encodeFramesUntil(subEndFrame: Int) {
        while (outputIndex < subEndFrame) {
            ensureActive()
            val current = currentPtsUs
            if (current == null) {
                if (pendingIndex < 0) {
                    if (decoderEnded) throw IllegalStateException("$label source video produced no frames")
                    pumpDecoder()
                    continue
                }
                latchPending()
                continue
            }
            if (pendingIndex >= 0) {
                val next = pendingPtsUs
                if (next <= current) {
                    throw IllegalStateException("$label decoder timestamps are not monotonic")
                }
                val boundaryUs = SurfaceTranscoderPolicy.frameBoundaryUs(current, next, plan.fps)
                drawThrough(boundaryUs, subEndFrame)
                if (outputIndex >= subEndFrame) break
                latchPending()
                continue
            }
            if (decoderEnded) {
                drawThrough(Double.POSITIVE_INFINITY, subEndFrame)
                break
            }
            pumpDecoder()
        }
        if (outputIndex != subEndFrame) {
            throw IllegalStateException("$label rendered through frame $outputIndex, expected $subEndFrame")
        }
        ensureActive()
    }

    private fun pumpDecoder() {
        val start = System.nanoTime()
        try {
            while (pendingIndex < 0 && !decoderEnded) {
                ensureActive()
                while (!inputEosQueued && feedDecoderInput()) ensureActive()
                when (val result = decoder.dequeueOutputBuffer(decoderInfo, POLL_TIMEOUT_US)) {
                    MediaCodec.INFO_TRY_AGAIN_LATER -> checkStall()
                    LEGACY_OUTPUT_BUFFERS_CHANGED -> Unit
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> markProgress()
                    else -> if (result >= 0) {
                        handleDecoderOutput(result, decoderInfo)
                    } else {
                        throw IllegalStateException("$label unexpected decoder dequeue result $result")
                    }
                }
            }
        } finally {
            decodeWaitNs += System.nanoTime() - start
        }
    }

    private fun feedDecoderInput(): Boolean {
        val inputIndex = decoder.dequeueInputBuffer(0L)
        if (inputIndex < 0) return false
        val sampleTimeUs = videoExtractor.sampleTime
        if (sampleTimeUs < 0L) {
            decoder.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            inputEosQueued = true
            markProgress()
            return false
        }
        val flags = videoExtractor.sampleFlags
        if (flags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED != 0) {
            throw UnsupportedOperationException("Protected video cannot be decoded")
        }
        if (flags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME != 0) {
            throw UnsupportedOperationException("Partial video samples cannot be decoded")
        }
        val buffer = decoder.getInputBuffer(inputIndex)
            ?: throw IllegalStateException("Decoder input buffer unavailable")
        buffer.clear()
        val size = videoExtractor.readSampleData(buffer, 0)
        if (size < 0) throw IllegalStateException("Could not read video sample at $sampleTimeUs")
        decoder.queueInputBuffer(inputIndex, 0, size, sampleTimeUs, 0)
        videoExtractor.advance()
        markProgress()
        return true
    }

    private fun handleDecoderOutput(index: Int, info: MediaCodec.BufferInfo) {
        val flags = info.flags
        val eos = flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        if (info.size <= 0 || flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
            decoder.releaseOutputBuffer(index, false)
            if (eos) decoderEnded = true
            markProgress()
            return
        }
        val rawPtsUs = info.presentationTimeUs
        if (requireOriginMatch && !checkedChunk0Origin) {
            checkedChunk0Origin = true
            val driftUs = kotlin.math.abs(rawPtsUs - originPtsUs)
            if (driftUs > 1_000L) {
                decoder.releaseOutputBuffer(index, false)
                throw UnsupportedOperationException(
                    "Source video has a first-frame PTS gap ($driftUs us from origin)",
                )
            }
        }
        val relativePtsUs = rawPtsUs - originPtsUs
        if (relativePtsUs < 0L || relativePtsUs <= lastDecodedPtsUs) {
            decoder.releaseOutputBuffer(index, false)
            throw IllegalStateException("$label decoder timestamps are not monotonic ($relativePtsUs <= $lastDecodedPtsUs)")
        }
        lastDecodedPtsUs = relativePtsUs
        pendingIndex = index
        pendingPtsUs = relativePtsUs
        pendingHasEos = eos
        markProgress()
    }

    private fun latchPending() {
        ensureActive()
        val index = pendingIndex
        val ptsUs = pendingPtsUs
        val eos = pendingHasEos
        val current = currentPtsUs
        if (current != null && ptsUs <= current) {
            throw IllegalStateException("$label decoder timestamps are not monotonic")
        }
        pendingIndex = -1
        decoder.releaseOutputBuffer(index, true)
        compositor.latchFrame(cancelled)
        currentPtsUs = ptsUs
        if (eos) decoderEnded = true
        markProgress()
    }

    private fun drawThrough(boundaryUs: Double, subEndFrame: Int) {
        while (outputIndex < subEndFrame) {
            val localIndex = outputIndex - range.startFrame
            val localPtsUs = SurfaceTranscoderPolicy.framePtsUs(localIndex, plan.fps)
            if (plan.sourceTimeUs(outputIndex) > boundaryUs) break
            ensureActive()
            val index = outputIndex
            drainEncoder(0L)
            val drawStart = System.nanoTime()
            compositor.draw(index, localPtsUs)
            drawNs += System.nanoTime() - drawStart
            outputIndex = index + 1
            markProgress()
            onFrame(localIndex + 1)
        }
    }

    private fun releaseBuffers() {
        if (heldCurrentIndex >= 0) {
            val index = heldCurrentIndex
            heldCurrentIndex = -1
            runCatching { decoder.releaseOutputBuffer(index, false) }
        }
        if (pendingIndex >= 0) {
            val index = pendingIndex
            pendingIndex = -1
            runCatching { decoder.releaseOutputBuffer(index, false) }
        }
    }

    private fun drainEncoder(firstTimeoutUs: Long) {
        val start = System.nanoTime()
        try {
            var timeoutUs = firstTimeoutUs
            while (true) {
                ensureActive()
                val result = encoder.dequeueOutputBuffer(encoderInfo, timeoutUs)
                timeoutUs = 0L
                when {
                    result == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                    result == LEGACY_OUTPUT_BUFFERS_CHANGED -> Unit
                    result == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        handleEncoderFormat()
                        markProgress()
                    }
                    result >= 0 -> {
                        handleEncoderOutput(result, encoderInfo)
                        if (encoderEos) return
                    }
                    else -> throw IllegalStateException("$label unexpected encoder dequeue result $result")
                }
            }
        } finally {
            drainNs += System.nanoTime() - start
        }
    }

    private fun handleEncoderFormat() {
        val format = encoder.outputFormat
        val mime = format.getString(MediaFormat.KEY_MIME)
        if (!mime.equals(VIDEO_MIME, ignoreCase = true)) {
            throw UnsupportedOperationException("Encoder produced $mime instead of H.264")
        }
        val (width, height) = visibleSize(format)
        if (width != plan.width || height != plan.height) {
            throw IllegalStateException(
                "Encoder produced ${width}x$height instead of ${plan.width}x${plan.height}",
            )
        }
        sink.onFormat(format)
    }

    private fun handleEncoderOutput(index: Int, info: MediaCodec.BufferInfo) {
        val flags = info.flags
        val eos = flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        if (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
            encoder.releaseOutputBuffer(index, false)
            if (eos) finishEncoderOutput()
            return
        }
        if (info.size > 0) {
            if (encodedFrames >= totalFrames) {
                throw IllegalStateException("$label encoder produced more than $totalFrames frames")
            }
            val expectedLocalPtsUs = SurfaceTranscoderPolicy.framePtsUs(encodedFrames, plan.fps)
            if (info.presentationTimeUs != expectedLocalPtsUs) {
                throw IllegalStateException(
                    "$label encoder frame $encodedFrames PTS ${info.presentationTimeUs} does not match $expectedLocalPtsUs",
                )
            }
            val buffer = encoder.getOutputBuffer(index)
                ?: throw IllegalStateException("Encoder output buffer unavailable")
            buffer.position(info.offset)
            buffer.limit(info.offset + info.size)
            val rebasedPtsUs = SurfaceTranscoderPolicy.framePtsUs(range.startFrame + encodedFrames, plan.fps)
            val sinkStart = System.nanoTime()
            sink.writeSample(buffer, info, rebasedPtsUs, ::ensureActive)
            sinkNs += System.nanoTime() - sinkStart
            encodedFrames++
            markProgress()
        }
        encoder.releaseOutputBuffer(index, false)
        if (eos) finishEncoderOutput()
    }

    private fun finishEncoderOutput() {
        encoderEos = true
        if (encodedFrames != totalFrames) {
            throw IllegalStateException("$label encoder ended after $encodedFrames of $totalFrames frames")
        }
    }

    private fun finishEncoder() {
        ensureActive()
        if (!encoderEos) encoder.signalEndOfInputStream()
        while (!encoderEos) {
            ensureActive()
            drainEncoder(POLL_TIMEOUT_US)
            if (!encoderEos) checkStall()
        }
        if (encodedFrames != totalFrames) {
            throw IllegalStateException("$label encoded $encodedFrames of $totalFrames frames")
        }
    }

    private fun markProgress() {
        lastProgressMs = SystemClock.elapsedRealtime()
    }

    private fun checkStall() {
        if (SystemClock.elapsedRealtime() - lastProgressMs > STALL_TIMEOUT_MS) {
            throw IllegalStateException(
                "$label made no progress for ${STALL_TIMEOUT_MS / 1000} seconds",
            )
        }
    }

    private fun ensureActive() {
        if (cancelled()) throw CancellationException("Surface export cancelled")
        checkStall()
    }
}

private class AudioPassthrough private constructor(
    private val extractor: MediaExtractor,
    private val trackIndex: Int,
    override val format: MediaFormat,
    private val audioDelayUs: Long,
) : EncodedAudioSource {
    private var buffer = ByteBuffer.allocateDirect(64 * 1024)
    private val sample = MediaCodec.BufferInfo()
    private val originUs: Long
    private var lastWrittenUs = -1L

    init {
        extractor.selectTrack(trackIndex)
        originUs = extractor.sampleTime
        require(originUs >= 0L) { "Missing first AAC sample" }
    }

    override fun writeDue(muxer: MediaMuxer, track: Int, throughUs: Long, checkActive: () -> Unit) {
        while (extractor.sampleTime >= 0L) {
            val ptsUs = extractor.sampleTime - originUs + audioDelayUs
            if (ptsUs > throughUs) return
            checkActive()
            require(ptsUs > lastWrittenUs) { "Non-monotonic AAC timestamps" }
            val flags = extractor.sampleFlags
            require(flags and (MediaExtractor.SAMPLE_FLAG_ENCRYPTED or MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) == 0)
            val bytes = extractor.sampleSize
            require(bytes in 1..MAX_AUDIO_SAMPLE_BYTES) { "Invalid AAC sample size" }
            if (bytes > buffer.capacity()) buffer = ByteBuffer.allocateDirect(bytes.toInt())
            buffer.clear()
            check(extractor.readSampleData(buffer, 0) == bytes.toInt()) { "Truncated AAC sample" }
            val sync = flags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
            sample.set(0, bytes.toInt(), ptsUs, if (sync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
            muxer.writeSampleData(track, buffer, sample)
            lastWrittenUs = ptsUs
            extractor.advance()
        }
    }

    override fun close() = extractor.release()

    companion object {
        fun open(file: File, audioDelayUs: Long): AudioPassthrough {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(file.path)
                val tracks = (0 until extractor.trackCount).filter {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                }
                val track = tracks.single()
                val format = extractor.getTrackFormat(track)
                require(format.getString(MediaFormat.KEY_MIME) == AUDIO_MIME)
                return AudioPassthrough(extractor, track, format, audioDelayUs)
            } catch (error: Throwable) {
                extractor.release()
                throw error
            }
        }
    }
}

private fun validateSdrAndOrientation(format: MediaFormat) {
    val rotation = formatInt(format, MediaFormat.KEY_ROTATION)
    if (((rotation % 360) + 360) % 360 != 0) {
        throw UnsupportedOperationException("Source video is rotated ($rotation degrees)")
    }
    val transfer = formatIntOrNull(format, MediaFormat.KEY_COLOR_TRANSFER)
    if (transfer == MediaFormat.COLOR_TRANSFER_ST2084 || transfer == MediaFormat.COLOR_TRANSFER_HLG) {
        throw UnsupportedOperationException("Source video has an HDR transfer function")
    }
    val standard = formatIntOrNull(format, MediaFormat.KEY_COLOR_STANDARD)
    if (standard == MediaFormat.COLOR_STANDARD_BT2020) {
        throw UnsupportedOperationException("Source video uses BT.2020 color primaries")
    }
    if (format.containsKey(KEY_HDR_STATIC_INFO) ||
        format.containsKey(KEY_HDR10_PLUS_INFO) ||
        format.containsKey("dolby-vision-profile") ||
        format.containsKey("dolby-vision-level")
    ) {
        throw UnsupportedOperationException("Source video carries HDR metadata")
    }
}

private fun visibleSize(format: MediaFormat): Pair<Int, Int> {
    val width = formatInt(format, MediaFormat.KEY_WIDTH)
    val height = formatInt(format, MediaFormat.KEY_HEIGHT)
    val left = formatIntOrNull(format, MediaFormat.KEY_CROP_LEFT) ?: return width to height
    val top = formatIntOrNull(format, MediaFormat.KEY_CROP_TOP) ?: return width to height
    val right = formatIntOrNull(format, MediaFormat.KEY_CROP_RIGHT) ?: return width to height
    val bottom = formatIntOrNull(format, MediaFormat.KEY_CROP_BOTTOM) ?: return width to height
    val croppedWidth = right - left + 1
    val croppedHeight = bottom - top + 1
    if (left < 0 || top < 0 || croppedWidth <= 0 || croppedHeight <= 0 ||
        croppedWidth > width || croppedHeight > height
    ) {
        return width to height
    }
    return croppedWidth to croppedHeight
}

private fun formatInt(format: MediaFormat, key: String): Int =
    formatIntOrNull(format, key) ?: 0

private fun formatIntOrNull(format: MediaFormat, key: String): Int? =
    if (format.containsKey(key)) format.getInteger(key) else null
