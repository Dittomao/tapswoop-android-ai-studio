package app.tapswoop.android

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.StatFs
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.io.File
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
private const val POLL_TIMEOUT_US = 10_000L
private const val STALL_TIMEOUT_MS = 30_000L
private const val LEGACY_OUTPUT_BUFFERS_CHANGED = -3 // Deprecated MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED
private const val KEY_ALLOW_FRAME_DROP = "allow-frame-drop" // API 29; constant added in API 31
private const val KEY_CROP_LEFT = "crop-left"
private const val KEY_CROP_TOP = "crop-top"
private const val KEY_CROP_RIGHT = "crop-right"
private const val KEY_CROP_BOTTOM = "crop-bottom"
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
        webcamFile: File? = null,
        chunk0Share: Double = SurfaceTranscoderPolicy.DEFAULT_CHUNK0_SHARE,
        progress: (Int) -> Unit,
    ): String {
        require(source.isFile && source.canonicalFile != destination.canonicalFile)
        require(!plan.hasSourceMap || !plan.audio || preparedAudio != null) {
            "Trimmed surface export with audio requires a prepared audio file"
        }
        // A webcam plan without its file would silently export without the
        // overlay; fail so the caller falls back to WebCodecs instead. The
        // file itself is resolved/validated by NativeBridge (media registry)
        // before reaching here.
        require(plan.webcam == null || webcamFile != null) {
            "Surface plan has a webcam overlay but no webcam file was supplied"
        }
        if (webcamFile != null) {
            require(webcamFile.canonicalFile != source.canonicalFile) {
                "Webcam file must differ from the source video"
            }
        }
        ensureNotCancelled(cancelled)

        val encoderSpecs = selectEncoderSpecs(plan)
        var lastError: Throwable? = null
        // Decoders that failed at configure time are skipped inside createDecoder.
        // Decoders that configure but break mid-stream are recorded here and the
        // same encoder candidate is retried with the next decoder, so a buggy
        // vendor hardware decoder cannot prevent the software decoder fallback.
        val excludedDecoders = mutableSetOf<String>()
        for (encoderSpec in encoderSpecs) {
            retrySameEncoder@ while (true) {
                ensureNotCancelled(cancelled)
                val estimatedBytes = encoderSpec.bitrate.toLong() * plan.frameCount / (8L * plan.fps)
                val usableSpace = availableBytes(destination.parentFile ?: destination)
                // Software and single-instance encoders stay single-chunk: two CPU
                // encodes on a budget phone only add heat and spool overhead.
                val canParallel = encoderSpec.hardware &&
                    encoderSpec.maxConcurrentInstances >= 2 &&
                    usableSpace != null &&
                    usableSpace >= estimatedBytes * 2L + MIN_PARALLEL_FREE_HEADROOM_BYTES
                // A webcam overlay needs a second decoder instance, which can
                // exceed device decoder caps alongside two parallel chunks: force
                // the single-chunk path whenever the plan carries a webcam.
                val chunks = SurfaceTranscoderPolicy.computeChunkRanges(
                    frameCount = plan.frameCount,
                    fps = plan.fps,
                    keyIntervalFrames = plan.keyInterval,
                    maxChunks = if (canParallel && plan.webcam == null) 2 else 1,
                    chunk0Share = chunk0Share,
                )
                val stallTimeoutMs = SurfaceTranscoderPolicy.stallTimeoutMs(encoderSpec.hardware)
                try {
                    if (chunks.size == 2) {
                        try {
                            return runParallelTwoChunk(
                                source, destination, plan, encoderSpec, chunks, preparedAudio,
                                cancelled, progress, stallTimeoutMs, excludedDecoders,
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
                    return runSingleChunk(
                        source, destination, plan, encoderSpec, preparedAudio, webcamFile,
                        cancelled, progress, stallTimeoutMs, excludedDecoders,
                    )
                } catch (error: DecoderRuntimeFailure) {
                    if (cancelled()) throw CancellationException("Surface export cancelled")
                    if (excludedDecoders.add(error.decoderName)) {
                        Log.w(
                            TAG,
                            "Decoder ${error.decoderName} failed during export; retrying " +
                                "${encoderSpec.name} with the next decoder",
                            error.cause ?: error,
                        )
                        if (destination.exists()) destination.delete()
                        progress(0)
                        continue@retrySameEncoder
                    }
                    lastError = error
                    Log.w(
                        TAG,
                        "Encoder ${encoderSpec.name} (${encoderSpec.profileLabel()}/${encoderSpec.modeLabel()}) " +
                            "failed; trying next candidate",
                        error,
                    )
                    if (destination.exists()) destination.delete()
                    progress(0)
                    break@retrySameEncoder
                } catch (error: CancellationException) {
                    if (cancelled()) throw error
                    lastError = error
                    Log.w(
                        TAG,
                        "Encoder ${encoderSpec.name} (${encoderSpec.profileLabel()}/${encoderSpec.modeLabel()}) " +
                            "failed; trying next candidate",
                        error,
                    )
                    if (destination.exists()) destination.delete()
                    progress(0)
                    break@retrySameEncoder
                } catch (error: Throwable) {
                    if (cancelled()) throw CancellationException("Surface export cancelled")
                    lastError = error
                    Log.w(
                        TAG,
                        "Encoder ${encoderSpec.name} (${encoderSpec.profileLabel()}/${encoderSpec.modeLabel()}) " +
                            "failed; trying next candidate",
                        error,
                    )
                    if (destination.exists()) destination.delete()
                    progress(0)
                    break@retrySameEncoder
                }
            }
        }
        throw UnsupportedOperationException("No H.264 encoder could complete the export", lastError)
    }

    /**
     * Free bytes on the volume holding [path], or null when it cannot be
     * stat'ed; null fails open to a single chunk (matching
     * `ExportStreams.availableBytes`).
     */
    private fun availableBytes(path: File): Long? {
        // `path` may not exist yet; stat its nearest existing ancestor, which
        // is on the same volume.
        var candidate: File? = path
        while (candidate != null && !candidate.exists()) candidate = candidate.parentFile
        val target = candidate ?: return null
        return runCatching { StatFs(target.absolutePath).availableBytes }
            .getOrNull()
            ?.takeIf { it >= 0L }
    }

    /**
     * Builds the audio opener handed to [MuxerWriter], which invokes it on the
     * writer thread. A prepared file always wins when present -- even for a
     * passthrough-shaped plan with no source map (Wave B audio regions) -- with
     * origin 0; source passthrough anchors on the probed video origin. The
     * duration cap is the output CFR duration, extended by the plan tail.
     */
    private fun audioOpener(
        source: File,
        plan: SurfacePlan,
        preparedAudio: File?,
        originPtsUs: Long,
    ): () -> AudioPassthrough? {
        val videoDurationUs = SurfaceTranscoderPolicy.framePtsUs(plan.frameCount, plan.fps)
        return {
            when {
                !plan.audio -> null
                preparedAudio != null -> AudioPassthrough.open(
                    file = preparedAudio,
                    originPtsUs = 0L,
                    audioDelayUs = 0L,
                    videoDurationUs = videoDurationUs,
                    allowAudioTailUs = plan.allowAudioTailUs,
                    explicitDropPackets = plan.audioPrimingPackets,
                    sampleRateHint = plan.audioSampleRate,
                )
                else -> AudioPassthrough.open(
                    file = source,
                    originPtsUs = originPtsUs,
                    audioDelayUs = plan.audioDelayUs,
                    videoDurationUs = videoDurationUs,
                    allowAudioTailUs = plan.allowAudioTailUs,
                    explicitDropPackets = plan.audioPrimingPackets,
                    sampleRateHint = plan.audioSampleRate,
                )
            }
        }
    }

    private fun runSingleChunk(
        source: File,
        destination: File,
        plan: SurfacePlan,
        encoderSpec: EncoderSpec,
        preparedAudio: File?,
        webcamFile: File?,
        cancelled: () -> Boolean,
        progress: (Int) -> Unit,
        stallTimeoutMs: Long,
        excludedDecoders: Set<String>,
    ): String {
        val startedMs = SystemClock.elapsedRealtime()
        val originPtsUs = probeOriginPtsUs(source, plan)
        var videoExtractor: MediaExtractor? = null
        var encoder: HardwareEncoder? = null
        var compositor: SurfaceCompositor? = null
        var decoder: MediaCodec? = null
        var webcamSource: WebcamFrameSource? = null
        var writer: MuxerWriter? = null
        try {
            val extractor = MediaExtractor()
            videoExtractor = extractor
            extractor.setDataSource(source.path)
            val videoTrack = findVideoTrack(extractor, plan)
            extractor.selectTrack(videoTrack)
            val inputFormat = extractor.getTrackFormat(videoTrack)
            ensureNotCancelled(cancelled)

            val createdEncoder = createEncoder(encoderSpec, plan)
            encoder = createdEncoder
            val webcamEnabled = webcamFile != null && plan.webcam != null
            val createdCompositor = SurfaceCompositor(
                createdEncoder.surface,
                plan,
                enableWebcam = webcamEnabled,
            )
            compositor = createdCompositor
            val createdDecoder = createDecoder(
                inputFormat,
                createdCompositor.decoderSurface,
                plan.sourceMime,
                excludedDecoders,
            )
            decoder = createdDecoder.codec
            if (webcamEnabled) {
                val createdWebcamSource = WebcamFrameSource(
                    file = checkNotNull(webcamFile),
                    surface = checkNotNull(createdCompositor.webcamSurface) {
                        "Webcam surface unavailable"
                    },
                    header = checkNotNull(plan.webcam),
                    latchFrame = { createdCompositor.latchWebcamFrame(cancelled) },
                )
                webcamSource = createdWebcamSource
                createdCompositor.setWebcamRotationDeg(createdWebcamSource.rotationDeg)
            }

            ensureNotCancelled(cancelled)
            // MediaMuxer + AudioPassthrough live on the writer thread from here.
            val createdWriter = MuxerWriter(
                destination = destination,
                fps = plan.fps,
                cancelled = cancelled,
                openAudio = audioOpener(source, plan, preparedAudio, originPtsUs),
            )
            writer = createdWriter
            val stats = ChunkPipeline(
                label = "single",
                plan = plan,
                range = SurfaceTranscoderPolicy.ChunkRange(0, plan.frameCount),
                originPtsUs = originPtsUs,
                videoExtractor = extractor,
                encoder = createdEncoder.codec,
                decoder = createdDecoder.codec,
                decoderName = createdDecoder.name,
                compositor = createdCompositor,
                sink = createdWriter.sink,
                cancelled = cancelled,
                webcamSource = webcamSource,
                onFrame = { done -> progress(minOf(plan.frameCount - 1, done)) },
                stallTimeoutMs = stallTimeoutMs,
            ).execute()
            createdWriter.finishAndJoin()
            if (destination.length() <= 0L) {
                throw IOException("Surface export produced an empty file")
            }
            val totalMs = (SystemClock.elapsedRealtime() - startedMs).coerceAtLeast(1L)
            Log.i(
                TAG,
                "single done: ${plan.frameCount}f v${plan.version} pieces=${plan.pieceStarts.size} " +
                    "${plan.width}x${plan.height} ${totalMs}ms " +
                    "(${plan.frameCount * 1000 / totalMs} fps) enc=${createdEncoder.name} " +
                    "dec=${createdDecoder.name} " +
                    "ll=${createdEncoder.lowLatency} opRate=${createdEncoder.operatingRate} " +
                    "prio=${createdEncoder.priority} ipf=${createdEncoder.iFrameIntervalSec}s " +
                    "seek=${stats.seekWarmupMs}ms decodeWait=${stats.decodeWaitMs}ms draw=${stats.drawMs}ms " +
                    "drain=${stats.drainMs}ms c0 sink=${stats.sinkMs}ms " +
                    "maxQ=${createdWriter.maxQueueDepth} writerBusy=${createdWriter.writerBusyMs}ms " +
                    "merge=${createdWriter.mergeMs}ms aacDrop=${createdWriter.audioDropPackets}",
            )
            return createdEncoder.name
        } finally {
            runCatching { writer?.abort() }
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            // The webcam codec feeds the compositor's webcam surface, so it
            // must stop before the compositor tears down its EGL context.
            runCatching { webcamSource?.close() }
            runCatching { compositor?.close() }
            runCatching { encoder?.codec?.stop() }
            runCatching { encoder?.codec?.release() }
            runCatching { encoder?.surface?.release() }
            runCatching { videoExtractor?.release() }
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
        stallTimeoutMs: Long,
        excludedDecoders: Set<String>,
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
                val createdDecoder = createDecoder(
                    inputFormat,
                    createdCompositor.decoderSurface,
                    plan.sourceMime,
                    excludedDecoders,
                )
                decoder = createdDecoder.codec
                val createdSpool = SpoolSink(spoolFile, chunk1.startFrame, plan.fps)
                spool = createdSpool
                chunk1Stats = ChunkPipeline(
                    label = "chunk1",
                    plan = plan,
                    range = chunk1,
                    originPtsUs = originPtsUs,
                    videoExtractor = extractor,
                    encoder = createdEncoder.codec,
                    decoder = createdDecoder.codec,
                    decoderName = createdDecoder.name,
                    compositor = createdCompositor,
                    sink = createdSpool,
                    cancelled = combinedCancelled,
                    onFrame = { done ->
                        chunk1Frames.set(done)
                        reportCombined()
                    },
                    stallTimeoutMs = stallTimeoutMs,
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
        var encoder: HardwareEncoder? = null
        var compositor: SurfaceCompositor? = null
        var decoder: MediaCodec? = null
        var writer: MuxerWriter? = null
        var joinStarted = false
        try {
            val extractor = MediaExtractor()
            videoExtractor = extractor
            extractor.setDataSource(source.path)
            val videoTrack = findVideoTrack(extractor, plan)
            extractor.selectTrack(videoTrack)
            val inputFormat = extractor.getTrackFormat(videoTrack)
            ensureNotCancelled(cancelled)

            val createdEncoder = createEncoder(encoderSpec, plan)
            encoder = createdEncoder
            val createdCompositor = SurfaceCompositor(createdEncoder.surface, plan)
            compositor = createdCompositor
            val createdDecoder = createDecoder(
                inputFormat,
                createdCompositor.decoderSurface,
                plan.sourceMime,
                excludedDecoders,
            )
            decoder = createdDecoder.codec

            chunk1Thread.start()
            joinStarted = true

            val createdWriter = MuxerWriter(
                destination = destination,
                fps = plan.fps,
                cancelled = combinedCancelled,
                openAudio = audioOpener(source, plan, preparedAudio, originPtsUs),
            )
            writer = createdWriter
            val sink = createdWriter.sink
            val chunk0Stats = ChunkPipeline(
                label = "chunk0",
                plan = plan,
                range = chunk0,
                originPtsUs = originPtsUs,
                videoExtractor = extractor,
                encoder = createdEncoder.codec,
                decoder = createdDecoder.codec,
                decoderName = createdDecoder.name,
                compositor = createdCompositor,
                sink = sink,
                cancelled = combinedCancelled,
                onFrame = { done ->
                    chunk0Frames.set(done)
                    reportCombined()
                },
                stallTimeoutMs = stallTimeoutMs,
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

            createdWriter.beginSpoolMerge(spoolFile, chunk1)
            createdWriter.finishAndJoin()
            if (createdWriter.spoolWrittenCount != chunk1.endFrame - chunk1.startFrame) {
                throw IllegalStateException(
                    "Appended ${createdWriter.spoolWrittenCount} of ${chunk1.endFrame - chunk1.startFrame} chunk 1 frames",
                )
            }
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
                    "prio=${createdEncoder.priority} ipf=${createdEncoder.iFrameIntervalSec}s " +
                    "merge=${createdWriter.mergeMs}ms maxQ=${createdWriter.maxQueueDepth} " +
                    "writerBusy=${createdWriter.writerBusyMs}ms aacDrop=${createdWriter.audioDropPackets} " +
                    "c0(seek=${chunk0Stats.seekWarmupMs} dec=${chunk0Stats.decodeWaitMs} draw=${chunk0Stats.drawMs} drain=${chunk0Stats.drainMs} sink=${chunk0Stats.sinkMs}ms) " +
                    "c1(seek=${chunk1Stats?.seekWarmupMs} dec=${chunk1Stats?.decodeWaitMs} draw=${chunk1Stats?.drawMs} drain=${chunk1Stats?.drainMs} sink=${chunk1Stats?.sinkMs}ms)",
            )
            return createdEncoder.name
        } finally {
            siblingFailed.set(true)
            if (joinStarted) {
                runCatching { chunk1Thread.join(10_000L) }
            }
            runCatching { writer?.abort() }
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { compositor?.close() }
            runCatching { encoder?.codec?.stop() }
            runCatching { encoder?.codec?.release() }
            runCatching { encoder?.surface?.release() }
            runCatching { videoExtractor?.release() }
            runCatching { spoolFile.delete() }
        }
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
        if (!mime.equals(plan.sourceMime, ignoreCase = true) ||
            !SurfaceTranscoderPolicy.isSupportedSdrMime(mime)
        ) {
            throw UnsupportedOperationException("Source video is $mime, not ${plan.sourceMime} (8-bit SDR AVC/HEVC only)")
        }
        validateSdrAndOrientation(videoFormat, plan.sourceMime)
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
        val profile: Int?,
        val level: Int?,
        val bitrate: Int,
        val bitrateMode: Int?,
        val maxSupportedRate: Double?,
        val maxConcurrentInstances: Int,
        val hardware: Boolean,
        /** 0 = exact portrait size/rate advertised; 1 = swapped advertised; 2 = not advertised. */
        val sizeRateRank: Int,
        /** True for the permissive fallback that omits profile/level/bitrate-mode keys. */
        val usesCodecDefaults: Boolean = false,
    ) {
        fun profileLabel(): String = when (profile) {
            null -> "default"
            MediaCodecInfo.CodecProfileLevel.AVCProfileHigh -> "high"
            MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedHigh -> "constrained-high"
            MediaCodecInfo.CodecProfileLevel.AVCProfileMain -> "main"
            MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline -> "constrained-baseline"
            MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline -> "baseline"
            MediaCodecInfo.CodecProfileLevel.AVCProfileExtended -> "extended"
            else -> "profile$profile"
        }

        fun modeLabel(): String = when (bitrateMode) {
            null -> "default"
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR -> "vbr"
            else -> "cbr"
        }
    }

    private fun avcProfileRank(profile: Int): Int? = when (profile) {
        MediaCodecInfo.CodecProfileLevel.AVCProfileHigh -> 0
        MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedHigh -> 1
        MediaCodecInfo.CodecProfileLevel.AVCProfileMain -> 2
        MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline -> 3
        MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline -> 4
        MediaCodecInfo.CodecProfileLevel.AVCProfileExtended -> 5
        else -> null
    }

    private fun avcProfileBitrateFactor(profile: Int): Double =
        if (profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh ||
            profile == MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedHigh
        ) {
            SurfaceTranscoderPolicy.HIGH_PROFILE_BITRATE_FACTOR
        } else {
            SurfaceTranscoderPolicy.STANDARD_PROFILE_BITRATE_FACTOR
        }

    private fun avcModeRank(mode: Int?): Int = when (mode) {
        null -> 3
        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR -> 0
        else -> 1
    }

    /**
     * Ranked encoder candidates for [plan]. Hardware first, then any advertised
     * profile (High -> ConstrainedHigh -> Main -> Baseline/ConstrainedBaseline
     * -> Extended), VBR before CBR, and finally software encoders such as
     * `c2.android.avc.encoder`. Bitrate is clamped to both the encoder range
     * and the chosen level's profile-adjusted MaxBR. Every encoder also gets a
     * permissive codec-default candidate (no profile/level/bitrate-mode keys)
     * after its explicit candidates so drivers with incomplete capability
     * tables or strict configure() validation still run, slowly if needed,
     * instead of failing outright. `configure()` remains the final arbiter;
     * the caller walks this list until one succeeds.
     */
    private fun selectEncoderSpecs(plan: SurfacePlan): List<EncoderSpec> {
        val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(VIDEO_MIME, ignoreCase = true) }
        }
        if (candidates.isEmpty()) {
            throw UnsupportedOperationException("No H.264 encoder available")
        }
        val specs = ArrayList<EncoderSpec>()
        var lastError: Throwable? = null
        for (info in candidates) {
            val capabilities = try {
                info.getCapabilitiesForType(VIDEO_MIME)
            } catch (error: Throwable) {
                lastError = error
                null
            }
            val videoCapabilities = capabilities?.videoCapabilities
            val encoderCapabilities = capabilities?.encoderCapabilities
            val exact = videoCapabilities != null && runCatching {
                videoCapabilities.areSizeAndRateSupported(plan.width, plan.height, plan.fps.toDouble())
            }.getOrDefault(false)
            val swapped = videoCapabilities != null && !exact && runCatching {
                videoCapabilities.areSizeAndRateSupported(plan.height, plan.width, plan.fps.toDouble())
            }.getOrDefault(false)
            val sizeRateRank = when {
                exact -> 0
                swapped -> 1
                else -> 2
            }
            val levelsByProfile = capabilities?.let { caps ->
                runCatching { caps.profileLevels }.getOrNull()
                    ?.groupBy({ it.profile }, { it.level })
                    .orEmpty()
            }.orEmpty()
            val bitrateRange = runCatching { videoCapabilities?.bitrateRange }.getOrNull()
            val maxRate = if (videoCapabilities != null) {
                runCatching {
                    videoCapabilities.getSupportedFrameRatesFor(plan.width, plan.height).upper
                }.getOrNull() ?: runCatching {
                    videoCapabilities.getSupportedFrameRatesFor(plan.height, plan.width).upper
                }.getOrNull()
            } else {
                null
            }
            val maxInstances = capabilities?.maxSupportedInstances?.coerceAtLeast(1) ?: 1
            if (capabilities != null && videoCapabilities != null && encoderCapabilities != null) {
                for (profile in levelsByProfile.keys
                    .filter { avcProfileRank(it) != null }
                    .sortedBy { avcProfileRank(it) ?: Int.MAX_VALUE }
                ) {
                    val factor = avcProfileBitrateFactor(profile)
                    val level = SurfaceTranscoderPolicy.selectAvcLevelForExport(
                        profileBitrateFactor = factor,
                        advertisedLevels = levelsByProfile[profile].orEmpty(),
                        width = plan.width,
                        height = plan.height,
                        fps = plan.fps,
                        requestedBitrate = plan.bitrate,
                    )
                    if (level == null) {
                        lastError = UnsupportedOperationException(
                            "${info.name} profile $profile has no level covering ${plan.width}x${plan.height}@${plan.fps}",
                        )
                        continue
                    }
                    val bitrate = SurfaceTranscoderPolicy.clampBitrate(
                        requestedBitrate = plan.bitrate,
                        rangeMin = bitrateRange?.lower ?: 1,
                        rangeMax = bitrateRange?.upper ?: Int.MAX_VALUE,
                        level = level,
                        profileBitrateFactor = factor,
                    )
                    if (bitrate <= 0) continue
                    val modes = listOf(
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                    ).filter { mode ->
                        runCatching { encoderCapabilities.isBitrateModeSupported(mode) }.getOrDefault(false)
                    }
                    if (modes.isEmpty()) {
                        lastError = UnsupportedOperationException("${info.name} has no VBR/CBR bitrate mode")
                        continue
                    }
                    for (mode in modes) {
                        specs += EncoderSpec(
                            name = info.name,
                            profile = profile,
                            level = level,
                            bitrate = bitrate,
                            bitrateMode = mode,
                            maxSupportedRate = maxRate,
                            maxConcurrentInstances = maxInstances,
                            hardware = info.isHardwareAccelerated,
                            sizeRateRank = sizeRateRank,
                        )
                    }
                }
            }
            val defaultBitrate = if (bitrateRange != null &&
                bitrateRange.lower > 0 && bitrateRange.upper > 0
            ) {
                SurfaceTranscoderPolicy.clampBitrateToRange(
                    plan.bitrate,
                    bitrateRange.lower,
                    bitrateRange.upper,
                )
            } else {
                plan.bitrate
            }
            if (defaultBitrate > 0) {
                specs += EncoderSpec(
                    name = info.name,
                    profile = null,
                    level = null,
                    bitrate = defaultBitrate,
                    bitrateMode = null,
                    maxSupportedRate = maxRate,
                    maxConcurrentInstances = maxInstances,
                    hardware = info.isHardwareAccelerated,
                    sizeRateRank = sizeRateRank,
                    usesCodecDefaults = true,
                )
            }
        }
        if (specs.isEmpty()) {
            throw UnsupportedOperationException("No compatible H.264 encoder", lastError)
        }
        return specs.sortedWith(
            compareBy<EncoderSpec>(
                { !it.hardware },
                { it.sizeRateRank },
                { it.profile?.let { profile -> avcProfileRank(profile) } ?: Int.MAX_VALUE },
                { avcModeRank(it.bitrateMode) },
                { it.usesCodecDefaults },
                { -it.maxConcurrentInstances },
                { it.name },
            ),
        )
    }

    private fun createEncoder(spec: EncoderSpec, plan: SurfacePlan): HardwareEncoder {
        val iFrameSec = SurfaceTranscoderPolicy.iFrameIntervalSeconds(plan.keyInterval, plan.fps)
        val safeOpRate = SurfaceTranscoderPolicy.safeOperatingRate(plan.fps, spec.maxSupportedRate)
        val supportsVendorLowLatency = spec.hardware && spec.name.startsWith("c2.qti.") &&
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
        // then relax optional hints cleanly on drivers that reject them. The
        // candidate list already carries profile/level/mode/bitrate, so a
        // budget encoder gets its own advertised mode instead of High+VBR.
        data class Attempt(
            val lowLatency: Boolean,
            val opRate: Int?,
            val priority: Int?,
            val maxBFrames: Boolean,
            val noFrameDrop: Boolean,
            val colorMetadata: Boolean = true,
        )
        val attempts = buildList {
            if (supportsVendorLowLatency) {
                add(Attempt(lowLatency = true, opRate = safeOpRate, priority = 0, maxBFrames = true, noFrameDrop = true))
            }
            add(Attempt(lowLatency = false, opRate = safeOpRate, priority = 0, maxBFrames = true, noFrameDrop = true))
            add(Attempt(lowLatency = false, opRate = safeOpRate, priority = 0, maxBFrames = true, noFrameDrop = false))
            add(Attempt(lowLatency = false, opRate = null, priority = 1, maxBFrames = true, noFrameDrop = false))
            add(Attempt(lowLatency = false, opRate = null, priority = null, maxBFrames = false, noFrameDrop = false))
            // Some budget drivers reject MediaFormat color keys they do not
            // document; colour stays Rec.709 limited/full by default on most
            // devices, so retry once without them before giving up on a codec.
            add(
                Attempt(
                    lowLatency = false,
                    opRate = null,
                    priority = null,
                    maxBFrames = false,
                    noFrameDrop = false,
                    colorMetadata = false,
                ),
            )
        }
        var lastError: Throwable? = null
        for (attempt in attempts) {
            var codec: MediaCodec? = null
            var surface: Surface? = null
            try {
                val format = MediaFormat.createVideoFormat(VIDEO_MIME, plan.width, plan.height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, spec.bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, plan.fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameSec)
                    if (attempt.colorMetadata) {
                        // Editor renders full-range RGB with Rec.709 primaries.
                        setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                        setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
                        setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                    }
                    spec.bitrateMode?.let { setInteger(MediaFormat.KEY_BITRATE_MODE, it) }
                    if (spec.profile != null && spec.level != null) {
                        setInteger(MediaFormat.KEY_PROFILE, spec.profile)
                        setInteger(MediaFormat.KEY_LEVEL, spec.level)
                    }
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
        throw UnsupportedOperationException(
            "Could not configure ${spec.name} (${spec.profileLabel()}/${spec.modeLabel()})",
            lastError,
        )
    }

    private fun createDecoder(
        inputFormat: MediaFormat,
        surface: Surface,
        sourceMime: String,
        excludedDecoders: Set<String> = emptySet(),
    ): CreatedDecoder {
        require(SurfaceTranscoderPolicy.isSupportedSdrMime(sourceMime)) { "Unsupported sourceMime $sourceMime" }
        val allCandidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { info ->
                !info.isEncoder &&
                    info.supportedTypes.any { it.equals(sourceMime, ignoreCase = true) }
            }
            .sortedBy { if (it.isHardwareAccelerated) 0 else 1 }
        if (allCandidates.isEmpty()) {
            throw UnsupportedOperationException("No $sourceMime decoder available")
        }
        val candidates = allCandidates.filter { info -> info.name !in excludedDecoders }
        if (candidates.isEmpty()) {
            throw UnsupportedOperationException("No compatible $sourceMime decoder (${allCandidates.size} excluded)")
        }
        val maxRate = maxOf(60, 240)
        var lastError: Throwable? = null
        for (info in candidates) {
            // First try hints + vendor no-frame-drop key. Budget decoders can
            // reject either the optional keys or the vendor key itself, so
            // retry without each before moving to the next decoder.
            for ((withHints, allowFrameDrop) in listOf(
                true to true,
                true to false,
                false to false,
            )) {
                var codec: MediaCodec? = null
                try {
                    val format = MediaFormat(inputFormat).apply {
                        if (allowFrameDrop) setInteger(KEY_ALLOW_FRAME_DROP, 0)
                        if (withHints) {
                            setInteger(MediaFormat.KEY_OPERATING_RATE, maxRate)
                            setInteger(MediaFormat.KEY_PRIORITY, 0)
                        }
                    }
                    val created = MediaCodec.createByCodecName(info.name)
                    codec = created
                    created.configure(format, surface, null, 0)
                    created.start()
                    return CreatedDecoder(created, info.name)
                } catch (error: Throwable) {
                    lastError = error
                    runCatching { codec?.stop() }
                    runCatching { codec?.release() }
                }
            }
        }
        throw UnsupportedOperationException("No compatible $sourceMime decoder", lastError)
    }
}

private class CreatedDecoder(
    val codec: MediaCodec,
    val name: String,
)

/**
 * A decoder that configured/started but failed while decoding. Carrying the
 * decoder name lets [SurfaceTranscoder.run] exclude it and retry the same
 * encoder candidate with another decoder (typically the software decoder).
 */
private class DecoderRuntimeFailure(
    val decoderName: String,
    cause: Throwable,
) : Exception("Decoder $decoderName failed: ${cause.message ?: cause.javaClass.simpleName}", cause)

private class HardwareEncoder(
    val codec: MediaCodec,
    val surface: Surface,
    val name: String,
    val lowLatency: Boolean,
    val operatingRate: Int?,
    val priority: Int?,
    val iFrameIntervalSec: Int,
)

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
    private val decoderName: String,
    private val compositor: SurfaceCompositor,
    private val sink: EncodedVideoSink,
    private val cancelled: () -> Boolean,
    private val webcamSource: WebcamFrameSource? = null,
    private val onFrame: (Int) -> Unit,
    private val stallTimeoutMs: Long = STALL_TIMEOUT_MS,
) {
    // Allocated once at construction; ChunkPipeline already received the
    // cancelled lambda here, so per-frame sink calls reuse this ref instead
    // of allocating a fresh callable reference per encoded frame.
    private val activeCheck: () -> Unit = { ensureActive() }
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

    private inline fun <T> withDecoder(block: () -> T): T =
        try {
            block()
        } catch (error: DecoderRuntimeFailure) {
            throw error
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            throw DecoderRuntimeFailure(decoderName, error)
        }

    fun execute(): ChunkStats {
        try {
            val subRanges = SurfaceTranscoderPolicy.subRangesForPieces(range, plan.pieceStarts)
            for ((subIdx, sub) in subRanges.withIndex()) {
                val targetUs = plan.sourceTimeUs(sub.startFrame)
                val needsSeek = subIdx > 0 || sub.startFrame > 0 || (plan.hasSourceMap && targetUs > 0.0)
                if (subIdx > 0) {
                    releaseBuffers()
                    withDecoder { decoder.flush() }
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
        withDecoder {
            seekToTargetFrameInner(targetUs)
        }
    }

    private fun seekToTargetFrameInner(targetUs: Double) {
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
                    if (decoderEnded) {
                        throw DecoderRuntimeFailure(
                            decoderName,
                            IllegalStateException("$label source video produced no frames"),
                        )
                    }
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
            withDecoder {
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
        withDecoder {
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
    }

    private fun drawThrough(boundaryUs: Double, subEndFrame: Int) {
        while (outputIndex < subEndFrame) {
            val localIndex = outputIndex - range.startFrame
            val localPtsUs = SurfaceTranscoderPolicy.framePtsUs(localIndex, plan.fps)
            if (plan.sourceTimeUs(outputIndex) > boundaryUs) break
            ensureActive()
            val index = outputIndex
            drainEncoder(0L)
            // Advance the webcam decoder to this output frame before drawing:
            // the precomputed time stream wins; without it, fall back to the
            // source-timeline time (best effort — the plan contract asks B2
            // to always emit the stream when a webcam is present). A
            // negative time is a hidden gap and decodes nothing.
            webcamSource?.advanceTo(
                if (plan.hasWebcamTimes) plan.webcamTimeUs(index) else plan.sourceTimeUs(index),
                cancelled,
            )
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
            val ptsDeltaUs = kotlin.math.abs(info.presentationTimeUs - expectedLocalPtsUs)
            if (ptsDeltaUs > SurfaceTranscoderPolicy.ENCODER_PTS_TOLERANCE_US) {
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
            sink.writeSample(buffer, info, rebasedPtsUs, activeCheck)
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
        if (SystemClock.elapsedRealtime() - lastProgressMs > stallTimeoutMs) {
            throw IllegalStateException(
                "$label made no progress for ${stallTimeoutMs / 1000} seconds",
            )
        }
    }

    private fun ensureActive() {
        if (cancelled()) throw CancellationException("Surface export cancelled")
        checkStall()
    }
}

private fun validateSdrAndOrientation(format: MediaFormat, sourceMime: String) {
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
    // 8-bit 4:2:0 SDR profile gate: only 8-bit profiles pass when the profile
    // is declared. This rejects AVC High10/4:2:2/4:4:4 and HEVC Main10/12
    // (and every other non-8-bit profile) without naming each one.
    val profile = formatIntOrNull(format, MediaFormat.KEY_PROFILE)
    if (profile != null) {
        val allowed = if (sourceMime.equals(SurfaceTranscoderPolicy.VIDEO_MIME_HEVC, ignoreCase = true)) {
            setOf(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
        } else {
            setOf(
                MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
                MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline,
                MediaCodecInfo.CodecProfileLevel.AVCProfileMain,
                MediaCodecInfo.CodecProfileLevel.AVCProfileExtended,
                MediaCodecInfo.CodecProfileLevel.AVCProfileHigh,
                MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedHigh,
            )
        }
        if (profile !in allowed) {
            throw UnsupportedOperationException(
                "Source video profile $profile is not 8-bit SDR ($sourceMime)",
            )
        }
    }
}

private fun visibleSize(format: MediaFormat): Pair<Int, Int> {
    val width = formatInt(format, MediaFormat.KEY_WIDTH)
    val height = formatInt(format, MediaFormat.KEY_HEIGHT)
    val left = formatIntOrNull(format, KEY_CROP_LEFT) ?: return width to height
    val top = formatIntOrNull(format, KEY_CROP_TOP) ?: return width to height
    val right = formatIntOrNull(format, KEY_CROP_RIGHT) ?: return width to height
    val bottom = formatIntOrNull(format, KEY_CROP_BOTTOM) ?: return width to height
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
