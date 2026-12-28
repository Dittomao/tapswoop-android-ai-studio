package app.tapswoop.android

/**
 * Pure policy helpers for [SurfaceTranscoder] (kept Android-free for JVM tests).
 */
internal object SurfaceTranscoderPolicy {
    // MediaCodecInfo.CodecProfileLevel H.264 level bit flags (Annex A constants).
    const val AVC_LEVEL_3 = 0x100
    const val AVC_LEVEL_31 = 0x200
    const val AVC_LEVEL_32 = 0x400
    const val AVC_LEVEL_4 = 0x800
    const val AVC_LEVEL_41 = 0x1000
    const val AVC_LEVEL_42 = 0x2000
    const val AVC_LEVEL_5 = 0x4000
    const val AVC_LEVEL_51 = 0x8000
    const val AVC_LEVEL_52 = 0x10000
    const val AVC_LEVEL_6 = 0x20000
    const val AVC_LEVEL_61 = 0x40000
    const val AVC_LEVEL_62 = 0x80000

    /**
     * Chunk 0 runs the MediaMuxer + audio interleaving in parallel with chunk 1's
     * spool write. MediaMuxer and AudioPassthrough now run off the encode thread
     * on the dedicated MuxerWriter thread, so chunk 0 no longer needs a smaller
     * share to compensate for muxer work: an even 50/50 GOP-aligned split
     * balances finish times and neither encode thread idles before the merge.
     */
    const val DEFAULT_CHUNK0_SHARE = 0.50

    const val HIGH_PROFILE_BITRATE_FACTOR = 1.25
    const val STANDARD_PROFILE_BITRATE_FACTOR = 1.0

    /**
     * Encoders normally echo the EGL presentation timestamp exactly, but some
     * budget/vendor drivers round it to their internal timebase. Frames are
     * written with our own CFR timeline, so a sub-millisecond difference is
     * harmless while a dropped/reordered frame still exceeds this tolerance.
     */
    const val ENCODER_PTS_TOLERANCE_US = 1_000L

    /** Hardware failures surface quickly; a CPU encoder may be slower than 30 s per frame. */
    fun stallTimeoutMs(hardware: Boolean): Long = if (hardware) 30_000L else 180_000L

    private data class LevelLimit(
        val flag: Int,
        val maxFs: Int,
        val maxMbps: Long,
        /** H.264 Annex A Table A-1 MaxBR for Baseline/Main/Extended 4:2:0 profiles. */
        val baseMaxBitrate: Int,
    )

    // H.264 Annex A Table A-1 limits. High Profile allows 1.25x the base
    // bitrate; Baseline/Main/Extended use the base value.
    private val LEVELS = listOf(
        LevelLimit(AVC_LEVEL_3, 1_620, 40_500L, 10_000_000),
        LevelLimit(AVC_LEVEL_31, 3_600, 108_000L, 14_000_000),
        LevelLimit(AVC_LEVEL_32, 5_120, 216_000L, 20_000_000),
        LevelLimit(AVC_LEVEL_4, 8_192, 245_760L, 20_000_000),
        LevelLimit(AVC_LEVEL_41, 8_192, 245_760L, 50_000_000),
        LevelLimit(AVC_LEVEL_42, 8_704, 522_240L, 50_000_000),
        LevelLimit(AVC_LEVEL_5, 22_080, 589_824L, 135_000_000),
        LevelLimit(AVC_LEVEL_51, 36_864, 983_040L, 240_000_000),
        LevelLimit(AVC_LEVEL_52, 36_864, 2_073_600L, 240_000_000),
        LevelLimit(AVC_LEVEL_6, 139_264, 4_177_920L, 240_000_000),
        LevelLimit(AVC_LEVEL_61, 139_264, 8_355_840L, 240_000_000),
        LevelLimit(AVC_LEVEL_62, 139_264, 16_711_680L, 240_000_000),
    )

