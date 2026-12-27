package app.tapswoop.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Static layers and per-frame parameters from androidSurfaceExport.ts.
 * No paths, shader source or decoded video pixels come from the plan.
 *
 * Binary layout (little-endian floats/doubles), by version:
 * - v1: poses (9f/frame), circles, pictures[wallpaper, shadows...]
 * - v2: poses, sourceMap (f64/frame), circles, pictures[wallpaper, shadows...]
 * - v3: poses, sourceMap (f64/frame iff the header carries `pieces`),
 *   circles, captionPoses (f32x5/frame iff `captionPoses` is true),
 *   webcamPoses (f32x11/frame iff `webcamPoses` is true),
 *   webcamTimesUs (f64/frame iff `webcam.hasTimeStream` is true),
 *   pictures[wallpaper, shadows..., captionAtlas?, annotationAtlas?, webcamMask?]
 *   where each optional named slot is present iff its rect count is > 0 /
 *   the webcam header is present, in that fixed order. v1/v2 bytes parse
 *   identically to before; v3 named slots only append.
 *
 * v3 header contracts (Wave B2 TS must emit exactly these):
 * - `annotations`: `[[startFrame, endFrame, rectIndex, x, y, w, h, zIndex]]`.
 *   `layoutRect` (x,y,w,h) is in source pixels, top-left origin, pre-camera;
 *   it may extend partially outside the source frame (draw is clipped).
 *   `annotationRects[rectIndex]` is the atlas sub-rect drawn stretched into it.
 * - `blurs`: `[[startFrame, endFrame, x, y, w, h, strengthPx, r, g, b, a, zIndex]]`.
 *   Rect is in source pixels, top-left origin, pre-camera, fully inside the
 *   source frame. `strengthPx` is the Gaussian sigma in source pixels;
 *   (r,g,b,a) is a straight RGBA tint composited over the blurred pixels.
 * - `webcam` (JSON object or null):
 *   `{rect:[x,y,w,h] (output px, top-left), radius (px, "radius" key),
 *     mirror (bool, selfie flip), rotationDeg (0|90|180|270 clockwise from
 *     raw buffer to upright; normalize -90 to 270),
 *     cropRect:[x,y,w,h] normalized 0..1 in upright-display coordinates
 *     (absent = [0,0,1,1]),
 *     shadowAlpha (0..1, absent = 0), rimAlpha (0..1, absent = 0),
 *     hasTimeStream (bool, absent = false)}`.
 * - `captionPoses` stream: 5f/frame `[rectIndexOrNeg1, cx, cy, scale, alpha]`.
 *   cx/cy are the caption centre in output pixels (top-left origin); the
 *   output size is `captionRects[rectIndex]` size (atlas px) times `scale`;
 *   rectIndex < 0 hides the caption. Integral rectIndex values only.
 * - `webcamPoses` stream: 11f/frame
 *   `[x, y, w, h, radius, visible, prevX, prevY, prevW, prevH, prevRadius]`
 *   in output pixels (top-left origin). `visible <= 0` hides the webcam.
 *   The prev* fields are the previous output frame's rect/radius (equal to
 *   the current fields on the first frame) and drive shutter interpolation.
 * - `webcamTimesUs` stream: f64/frame microseconds relative to the webcam
 *   track's first presented frame (its Pixi `<video>` timeline, origin 0);
 *   the Kotlin decoder adds the container's first-sample PTS. Values in
 *   [-1, 0) mean hidden/gap (validates >= -1.0); emit them consistently
 *   with `webcamPoses.visible` (hidden => visible 0).
 * - `webcamMask` picture: see the mask contract on
 *   [SurfaceShaders.WEBCAM_COMPOSITE]; it must be an opaque PNG.
 */
internal class SurfacePlan private constructor(header: JSONObject, input: DataInputStream) {
    val version = header.getInt("version")
    val width = header.getInt("width")
    val height = header.getInt("height")
    val sourceWidth = header.getInt("sourceWidth")
    val sourceHeight = header.getInt("sourceHeight")
    val fps = header.getInt("fps")
    val bitrate = header.getInt("bitrate")
    val frameCount = header.getInt("frameCount")
    val keyInterval = header.getInt("keyInterval")
    val audio = header.getBoolean("audio")
    val audioDelayUs = header.getLong("audioDelayUs")
    val sourceDurationUs: Long
    val pieceStarts: IntArray
    private val sourceMap: DoubleArray?
    val hasSourceMap: Boolean get() = sourceMap != null
    val mask = rect(header.getJSONArray("mask"))
    val video = rect(header.getJSONArray("video"))
    val radius = header.getDouble("radius").toFloat()
    val shadows: List<FloatArray>
    val poses: FloatArray
    val circles: FloatArray
    private val pictures: List<ByteArray>

