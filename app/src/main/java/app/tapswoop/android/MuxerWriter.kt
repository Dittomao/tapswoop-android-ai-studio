package app.tapswoop.android

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal const val MAX_VIDEO_SAMPLE_BYTES = 32 * 1024 * 1024
internal const val SPOOL_HEADER_BYTES = 16

/** Encoder-output sink handed to a chunk pipeline; implemented on both threads. */
internal interface EncodedVideoSink {
    fun onFormat(format: MediaFormat)
    fun writeSample(buffer: ByteBuffer, info: MediaCodec.BufferInfo, expectedPtsUs: Long, checkActive: () -> Unit)
}

/**
 * Zero-GC pool of direct-buffer envelopes shared between the encode thread(s)
 * (acquire + copy) and the MuxerWriter thread (write + recycle).
 *
 * Buffers start at [INITIAL_CAPACITY_BYTES] and grow x2 up to
 * [MAX_VIDEO_SAMPLE_BYTES] for rare oversized keyframes; the grown envelope
 * (and its buffer) is retained on recycle. At most [MAX_BUFFERS] envelopes /
 * [MAX_DIRECT_BYTES] of initial direct memory are ever created: once the cap
 * is hit [acquire] blocks (polling the caller's abort predicate) until the
 * writer recycles -- real backpressure rather than unbounded growth.
 */
internal class SamplePool {
    internal class Envelope {
        var buf: ByteBuffer = ByteBuffer.allocateDirect(SamplePool.INITIAL_CAPACITY_BYTES)
        var size: Int = 0
        var ptsUs: Long = 0L
        var flags: Int = 0
        var kind: Int = 0
        var format: MediaFormat? = null
        var spoolFile: File? = null
        var spoolStartFrame: Int = 0
        var spoolFrameCount: Int = 0

        fun reset() {
            size = 0
            ptsUs = 0L
            flags = 0
            kind = 0
            format = null
            spoolFile = null
            spoolStartFrame = 0
            spoolFrameCount = 0
            buf.clear()
        }
    }

    private val idle = ConcurrentLinkedDeque<Envelope>()
    private val lock = Any()
    private var createdCount = 0
    private var directBytes = 0L

    /** Envelopes currently retained in the pool. */
    val pooledCount: Int get() = idle.size

    /** Envelopes ever created and not dropped (live + pooled). */
    val createdBuffers: Int get() = synchronized(lock) { createdCount }

    /** Total direct bytes held by live + pooled buffers (growth included). */
    val totalDirectBytes: Long get() = synchronized(lock) { directBytes }

    fun acquire(shouldAbort: () -> Boolean = { false }): Envelope {
        while (true) {
            idle.pollFirst()?.let {
                it.reset()
                return it
            }
            synchronized(lock) {
                if (createdCount < MAX_BUFFERS &&
                    directBytes + INITIAL_CAPACITY_BYTES <= MAX_DIRECT_BYTES
                ) {
                    createdCount++
                    directBytes += INITIAL_CAPACITY_BYTES
                    return Envelope()
                }
            }
            if (shouldAbort()) throw CancellationException("Surface export cancelled")
            Thread.sleep(1L)
        }
    }

    /** Grows [envelope]'s buffer x2 (up to the max sample size) if [needed] requires it. */
    fun ensureCapacity(envelope: Envelope, needed: Int) {
        require(needed in 1..MAX_VIDEO_SAMPLE_BYTES) { "Invalid sample size $needed" }
        if (needed <= envelope.buf.capacity()) return
        var nextCapacity = envelope.buf.capacity()
        while (nextCapacity < needed) {
            nextCapacity = minOf(MAX_VIDEO_SAMPLE_BYTES, nextCapacity * 2)
        }
        synchronized(lock) {
            directBytes += (nextCapacity - envelope.buf.capacity()).toLong()
        }
        envelope.buf = ByteBuffer.allocateDirect(nextCapacity)
    }

    fun recycle(envelope: Envelope) {
        envelope.reset()
        if (idle.size < MAX_BUFFERS && idle.offerFirst(envelope)) return
        synchronized(lock) {
            createdCount--
            directBytes -= envelope.buf.capacity().toLong()
        }
    }