    private fun coveringLevels(
        advertisedLevels: Collection<Int>,
        width: Int,
        height: Int,
        fps: Int,
    ): List<LevelLimit> {
        if (width <= 0 || height <= 0 || fps <= 0) return emptyList()
        val mbW = (width + 15) / 16
        val mbH = (height + 15) / 16
        val mbFs = mbW * mbH
        val mbps = mbFs.toLong() * fps.toLong()
        val advertised = advertisedLevels.toSet()
        return LEVELS.filter { limit -> limit.flag in advertised && mbFs <= limit.maxFs && mbps <= limit.maxMbps }
    }

    private fun levelMaxBitrate(limit: LevelLimit, profileBitrateFactor: Double): Int {
        val scaled = (limit.baseMaxBitrate.toDouble() * profileBitrateFactor)
        return if (!scaled.isFinite() || scaled >= Int.MAX_VALUE.toDouble()) Int.MAX_VALUE else scaled.toInt()
    }

    /**
     * Picks the lowest advertised AVC level covering [width]x[height]@[fps]
     * whose profile-adjusted MaxBR also covers [bitrate]. Returns null when
     * no advertised level covers the size/rate/bitrate combination.
     */
    fun selectAvcHighLevel(
        advertisedLevels: Collection<Int>,
        width: Int,
        height: Int,
        fps: Int,
        bitrate: Int,
    ): Int? {
        if (bitrate <= 0) return null
        return coveringLevels(advertisedLevels, width, height, fps)
            .firstOrNull { bitrate <= levelMaxBitrate(it, HIGH_PROFILE_BITRATE_FACTOR) }
            ?.flag
    }

    /**
     * Budget-encoder policy: pick the level that covers size/rate and, when
     * possible, the requested bitrate; if no advertised level covers the
     * bitrate, fall back to the lowest level covering size/rate so
     * [clampBitrate] can lower the bitrate instead of refusing the encoder.
     */
    fun selectAvcLevelForExport(
        profileBitrateFactor: Double,
        advertisedLevels: Collection<Int>,
        width: Int,
        height: Int,
        fps: Int,
        requestedBitrate: Int,
    ): Int? {
        val covering = coveringLevels(advertisedLevels, width, height, fps)
        if (covering.isEmpty()) return null
        if (requestedBitrate > 0) {
            covering.firstOrNull {
                requestedBitrate <= levelMaxBitrate(it, profileBitrateFactor)
            }?.let { return it.flag }
        }
        return covering.first().flag
    }

    /** Profile-adjusted MaxBR of [level], or null when the level is unknown. */
    fun levelMaxBitrate(level: Int, profileBitrateFactor: Double): Int? =
        LEVELS.firstOrNull { it.flag == level }?.let { levelMaxBitrate(it, profileBitrateFactor) }

    /**
     * Clamps a requested bitrate into both the encoder's advertised range and
     * the selected level's profile-adjusted MaxBR. Never returns a value
     * outside [rangeMin]..[rangeMax] (or above the level ceiling).
     */
    fun clampBitrate(
        requestedBitrate: Int,
        rangeMin: Int,
        rangeMax: Int,
        level: Int,
        profileBitrateFactor: Double,
    ): Int {
        val levelMax = levelMaxBitrate(level, profileBitrateFactor) ?: Int.MAX_VALUE
        return clampBitrateToRange(requestedBitrate, rangeMin, minOf(rangeMax, levelMax))
    }

    /** Clamps a bitrate into an encoder's advertised range, ignoring invalid bounds. */
    fun clampBitrateToRange(requestedBitrate: Int, rangeMin: Int, rangeMax: Int): Int {
        val upper = rangeMax.coerceAtLeast(1)
        val lower = rangeMin.coerceIn(1, upper)
        return requestedBitrate.coerceIn(lower, upper)
    }

    /** True when [size] fits the level's macroblock capacity at [fps]. */
    fun levelCoversSizeAndRate(level: Int, width: Int, height: Int, fps: Int): Boolean {
        val limit = LEVELS.firstOrNull { it.flag == level } ?: return false
        if (width <= 0 || height <= 0 || fps <= 0) return false
        val mbFs = ((width + 15) / 16) * ((height + 15) / 16)
        return mbFs <= limit.maxFs && mbFs.toLong() * fps.toLong() <= limit.maxMbps
    }