    // ---- v3 superset fields (defaults keep v1/v2 plans byte-compatible) ----
    /** Source video mime: `"video/avc"` (default) or `"video/hevc"`. */
    val sourceMime: String
    /** Explicit AAC priming packets to drop at open, or null to measure. */
    val audioPrimingPackets: Int?
    /** Declared audio sample rate hint when the container omits it, or null. */
    val audioSampleRate: Int?
    /** Extra audio allowed past the video duration (ms), or null for none. */
    val allowAudioTailMs: Double?
    /** [allowAudioTailMs] in microseconds, or 0 when absent. */
    val allowAudioTailUs: Long
    /** Atlas sub-rects (x,y,w,h) the caption poses sample, in atlas pixels. */
    val captionRects: List<FloatArray>
    val annotationRects: List<FloatArray>
    val captionRectCount: Int
    val annotationRectCount: Int
    val annotations: List<AnnotationEntry>
    val blurs: List<BlurEntry>
    val webcam: WebcamHeader?
    /** f32x5 per frame when the stream is present; empty otherwise. */
    val captionPoses: FloatArray
    /** f32x11 per frame when the stream is present; empty otherwise. */
    val webcamPoses: FloatArray
    /**
     * f64 per frame when `webcam.hasTimeStream` is true; empty otherwise.
     * Microseconds relative to the webcam track's first presented frame;
     * values < 0 mean hidden/gap. See the class contract.
     */
    val webcamTimesUs: DoubleArray
    val hasCaptionPoses: Boolean get() = captionPoses.isNotEmpty()
    val hasWebcamPoses: Boolean get() = webcamPoses.isNotEmpty()
    val hasWebcamTimes: Boolean get() = webcamTimesUs.isNotEmpty()

    /** Webcam time for [frameIndex] (relative us), or -1.0 when absent/hidden. */
    fun webcamTimeUs(frameIndex: Int): Double =
        if (frameIndex in webcamTimesUs.indices) webcamTimesUs[frameIndex] else -1.0
    private val captionAtlasIndex: Int
    private val annotationAtlasIndex: Int
    private val webcamMaskIndex: Int