    companion object {
        const val INITIAL_CAPACITY_BYTES = 512 * 1024
        const val MAX_BUFFERS = 48
        const val MAX_DIRECT_BYTES = 32L * 1024 * 1024
    }
}

/**
 * Owns [MediaMuxer], [AudioPassthrough] and the chunk-1 spool merge on one
 * dedicated thread (`tapswoop-muxer-writer`), off the encode threads. Encode
 * threads hand zero-copy-ownership envelopes through a bounded FIFO queue
 * (capacity [QUEUE_CAPACITY]); [QueuedMuxerSink] copies each encoder buffer
 * into a pooled direct buffer before offering, so the encoder can immediately
 * reuse its output buffer.
 *
 * Deadlock freedom: every blocking wait (queue offer in [offerBounded], pool
 * acquire, spool merge) is a bounded poll loop that re-checks `cancelled()`
 * and [error] (and the abort flag), so a cancelled export or a writer failure
 * always unwinds both sides. The writer thread never waits on an encode
 * thread: spool merge reads only the closed spool file.
 */
internal class MuxerWriter(
    private val destination: File,
    private val fps: Int,
    private val cancelled: () -> Boolean,
    private val openAudio: () -> AudioPassthrough?,
) {
    val error = AtomicReference<Throwable?>()

    private val queue = ArrayBlockingQueue<SamplePool.Envelope>(QUEUE_CAPACITY)
    private val pool = SamplePool()
    private val aborted = AtomicBoolean(false)
    private val maxQueueDepthValue = AtomicInteger(0)
    private val writerActiveCheck: () -> Unit = { ensureWriterActive() }

    @Volatile
    var maxQueueDepth: Int = 0
        private set

    @Volatile
    var writtenVideoSamples: Long = 0L
        private set

    @Volatile
    var writtenAudioSamples: Long = 0L
        private set

    @Volatile
    var audioDropPackets: Int = 0
        private set

    @Volatile
    var writerBusyMs: Long = 0L
        private set

    @Volatile
    var mergeMs: Long = 0L
        private set

    @Volatile
    var spoolWrittenCount: Int = 0
        private set

    /** The sink a chunk pipeline writes encoder output into. */
    val sink: QueuedMuxerSink = QueuedMuxerSink()

    private val thread = Thread({ runLoop() }, "tapswoop-muxer-writer").apply { start() }

    private fun acquireEnvelope(): SamplePool.Envelope {
        return try {
            pool.acquire { aborted.get() || cancelled() || error.get() != null }
        } catch (ce: CancellationException) {
            error.get()?.let { throw it }
            throw ce
        }
    }

    /** Queues the chunk-1 spool for merge on the writer thread (after chunk 0). */
    fun beginSpoolMerge(spoolFile: File, range: SurfaceTranscoderPolicy.ChunkRange) {
        val env = acquireEnvelope()
        env.kind = KIND_SPOOL_MERGE
        env.spoolFile = spoolFile
        env.spoolStartFrame = range.startFrame
        env.spoolFrameCount = range.endFrame - range.startFrame
        offerBounded(env)
    }

    /** Queues FINISH, joins the writer thread, and rethrows any writer error. */
    fun finishAndJoin() {
        error.get()?.let { throw it }
        val env = acquireEnvelope()
        env.kind = KIND_FINISH
        offerBounded(env)
        try {
            thread.join(FINISH_JOIN_TIMEOUT_MS)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("Surface export interrupted")
        }
        error.get()?.let { throw it }
        if (thread.isAlive) {
            aborted.set(true)
            thread.interrupt()
            throw IllegalStateException("MuxerWriter did not finish within ${FINISH_JOIN_TIMEOUT_MS}ms")
        }
    }

    /** Aborts without waiting for queued work; joins (bounded) until the thread exits. */
    fun abort() {
        aborted.set(true)
        if (!thread.isAlive) return
        thread.interrupt()
        runCatching { thread.join(5_000L) }
        if (thread.isAlive) runCatching { thread.join(5_000L) }
    }

    inner class QueuedMuxerSink : EncodedVideoSink {
        @Volatile
        var encoderFormat: MediaFormat? = null
            private set

        override fun onFormat(format: MediaFormat) {
            if (encoderFormat != null) throw IllegalStateException("Encoder output format changed twice")
            // Copy on this thread: the encoder may hand out a reused/native format.
            val copy = MediaFormat(format)
            encoderFormat = copy
            val env = pool.acquire { aborted.get() || cancelled() || error.get() != null }
            env.kind = KIND_FORMAT
            env.format = copy
            offerBounded(env)
        }

        override fun writeSample(
            buffer: ByteBuffer,
            info: MediaCodec.BufferInfo,
            expectedPtsUs: Long,
            checkActive: () -> Unit,
        ) {
            checkActive()
            val size = info.size
            require(size in 1..MAX_VIDEO_SAMPLE_BYTES) { "Invalid encoded video sample size $size" }
            val env = pool.acquire { aborted.get() || cancelled() || error.get() != null }
            try {
                pool.ensureCapacity(env, size)
                env.buf.clear()
                env.buf.limit(size)
                require(buffer.remaining() == size) { "Encoder buffer holds ${buffer.remaining()} of $size bytes" }
                val source = buffer.duplicate()
                source.position(buffer.position())
                source.limit(buffer.position() + buffer.remaining())
                env.buf.put(source)
                env.buf.flip()
                env.kind = KIND_SAMPLE
                env.size = size
                env.ptsUs = expectedPtsUs
                env.flags = info.flags
            } catch (error: Throwable) {
                pool.recycle(env)
                throw error
            }
            offerBounded(env)
        }
    }

    private fun offerBounded(env: SamplePool.Envelope) {
        while (true) {
            if (aborted.get() || cancelled()) {
                pool.recycle(env)
                throw CancellationException("Surface export cancelled")
            }
            error.get()?.let {
                pool.recycle(env)
                throw it
            }
            if (queue.offer(env)) {
                val depth = queue.size
                while (depth > maxQueueDepthValue.get()) {
                    if (maxQueueDepthValue.compareAndSet(maxQueueDepthValue.get(), depth)) break
                }
                maxQueueDepth = maxQueueDepthValue.get()
                return
            }
            Thread.sleep(1L)
        }
    }

    private fun ensureWriterActive() {
        if (aborted.get() || cancelled()) throw CancellationException("Surface export cancelled")
        error.get()?.let { throw it }
    }

    private fun runLoop() {
        var muxer: MediaMuxer? = null
        var audio: AudioPassthrough? = null
        var audioTrack = -1
        var videoTrack = -1
        var muxerStarted = false
        var busyNs = 0L
        try {
            val createdMuxer = MediaMuxer(destination.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = createdMuxer
            createdMuxer.setOrientationHint(0)
            // AudioPassthrough is opened here, on the writer thread.
            audio = openAudio()
            audioDropPackets = audio?.dropPackets ?: 0
            if (audio != null && !audio.isEmpty) {
                audioTrack = createdMuxer.addTrack(audio.format)
            } else {
                audio?.close()
                audio = null
            }
            val info = MediaCodec.BufferInfo()
            var finished = false
            while (!finished) {
                val env = queue.poll(10L, TimeUnit.MILLISECONDS) ?: run {
                    if (aborted.get()) throw CancellationException("Surface export cancelled")
                    if (cancelled()) throw CancellationException("Surface export cancelled")
                    return@run null
                }
                if (env == null) continue
                val busyStart = System.nanoTime()
                try {
                    when (env.kind) {
                        KIND_FORMAT -> {
                            if (videoTrack >= 0) throw IllegalStateException("Encoder output format changed twice")
                            videoTrack = createdMuxer.addTrack(
                                env.format ?: throw IllegalStateException("Format envelope without a format"),
                            )
                            if (!muxerStarted) {
                                createdMuxer.start()
                                muxerStarted = true
                            }
                        }
                        KIND_SAMPLE -> {
                            if (!muxerStarted || videoTrack < 0) {
                                throw IllegalStateException("Encoder produced a sample before its format")
                            }
                            audio?.writeDue(createdMuxer, audioTrack, env.ptsUs, writerActiveCheck)
                            info.set(0, env.size, env.ptsUs, env.flags)
                            createdMuxer.writeSampleData(videoTrack, env.buf, info)
                            writtenVideoSamples++
                        }
                        KIND_SPOOL_MERGE -> {
                            val mergeStart = System.nanoTime()
                            mergeSpool(createdMuxer, videoTrack, audio, audioTrack, env)
                            mergeMs = (System.nanoTime() - mergeStart) / 1_000_000L
                        }
                        KIND_FINISH -> {
                            if (!muxerStarted || videoTrack < 0) {
                                throw IllegalStateException("Encoder produced no video samples")
                            }
                            // The duration cap inside AudioPassthrough still applies.
                            audio?.writeDue(createdMuxer, audioTrack, Long.MAX_VALUE, writerActiveCheck)
                            createdMuxer.stop()
                            muxerStarted = false
                            finished = true
                        }
                        else -> throw IllegalStateException("Unknown muxer envelope kind ${env.kind}")
                    }
                } finally {
                    busyNs += System.nanoTime() - busyStart
                    pool.recycle(env)
                }
            }
        } catch (thrown: Throwable) {
            if (thrown is InterruptedException) Thread.currentThread().interrupt()
            val failure = if (aborted.get() && thrown is InterruptedException) {
                CancellationException("Surface export cancelled")
            } else {
                thrown
            }
            error.compareAndSet(null, failure)
        } finally {
            writerBusyMs = busyNs / 1_000_000L
            writtenAudioSamples = audio?.writtenPackets ?: 0L
            audioDropPackets = audio?.dropPackets ?: audioDropPackets
            runCatching { audio?.close() }
            runCatching { muxer?.release() }
            // Return any never-processed envelopes so pooled buffers do not leak.
            while (true) {
                val env = queue.poll() ?: break
                pool.recycle(env)
            }
        }
    }

    private fun mergeSpool(
        muxer: MediaMuxer,
        videoTrack: Int,
        audio: AudioPassthrough?,
        audioTrack: Int,
        env: SamplePool.Envelope,
    ) {
        if (videoTrack < 0) throw IllegalStateException("Spool merge before the video format")
        val spoolFile = env.spoolFile ?: throw IllegalStateException("Spool merge without a file")
        val info = MediaCodec.BufferInfo()
        val header = ByteBuffer.allocateDirect(SPOOL_HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
        var written = 0
        FileInputStream(spoolFile).channel.use { channel ->
            while (true) {
                ensureWriterActive()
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
                pool.ensureCapacity(env, size)
                val body = env.buf
                body.clear()
                body.limit(size)
                readFully(channel, body, allowEofAtStart = false)
                body.flip()
                val expectedPtsUs = SurfaceTranscoderPolicy.framePtsUs(env.spoolStartFrame + written, fps)
                val expectedLocalUs = SurfaceTranscoderPolicy.framePtsUs(written, fps)
                if (kotlin.math.abs(localPtsUs - expectedLocalUs) > 1L) {
                    throw IllegalStateException("Chunk 1 sample $written local PTS $localPtsUs != $expectedLocalUs")
                }
                ensureWriterActive()
                audio?.writeDue(muxer, audioTrack, expectedPtsUs, writerActiveCheck)
                info.set(0, size, expectedPtsUs, flags)
                muxer.writeSampleData(videoTrack, body, info)
                written++
                writtenVideoSamples++
                spoolWrittenCount = written
            }
        }
        if (written != env.spoolFrameCount) {
            throw IllegalStateException("Merged $written of ${env.spoolFrameCount} chunk 1 frames")
        }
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

    companion object {
        private const val FINISH_JOIN_TIMEOUT_MS = 60_000L
        const val QUEUE_CAPACITY = 128
        const val KIND_FORMAT = 0
        const val KIND_SAMPLE = 1
        const val KIND_SPOOL_MERGE = 2
        const val KIND_FINISH = 3
    }
}