    data class ChunkRange(val startFrame: Int, val endFrame: Int)

    /** Android KEY_I_FRAME_INTERVAL integer seconds matching the requested GOP. */
    fun iFrameIntervalSeconds(keyIntervalFrames: Int, fps: Int): Int {
        if (fps <= 0) return 1
        return maxOf(1, (keyIntervalFrames + fps / 2) / fps)
    }

    /** Safe non-overflowing operating rate hint (avoids Int.MAX_VALUE bugs). */
    fun safeOperatingRate(fps: Int, maxSupportedRate: Double?): Int {
        val desired = maxOf(fps, 240)
        val upper = maxSupportedRate?.takeIf { it.isFinite() && it >= fps }?.toInt()
        return if (upper != null) minOf(desired, upper) else desired
    }

    /**
     * Splits a clip into 2 GOP-aligned chunks when long enough to outweigh
     * dual-instance warmup and spool overhead; otherwise returns 1 chunk.
     */
    fun computeChunkRanges(
        frameCount: Int,
        fps: Int,
        keyIntervalFrames: Int,
        maxChunks: Int,
        minFramesForParallel: Int = fps * 12,
        chunk0Share: Double = DEFAULT_CHUNK0_SHARE,
    ): List<ChunkRange> {
        if (frameCount <= 0) return emptyList()
        if (maxChunks < 2 || fps <= 0 || frameCount < minFramesForParallel) {
            return listOf(ChunkRange(0, frameCount))
        }
        val gopFrames = iFrameIntervalSeconds(keyIntervalFrames, fps) * fps
        if (gopFrames <= 0 || frameCount < gopFrames * 2) {
            return listOf(ChunkRange(0, frameCount))
        }
        val safeShare = if (chunk0Share.isFinite()) chunk0Share.coerceIn(0.25, 0.75) else DEFAULT_CHUNK0_SHARE
        val rawMid = (frameCount * safeShare).toInt()
        val mid = ((rawMid + (gopFrames - 1) / 2) / gopFrames) * gopFrames
        if (mid < gopFrames || frameCount - mid < gopFrames) {
            return listOf(ChunkRange(0, frameCount))
        }
        return listOf(ChunkRange(0, mid), ChunkRange(mid, frameCount))
    }

    /** Validates a v2 trimmed-timeline source map and piece table. */
    fun validateSourceMap(
        sourceMap: DoubleArray,
        sourceDurationUs: Long,
        pieceStarts: IntArray,
        frameCount: Int,
    ) {
        require(sourceDurationUs > 0L && sourceDurationUs <= 21_600_000_000L) {
            "Invalid source duration: $sourceDurationUs"
        }
        require(sourceMap.size == frameCount) { "sourceMap size ${sourceMap.size} != $frameCount" }
        require(pieceStarts.isNotEmpty() && pieceStarts[0] == 0) { "pieces must start at frame 0" }
        for (i in 1 until pieceStarts.size) {
            require(pieceStarts[i] > pieceStarts[i - 1] && pieceStarts[i] < frameCount) {
                "Invalid piece start index ${pieceStarts[i]}"
            }
        }
        val maxUs = sourceDurationUs.toDouble()
        // Within one piece the timeline must be non-decreasing: equal neighbours
        // are legal because slow-motion (speed < 1) repeats a source instant
        // across consecutive output frames. A backward jump within a piece is
        // still rejected. At a piece boundary the source may jump anywhere
        // (a cut) -- forward to the next clip or backward for a replay -- so
        // only the finite/bounds checks above apply there.
        val pieceStartSet = pieceStarts.toSet()
        for (i in sourceMap.indices) {
            val t = sourceMap[i]
            require(t.isFinite() && t >= 0.0 && t <= maxUs) {
                "sourceMap[$i]=$t out of [0, $maxUs]"
            }
            if (i > 0 && i !in pieceStartSet) {
                require(t >= sourceMap[i - 1]) {
                    "sourceMap must be non-decreasing within a piece at $i ($t < ${sourceMap[i - 1]})"
                }
            }
        }
    }