    init {
        SurfaceTranscoderPolicy.validatePlanVersion(version)
        require(width in 2..1920 && height in 2..1920 && width % 2 == 0 && height % 2 == 0)
        require(sourceWidth in 2..1920 && sourceHeight in 2..1920 && radius in 0f..960f)
        require(fps == 24 || fps == 30 || fps == 60)
        require(bitrate in 1_000_000..80_000_000 && keyInterval in 1..fps * 5)
        require(frameCount in 1..216000)
        val maxDelayUs = if (version >= 2) 21_600_000_000L else frameCount * 1_000_000L / fps
        require(audioDelayUs in 0..maxDelayUs)
        sourceMime = if (header.has("sourceMime")) header.getString("sourceMime") else "video/avc"
        require(SurfaceTranscoderPolicy.isSupportedSdrMime(sourceMime)) {
            "Unsupported sourceMime $sourceMime"
        }
        audioPrimingPackets = if (header.has("audioPrimingPackets")) {
            header.getInt("audioPrimingPackets").also {
                require(it in 0..AacPrimingPolicy.MAX_DROP_PACKETS) { "Invalid audioPrimingPackets $it" }
            }
        } else {
            null
        }
        audioSampleRate = if (header.has("audioSampleRate")) {
            header.getInt("audioSampleRate").also {
                require(it in 8_000..192_000) { "Invalid audioSampleRate $it" }
            }
        } else {
            null
        }
        allowAudioTailMs = if (header.has("allowAudioTailMs")) {
            header.getDouble("allowAudioTailMs").also {
                require(it.isFinite() && it in 0.0..3_600_000.0) { "Invalid allowAudioTailMs $it" }
            }
        } else {
            null
        }
        allowAudioTailUs = allowAudioTailMs?.let { (it * 1_000.0).toLong() } ?: 0L
        val positions = header.getJSONArray("shadows")
        require(positions.length() <= 2)
        shadows = List(positions.length()) { rect(positions.getJSONArray(it)) }
        poses = input.floats(frameCount * POSE_SIZE)
        for (i in poses.indices step POSE_SIZE) require(poses[i] in 0.1f..16f)
        val hasSourceMapStream = version == 2 || (version == 3 && header.has("pieces"))
        if (hasSourceMapStream) {
            sourceDurationUs = header.getLong("sourceDurationUs")
            val piecesJson = header.getJSONArray("pieces")
            require(piecesJson.length() in 1..50_000)
            pieceStarts = IntArray(piecesJson.length()) { piecesJson.getInt(it) }
            val map = input.doubles(frameCount)
            SurfaceTranscoderPolicy.validateSourceMap(map, sourceDurationUs, pieceStarts, frameCount)
            sourceMap = map
        } else {
            sourceDurationUs = 0L
            pieceStarts = intArrayOf(0)
            sourceMap = null
        }
        val marks = header.getInt("circles")
        require(marks in 0..200000)
        circles = input.floats(marks * CIRCLE_SIZE)
        for (i in circles.indices step CIRCLE_SIZE) {
            require(circles[i + 3] >= 0f && circles[i + 4] >= 0f && circles[i + 6] in 0f..1f)
        }
        if (version == 3) {
            captionRects = rectList(header.optJSONArray("captionRects"))
            annotationRects = rectList(header.optJSONArray("annotationRects"))
            captionRects.forEach { SurfaceTranscoderPolicy.validateAtlasRect(it) }
            annotationRects.forEach { SurfaceTranscoderPolicy.validateAtlasRect(it) }
            captionRectCount = if (header.has("captionRectCount")) {
                header.getInt("captionRectCount").also {
                    require(it == captionRects.size) { "captionRectCount $it != ${captionRects.size} rects" }
                }
            } else {
                captionRects.size
            }
            annotationRectCount = if (header.has("annotationRectCount")) {
                header.getInt("annotationRectCount").also {
                    require(it == annotationRects.size) { "annotationRectCount $it != ${annotationRects.size} rects" }
                }
            } else {
                annotationRects.size
            }
            annotations = entryList(header.optJSONArray("annotations")) { entry ->
                require(entry.length() == 8) {
                    "annotation entry must have 8 fields [start,end,rectIndex,x,y,w,h,zIndex], has ${entry.length()}"
                }
                val start = entry.getInt(0)
                val end = entry.getInt(1)
                val rectIndex = entry.getInt(2)
                val layoutRect = FloatArray(4) { entry.getDouble(it + 3).toFloat() }
                val zIndex = entry.getInt(7)
                SurfaceTranscoderPolicy.validateAnnotationEntry(
                    start, end, rectIndex, layoutRect, frameCount, annotationRectCount,
                )
                AnnotationEntry(start, end, rectIndex, layoutRect, zIndex)
            }
            blurs = entryList(header.optJSONArray("blurs")) { entry ->
                require(entry.length() == 12) {
                    "blur entry must have 12 fields [start,end,x,y,w,h,strengthPx,r,g,b,a,zIndex], has ${entry.length()}"
                }
                val start = entry.getInt(0)
                val end = entry.getInt(1)
                val blurRect = FloatArray(4) { entry.getDouble(it + 2).toFloat() }
                val strengthPx = entry.getDouble(6).toFloat()
                val colorRgba = FloatArray(4) { entry.getDouble(it + 7).toFloat() }
                val zIndex = entry.getInt(11)
                SurfaceTranscoderPolicy.validateBlurEntry(
                    start, end, blurRect, strengthPx, colorRgba, frameCount, width, height,
                )
                BlurEntry(start, end, blurRect, strengthPx, colorRgba, zIndex)
            }
            webcam = if (header.has("webcam") && !header.isNull("webcam")) {
                val webcamJson = header.getJSONObject("webcam")
                val webcamRect = rect(webcamJson.getJSONArray("rect"))
                val webcamRadius = webcamJson.optDouble("radius", 0.0).toFloat()
                val webcamMirror = webcamJson.optBoolean("mirror", false)
                val rotationDeg = webcamJson.optInt("rotationDeg", 0)
                val cropRect = webcamJson.optJSONArray("cropRect")?.let { rect(it) }
                    ?: floatArrayOf(0f, 0f, 1f, 1f)
                val shadowAlpha = webcamJson.optDouble("shadowAlpha", 0.0).toFloat()
                val rimAlpha = webcamJson.optDouble("rimAlpha", 0.0).toFloat()
                val hasTimeStream = webcamJson.optBoolean("hasTimeStream", false)
                SurfaceTranscoderPolicy.validateWebcamHeader(
                    webcamRect, webcamRadius, rotationDeg, cropRect, shadowAlpha, rimAlpha, width, height,
                )
                WebcamHeader(
                    webcamRect, webcamRadius, webcamMirror, rotationDeg, cropRect,
                    shadowAlpha, rimAlpha, hasTimeStream,
                )
            } else {
                null
            }
            captionPoses = if (header.optBoolean("captionPoses", false)) {
                input.floats(frameCount * CAPTION_POSE_SIZE).also { stream ->
                    for (i in stream.indices step CAPTION_POSE_SIZE) {
                        SurfaceTranscoderPolicy.validateCaptionPose(
                            stream.copyOfRange(i, i + CAPTION_POSE_SIZE),
                        )
                    }
                }
            } else {
                FloatArray(0)
            }
            webcamPoses = if (header.optBoolean("webcamPoses", false)) {
                input.floats(frameCount * WEBCAM_POSE_SIZE).also { stream ->
                    for (i in stream.indices step WEBCAM_POSE_SIZE) {
                        SurfaceTranscoderPolicy.validateWebcamPose(
                            stream.copyOfRange(i, i + WEBCAM_POSE_SIZE),
                        )
                    }
                }
            } else {
                FloatArray(0)
            }
            // Binary slot directly after webcamPoses, present iff the header
            // opts in with hasTimeStream under a non-null webcam object.
            webcamTimesUs = if (webcam?.hasTimeStream == true) {
                input.doubles(frameCount).also { stream ->
                    SurfaceTranscoderPolicy.validateWebcamTimesUs(stream, frameCount)
                }
            } else {
                DoubleArray(0)
            }
        } else {
            captionRects = emptyList()
            annotationRects = emptyList()
            captionRectCount = 0
            annotationRectCount = 0
            annotations = emptyList()
            blurs = emptyList()
            webcam = null
            captionPoses = FloatArray(0)
            webcamPoses = FloatArray(0)
            webcamTimesUs = DoubleArray(0)
        }
        var nextPictureIndex = shadows.size + 1
        captionAtlasIndex = if (version == 3 && captionRectCount > 0) nextPictureIndex++ else -1
        annotationAtlasIndex = if (version == 3 && annotationRectCount > 0) nextPictureIndex++ else -1
        webcamMaskIndex = if (version == 3 && webcam != null) nextPictureIndex++ else -1
        val lengths = header.getJSONArray("lengths")
        require(lengths.length() == nextPictureIndex) {
            "lengths ${lengths.length()} != ${nextPictureIndex} picture slots"
        }
        pictures = List(lengths.length()) {
            val length = lengths.getInt(it)
            require(length in 1..20_000_000)
            ByteArray(length).also(input::readFully)
        }
        require(input.read() == -1)
    }

