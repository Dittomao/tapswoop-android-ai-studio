package app.tapswoop.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SurfaceTranscoderPolicyTest {
    private val phoneLevels = listOf(
        SurfaceTranscoderPolicy.AVC_LEVEL_4,
        SurfaceTranscoderPolicy.AVC_LEVEL_41,
        SurfaceTranscoderPolicy.AVC_LEVEL_42,
        SurfaceTranscoderPolicy.AVC_LEVEL_5,
        SurfaceTranscoderPolicy.AVC_LEVEL_51,
        SurfaceTranscoderPolicy.AVC_LEVEL_52,
    )

    @Test
    fun selectsLevel42ForPortraitFhd60At30Mbps() {
        assertEquals(
            SurfaceTranscoderPolicy.AVC_LEVEL_42,
            SurfaceTranscoderPolicy.selectAvcHighLevel(phoneLevels, 870, 1920, 60, 30_067_200),
        )
    }

    @Test
    fun selectsLevel51ForSquare1920x1920At60fps() {
        // 120*120 = 14400 MB/frame (> 8704 L4.2), 864000 MB/s (> 522240 L4.2 / 589824 L5.0).
        assertEquals(
            SurfaceTranscoderPolicy.AVC_LEVEL_51,
            SurfaceTranscoderPolicy.selectAvcHighLevel(phoneLevels, 1920, 1920, 60, 30_000_000),
        )
    }

    @Test
    fun selectsLevel52WhenBitrateOrMbpsNeedsIt() {
        assertEquals(
            SurfaceTranscoderPolicy.AVC_LEVEL_52,
            SurfaceTranscoderPolicy.selectAvcHighLevel(phoneLevels, 1920, 1920, 120, 30_000_000),
        )
        assertEquals(
            SurfaceTranscoderPolicy.AVC_LEVEL_5,
            SurfaceTranscoderPolicy.selectAvcHighLevel(phoneLevels, 1920, 1920, 30, 30_000_000),
        )
    }

    @Test
    fun returnsNullWhenNoAdvertisedLevelCoversSize() {
        val limited = listOf(SurfaceTranscoderPolicy.AVC_LEVEL_42)
        assertNull(SurfaceTranscoderPolicy.selectAvcHighLevel(limited, 1920, 1920, 60, 30_000_000))
    }

    @Test
    fun roundsKeyFrameIntervalToPositiveIntegerSeconds() {
        assertEquals(3, SurfaceTranscoderPolicy.iFrameIntervalSeconds(150, 60)) // 2.5s -> 3s
        assertEquals(3, SurfaceTranscoderPolicy.iFrameIntervalSeconds(180, 60)) // 3.0s -> 3s
        assertEquals(4, SurfaceTranscoderPolicy.iFrameIntervalSeconds(240, 60)) // 4.0s -> 4s
        assertEquals(1, SurfaceTranscoderPolicy.iFrameIntervalSeconds(10, 60))
    }

    @Test
    fun clampsOperatingRateSafely() {
        assertEquals(240, SurfaceTranscoderPolicy.safeOperatingRate(60, 480.0))
        assertEquals(180, SurfaceTranscoderPolicy.safeOperatingRate(60, 180.0))
        assertEquals(240, SurfaceTranscoderPolicy.safeOperatingRate(60, null))
        assertEquals(240, SurfaceTranscoderPolicy.safeOperatingRate(60, Double.NaN))
    }

    @Test
    fun selectsLevel3xFor720pEncodersWithoutLevel4() {
        val level3 = listOf(
            SurfaceTranscoderPolicy.AVC_LEVEL_3,
            SurfaceTranscoderPolicy.AVC_LEVEL_31,
            SurfaceTranscoderPolicy.AVC_LEVEL_32,
        )
        assertEquals(
            SurfaceTranscoderPolicy.AVC_LEVEL_31,
            SurfaceTranscoderPolicy.selectAvcHighLevel(level3, 1280, 720, 30, 8_000_000),
        )
        assertEquals(
            SurfaceTranscoderPolicy.AVC_LEVEL_32,
            SurfaceTranscoderPolicy.selectAvcHighLevel(level3, 1280, 720, 60, 12_000_000),
        )
        assertNull(
            SurfaceTranscoderPolicy.selectAvcHighLevel(level3, 1920, 1080, 60, 20_000_000),
        )
    }

    @Test
    fun splitsLongClipsOnGopBoundariesAndKeepsShortClipsSingle() {
        // Short 6s clip stays single chunk.
        assertEquals(
            listOf(SurfaceTranscoderPolicy.ChunkRange(0, 360)),
            SurfaceTranscoderPolicy.computeChunkRanges(360, 60, 150, maxChunks = 2),
        )
        // 30s @ 60fps, ipf=3s (180f GOP), default 45/55 share -> 720 (4*180) vs 1080.
        assertEquals(
            listOf(
                SurfaceTranscoderPolicy.ChunkRange(0, 720),
                SurfaceTranscoderPolicy.ChunkRange(720, 1800),
            ),
            SurfaceTranscoderPolicy.computeChunkRanges(1800, 60, 150, maxChunks = 2),
        )
        // Explicit 50/50 share still yields exact midpoint GOP split.
        assertEquals(
            listOf(
                SurfaceTranscoderPolicy.ChunkRange(0, 900),
                SurfaceTranscoderPolicy.ChunkRange(900, 1800),
            ),
            SurfaceTranscoderPolicy.computeChunkRanges(1800, 60, 150, maxChunks = 2, chunk0Share = 0.5),
        )
        // 5-min @ 60fps, ipf=3s, default 45/55 -> 8100 (45*180) vs 9900.
        assertEquals(
            listOf(
                SurfaceTranscoderPolicy.ChunkRange(0, 8100),
                SurfaceTranscoderPolicy.ChunkRange(8100, 18000),
            ),
            SurfaceTranscoderPolicy.computeChunkRanges(18000, 60, 150, maxChunks = 2),
        )
        // Single-chunk cap always respected.
        assertEquals(
            listOf(SurfaceTranscoderPolicy.ChunkRange(0, 1800)),
            SurfaceTranscoderPolicy.computeChunkRanges(1800, 60, 150, maxChunks = 1),
        )
    }

    @Test
    fun validatesSourceMapAndClipsPiecesToChunkRanges() {
        val map = doubleArrayOf(0.0, 16_666.0, 33_333.0, 2_000_000.0, 2_016_666.0, 2_033_333.0)
        val pieces = intArrayOf(0, 3)
        SurfaceTranscoderPolicy.validateSourceMap(map, 5_000_000L, pieces, 6)
        assertEquals(
            listOf(
                SurfaceTranscoderPolicy.ChunkRange(0, 3),
                SurfaceTranscoderPolicy.ChunkRange(3, 5),
            ),
            SurfaceTranscoderPolicy.subRangesForPieces(SurfaceTranscoderPolicy.ChunkRange(0, 5), pieces),
        )
        assertEquals(
            listOf(SurfaceTranscoderPolicy.ChunkRange(3, 6)),
            SurfaceTranscoderPolicy.subRangesForPieces(SurfaceTranscoderPolicy.ChunkRange(3, 6), pieces),
        )
        val rejects = listOf(
            { SurfaceTranscoderPolicy.validateSourceMap(doubleArrayOf(0.0, 0.0), 100_000L, intArrayOf(0), 2) },
            { SurfaceTranscoderPolicy.validateSourceMap(doubleArrayOf(10.0, 5.0), 100_000L, intArrayOf(0), 2) },
            { SurfaceTranscoderPolicy.validateSourceMap(doubleArrayOf(-1.0, 5.0), 100_000L, intArrayOf(0), 2) },
            { SurfaceTranscoderPolicy.validateSourceMap(doubleArrayOf(0.0, 200_000.0), 100_000L, intArrayOf(0), 2) },
            { SurfaceTranscoderPolicy.validateSourceMap(doubleArrayOf(0.0, Double.NaN), 100_000L, intArrayOf(0), 2) },
            { SurfaceTranscoderPolicy.validateSourceMap(doubleArrayOf(0.0, 10.0), 100_000L, intArrayOf(1), 2) },
            { SurfaceTranscoderPolicy.validateSourceMap(doubleArrayOf(0.0, 10.0), 100_000L, intArrayOf(0, 2), 2) },
        )
        for (check in rejects) {
            var threw = false
            try {
                check()
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("expected IllegalArgumentException", threw)
        }
    }

    @Test
    fun comparesCsdBuffersExactly() {
        val sps = byteArrayOf(0, 0, 0, 1, 0x67)
        val pps = byteArrayOf(0, 0, 0, 1, 0x68)
        assertTrue(SurfaceTranscoderPolicy.csdMatches(sps, pps, sps.copyOf(), pps.copyOf()))
        assertFalse(SurfaceTranscoderPolicy.csdMatches(sps, pps, byteArrayOf(0, 0, 0, 1, 0x66), pps))
        assertFalse(SurfaceTranscoderPolicy.csdMatches(sps, pps, sps, null))
        assertFalse(SurfaceTranscoderPolicy.csdMatches(byteArrayOf(), pps, byteArrayOf(), pps))
    }
}