    /** Clips global piece boundaries to [range], returning contiguous sub-ranges. */
    fun subRangesForPieces(range: ChunkRange, pieceStarts: IntArray): List<ChunkRange> {
        if (range.endFrame <= range.startFrame) return emptyList()
        if (pieceStarts.isEmpty()) return listOf(range)
        val result = ArrayList<ChunkRange>(pieceStarts.size)
        for (i in pieceStarts.indices) {
            val pStart = pieceStarts[i]
            val pEnd = if (i + 1 < pieceStarts.size) pieceStarts[i + 1] else Int.MAX_VALUE
            val s = maxOf(range.startFrame, pStart)
            val e = minOf(range.endFrame, pEnd)
            if (s < e) result.add(ChunkRange(s, e))
        }
        return result
    }

    fun framePtsUs(index: Int, fps: Int): Long =
        (index.toLong() * 2_000_000L + fps) / (2L * fps)

    fun frameBoundaryUs(currentPtsUs: Long, nextPtsUs: Long, fps: Int): Double =
        maxOf((currentPtsUs + nextPtsUs) / 2.0, nextPtsUs.toDouble() - 500_000.0 / fps)

    /** Supported SurfacePlan versions: v1 passthrough, v2 trimmed, v3 superset. */
    fun validatePlanVersion(version: Int) {
        require(version in 1..3) { "Unsupported SurfacePlan version $version" }
    }

    /**
     * 8-bit 4:2:0 SDR source mimes the hardware decoder path accepts. The mime
     * alone does not prove bit depth or transfer function; SurfaceTranscoder
     * additionally gates on profile and color metadata (rejecting 10-bit/HDR).
     */
    fun isSupportedSdrMime(mime: String?): Boolean =
        mime != null &&
            (mime.equals(VIDEO_MIME_AVC, ignoreCase = true) ||
                mime.equals(VIDEO_MIME_HEVC, ignoreCase = true))

    const val VIDEO_MIME_AVC = "video/avc"
    const val VIDEO_MIME_HEVC = "video/hevc"

    /** Validates one atlas sub-rectangle against the atlas pixel bounds. */
    fun validateAtlasRect(rect: FloatArray, atlasWidth: Int = 4096, atlasHeight: Int = 4096) {
        require(rect.size == 4) { "atlas rect must have 4 floats, has ${rect.size}" }
        require(atlasWidth in 1..4096 && atlasHeight in 1..4096) {
            "atlas bounds ${atlasWidth}x$atlasHeight outside 4096x4096"
        }
        val x = rect[0]
        val y = rect[1]
        val w = rect[2]
        val h = rect[3]
        require(rect.all { it.isFinite() }) { "atlas rect must be finite" }
        require(x >= 0f && y >= 0f && w > 0f && h > 0f) {
            "atlas rect x=$x y=$y w=$w h=$h must be positive"
        }
        require(x + w <= atlasWidth.toFloat() && y + h <= atlasHeight.toFloat()) {
            "atlas rect [$x,$y,$w,$h] exceeds ${atlasWidth}x$atlasHeight"
        }
    }

    /** One caption pose frame: exactly [SurfacePlan.CAPTION_POSE_SIZE] finite floats. */
    fun validateCaptionPose(pose: FloatArray) {
        require(pose.size == SurfacePlan.CAPTION_POSE_SIZE) {
            "caption pose must have ${SurfacePlan.CAPTION_POSE_SIZE} floats, has ${pose.size}"
        }
        require(pose.all { it.isFinite() }) { "caption pose must be finite" }
    }

    /** One webcam pose frame: exactly [SurfacePlan.WEBCAM_POSE_SIZE] finite floats. */
    fun validateWebcamPose(pose: FloatArray) {
        require(pose.size == SurfacePlan.WEBCAM_POSE_SIZE) {
            "webcam pose must have ${SurfacePlan.WEBCAM_POSE_SIZE} floats, has ${pose.size}"
        }
        require(pose.all { it.isFinite() }) { "webcam pose must be finite" }
    }