    fun sourceTimeUs(outputIndex: Int): Double =
        sourceMap?.get(outputIndex) ?: (outputIndex * 1_000_000.0 / fps)

    fun picture(index: Int): Bitmap {
        val position = shadows.getOrNull(index - 1)
        val (expectedWidth, expectedHeight) = if (position != null) {
            position[2].toInt() to position[3].toInt()
        } else {
            width to height
        }
        return decodePicture(index, expectedWidth, expectedHeight)
    }

    /** Caption atlas bitmap (<= 4096x4096 PNG), or null when the slot is absent. */
    fun captionAtlasPicture(): Bitmap? =
        if (captionAtlasIndex < 0) null else decodePicture(captionAtlasIndex, null, null)

    /** Annotation atlas bitmap (<= 4096x4096 PNG), or null when absent. */
    fun annotationAtlasPicture(): Bitmap? =
        if (annotationAtlasIndex < 0) null else decodePicture(annotationAtlasIndex, null, null)

    /** Webcam mask bitmap (<= 4096x4096 PNG), or null when absent. */
    fun webcamMaskPicture(): Bitmap? =
        if (webcamMaskIndex < 0) null else decodePicture(webcamMaskIndex, null, null)

    private fun decodePicture(index: Int, expectedWidth: Int?, expectedHeight: Int?): Bitmap {
        val bytes = pictures[index]
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outMimeType == "image/png")
        require(bounds.outWidth in 1..4096 && bounds.outHeight in 1..4096)
        if (expectedWidth != null) require(bounds.outWidth == expectedWidth)
        if (expectedHeight != null) require(bounds.outHeight == expectedHeight)
        return requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
    }

    companion object {
        const val POSE_SIZE = 9
        const val CIRCLE_SIZE = 7
        const val CAPTION_POSE_SIZE = 5
        const val WEBCAM_POSE_SIZE = 11
        private const val MAX_HEADER_BYTES = 256 * 1024

        private fun rect(values: JSONArray): FloatArray {
            val result = FloatArray(4) { values.getDouble(it).toFloat() }
            require(result.all { it.isFinite() } && result[2] > 0 && result[3] > 0)
            return result
        }

        private fun rectList(values: JSONArray?): List<FloatArray> {
            if (values == null) return emptyList()
            return List(values.length()) { rect(values.getJSONArray(it)) }
        }

        private fun <T> entryList(values: JSONArray?, parse: (JSONArray) -> T): List<T> {
            if (values == null) return emptyList()
            return List(values.length()) { parse(values.getJSONArray(it)) }
        }

        private fun DataInputStream.floats(count: Int): FloatArray {
            val bytes = ByteArray(count * 4)
            readFully(bytes)
            val values = FloatArray(count)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(values)
            require(values.all { it.isFinite() })
            return values
        }

        private fun DataInputStream.doubles(count: Int): DoubleArray {
            val bytes = ByteArray(count * 8)
            readFully(bytes)
            val values = DoubleArray(count)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asDoubleBuffer().get(values)
            require(values.all { it.isFinite() })
            return values
        }

        fun read(file: File): SurfacePlan = DataInputStream(file.inputStream().buffered()).use { input ->
            val length = Integer.reverseBytes(input.readInt())
            require(length in 1..MAX_HEADER_BYTES)
            val header = ByteArray(length).also(input::readFully)
            SurfacePlan(JSONObject(String(header, Charsets.UTF_8)), input)
        }
    }
}

