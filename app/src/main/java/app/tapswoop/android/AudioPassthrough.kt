package app.tapswoop.android

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

internal const val MAX_AUDIO_SAMPLE_BYTES = 16L * 1024 * 1024
private const val AAC_MIME = MediaFormat.MIMETYPE_AUDIO_AAC
private const val DEFAULT_SAMPLE_RATE = 48_000

/**
 * AAC passthrough reader owned entirely by the MuxerWriter thread: it is
 * opened, read and closed there (never on an encode thread), which fixes the
 * old thread-affinity smell where the extractor lived on the encode thread
 * while MediaMuxer calls happened on it too.
 *
 * Priming uses [AacPrimingPolicy] with absolute container times:
 * `expectedUs = originPtsUs + audioDelayUs` vs the first extractor packet.
 * Confirmed whole priming packets are skipped at open (or the plan's explicit
 * `audioPrimingPackets` when present); sub-packet residuals shift instead of
 * dropping. If skipping exhausts the track the source reports [isEmpty] and
 * the coordinator omits the audio track rather than adding an empty one.
 *
 * Written timestamps are the ordinal-based absolute PTS minus [originPtsUs],
 * i.e. on the 0-based output timeline the CFR video track uses. Writing stops
 * at [capUs] (video duration plus the optional allow-tail), mirroring the TS
 * `sample >= outputSamples` drop.
 */
internal class AudioPassthrough private constructor(
    private val extractor: MediaExtractor,
    overrideFormat: MediaFormat,
    private val originPtsUs: Long,
    private val expectedUs: Long,
    val sampleRate: Int,
    val dropPackets: Int,
    val isEmpty: Boolean,
    private val capUs: Long,
) : AutoCloseable {
    val format: MediaFormat = overrideFormat

    @Volatile
    var writtenPackets: Long = 0L
        private set

    private var buffer = ByteBuffer.allocateDirect(64 * 1024)
    private val sample = MediaCodec.BufferInfo()
    private var sourceOrdinal = dropPackets
    private var lastWrittenUs = -1L

    fun writeDue(muxer: MediaMuxer, track: Int, throughUs: Long, checkActive: () -> Unit) {
        if (isEmpty) return
        // MediaExtractor reports EOS via sampleTrackIndex == -1 (or sampleSize == -1).
        // Never test sampleTime < 0L: edit-list AAC priming packets carry valid
        // negative presentation timestamps (e.g. -21333 us).
        while (extractor.sampleTrackIndex >= 0) {
            val absoluteUs = AacPrimingPolicy.packetPtsUs(
                sourceOrdinal, dropPackets, sampleRate, expectedUs,
            )
            val ptsUs = absoluteUs - originPtsUs
            if (AacPrimingPolicy.shouldStopAtDuration(ptsUs, capUs)) return
            if (ptsUs > throughUs) return
            checkActive()
            require(ptsUs > lastWrittenUs) { "Non-monotonic AAC timestamps" }
            val flags = extractor.sampleFlags
            require(
                flags and (MediaExtractor.SAMPLE_FLAG_ENCRYPTED or MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) == 0,
            ) { "Protected or partial AAC sample" }
            val bytes = extractor.sampleSize
            require(bytes in 1..MAX_AUDIO_SAMPLE_BYTES) { "Invalid AAC sample size" }
            if (bytes > buffer.capacity()) buffer = ByteBuffer.allocateDirect(bytes.toInt())
            buffer.clear()
            check(extractor.readSampleData(buffer, 0) == bytes.toInt()) { "Truncated AAC sample" }
            val sync = flags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
            sample.set(0, bytes.toInt(), ptsUs, if (sync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
            muxer.writeSampleData(track, buffer, sample)
            lastWrittenUs = ptsUs
            writtenPackets++
            sourceOrdinal++
            extractor.advance()
        }
    }

    override fun close() = extractor.release()

    companion object {
        /**
         * Opens [file] on the calling (writer) thread. [originPtsUs] is the
         * video track origin for source passthrough and 0 for a prepared file;
         * [audioDelayUs] is the plan delay (0 for prepared). [videoDurationUs]
         * caps the output timeline unless [allowAudioTailUs] extends it.
         */
        fun open(
            file: File,
            originPtsUs: Long,
            audioDelayUs: Long,
            videoDurationUs: Long,
            allowAudioTailUs: Long = 0L,
            explicitDropPackets: Int? = null,
            sampleRateHint: Int? = null,
        ): AudioPassthrough {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(file.path)
                val tracks = (0 until extractor.trackCount).filter {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                }
                val track = tracks.single()
                val format = extractor.getTrackFormat(track)
                require(format.getString(MediaFormat.KEY_MIME) == AAC_MIME) {
                    "Audio track is ${format.getString(MediaFormat.KEY_MIME)}, not AAC"
                }
                extractor.selectTrack(track)
                val sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                    format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                } else {
                    sampleRateHint ?: DEFAULT_SAMPLE_RATE
                }
                require(sampleRate > 0) { "Invalid AAC sample rate $sampleRate" }
                val expectedUs = originPtsUs + audioDelayUs
                val firstUs = extractor.sampleTime
                val capUs = durationCapUs(videoDurationUs, allowAudioTailUs)
                if (extractor.sampleTrackIndex < 0) {
                    return AudioPassthrough(
                        extractor, format, originPtsUs, expectedUs, sampleRate,
                        dropPackets = 0, isEmpty = true, capUs = capUs,
                    )
                }
                val dropPackets = explicitDropPackets?.also {
                    require(it in 0..AacPrimingPolicy.MAX_DROP_PACKETS) { "Invalid priming packets $it" }
                } ?: AacPrimingPolicy.computeDropPackets(expectedUs, firstUs, sampleRate)
                // Advance past confirmed priming packets at open, on this thread.
                var skipped = 0
                while (skipped < dropPackets && extractor.advance()) skipped++
                val empty = extractor.sampleTrackIndex < 0
                return AudioPassthrough(
                    extractor, format, originPtsUs, expectedUs, sampleRate,
                    dropPackets = dropPackets, isEmpty = empty, capUs = capUs,
                )
            } catch (error: Throwable) {
                extractor.release()
                throw error
            }
        }

        private fun durationCapUs(videoDurationUs: Long, allowAudioTailUs: Long): Long = when {
            videoDurationUs == Long.MAX_VALUE || videoDurationUs <= 0L -> Long.MAX_VALUE
            allowAudioTailUs <= 0L -> videoDurationUs
            videoDurationUs > Long.MAX_VALUE - allowAudioTailUs -> Long.MAX_VALUE
            else -> videoDurationUs + allowAudioTailUs
        }
    }
}