    /**
     * An annotation is visible over [startFrame, endFrame) at one atlas rect.
     * [layoutRect] is its destination rect (x,y,w,h) in source pixels,
     * top-left origin, pre-camera (the compositor applies the per-frame
     * camera pose); it may extend partially outside the source frame, where
     * the draw is clipped, but it must be finite with a sane positive size.
     */
    fun validateAnnotationEntry(
        startFrame: Int,
        endFrame: Int,
        rectIndex: Int,
        layoutRect: FloatArray,
        frameCount: Int,
        rectCount: Int,
    ) {
        require(layoutRect.size == 4) { "annotation layout rect must have 4 floats, has ${layoutRect.size}" }
        require(startFrame >= 0 && endFrame > startFrame && endFrame <= frameCount) {
            "annotation [$startFrame, $endFrame) outside frameCount $frameCount"
        }
        require(rectIndex in 0 until rectCount) {
            "annotation rectIndex $rectIndex outside rectCount $rectCount"
        }
        require(layoutRect.all { it.isFinite() }) { "annotation layout rect must be finite" }
        require(layoutRect[2] > 0f && layoutRect[3] > 0f && layoutRect[2] <= 8192f && layoutRect[3] <= 8192f) {
            "annotation layout size ${layoutRect[2]}x${layoutRect[3]} must be in (0, 8192]"
        }
    }

    /**
     * A blur rect visible over [startFrame, endFrame). [rect] is in source
     * pixels (top-left origin, pre-camera; callers pass the source frame
     * size as [frameWidth]x[frameHeight] and the compositor camera-transforms
     * it). [strengthPx] is the Gaussian sigma in source pixels;
     * [colorRgba] is a straight (non-premultiplied) RGBA tint, each 0..1.
     */
    fun validateBlurEntry(
        startFrame: Int,
        endFrame: Int,
        rect: FloatArray,
        strengthPx: Float,
        colorRgba: FloatArray,
        frameCount: Int,
        frameWidth: Int,
        frameHeight: Int,
    ) {
        require(rect.size == 4) { "blur rect must have 4 floats, has ${rect.size}" }
        require(colorRgba.size == 4) { "blur tint must have 4 floats, has ${colorRgba.size}" }
        require(startFrame >= 0 && endFrame > startFrame && endFrame <= frameCount) {
            "blur [$startFrame, $endFrame) outside frameCount $frameCount"
        }
        require(frameWidth > 0 && frameHeight > 0) { "invalid frame size ${frameWidth}x$frameHeight" }
        val x = rect[0]
        val y = rect[1]
        val w = rect[2]
        val h = rect[3]
        require(rect.all { it.isFinite() }) { "blur rect must be finite" }
        require(w > 0f && h > 0f && w <= 4096f && h <= 4096f) {
            "blur rect size ${w}x$h must be positive and <= 4096"
        }
        require(x >= 0f && y >= 0f && x + w <= frameWidth.toFloat() && y + h <= frameHeight.toFloat()) {
            "blur rect [$x,$y,$w,$h] outside ${frameWidth}x$frameHeight"
        }
        require(strengthPx.isFinite() && strengthPx in 0f..120f) {
            "blur strengthPx $strengthPx outside 0..120"
        }
        require(colorRgba.all { it.isFinite() && it in 0f..1f }) {
            "blur tint components must be finite and in 0..1"
        }
    }