/**
 * Visible over [startFrame, endFrame) at `annotationRects[rectIndex]`.
 * [layoutRect] is (x,y,w,h) in source pixels, top-left origin, pre-camera.
 * (Array field: equals/hashCode compare by reference; do not key maps by it.)
 */
internal data class AnnotationEntry(
    val startFrame: Int,
    val endFrame: Int,
    val rectIndex: Int,
    val layoutRect: FloatArray,
    val zIndex: Int,
)

/**
 * Blur over [startFrame, endFrame). [rect] is (x,y,w,h) in source pixels,
 * top-left origin, pre-camera, inside the source frame; [strengthPx] is the
 * Gaussian sigma in source pixels; [colorRgba] is a straight RGBA tint.
 * (Array fields: equals/hashCode compare by reference.)
 */
internal data class BlurEntry(
    val startFrame: Int,
    val endFrame: Int,
    val rect: FloatArray,
    val strengthPx: Float,
    val colorRgba: FloatArray,
    val zIndex: Int,
)

/**
 * Webcam bubble header:
 * - [rect]: static fallback rect (x,y,w,h) in output pixels, top-left origin.
 * - [radiusPx]: corner radius in output px.
 * - [mirror]: selfie mirror (flip displayed image horizontally).
 * - [rotationDeg]: clockwise degrees (0/90/180/270) to rotate the raw decoded
 *   buffer upright; the shader applies it (see SurfaceShaders).
 * - [cropRect]: normalized (x,y,w,h) crop in upright-display coordinates.
 * - [shadowAlpha]/[rimAlpha]: 0..1 halo-shadow / glass-rim strengths.
 * - [hasTimeStream]: a `webcamTimesUs` f64 stream follows `webcamPoses`.
 * (Array fields: equals/hashCode compare by reference.)
 */
internal data class WebcamHeader(
    val rect: FloatArray,
    val radiusPx: Float,
    val mirror: Boolean,
    val rotationDeg: Int,
    val cropRect: FloatArray,
    val shadowAlpha: Float,
    val rimAlpha: Float,
    val hasTimeStream: Boolean,
)
