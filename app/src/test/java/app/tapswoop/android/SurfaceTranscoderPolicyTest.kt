package app.tapswoop.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
    fun exportLevelSelectionClampsBitrateInsteadOfRefusingBudgetEncoders() {
        val level31Only = listOf(SurfaceTranscoderPolicy.AVC_LEVEL_31)
        assertEquals(
            SurfaceTranscoderPolicy.AVC_LEVEL_31,
            SurfaceTranscoderPolicy.selectAvcLevelForExport(
                SurfaceTranscoderPolicy.HIGH_PROFILE_BITRATE_FACTOR,
                level31Only,
                1280,
                720,
                30,
                30_000_000,
            ),
        )
        assertEquals(
            17_500_000,
            SurfaceTranscoderPolicy.clampBitrate(
                30_000_000, 1_000_000, 40_000_000,
                SurfaceTranscoderPolicy.AVC_LEVEL_31,
                SurfaceTranscoderPolicy.HIGH_PROFILE_BITRATE_FACTOR,
            ),
        )
        assertEquals(
            14_000_000,
            SurfaceTranscoderPolicy.clampBitrate(
                30_000_000, 1_000_000, 40_000_000,
                SurfaceTranscoderPolicy.AVC_LEVEL_31,
                SurfaceTranscoderPolicy.STANDARD_PROFILE_BITRATE_FACTOR,
            ),
        )
        // Encoder range also wins when it is tighter than the level ceiling.
        assertEquals(
            40_000_000,
            SurfaceTranscoderPolicy.clampBitrate(
                50_000_000, 1_000_000, 40_000_000,
                SurfaceTranscoderPolicy.AVC_LEVEL_51,
                SurfaceTranscoderPolicy.HIGH_PROFILE_BITRATE_FACTOR,
            ),
        )
        // Never drops below the encoder's minimum.
        assertEquals(
            1_000_000,
            SurfaceTranscoderPolicy.clampBitrate(
                500_000, 1_000_000, 40_000_000,
                SurfaceTranscoderPolicy.AVC_LEVEL_31,
                SurfaceTranscoderPolicy.HIGH_PROFILE_BITRATE_FACTOR,
            ),
        )
    }

    @Test
    fun exportLevelPrefersAnAdvertisedLevelThatFitsTheRequestedBitrate() {
        val advertised = listOf(
            SurfaceTranscoderPolicy.AVC_LEVEL_31,
            SurfaceTranscoderPolicy.AVC_LEVEL_4,
            SurfaceTranscoderPolicy.AVC_LEVEL_41,
        )
        // 720p30 / 30 Mbps fits High MaxBR first at 1080p60 level 4.1
        // (level 3.1 High allows 17.5 Mbps, level 4 High allows 25 Mbps).
        assertEquals(
            SurfaceTranscoderPolicy.AVC_LEVEL_41,
            SurfaceTranscoderPolicy.selectAvcLevelForExport(
                SurfaceTranscoderPolicy.HIGH_PROFILE_BITRATE_FACTOR,
                advertised,
                1280,
                720,
                30,
                30_000_000,
            ),
        )
        // Main profile caps level 4 at 20 Mbps and 4.1 at 50 Mbps.
        assertEquals(
            SurfaceTranscoderPolicy.AVC_LEVEL_41,
            SurfaceTranscoderPolicy.selectAvcLevelForExport(
                SurfaceTranscoderPolicy.STANDARD_PROFILE_BITRATE_FACTOR,
                advertised,
                1280,
                720,
                30,
                30_000_000,
            ),
        )
        // A lower bitrate stays on the smaller level.
        assertEquals(
            SurfaceTranscoderPolicy.AVC_LEVEL_31,
            SurfaceTranscoderPolicy.selectAvcLevelForExport(
                SurfaceTranscoderPolicy.STANDARD_PROFILE_BITRATE_FACTOR,
                advertised,
                1280,
                720,
                30,
                8_000_000,
            ),
        )
        assertNull(
            SurfaceTranscoderPolicy.selectAvcLevelForExport(
                SurfaceTranscoderPolicy.HIGH_PROFILE_BITRATE_FACTOR,
                listOf(SurfaceTranscoderPolicy.AVC_LEVEL_3),
                1920,
                1080,
                60,
                20_000_000,
            ),
        )
    }

    @Test
    fun levelCapacityAndProfileCeilings() {
        assertEquals(
            12_500_000,
            SurfaceTranscoderPolicy.levelMaxBitrate(
                SurfaceTranscoderPolicy.AVC_LEVEL_3,
                SurfaceTranscoderPolicy.HIGH_PROFILE_BITRATE_FACTOR,
            ),
        )
        assertEquals(
            10_000_000,
            SurfaceTranscoderPolicy.levelMaxBitrate(
                SurfaceTranscoderPolicy.AVC_LEVEL_3,
                SurfaceTranscoderPolicy.STANDARD_PROFILE_BITRATE_FACTOR,
            ),
        )
        assertNull(
            SurfaceTranscoderPolicy.levelMaxBitrate(
                0x7FFF,
                SurfaceTranscoderPolicy.HIGH_PROFILE_BITRATE_FACTOR,
            ),
        )
        assertTrue(
            SurfaceTranscoderPolicy.levelCoversSizeAndRate(
                SurfaceTranscoderPolicy.AVC_LEVEL_42, 870, 1920, 60,
            ),
        )
        assertFalse(
            SurfaceTranscoderPolicy.levelCoversSizeAndRate(
                SurfaceTranscoderPolicy.AVC_LEVEL_31, 870, 1920, 60,
            ),
        )
        assertEquals(30_000L, SurfaceTranscoderPolicy.stallTimeoutMs(hardware = true))
        assertEquals(180_000L, SurfaceTranscoderPolicy.stallTimeoutMs(hardware = false))
        assertEquals(1_000L, SurfaceTranscoderPolicy.ENCODER_PTS_TOLERANCE_US)
    }

    @Test
    fun codecDefaultBitrateClampsToAdvertisedRangeWithoutALevel() {
        assertEquals(
            12_000_000,
            SurfaceTranscoderPolicy.clampBitrateToRange(30_000_000, 1_000_000, 12_000_000),
        )
        assertEquals(
            1_000_000,
            SurfaceTranscoderPolicy.clampBitrateToRange(500_000, 1_000_000, 12_000_000),
        )
        assertEquals(
            8_000_000,
            SurfaceTranscoderPolicy.clampBitrateToRange(8_000_000, 1_000_000, 12_000_000),
        )
        // Invalid upper bounds never yield a zero/negative bitrate.
        assertEquals(
            1,
            SurfaceTranscoderPolicy.clampBitrateToRange(0, 0, 0),
        )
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
        // 30s @ 60fps, ipf=3s (180f GOP), default share is now 50/50 -> 900 vs 900.
        assertEquals(
            listOf(
                SurfaceTranscoderPolicy.ChunkRange(0, 900),
                SurfaceTranscoderPolicy.ChunkRange(900, 1800),
            ),
            SurfaceTranscoderPolicy.computeChunkRanges(1800, 60, 150, maxChunks = 2),
        )
        // Explicit 50/50 share yields the same exact midpoint GOP split.
        assertEquals(
            listOf(
                SurfaceTranscoderPolicy.ChunkRange(0, 900),
                SurfaceTranscoderPolicy.ChunkRange(900, 1800),
            ),
            SurfaceTranscoderPolicy.computeChunkRanges(1800, 60, 150, maxChunks = 2, chunk0Share = 0.5),
        )
        // 5-min @ 60fps, ipf=3s, default 50/50 -> 9000 vs 9000.
        assertEquals(
            listOf(
                SurfaceTranscoderPolicy.ChunkRange(0, 9000),
                SurfaceTranscoderPolicy.ChunkRange(9000, 18000),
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
        // Slow-motion repeats a source instant within a piece: equal neighbours
        // are legal, and a cut may jump anywhere at a piece boundary.
        SurfaceTranscoderPolicy.validateSourceMap(
            doubleArrayOf(0.0, 0.0, 16_666.0, 16_666.0), 100_000L, intArrayOf(0), 4,
        )
        SurfaceTranscoderPolicy.validateSourceMap(
            doubleArrayOf(50_000.0, 66_666.0, 0.0, 16_666.0), 100_000L, intArrayOf(0, 2), 4,
        )
        val rejects = listOf(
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

    // ---- AacPrimingPolicy ----

    private fun usForSamples(samples: Long, sampleRate: Int): Long =
        (samples * 1_000_000L + sampleRate / 2L) / sampleRate

    @Test
    fun aacPrimingDropsOnlyConfirmedWholePackets() {
        // 48 kHz: leading priming packets before expectedUs (e.g. -21333 us)
        // drop for 1..2 whole packets; 3 packets is past the cap.
        assertEquals(0, AacPrimingPolicy.computeDropPackets(0L, 0L, 48_000))
        assertEquals(1, AacPrimingPolicy.computeDropPackets(0L, -usForSamples(1024, 48_000), 48_000))
        assertEquals(2, AacPrimingPolicy.computeDropPackets(0L, -usForSamples(2048, 48_000), 48_000))
        assertEquals(0, AacPrimingPolicy.computeDropPackets(0L, -usForSamples(3072, 48_000), 48_000))
        // Non-zero expectedUs with matching negative/positive priming lead drops 1.
        assertEquals(1, AacPrimingPolicy.computeDropPackets(100_000L, 100_000L - usForSamples(1024, 48_000), 48_000))
        // Delayed real audio (starts after expectedUs) never drops.
        assertEquals(0, AacPrimingPolicy.computeDropPackets(0L, 100_000L, 48_000))
        // 44.1 kHz: one or two exact leading packets drop.
        assertEquals(1, AacPrimingPolicy.computeDropPackets(0L, -usForSamples(1024, 44_100), 44_100))
        assertEquals(2, AacPrimingPolicy.computeDropPackets(0L, -usForSamples(2048, 44_100), 44_100))
    }

    @Test
    fun aacPrimingSubPacketResidualShiftsInsteadOfDropping() {
        // 500 samples of lead: not a whole packet, drop 0 (shift handles it).
        assertEquals(0, AacPrimingPolicy.computeDropPackets(0L, -usForSamples(500, 48_000), 48_000))
        // 600 samples: rounds to 1 packet but >16 samples off, so no drop --
        // that packet is more than 40% real audio and must be kept.
        assertEquals(0, AacPrimingPolicy.computeDropPackets(0L, -usForSamples(600, 48_000), 48_000))
        // 1030 samples: within the 16-sample tolerance of one packet, drops 1.
        assertEquals(1, AacPrimingPolicy.computeDropPackets(0L, -usForSamples(1030, 48_000), 48_000))
        // 1008 samples is exactly 16 under one packet: still drops 1.
        assertEquals(1, AacPrimingPolicy.computeDropPackets(0L, -usForSamples(1008, 48_000), 48_000))
        // 1007 samples is 17 under: outside tolerance, drops 0.
        assertEquals(0, AacPrimingPolicy.computeDropPackets(0L, -usForSamples(1007, 48_000), 48_000))
    }

    @Test
    fun aacPacketPtsIsOrdinalExactMonotonicAndDriftFree() {
        assertEquals(21_333.333333333332, AacPrimingPolicy.packetDurationUs(48_000), 0.001)
        // First kept packet after dropping 1 lands exactly on expectedUs.
        assertEquals(
            1_000_000L,
            AacPrimingPolicy.packetPtsUs(1, 1, 48_000, 1_000_000L),
        )
        // Dropped packet 0 would have landed one packet earlier.
        assertEquals(
            978_667L,
            AacPrimingPolicy.packetPtsUs(0, 1, 48_000, 1_000_000L),
        )
        // Drift < 1 us over 14,036 packets vs the exact rational value.
        val ordinal = 14_036
        val exactUs = (ordinal.toLong() * 1024L * 1_000_000L + 48_000L / 2L) / 48_000L
        val actualUs = AacPrimingPolicy.packetPtsUs(ordinal, 0, 48_000, 0L)
        assertTrue("drift ${actualUs - exactUs}us", kotlin.math.abs(actualUs - exactUs) < 1L)
        // Strictly monotonic across a window (no container-timescale jitter).
        var previous = Long.MIN_VALUE
        for (n in 0..5_000) {
            val pts = AacPrimingPolicy.packetPtsUs(n, 2, 44_100, 123_456L)
            assertTrue(pts > previous)
            previous = pts
        }
    }

    @Test
    fun aacPacketPtsHasNoOverflowOverSixHours() {
        // 6 h at 48 kHz is 1,012,500 AAC-LC packets exactly.
        assertEquals(
            21_600_000_000L,
            AacPrimingPolicy.packetPtsUs(1_012_500, 0, 48_000, 0L),
        )
        // Tail cap mirrors the TS `sample >= outputSamples` drop.
        assertTrue(AacPrimingPolicy.shouldStopAtDuration(100L, 100L))
        assertFalse(AacPrimingPolicy.shouldStopAtDuration(99L, 100L))
        assertFalse(AacPrimingPolicy.shouldStopAtDuration(Long.MAX_VALUE, Long.MAX_VALUE))
        assertFalse(AacPrimingPolicy.shouldStopAtDuration(5L, 0L))
    }

    // ---- SamplePool ----

    @Test
    fun samplePoolRecyclesAndRetainsGrownBuffer() {
        val pool = SamplePool()
        val first = pool.acquire()
        first.size = 123
        first.ptsUs = 456L
        pool.ensureCapacity(first, 1024 * 1024)
        val grownCapacity = first.buf.capacity()
        assertTrue(grownCapacity >= 1024 * 1024)
        pool.recycle(first)
        val second = pool.acquire()
        assertSame(first, second)
        assertEquals(0, second.size)
        assertEquals(0L, second.ptsUs)
        assertTrue(second.buf.capacity() >= grownCapacity)
        pool.recycle(second)
    }

    @Test
    fun samplePoolCapsCreationAt48BuffersAnd32MiB() {
        val pool = SamplePool()
        val envelopes = List(SamplePool.MAX_BUFFERS) { pool.acquire() }
        assertEquals(SamplePool.MAX_BUFFERS, pool.createdBuffers)
        assertEquals(SamplePool.MAX_BUFFERS * SamplePool.INITIAL_CAPACITY_BYTES.toLong(), pool.totalDirectBytes)
        assertTrue(pool.totalDirectBytes <= SamplePool.MAX_DIRECT_BYTES)
        pool.recycle(envelopes[0])
        // A recycled envelope is reused instead of creating buffer 49.
        assertSame(envelopes[0], pool.acquire())
        assertEquals(SamplePool.MAX_BUFFERS, pool.createdBuffers)
        envelopes.drop(1).forEach(pool::recycle)
    }

    // ---- SurfacePlan v3 validators (policy level; binary parse needs a device) ----

    @Test
    fun planVersionAndMimeGates() {
        SurfaceTranscoderPolicy.validatePlanVersion(1)
        SurfaceTranscoderPolicy.validatePlanVersion(2)
        SurfaceTranscoderPolicy.validatePlanVersion(3)
        assertThrowsIllegalArgument { SurfaceTranscoderPolicy.validatePlanVersion(0) }
        assertThrowsIllegalArgument { SurfaceTranscoderPolicy.validatePlanVersion(4) }
        assertTrue(SurfaceTranscoderPolicy.isSupportedSdrMime("video/avc"))
        assertTrue(SurfaceTranscoderPolicy.isSupportedSdrMime("video/hevc"))
        assertTrue(SurfaceTranscoderPolicy.isSupportedSdrMime("VIDEO/HEVC"))
        assertFalse(SurfaceTranscoderPolicy.isSupportedSdrMime("video/vp9"))
        assertFalse(SurfaceTranscoderPolicy.isSupportedSdrMime("video/av01"))
        assertFalse(SurfaceTranscoderPolicy.isSupportedSdrMime("video/dolby-vision"))
        assertFalse(SurfaceTranscoderPolicy.isSupportedSdrMime(null))
    }

    @Test
    fun planV3EntryValidatorsEnforceBounds() {
        SurfaceTranscoderPolicy.validateAtlasRect(floatArrayOf(0f, 0f, 4096f, 4096f))
        assertThrowsIllegalArgument {
            SurfaceTranscoderPolicy.validateAtlasRect(floatArrayOf(-1f, 0f, 10f, 10f))
        }
        assertThrowsIllegalArgument {
            SurfaceTranscoderPolicy.validateAtlasRect(floatArrayOf(4000f, 0f, 200f, 10f))
        }
        assertThrowsIllegalArgument {
            SurfaceTranscoderPolicy.validateAtlasRect(floatArrayOf(0f, 0f, 10f, Float.NaN))
        }
        assertThrowsIllegalArgument {
            SurfaceTranscoderPolicy.validateAtlasRect(floatArrayOf(0f, 0f, 10f, 10f), atlasWidth = 8192)
        }

        SurfaceTranscoderPolicy.validateCaptionPose(FloatArray(5))
        assertThrowsIllegalArgument { SurfaceTranscoderPolicy.validateCaptionPose(FloatArray(4)) }
        assertThrowsIllegalArgument {
            SurfaceTranscoderPolicy.validateCaptionPose(floatArrayOf(0f, 0f, Float.POSITIVE_INFINITY, 0f, 0f))
        }
        SurfaceTranscoderPolicy.validateWebcamPose(FloatArray(11))
        assertThrowsIllegalArgument { SurfaceTranscoderPolicy.validateWebcamPose(FloatArray(10)) }

        val layout = floatArrayOf(10f, 20f, 200f, 80f)
        SurfaceTranscoderPolicy.validateAnnotationEntry(
            0, 60, 1, layout, frameCount = 120, rectCount = 2,
        )
        // Layout rects may extend partially outside the source frame.
        SurfaceTranscoderPolicy.validateAnnotationEntry(
            0, 60, 0, floatArrayOf(-12f, 0f, 200f, 80f), frameCount = 120, rectCount = 2,
        )
        assertThrowsIllegalArgument {
            SurfaceTranscoderPolicy.validateAnnotationEntry(
                0, 60, 2, layout, frameCount = 120, rectCount = 2,
            )
        }
        assertThrowsIllegalArgument {
            SurfaceTranscoderPolicy.validateAnnotationEntry(
                60, 60, 0, layout, frameCount = 120, rectCount = 2,
            )
        }
        assertThrowsIllegalArgument {
            SurfaceTranscoderPolicy.validateAnnotationEntry(
                0, 121, 0, layout, frameCount = 120, rectCount = 2,
            )
        }
        assertThrowsIllegalArgument {
            SurfaceTranscoderPolicy.validateAnnotationEntry(
                0, 60, 0, floatArrayOf(0f, 0f, 0f, 80f), frameCount = 120, rectCount = 2,
            )
        }
        assertThrowsIllegalArgument {
            SurfaceTranscoderPolicy.validateAnnotationEntry(
                0, 60, 0, floatArrayOf(0f, Float.NaN, 10f, 80f), frameCount = 120, rectCount = 2,
            )
        }

        val tint = floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f)
        SurfaceTranscoderPolicy.validateBlurEntry(
            0, 60, floatArrayOf(10f, 10f, 100f, 50f), strengthPx = 12f, colorRgba = tint,
            frameCount = 120, frameWidth = 1280, frameHeight = 720,
        )
        assertThrowsIllegalArgument {
            SurfaceTranscoderPolicy.validateBlurEntry(
                0, 60, floatArrayOf(1200f, 10f, 100f, 50f), strengthPx = 12f, colorRgba = tint,
                frameCount = 120, frameWidth = 1280, frameHeight = 720,
            )
        }
        assertThrowsIllegalArgument {
            SurfaceTranscoderPolicy.validateBlurEntry(
                0, 121, floatArrayOf(10f, 10f, 100f, 50f), strengthPx = 12f, colorRgba = tint,
                frameCount = 120, frameWidth = 1280, frameHeight = 720,
            )
        }
        assertThrowsIllegalArgument {
            SurfaceTranscoderPolicy.validateBlurEntry(
                0, 60, floatArrayOf(10f, 10f, 100f, 50f), strengthPx = 121f, colorRgba = tint,
                frameCount = 120, frameWidth = 1280, frameHeight = 720,
            )
        }
        assertThrowsIllegalArgument {
            SurfaceTranscoderPolicy.validateBlurEntry(
                0, 60, floatArrayOf(10f, 10f, 100f, 50f), strengthPx = 12f,
                colorRgba = floatArrayOf(0f, 0f, 0f, 1.5f),
                frameCount = 120, frameWidth = 1280, frameHeight = 720,
            )
        }

        SurfaceTranscoderPolicy.validateWebcamHeader(
            rect = floatArrayOf(100f, 100f, 200f, 100f), radiusPx = 20f, rotationDeg = 270,
            cropRect = floatArrayOf(0.1f, 0.1f, 0.8f, 0.8f), shadowAlpha = 0.35f, rimAlpha = 0.5f,
            outputWidth = 1280, outputHeight = 720,
        )
        assertThrowsIllegalArgument {
            SurfaceTranscoderPolicy.validateWebcamHeader(
                floatArrayOf(100f, 100f, 200f, 100f), radiusPx = 60f, rotationDeg = 0,
                cropRect = floatArrayOf(0f, 0f, 1f, 1f), shadowAlpha = 0f, rimAlpha = 0f,
                outputWidth = 1280, outputHeight = 720,
            )
        }
        assertThrowsIllegalArgument {
            SurfaceTranscoderPolicy.validateWebcamHeader(
                floatArrayOf(1200f, 100f, 200f, 100f), radiusPx = 20f, rotationDeg = 0,
                cropRect = floatArrayOf(0f, 0f, 1f, 1f), shadowAlpha = 0f, rimAlpha = 0f,
                outputWidth = 1280, outputHeight = 720,
            )
        }
        assertThrowsIllegalArgument {
            SurfaceTranscoderPolicy.validateWebcamHeader(
                floatArrayOf(100f, 100f, 200f, 100f), radiusPx = 20f, rotationDeg = 45,
                cropRect = floatArrayOf(0f, 0f, 1f, 1f), shadowAlpha = 0f, rimAlpha = 0f,
                outputWidth = 1280, outputHeight = 720,
            )
        }
        assertThrowsIllegalArgument {
            SurfaceTranscoderPolicy.validateWebcamHeader(
                floatArrayOf(100f, 100f, 200f, 100f), radiusPx = 20f, rotationDeg = 0,
                cropRect = floatArrayOf(0.5f, 0f, 0.6f, 1f), shadowAlpha = 0f, rimAlpha = 0f,
                outputWidth = 1280, outputHeight = 720,
            )
        }
        assertThrowsIllegalArgument {
            SurfaceTranscoderPolicy.validateWebcamHeader(
                floatArrayOf(100f, 100f, 200f, 100f), radiusPx = 20f, rotationDeg = 0,
                cropRect = floatArrayOf(0f, 0f, 1f, 1f), shadowAlpha = 1.5f, rimAlpha = 0f,
                outputWidth = 1280, outputHeight = 720,
            )
        }

        SurfaceTranscoderPolicy.validateWebcamTimesUs(doubleArrayOf(-1.0, 0.0, 16_666.0), frameCount = 3)
        assertThrowsIllegalArgument {
            SurfaceTranscoderPolicy.validateWebcamTimesUs(doubleArrayOf(0.0), frameCount = 3)
        }
        assertThrowsIllegalArgument {
            SurfaceTranscoderPolicy.validateWebcamTimesUs(doubleArrayOf(-2.0, 0.0, 1.0), frameCount = 3)
        }
        assertThrowsIllegalArgument {
            SurfaceTranscoderPolicy.validateWebcamTimesUs(doubleArrayOf(0.0, Double.NaN, 1.0), frameCount = 3)
        }
    }

    @Test
    fun planV3EntryDataHoldersCarryFields() {
        val annotation = AnnotationEntry(
            startFrame = 10, endFrame = 70, rectIndex = 2,
            layoutRect = floatArrayOf(1f, 2f, 3f, 4f), zIndex = 7,
        )
        assertEquals(10, annotation.startFrame)
        assertEquals(70, annotation.endFrame)
        assertEquals(2, annotation.rectIndex)
        assertEquals(3f, annotation.layoutRect[2], 0f)
        assertEquals(7, annotation.zIndex)
        val blur = BlurEntry(
            startFrame = 0, endFrame = 30, rect = floatArrayOf(1f, 2f, 3f, 4f),
            strengthPx = 12.5f, colorRgba = floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f), zIndex = -3,
        )
        assertEquals(3f, blur.rect[2], 0f)
        assertEquals(12.5f, blur.strengthPx, 0f)
        assertEquals(0.4f, blur.colorRgba[3], 0f)
        assertEquals(-3, blur.zIndex)
        val webcam = WebcamHeader(
            rect = floatArrayOf(0f, 0f, 320f, 240f), radiusPx = 24f, mirror = true,
            rotationDeg = 270, cropRect = floatArrayOf(0f, 0f, 1f, 1f),
            shadowAlpha = 0.35f, rimAlpha = 0.5f, hasTimeStream = true,
        )
        assertTrue(webcam.mirror)
        assertEquals(24f, webcam.radiusPx, 0f)
        assertEquals(270, webcam.rotationDeg)
        assertEquals(0.35f, webcam.shadowAlpha, 0f)
        assertEquals(0.5f, webcam.rimAlpha, 0f)
        assertTrue(webcam.hasTimeStream)
        assertEquals(5, SurfacePlan.CAPTION_POSE_SIZE)
        assertEquals(11, SurfacePlan.WEBCAM_POSE_SIZE)
    }

    private fun assertThrowsIllegalArgument(check: () -> Unit) {
        var threw = false
        try {
            check()
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("expected IllegalArgumentException", threw)
    }
}