    /**
     * The webcam bubble header. [rect] is the static fallback rect in output
     * pixels (top-left origin); [rotationDeg] is the clockwise rotation to
     * apply to the raw decoded buffer to upright it; [cropRect] is a
     * normalized (0..1, w>0,h>0) crop in upright-display coordinates;
     * [shadowAlpha]/[rimAlpha] are 0..1 effect strengths.
     */
    fun validateWebcamHeader(
        rect: FloatArray,
        radiusPx: Float,
        rotationDeg: Int,
        cropRect: FloatArray,
        shadowAlpha: Float,
        rimAlpha: Float,
        outputWidth: Int,
        outputHeight: Int,
    ) {
        require(rect.size == 4) { "webcam rect must have 4 floats, has ${rect.size}" }
        require(cropRect.size == 4) { "webcam crop rect must have 4 floats, has ${cropRect.size}" }
        require(outputWidth > 0 && outputHeight > 0) { "invalid output size ${outputWidth}x$outputHeight" }
        val x = rect[0]
        val y = rect[1]
        val w = rect[2]
        val h = rect[3]
        require(rect.all { it.isFinite() } && radiusPx.isFinite()) { "webcam header must be finite" }
        require(w > 0f && h > 0f && radiusPx >= 0f && radiusPx <= minOf(w, h) / 2f) {
            "webcam rect ${w}x$h radius $radiusPx invalid"
        }
        require(x >= 0f && y >= 0f && x + w <= outputWidth.toFloat() && y + h <= outputHeight.toFloat()) {
            "webcam rect [$x,$y,$w,$h] outside ${outputWidth}x$outputHeight"
        }
        require(rotationDeg in WEBCAM_ROTATION_DEGREES) {
            "webcam rotationDeg $rotationDeg not in $WEBCAM_ROTATION_DEGREES"
        }
        require(cropRect.all { it.isFinite() }) { "webcam crop rect must be finite" }
        // 1e-4 slack absorbs JSON decimal->float rounding at the far edge.
        require(
            cropRect[0] >= 0f && cropRect[1] >= 0f &&
                cropRect[2] > 0f && cropRect[3] > 0f &&
                cropRect[0] + cropRect[2] <= 1.0001f &&
                cropRect[1] + cropRect[3] <= 1.0001f,
        ) {
            "webcam crop rect must be normalized inside [0,1] with positive size"
        }
        require(shadowAlpha.isFinite() && shadowAlpha in 0f..1f) {
            "webcam shadowAlpha $shadowAlpha outside 0..1"
        }
        require(rimAlpha.isFinite() && rimAlpha in 0f..1f) {
            "webcam rimAlpha $rimAlpha outside 0..1"
        }
    }

    val WEBCAM_ROTATION_DEGREES: Set<Int> = setOf(0, 90, 180, 270)

    /** Upper bound for a webcam time-stream entry (6 h in microseconds). */
    const val MAX_WEBCAM_TIME_US = 21_600_000_000.0

    /**
     * One `webcamTimesUs` entry per output frame: finite, >= -1.0, where
     * < 0 means the webcam is hidden/a gap (no decode); >= 0 is microseconds
     * relative to the webcam track's first presented frame.
     */
    fun validateWebcamTimesUs(timesUs: DoubleArray, frameCount: Int) {
        require(timesUs.size == frameCount) { "webcamTimesUs size ${timesUs.size} != $frameCount" }
        for (i in timesUs.indices) {
            val t = timesUs[i]
            require(t.isFinite() && t >= -1.0 && t <= MAX_WEBCAM_TIME_US) {
                "webcamTimesUs[$i]=$t outside [-1, $MAX_WEBCAM_TIME_US]"
            }
        }
    }

    fun csdMatches(
        aCsd0: ByteArray?,
        aCsd1: ByteArray?,
        bCsd0: ByteArray?,
        bCsd1: ByteArray?,
    ): Boolean {
        if (aCsd0 == null || aCsd0.isEmpty() || bCsd0 == null || bCsd0.isEmpty()) return false
        if (!aCsd0.contentEquals(bCsd0)) return false
        if (aCsd1 == null && bCsd1 == null) return true
        if (aCsd1 == null || bCsd1 == null) return false
        return aCsd1.contentEquals(bCsd1)
    }
}

/**
 * Exact absolute-PTS AAC priming policy (pure, JVM-testable).
 *
 * Mirrors `androidAacPriming.ts`: only confirmed whole AAC-LC packets are ever
 * dropped (at most [MAX_DROP_PACKETS], and only when the measured delay is
 * within [TOLERANCE_SAMPLES] of a whole number of packets). A sub-packet
 * residual never drops a packet that is more than half real audio; instead
 * [packetPtsUs] shifts the written timeline by that residual.
 *
 * [packetPtsUs] is ordinal-based: `ordinal` is the source packet index as
 * read from the extractor (0-based, counting packets dropped at open), and
 * `expectedUs` is the absolute container time at which real audio should
 * start (`originPtsUs + audioDelayUs`, or `0 + preparedDelay` for a prepared
 * file). Packet `dropPackets` lands exactly on `expectedUs`; earlier packets
 * land before it (callers drop them at open and never write them). Because
 * the timestamp derives from the ordinal with exact integer rounding, it is
 * strictly monotonic, immune to container timescale rounding, and drifts by
 * less than 1 us over 14k+ packets -- with no overflow for 6 h of audio.
 */
