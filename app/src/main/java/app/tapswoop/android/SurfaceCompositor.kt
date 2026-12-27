package app.tapswoop.android

import android.graphics.Bitmap
import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES30.*
import android.opengl.GLUtils
import android.view.Surface
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max

/**
 * The editor supplies the actual layout, shadow rasters, poses, blur samples
 * and echo geometry. Keep decoded video on the GPU all the way to the
 * encoder. Only moving frames with a shutter need an intermediate texture.
 *
 * v1/v2 fast path (no captions, annotations, blurs or webcam in the plan is
 * not required — the path is taken whenever no v3 overlay is *active* on a
 * frame): base scene to the encoder surface, shutter composite through the
 * layer texture, echo pulses, present. Untouched when v3 is absent.
 *
 * v3 overlays draw in the Pixi `modernFrameScene` order:
 * 1. backdrop + video (shutter blur if moving),
 * 2. camera-transformed annotations and blurs sorted by zIndex
 *    (annotations first on a tie, then plan order),
 * 3. echo tap pulses (camera-transformed),
 * 4. webcam overlay (screen-space, shutter-interpolated, mask/shadow/rim),
 * 5. captions (screen-space, topmost).
 *
 * When a blur is active on a frame the base scene is rendered into an
 * FBO ("current" = the blur ping-pong texture) instead of the default
 * framebuffer, annotations/blurs/echo/webcam/captions composite into it,
 * blurs ping-pong current <-> scratch (the shutter layer texture), and the
 * result is copied to the encoder surface before present. Without an active
 * blur every overlay draws directly to the default framebuffer over the
 * base scene. All overlay draws are premultiplied
 * (`GL_ONE, GL_ONE_MINUS_SRC_ALPHA`); atlas bitmaps decode premultiplied
 * and blur passes overwrite (blend off) with a shader-side rect discard.
 */