internal object AacPrimingPolicy {
    const val SAMPLES_PER_PACKET = 1024
    const val TOLERANCE_SAMPLES = 16
    const val MAX_DROP_PACKETS = 2

    private const val MICROS_PER_SECOND = 1_000_000L
    private const val MICROS_NUMERATOR_PER_PACKET = SAMPLES_PER_PACKET * MICROS_PER_SECOND // 1_024_000_000

    /** Exact AAC-LC packet duration in microseconds at [sampleRate]. */
    fun packetDurationUs(sampleRate: Int): Double {
        require(sampleRate > 0) { "Invalid sample rate $sampleRate" }
        return SAMPLES_PER_PACKET * 1_000_000.0 / sampleRate
    }

    /**
     * Whole priming packets to drop, given the absolute time real audio was
     * expected ([expectedUs]) and the first extractor packet's container time
     * ([firstUs]). Leading priming packets present *before* [expectedUs]
     * (e.g. `firstUs = -21333 us`, `expectedUs = 0`). Returns 0 unless the
     * lead rounds to 1..[MAX_DROP_PACKETS] packets within [TOLERANCE_SAMPLES]
     * samples; audio starting after [expectedUs] never drops packets.
     */
    fun computeDropPackets(expectedUs: Long, firstUs: Long, sampleRate: Int): Int {
        require(sampleRate > 0) { "Invalid sample rate $sampleRate" }
        val leadUs = expectedUs - firstUs
        if (leadUs <= 0L) return 0
        // Guard the multiplication: a lead this large is far past the drop
        // cap, so the mirrored TS result is 0 (never drop) rather than overflow.
        if (leadUs > Long.MAX_VALUE / sampleRate) return 0
        val leadSamples = roundHalfUp(leadUs * sampleRate.toLong(), MICROS_PER_SECOND)
        val packets = roundHalfUp(leadSamples, SAMPLES_PER_PACKET.toLong())
        if (packets !in 1L..MAX_DROP_PACKETS.toLong()) return 0
        val residual = leadSamples - packets * SAMPLES_PER_PACKET
        return if (kotlin.math.abs(residual) <= TOLERANCE_SAMPLES) packets.toInt() else 0
    }

    /**
     * Absolute container PTS for source packet [ordinal] (see class doc).
     * Uses exact integer rounding; no floating point, no drift accumulation.
     */
    fun packetPtsUs(ordinal: Int, dropPackets: Int, sampleRate: Int, expectedUs: Long): Long {
        require(sampleRate > 0) { "Invalid sample rate $sampleRate" }
        require(ordinal >= 0) { "Invalid packet ordinal $ordinal" }
        require(dropPackets >= 0) { "Invalid drop count $dropPackets" }
        val shifted = (ordinal - dropPackets).toLong()
        // |shifted| <= Int range, so |shifted * 1_024_000_000| < 2.2e18 fits Long.
        val numerator = shifted * MICROS_NUMERATOR_PER_PACKET
        val offsetUs = if (numerator >= 0L) {
            roundHalfUp(numerator, sampleRate.toLong())
        } else {
            -roundHalfUp(-numerator, sampleRate.toLong())
        }
        return expectedUs + offsetUs
    }

    /**
     * True when [ptsUs] must not be written because it reached the video
     * duration cap. [maxDurationUs] <= 0 or [Long.MAX_VALUE] means "no cap".
     * Mirrors the TS `sample >= outputSamples` drop.
     */
    fun shouldStopAtDuration(ptsUs: Long, maxDurationUs: Long): Boolean =
        maxDurationUs > 0L && maxDurationUs != Long.MAX_VALUE && ptsUs >= maxDurationUs

    private fun roundHalfUp(numerator: Long, denominator: Long): Long =
        (numerator + denominator / 2L) / denominator
}