internal class SurfaceCompositor(
    encoderSurface: Surface,
    private val plan: SurfacePlan,
    enableWebcam: Boolean = false,
) : AutoCloseable {
    private val egl = ExportEgl(
        encoderSurface,
        plan.sourceWidth,
        plan.sourceHeight,
        enableWebcam = enableWebcam && plan.webcam != null,
    )
    val decoderSurface get() = egl.decoderSurface
    /** Webcam decoder surface, or null when the webcam slot is disabled. */
    val webcamSurface: Surface? get() = egl.webcamSurface
    fun latchFrame(cancelled: () -> Boolean = { false }) = egl.latchFrame(cancelled)
    fun latchWebcamFrame(cancelled: () -> Boolean = { false }) = egl.latchWebcamFrame(cancelled)
    fun signalCancel() = egl.signalCancel()

    /**
     * Overrides the webcam rotation the shader applies (the transcoder sets
     * this from `WebcamFrameSource.rotationDeg`, which resolves plan vs
     * container rotation). Null means "use the plan header value".
     */
    fun setWebcamRotationDeg(rotationDeg: Int) {
        require(rotationDeg in SurfaceTranscoderPolicy.WEBCAM_ROTATION_DEGREES) {
            "Invalid webcam rotation $rotationDeg"
        }
        webcamRotationOverride = rotationDeg
    }

    /** Advance the monotonic echo-mark cursor for parallel chunk workers. */
    fun seekToFrame(startFrame: Int) {
        val circles = plan.circles
        while (nextCircle < circles.size && circles[nextCircle].toInt() < startFrame) {
            nextCircle += SurfacePlan.CIRCLE_SIZE
        }
    }

    private val textures = IntArray(4)
    private val target = IntArray(1)
    private val screen: Program
    private val base: Program
    private val filtered: Program
    private val echo: Program
    private var nextCircle = 0

    // ---- v3 overlay state (all zero/null on the v1/v2 fast path) ----
    private var webcamRotationOverride: Int? = null
    private val atlasProg: Program?
    private val blurHProg: Program?
    private val blurVProg: Program?
    private val webcamProg: Program?
    private val sortedOverlays: List<SortedOverlay>
    private var captionAtlasTex = 0
    private var captionAtlasW = 1
    private var captionAtlasH = 1
    private var annotationAtlasTex = 0
    private var annotationAtlasW = 1
    private var annotationAtlasH = 1
    private var webcamMaskTex = 0
    private var blurTempTex = 0
    private var blurFbo = 0

    /** kind 0 = annotation, kind 1 = blur; [index] into the plan list. */
    private data class SortedOverlay(val zIndex: Int, val kind: Int, val index: Int)

    private data class UploadedTex(val id: Int, val width: Int, val height: Int)

    init {
        try {
            glViewport(0, 0, plan.width, plan.height)
            glGenTextures(textures.size, textures, 0)
            // Texture 0 in this array holds the wallpaper; 1 and 2 are
            // shadow layers. The final slot is the shutter layer, reused as
            // the blur scratch texture when blurs are active.
            for (i in textures.indices) {
                glActiveTexture(GL_TEXTURE1 + i)
                glBindTexture(GL_TEXTURE_2D, textures[i])
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
                if (i <= plan.shadows.size) {
                    val layer = plan.picture(i)
                    try {
                        GLUtils.texImage2D(GL_TEXTURE_2D, 0, layer, 0)
                    } finally {
                        layer.recycle()
                    }
                } else {
                    val width = if (i == 3) plan.width else 1
                    val height = if (i == 3) plan.height else 1
                    glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, width, height)
                }
            }
            glGenFramebuffers(1, target, 0)
            glBindFramebuffer(GL_FRAMEBUFFER, target[0])
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, textures[3], 0)
            check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE)
            glBindFramebuffer(GL_FRAMEBUFFER, 0)
            glActiveTexture(GL_TEXTURE0)
            glBindTexture(GL_TEXTURE_EXTERNAL_OES, egl.videoTexture)

            screen = Program(SurfaceShaders.VIDEO + "void main(){ color = sampleScreen(gl_FragCoord.xy); }")
            base = Program(SurfaceShaders.VIDEO + SurfaceShaders.BACKGROUND + """
                void main() {
                    vec2 p = vec2(gl_FragCoord.x, viewport.y - gl_FragCoord.y);
                    vec4 s = sampleScreen(p);
                    color = s + (1.0 - s.a) * backdrop(p);
                }
            """)
            filtered = Program(SurfaceShaders.HEADER + SurfaceShaders.BACKGROUND + SurfaceShaders.SHUTTER)
            echo = Program(SurfaceShaders.HEADER + SurfaceShaders.ECHO)
            for (shader in listOf(screen, base, filtered, echo)) {
                glUseProgram(shader.id)
                glUniform2f(shader["viewport"], plan.width.toFloat(), plan.height.toFloat())
                glUniform1i(shader["video"], 0)
                glUniform1i(shader["wallpaper"], 1)
                glUniform1i(shader["ambient"], 2)
                glUniform1i(shader["contact"], 3)
                glUniform1i(shader["layer"], 4)
                glUniform1i(shader["shadowCount"], plan.shadows.size)
                for ((index, shadow) in plan.shadows.withIndex()) {
                    glUniform4fv(shader["shade$index"], 1, shadow, 0)
                }
                glUniform4fv(shader["mask"], 1, plan.mask, 0)
                glUniform4fv(shader["bounds"], 1, plan.video, 0)
                glUniform1f(shader["radius"], plan.radius)
            }
            glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)

            sortedOverlays = buildList {
                plan.annotations.forEachIndexed { index, entry ->
                    add(SortedOverlay(entry.zIndex, 0, index))
                }
                plan.blurs.forEachIndexed { index, entry ->
                    add(SortedOverlay(entry.zIndex, 1, index))
                }
            }.sortedWith(compareBy({ it.zIndex }, { it.kind }, { it.index }))

            // Atlas/mask textures are allocated lazily, only for slots the
            // plan actually carries. Units: 5 caption atlas, 6 annotation
            // atlas, 7 webcam mask, 9 webcam OES (bound per draw).
            if (plan.captionRectCount > 0) {
                plan.captionAtlasPicture()?.let { bitmap ->
                    val uploaded = uploadBitmap(UNIT_CAPTION_ATLAS, bitmap)
                    captionAtlasTex = uploaded.id
                    captionAtlasW = uploaded.width
                    captionAtlasH = uploaded.height
                }
            }
            if (plan.annotationRectCount > 0) {
                plan.annotationAtlasPicture()?.let { bitmap ->
                    val uploaded = uploadBitmap(UNIT_ANNOTATION_ATLAS, bitmap)
                    annotationAtlasTex = uploaded.id
                    annotationAtlasW = uploaded.width
                    annotationAtlasH = uploaded.height
                }
            }
            if (plan.webcam != null) {
                plan.webcamMaskPicture()?.let { bitmap ->
                    webcamMaskTex = uploadBitmap(UNIT_WEBCAM_MASK, bitmap).id
                }
            }
            if (plan.blurs.isNotEmpty()) {
                val ids = IntArray(1)
                glGenTextures(1, ids, 0)
                check(ids[0] != 0) { "glGenTextures(blurTemp) failed" }
                blurTempTex = ids[0]
                glActiveTexture(GL_TEXTURE0 + UNIT_BLUR_TEMP)
                glBindTexture(GL_TEXTURE_2D, blurTempTex)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
                glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, plan.width, plan.height)
                val fbos = IntArray(1)
                glGenFramebuffers(1, fbos, 0)
                blurFbo = fbos[0]
                glBindFramebuffer(GL_FRAMEBUFFER, blurFbo)
                glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, blurTempTex, 0)
                check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE)
                glBindFramebuffer(GL_FRAMEBUFFER, 0)
            }

            val needsAtlas = plan.annotations.isNotEmpty() ||
                plan.blurs.isNotEmpty() || plan.captionRectCount > 0
            atlasProg = if (needsAtlas) {
                Program(SurfaceShaders.ATLAS_QUAD).also { program ->
                    glUseProgram(program.id)
                    glUniform2f(program["viewport"], plan.width.toFloat(), plan.height.toFloat())
                }
            } else {
                null
            }
            if (plan.blurs.isNotEmpty()) {
                blurHProg = Program(SurfaceShaders.BLUR_H).also { program ->
                    glUseProgram(program.id)
                    glUniform2f(program["viewport"], plan.width.toFloat(), plan.height.toFloat())
                    glUniform1i(program["uTex"], UNIT_LAYER)
                }
                blurVProg = Program(SurfaceShaders.BLUR_V).also { program ->
                    glUseProgram(program.id)
                    glUniform2f(program["viewport"], plan.width.toFloat(), plan.height.toFloat())
                    glUniform1i(program["uTex"], UNIT_LAYER)
                }
            } else {
                blurHProg = null
                blurVProg = null
            }
            webcamProg = if (egl.webcamSurface != null && plan.webcam != null) {
                Program(SurfaceShaders.WEBCAM_COMPOSITE).also { program ->
                    glUseProgram(program.id)
                    glUniform2f(program["viewport"], plan.width.toFloat(), plan.height.toFloat())
                    glUniform1i(program["uWebcam"], UNIT_WEBCAM_OES)
                    glUniform1i(program["uMask"], UNIT_WEBCAM_MASK)
                }
            } else {
                null
            }
            checkGl()
        } catch (error: Throwable) {
            egl.close()
            throw error
        }
    }

    fun draw(frameIndex: Int, ptsUs: Long) {
        val offset = frameIndex * SurfacePlan.POSE_SIZE
        currentPoseOffset = offset
        val poses = plan.poses
        val moving = poses[offset + 3] != 0f || poses[offset + 4] != 0f || poses[offset + 6] != 0f
        val scale = poses[offset]
        val camTx = poses[offset + 1]
        val camTy = poses[offset + 2]

        // An active blur needs the base scene in an FBO so it can read real
        // scene pixels; with none active, overlays composite directly onto
        // the default framebuffer over the base scene (the v1/v2 path).
        val blurActive = blurTempTex != 0 && plan.blurs.any { entry ->
            frameIndex >= entry.startFrame && frameIndex < entry.endFrame
        }
        var currentFbo = 0
        var currentTex = 0
        if (blurActive) {
            if (moving) {
                drawBaseScene(moving = true, fbo = target[0])
                drawShutterComposite(fbo = blurFbo)
            } else {
                drawBaseScene(moving = false, fbo = blurFbo)
            }
            currentFbo = blurFbo
            currentTex = blurTempTex
        } else {
            val shader = if (moving) screen else base
            if (moving) glBindFramebuffer(GL_FRAMEBUFFER, target[0])
            glUseProgram(shader.id)
            glUniform3fv(shader["camera"], 1, poses, offset)
            glUniformMatrix4fv(shader["st"], 1, false, egl.transform, 0)
            glDrawArrays(GL_TRIANGLES, 0, 3)
            if (moving) {
                drawShutterComposite(fbo = 0)
            }
        }

        if (sortedOverlays.isNotEmpty()) {
            drawSortedOverlays(frameIndex, scale, camTx, camTy, currentFbo, currentTex)
        }

        val circles = plan.circles
        if (nextCircle < circles.size && circles[nextCircle].toInt() == frameIndex) {
            glBindFramebuffer(GL_FRAMEBUFFER, currentFbo)
            glUseProgram(echo.id)
            glEnable(GL_BLEND)
            glEnable(GL_SCISSOR_TEST)
            while (nextCircle < circles.size && circles[nextCircle].toInt() == frameIndex) {
                val i = nextCircle
                val x = circles[i + 1] * scale + camTx
                val y = plan.height - (circles[i + 2] * scale + camTy)
                val r = circles[i + 3] * scale
                val stroke = circles[i + 4] * scale
                val pad = r + stroke * .5f + 2f
                val side = ceil(pad * 2).toInt()
                glScissor(floor(x - pad).toInt(), floor(y - pad).toInt(), side, side)
                glUniform4f(echo["circle"], x, y, r, stroke)
                val rgb = circles[i + 5].toInt()
                glUniform4f(echo["ink"], (rgb shr 16 and 255) / 255f, (rgb shr 8 and 255) / 255f,
                    (rgb and 255) / 255f, circles[i + 6])
                glDrawArrays(GL_TRIANGLES, 0, 3)
                nextCircle += SurfacePlan.CIRCLE_SIZE
            }
            glDisable(GL_SCISSOR_TEST)
            glDisable(GL_BLEND)
        }

        drawWebcam(frameIndex, currentFbo)
        drawCaption(frameIndex, currentFbo)

        if (blurActive) {
            copyToScreen(currentTex)
        }
        if (frameIndex == 0) checkGl()
        egl.present(ptsUs)
    }

    /** Renders `screen` (moving) or `base` (still) into [fbo]. */
    private fun drawBaseScene(moving: Boolean, fbo: Int) {
        val offset = currentPoseOffset
        val shader = if (moving) screen else base
        glBindFramebuffer(GL_FRAMEBUFFER, fbo)
        glUseProgram(shader.id)
        glUniform3fv(shader["camera"], 1, plan.poses, offset)
        glUniformMatrix4fv(shader["st"], 1, false, egl.transform, 0)
        glDrawArrays(GL_TRIANGLES, 0, 3)
    }

    /** Shutter-composites the layer texture (unit [UNIT_LAYER]) into [fbo]. */
    private fun drawShutterComposite(fbo: Int) {
        val offset = currentPoseOffset
        glBindFramebuffer(GL_FRAMEBUFFER, fbo)
        bind2D(UNIT_LAYER, textures[3])
        glUseProgram(filtered.id)
        glUniform3fv(filtered["camera"], 1, plan.poses, offset)
        glUniform3fv(filtered["move"], 1, plan.poses, offset + 3)
        glUniform3fv(filtered["zoom"], 1, plan.poses, offset + 6)
        glDrawArrays(GL_TRIANGLES, 0, 3)
    }

    // Set by draw() before any helper runs; helpers keep draw()'s signature.
    private var currentPoseOffset = 0

    private fun drawSortedOverlays(
        frameIndex: Int,
        scale: Float,
        camTx: Float,
        camTy: Float,
        currentFbo: Int,
        currentTex: Int,
    ) {
        for (overlay in sortedOverlays) {
            if (overlay.kind == 0) {
                val entry = plan.annotations[overlay.index]
                if (frameIndex < entry.startFrame || frameIndex >= entry.endFrame) continue
                val srcRect = plan.annotationRects.getOrNull(entry.rectIndex) ?: continue
                drawAtlasQuad(
                    fbo = currentFbo,
                    tex = annotationAtlasTex,
                    unit = UNIT_ANNOTATION_ATLAS,
                    atlasW = annotationAtlasW,
                    atlasH = annotationAtlasH,
                    dstX = entry.layoutRect[0] * scale + camTx,
                    dstY = entry.layoutRect[1] * scale + camTy,
                    dstW = entry.layoutRect[2] * scale,
                    dstH = entry.layoutRect[3] * scale,
                    srcRect = srcRect,
                    alpha = 1f,
                )
            } else {
                val entry = plan.blurs[overlay.index]
                if (frameIndex < entry.startFrame || frameIndex >= entry.endFrame) continue
                drawBlur(
                    entry = entry,
                    scale = scale,
                    dstX = entry.rect[0] * scale + camTx,
                    dstY = entry.rect[1] * scale + camTy,
                    dstW = entry.rect[2] * scale,
                    dstH = entry.rect[3] * scale,
                    currentFbo = currentFbo,
                    currentTex = currentTex,
                )
            }
        }
    }

    private fun drawBlur(
        entry: BlurEntry,
        scale: Float,
        dstX: Float,
        dstY: Float,
        dstW: Float,
        dstH: Float,
        currentFbo: Int,
        currentTex: Int,
    ) {
        val progH = blurHProg ?: return
        val progV = blurVProg ?: return
        // Blurs only run in the ping-pong path (currentFbo is the blur FBO);
        // the scratch partner is the shutter layer FBO/texture.
        if (currentFbo == 0 || currentFbo != blurFbo || currentTex == 0) return
        if (dstW <= 0f || dstH <= 0f) return
        val sigmaOut = entry.strengthPx * scale
        if (sigmaOut <= 0.001f && entry.colorRgba[3] <= 0f) return
        val stride = maxOf(1f, 3f * sigmaOut / BLUR_TAPS_PER_SIDE)
        val grow = ceil(3f * sigmaOut)
        val expX = maxOf(0f, dstX - grow)
        val expY = maxOf(0f, dstY - grow)
        val expW = minOf(plan.width.toFloat(), dstX + dstW + grow) - expX
        val expH = minOf(plan.height.toFloat(), dstY + dstH + grow) - expY
        if (expW <= 0f || expH <= 0f) return

        glDisable(GL_BLEND)
        glDisable(GL_SCISSOR_TEST)
        // Horizontal: current -> scratch, over the kernel-expanded rect so
        // the vertical pass finds valid neighbours at the true rect's edges.
        glBindFramebuffer(GL_FRAMEBUFFER, target[0])
        bind2D(UNIT_LAYER, currentTex)
        glUseProgram(progH.id)
        glUniform4f(progH["uDstRect"], expX, expY, expW, expH)
        glUniform1f(progH["uSigmaPx"], sigmaOut)
        glUniform1f(progH["uStridePx"], stride)
        glUniform4f(progH["uColorTint"], 0f, 0f, 0f, 0f)
        glDrawArrays(GL_TRIANGLES, 0, 3)
        // Vertical: scratch -> current, over the true rect, applying tint.
        glBindFramebuffer(GL_FRAMEBUFFER, currentFbo)
        bind2D(UNIT_LAYER, textures[3])
        glUseProgram(progV.id)
        glUniform4f(progV["uDstRect"], dstX, dstY, dstW, dstH)
        glUniform1f(progV["uSigmaPx"], sigmaOut)
        glUniform1f(progV["uStridePx"], stride)
        glUniform4f(
            progV["uColorTint"],
            entry.colorRgba[0], entry.colorRgba[1], entry.colorRgba[2], entry.colorRgba[3],
        )
        glDrawArrays(GL_TRIANGLES, 0, 3)
        glBindFramebuffer(GL_FRAMEBUFFER, currentFbo)
    }

    private fun drawWebcam(frameIndex: Int, destFbo: Int) {
        val header = plan.webcam ?: return
        val program = webcamProg ?: return
        val camTexture = egl.webcamTexture
        if (camTexture == 0) return
        glBindFramebuffer(GL_FRAMEBUFFER, destFbo)

        var currX: Float
        var currY: Float
        var currW: Float
        var currH: Float
        var currRadius: Float
        var prevX: Float
        var prevY: Float
        var prevW: Float
        var prevH: Float
        var prevRadius: Float
        if (plan.hasWebcamPoses) {
            val o = frameIndex * SurfacePlan.WEBCAM_POSE_SIZE
            val poses = plan.webcamPoses
            if (poses[o + 5] <= 0f) return
            currX = poses[o]
            currY = poses[o + 1]
            currW = poses[o + 2]
            currH = poses[o + 3]
            currRadius = poses[o + 4]
            prevX = poses[o + 6]
            prevY = poses[o + 7]
            prevW = poses[o + 8]
            prevH = poses[o + 9]
            prevRadius = poses[o + 10]
        } else {
            currX = header.rect[0]
            currY = header.rect[1]
            currW = header.rect[2]
            currH = header.rect[3]
            currRadius = header.radiusPx
            prevX = currX
            prevY = currY
            prevW = currW
            prevH = currH
            prevRadius = currRadius
        }
        if (currW <= 0f || currH <= 0f || prevW <= 0f || prevH <= 0f) return

        // The quad covers the union of both shutter rects plus the mask
        // gutter (50% of size per axis, mirroring the mask UV domain).
        val padX = 0.5f * max(currW, prevW)
        val padY = 0.5f * max(currH, prevH)
        val quadX = minOf(currX, prevX) - padX
        val quadY = minOf(currY, prevY) - padY
        val quadW = maxOf(currX + currW, prevX + prevW) + padX - quadX
        val quadH = maxOf(currY + currH, prevY + prevH) + padY - quadY
        if (!clipScissor(quadX, quadY, quadW, quadH)) return

        glEnable(GL_BLEND)
        glActiveTexture(GL_TEXTURE0 + UNIT_WEBCAM_OES)
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, camTexture)
        if (webcamMaskTex != 0) bind2D(UNIT_WEBCAM_MASK, webcamMaskTex)
        glUseProgram(program.id)
        glUniform4f(program["uCamRect"], currX, currY, currW, currH)
        glUniform4f(program["uPrevRect"], prevX, prevY, prevW, prevH)
        glUniform1f(program["uRadius"], currRadius)
        glUniform1f(program["uPrevRadius"], prevRadius)
        glUniform4fv(program["uCrop"], 1, header.cropRect, 0)
        glUniform1i(program["uMirror"], if (header.mirror) 1 else 0)
        glUniform1i(program["uRotationDeg"], webcamRotationOverride ?: header.rotationDeg)
        glUniformMatrix4fv(
            program["uWebcamTransform"], 1, false,
            checkNotNull(egl.webcamTransform) { "Webcam transform unavailable" }, 0,
        )
        // Without a mask picture the analytic shape still works, but the
        // mask-driven shadow/rim have no data: force them off.
        glUniform1f(program["uShadowAlpha"], if (webcamMaskTex != 0) header.shadowAlpha else 0f)
        glUniform1f(program["uRimAlpha"], if (webcamMaskTex != 0) header.rimAlpha else 0f)
        glUniform1i(program["uUseMask"], if (webcamMaskTex != 0) 1 else 0)
        val moved = abs(currX - prevX) > 0.5f || abs(currY - prevY) > 0.5f ||
            abs(currW - prevW) > 0.5f || abs(currH - prevH) > 0.5f ||
            abs(currRadius - prevRadius) > 0.5f
        glUniform1i(program["uShutterSteps"], if (moved) WEBCAM_SHUTTER_STEPS else 1)
        glDrawArrays(GL_TRIANGLES, 0, 3)
        glDisable(GL_SCISSOR_TEST)
        glDisable(GL_BLEND)
    }

    private fun drawCaption(frameIndex: Int, destFbo: Int) {
        if (!plan.hasCaptionPoses || captionAtlasTex == 0) return
        val o = frameIndex * SurfacePlan.CAPTION_POSE_SIZE
        val poses = plan.captionPoses
        val rectIndex = poses[o].toInt()
        val srcRect = plan.captionRects.getOrNull(rectIndex) ?: return
        val scale = poses[o + 3]
        if (scale <= 0f) return
        val dstW = srcRect[2] * scale
        val dstH = srcRect[3] * scale
        drawAtlasQuad(
            fbo = destFbo,
            tex = captionAtlasTex,
            unit = UNIT_CAPTION_ATLAS,
            atlasW = captionAtlasW,
            atlasH = captionAtlasH,
            dstX = poses[o + 1] - dstW * 0.5f,
            dstY = poses[o + 2] - dstH * 0.5f,
            dstW = dstW,
            dstH = dstH,
            srcRect = srcRect,
            alpha = poses[o + 4].coerceIn(0f, 1f),
        )
    }

    /**
     * Draws one atlas sub-rect into [fbo] at the top-left-origin dst rect,
     * premultiplied over. Scissored to the clipped dst rect; a fully
     * off-screen rect is skipped.
     */
    private fun drawAtlasQuad(
        fbo: Int,
        tex: Int,
        unit: Int,
        atlasW: Int,
        atlasH: Int,
        dstX: Float,
        dstY: Float,
        dstW: Float,
        dstH: Float,
        srcRect: FloatArray,
        alpha: Float,
    ) {
        val program = atlasProg ?: return
        if (tex == 0 || dstW <= 0f || dstH <= 0f) return
        glBindFramebuffer(GL_FRAMEBUFFER, fbo)
        if (!clipScissor(dstX, dstY, dstW, dstH)) return
        glEnable(GL_BLEND)
        bind2D(unit, tex)
        glUseProgram(program.id)
        glUniform1i(program["uAtlas"], unit)
        glUniform4f(program["uDstRect"], dstX, dstY, dstW, dstH)
        glUniform4f(
            program["uUvRect"],
            srcRect[0] / atlasW,
            srcRect[1] / atlasH,
            (srcRect[0] + srcRect[2]) / atlasW,
            (srcRect[1] + srcRect[3]) / atlasH,
        )
        glUniform1f(program["uAlpha"], alpha.coerceIn(0f, 1f))
        glUniform1f(program["uFlipY"], 0f)
        glDrawArrays(GL_TRIANGLES, 0, 3)
        glDisable(GL_SCISSOR_TEST)
        glDisable(GL_BLEND)
    }

    /** Fullscreen overwrite copy of the ping-pong texture to the screen. */
    private fun copyToScreen(tex: Int) {
        val program = atlasProg ?: return
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glDisable(GL_BLEND)
        glDisable(GL_SCISSOR_TEST)
        bind2D(UNIT_CAPTION_ATLAS, tex)
        glUseProgram(program.id)
        glUniform1i(program["uAtlas"], UNIT_CAPTION_ATLAS)
        glUniform4f(program["uDstRect"], 0f, 0f, plan.width.toFloat(), plan.height.toFloat())
        glUniform4f(program["uUvRect"], 0f, 0f, 1f, 1f)
        glUniform1f(program["uAlpha"], 1f)
        glUniform1f(program["uFlipY"], 1f)
        glDrawArrays(GL_TRIANGLES, 0, 3)
    }

    /**
     * Enables the scissor test clipped to the top-left-origin rect
     * (converted to GL bottom-left origin: `y = height - top - h`).
     * Returns false, with the scissor test left disabled, when the clipped
     * rect is empty.
     */
    private fun clipScissor(x: Float, y: Float, w: Float, h: Float): Boolean {
        val left = floor(x).toInt().coerceIn(0, plan.width)
        val top = floor(y).toInt().coerceIn(0, plan.height)
        val right = ceil(x + w).toInt().coerceIn(0, plan.width)
        val bottom = ceil(y + h).toInt().coerceIn(0, plan.height)
        if (right <= left || bottom <= top) return false
        glEnable(GL_SCISSOR_TEST)
        glScissor(left, plan.height - bottom, right - left, bottom - top)
        return true
    }

    private fun bind2D(unit: Int, tex: Int) {
        glActiveTexture(GL_TEXTURE0 + unit)
        glBindTexture(GL_TEXTURE_2D, tex)
    }

    private fun uploadBitmap(unit: Int, bitmap: Bitmap): UploadedTex {
        val width = bitmap.width
        val height = bitmap.height
        val ids = IntArray(1)
        glGenTextures(1, ids, 0)
        check(ids[0] != 0) { "glGenTextures(atlas) failed" }
        glActiveTexture(GL_TEXTURE0 + unit)
        glBindTexture(GL_TEXTURE_2D, ids[0])
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        try {
            // BitmapFactory bitmaps are premultiplied, matching the
            // GL_ONE / GL_ONE_MINUS_SRC_ALPHA overlay blend below.
            GLUtils.texImage2D(GL_TEXTURE_2D, 0, bitmap, 0)
        } finally {
            bitmap.recycle()
        }
        return UploadedTex(ids[0], width, height)
    }

    // This EGL context is private. Destroying it releases programs, textures and FBOs.
    override fun close() = egl.close()

    private class Program(fragment: String) {
        val id = glCreateProgram()
        private val locations = mutableMapOf<String, Int>()
        operator fun get(name: String) = locations.getOrPut(name) { glGetUniformLocation(id, name) }

        init {
            for ((type, source) in listOf(GL_VERTEX_SHADER to SurfaceShaders.VERTEX, GL_FRAGMENT_SHADER to fragment)) {
                val shader = glCreateShader(type)
                glShaderSource(shader, source)
                glCompileShader(shader)
                val ok = IntArray(1)
                glGetShaderiv(shader, GL_COMPILE_STATUS, ok, 0)
                check(ok[0] != 0) { glGetShaderInfoLog(shader) }
                glAttachShader(id, shader)
                glDeleteShader(shader)
            }
            glLinkProgram(id)
            val ok = IntArray(1)
            glGetProgramiv(id, GL_LINK_STATUS, ok, 0)
            check(ok[0] != 0) { glGetProgramInfoLog(id) }
        }
    }

    companion object {
        private const val UNIT_LAYER = 4
        private const val UNIT_CAPTION_ATLAS = 5
        private const val UNIT_ANNOTATION_ATLAS = 6
        private const val UNIT_WEBCAM_MASK = 7
        private const val UNIT_BLUR_TEMP = 8
        private const val UNIT_WEBCAM_OES = 9
        private const val BLUR_TAPS_PER_SIDE = 12f
        private const val WEBCAM_SHUTTER_STEPS = 8

        private fun checkGl() {
            val error = glGetError()
            check(error == GL_NO_ERROR) { "Export GL error $error" }
        }
    }
}
