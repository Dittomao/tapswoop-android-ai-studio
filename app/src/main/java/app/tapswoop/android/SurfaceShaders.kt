package app.tapswoop.android

/**
 * GLSL ES 3.00 shader sources for [SurfaceCompositor], kept out of the
 * compositor so the v3 overlay programs can be reviewed (and targeted by
 * Wave B2) as data. All programs use the fullscreen-triangle vertex shader
 * ([VERTEX]) and read the fragment position from `gl_FragCoord`.
 *
 * Coordinate conventions shared by every shader below:
 * - "Top-left pixels": viewport-sized coordinates with origin at the
 *   top-left, y down — the TS/Pixi plan space. Converted from
 *   `gl_FragCoord` (bottom-left origin) as
 *   `vec2(gl_FragCoord.x, viewport.y - gl_FragCoord.y)`.
 * - FBO textures sampled with top-down UVs (`p / viewport`): a fullscreen
 *   render into an FBO stores the image top row at high t, and sampling at
 *   `v = topDownY / height` reads the same visual row back. The existing
 *   shutter pass relies on exactly this and is SSIM-verified.
 * - Canvas PNG atlases uploaded with `GLUtils.texImage2D` keep bitmap row 0
 *   (the image top) at t = 0, so PNG top-down UVs sample directly.
 * - All overlay output is premultiplied alpha, composited with
 *   `glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)`. `BitmapFactory` decodes
 *   ARGB_8888 premultiplied by default, so atlas texels are already in the
 *   shader's expected form; scaling rgba by one alpha keeps them so.
 */
internal object SurfaceShaders {

    const val VERTEX = """#version 300 es
        void main() {
            vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
            gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
        }
    """

    const val HEADER = """#version 300 es
        #extension GL_OES_EGL_image_external_essl3 : require
        precision highp float;
        uniform vec2 viewport;
        uniform vec3 camera;
        out vec4 color;
        vec2 localPoint(vec2 p) { return (p-camera.yz)/camera.x; }
    """

    const val VIDEO = HEADER + """
        uniform highp samplerExternalOES video;
        uniform mat4 st;
        uniform vec4 bounds, mask;
        uniform float radius;
        vec4 sampleScreen(vec2 p) {
            vec2 q = localPoint(p);
            vec2 uv = (q-bounds.xy)/bounds.zw;
            vec2 tc = (st * vec4(uv.x,1.0-uv.y,0,1)).xy;
            vec2 d = abs(q - mask.xy - mask.zw*0.5) - mask.zw*0.5;
            // Fourth-power superellipse, like getSquirclePathPoints.
            vec2 corner = max(d+radius, vec2(0));
            vec2 squared = corner*corner;
            float distanceToEdge = sqrt(sqrt(dot(squared,squared))) - radius;
            float coverage = clamp(0.5-distanceToEdge*camera.x,0.0,1.0);
            if (min(corner.x,corner.y) == 0.0)
                coverage = clamp(0.5-max(d.x,d.y)*camera.x,0.0,1.0);
            return vec4(texture(video,tc).rgb,1.0)*coverage;
        }
    """

    const val BACKGROUND = """
        uniform sampler2D wallpaper, ambient, contact;
        uniform vec4 shade0, shade1;
        uniform int shadowCount;
        vec4 backdrop(vec2 p) {
            vec3 rgb = texture(wallpaper,p/viewport).rgb;
            vec2 q = localPoint(p);
            if (shadowCount >= 1) rgb *= 1.0-texture(ambient,(q-shade0.xy)/shade0.zw).a;
            if (shadowCount >= 2) rgb *= 1.0-texture(contact,(q-shade1.xy)/shade1.zw).a;
            return vec4(rgb,1);
        }
    """

    // 13-tap shutter matching TapSwoop's Pixi configuration, not Pixi's
    // defaults: ZoomBlurFilter({maxKernelSize: 13}) and MotionBlurFilter
    // with DIRECTIONAL_BLUR_KERNEL_SIZE = 13, both with innerRadius = 0
    // and radius = -1. radius = -1 disables Pixi's falloff branch, so the
    // zoom taps below uniformly cover [0, 1) with no center-weighted
    // falloff; verified 0.991 SSIM vs WebCodecs. CameraStepAnalysis
    // selects exactly one, and the touch overlay is always drawn after it.
    const val SHUTTER = """
        uniform sampler2D layer;
        uniform vec3 move, zoom;
        void main() {
            vec2 p = vec2(gl_FragCoord.x,viewport.y-gl_FragCoord.y);
            vec2 uv = p/viewport;
            vec4 s = vec4(0);
            if (zoom.x != 0.0) {
                vec2 dir = (zoom.yz/viewport-uv)*zoom.x;
                float jitter = fract(sin(mod(dot(uv,vec2(12.9898,78.233)),3.14159))*43758.5453);
                float sum = 0.0;
                for (int j=0;j<13;j++) {
                    float t = (float(j)+jitter)/13.0;
                    float weight = t*(1.0-t);
                    s += weight*texture(layer,uv+dir*t);
                    sum += weight;
                }
                s /= sum;
            } else {
                vec2 v = move.xy/viewport;
                float bias = -0.5-move.z/length(move.xy);
                s = texture(layer,uv);
                for (int j=0;j<12;j++)
                    s += texture(layer,uv+v*(float(j)/12.0+bias));
                s /= 13.0;
            }
            color = s + (1.0-s.a)*backdrop(p);
        }
    """

    const val ECHO = """
        uniform vec4 circle, ink;
        void main() {
            float edge = length(gl_FragCoord.xy-circle.xy)-circle.z;
            if (circle.w>0.0) edge = abs(edge)-circle.w*0.5;
            float a = ink.a*clamp(0.5-edge,0.0,1.0);
            color = vec4(ink.rgb*a,a);
        }
    """

    /**
     * premultiplied-alpha textured quad. Uniforms:
     * - `uDstRect` (x,y,w,h): destination rect in top-left-origin output
     *   pixels. The caller camera-transforms annotations and passes
     *   screen-space rects for captions; fragments outside are discarded.
     * - `uUvRect` (u0,v0,u1,v1): atlas sub-rect in normalized texture UVs,
     *   v0 at the image top (canvas/PNG top-down, see the object doc).
     * - `uAtlas`: the atlas texture (caption or annotation atlas; also used
     *   as the fullscreen copy source with a full-frame dst/uv rect).
     * - `uAlpha`: scalar multiplier applied to premultiplied rgba.
     * - `uFlipY`: local.y is mirrored inside the rect when > 0.5. Pass 0 for
     *   every PNG atlas in this pipeline (GLUtils keeps PNG top at t = 0);
     *   1 exists for bottom-up sources only.
     */
    const val ATLAS_QUAD = """#version 300 es
        precision highp float;
        uniform vec2 viewport;
        uniform sampler2D uAtlas;
        uniform vec4 uDstRect;
        uniform vec4 uUvRect;
        uniform float uAlpha;
        uniform float uFlipY;
        out vec4 color;
        void main() {
            vec2 p = vec2(gl_FragCoord.x, viewport.y - gl_FragCoord.y);
            vec2 local = (p - uDstRect.xy) / uDstRect.zw;
            if (local.x < 0.0 || local.x > 1.0 || local.y < 0.0 || local.y > 1.0) discard;
            float ly = uFlipY > 0.5 ? 1.0 - local.y : local.y;
            vec2 uv = vec2(mix(uUvRect.x, uUvRect.z, local.x),
                           mix(uUvRect.y, uUvRect.w, ly));
            vec4 tex = texture(uAtlas, uv);
            color = vec4(tex.rgb * uAlpha, tex.a * uAlpha);
        }
    """

    /**
     * Separable Gaussian blur, horizontal then vertical ([BLUR_H] into the
     * scratch FBO, [BLUR_V] back). Uniforms:
     * - `uTex`: source scene texture (premultiplied), sampled top-down.
     * - `uDstRect` (x,y,w,h): top-left-origin output rect this pass writes;
     *   fragments outside are discarded, leaving the destination unchanged
     *   (passes run with blending off). The horizontal pass must use a rect
     *   expanded by the kernel radius so the vertical pass has valid
     *   neighbours at the true rect's edges; the vertical pass uses the
     *   true transformed rect.
     * - `uSigmaPx`: Gaussian sigma in output pixels.
     * - `uStridePx`: sampling stride in output pixels. The kernel is 25
     *   taps (±12) at this stride with normalized weights
     *   `exp(-off^2 / 2σ²)`; the caller picks stride = max(1, 3σ/12) so
     *   large sigmas stay at 25 taps (bounded cost) and the taps span ±3σ.
     * - `uColorTint` (r,g,b,a): straight (non-premultiplied) tint composited
     *   source-over the blurred premultiplied result. Pass a = 0 on the
     *   horizontal pass; pass the plan tint on the vertical pass.
     * Edge texels clamp to the edge (all scene textures use CLAMP_TO_EDGE).
     */
    val BLUR_H: String = blurShader("vec2(1.0, 0.0)")
    val BLUR_V: String = blurShader("vec2(0.0, 1.0)")

    private fun blurShader(direction: String): String = """#version 300 es
        precision highp float;
        uniform vec2 viewport;
        uniform sampler2D uTex;
        uniform vec4 uDstRect;
        uniform float uSigmaPx;
        uniform float uStridePx;
        uniform vec4 uColorTint;
        out vec4 color;
        void main() {
            vec2 p = vec2(gl_FragCoord.x, viewport.y - gl_FragCoord.y);
            vec2 local = (p - uDstRect.xy) / uDstRect.zw;
            if (local.x < 0.0 || local.x > 1.0 || local.y < 0.0 || local.y > 1.0) discard;
            vec2 uv = p / viewport;
            vec2 dir = $direction / viewport;
            float sigma = max(uSigmaPx, 0.001);
            float stride = max(uStridePx, 0.001);
            vec3 rgb = vec3(0.0);
            float alpha = 0.0;
            float sum = 0.0;
            for (int i = -12; i <= 12; i++) {
                float off = float(i) * stride;
                float w = exp(-(off * off) / (2.0 * sigma * sigma));
                vec4 s = texture(uTex, uv + dir * off);
                rgb += s.rgb * w;
                alpha += s.a * w;
                sum += w;
            }
            vec4 blurred = vec4(rgb / sum, alpha / sum);
            float ta = clamp(uColorTint.a, 0.0, 1.0);
            color = vec4(uColorTint.rgb * ta + blurred.rgb * (1.0 - ta),
                         ta + blurred.a * (1.0 - ta));
        }
    """

    /**
     * Webcam bubble composite, drawn screen-space above annotations and
     * below captions (the Pixi `modernFrameScene` overlay order). Uniforms:
     * - `uCamRect`/`uPrevRect` (x,y,w,h): current and previous bubble rects
     *   in top-left-origin output pixels; `uRadius`/`uPrevRadius`: their
     *   corner radii in px. 8 shutter samples interpolate prev -> curr at
     *   midpoints `(i + 0.5) / 8` when the rect/radius moved by > 0.5 px
     *   (caller decides; `uShutterSteps` is 8 or 1); the 8 premultiplied
     *   samples are averaged.
     * - `uWebcam` (samplerExternalOES): the webcam decoder texture on its
     *   own texture unit; `uWebcamTransform`: its SurfaceTexture matrix
     *   from `ExportEgl.latchWebcamFrame`.
     * - `uCrop` (x,y,w,h): normalized crop in upright-display coordinates.
     * - `uMirror` (int 0/1): selfie flip of the displayed (bubble-local) x.
     * - `uRotationDeg` (int 0/90/180/270): clockwise rotation applied to
     *   the raw buffer to upright it. Sampling inverts it in normalized
     *   top-left space (0: (u,v); 90 CW: (v, 1-u); 180: (1-u, 1-v);
     *   270 CW: (1-v, u)), then flips y and multiplies by
     *   `uWebcamTransform` — the main video pass's convention.
     *   Rotation authority: `WebcamFrameSource` removes KEY_ROTATION from
     *   the decoder format so the container rotation is not also baked into
     *   the buffer/SurfaceTexture transform; this uniform (plan
     *   `rotationDeg`, or the container value when the plan carries 0 —
     *   resolved by the transcoder) is the single rotation source. The
     *   SurfaceTexture transform itself carries no mirror either; the flip
     *   above is authoritative. If a device check ever shows a transform
     *   that already rotates, compensate by emitting rotationDeg 0 from B2.
     * - `uMask`: unit mask texture (contract in the next paragraph).
     * - `uUseMask` (int 0/1): 0 when no mask picture was uploaded; the
     *   analytic SDF coverage then stands alone.
     * - `uShadowAlpha`/`uRimAlpha`: 0..1 effect strengths from the plan
     *   header (forced to 0 by the caller when no mask picture exists).
     *
     * Mask contract for Wave B2 to rasterize (the `webcamMask` PNG):
     * - Opaque RGBA PNG (alpha 255 everywhere). Android `BitmapFactory`
     *   premultiplies, which would destroy RGB in transparent texels, so
     *   all information lives in RGB and the shader never reads mask alpha.
     * - The canvas covers bubble-local coordinates [-0.5, 1.5] on both axes
     *   (50% gutter per axis around the rect, each axis stretched
     *   independently): local (0,0) is the rect's top-left, (1,1) its
     *   bottom-right; mask UV = (local + 0.5) / 2. Rasterize at the header
     *   rect size plus a 50%-of-size gutter on every side (e.g. a 320x240
     *   header rect ships a 640x480 mask). CLAMP_TO_EDGE sampling means
     *   gutter-edge texels must be 0 in every channel.
     * - R: AA shape coverage of the rounded rect (header radius).
     * - G: halo-shadow falloff — 1 on the rect edge, decaying to 0 at the
     *   gutter edge with outside distance (inside the rect, 1).
     * - B: glass rim highlight — a band just inside the edge (peak ~2 px
     *   inside at header scale), 0 away from the edge and in the gutter.
     *
     * Shape coverage is `min(analytic rounded-rect SDF coverage from the
     * interpolated rect/radius, mask R)`: the analytic term is exact for
     * per-pose radii and the mask R (stretched with the rect) keeps the AA
     * edge aligned; with a white 1x1 fallback mask R = 1 and the analytic
     * term wins unchanged. Shadow is a black premultiplied layer under the
     * bubble (gated to outside the analytic edge), rim is white
     * premultiplied over it. Samples outside the mask domain contribute 0
     * because the caller expands the draw quad by the same 50% gutter and
     * the gutter-edge texels are 0.
     */
    const val WEBCAM_COMPOSITE = """#version 300 es
        #extension GL_OES_EGL_image_external_essl3 : require
        precision highp float;
        uniform vec2 viewport;
        uniform highp samplerExternalOES uWebcam;
        uniform mat4 uWebcamTransform;
        uniform sampler2D uMask;
        uniform vec4 uCamRect;
        uniform vec4 uPrevRect;
        uniform float uRadius;
        uniform float uPrevRadius;
        uniform vec4 uCrop;
        uniform int uMirror;
        uniform int uRotationDeg;
        uniform float uShadowAlpha;
        uniform float uRimAlpha;
        uniform int uUseMask;
        uniform int uShutterSteps;
        out vec4 color;

        float roundedRectSdf(vec2 pPx, vec2 size, float radius) {
            vec2 q = abs(pPx - size * 0.5) - (size * 0.5 - radius);
            return length(max(q, vec2(0.0))) + min(max(q.x, q.y), 0.0) - radius;
        }

        vec4 sampleBubble(vec2 fragTopLeft, vec4 rect, float radius) {
            vec2 local = (fragTopLeft - rect.xy) / rect.zw;
            vec2 maskUv = (local + 0.5) * 0.5;
            vec4 mask = texture(uMask, maskUv);

            float sd = roundedRectSdf(fragTopLeft - rect.xy, rect.zw, radius);
            float analyticCov = clamp(0.5 - sd, 0.0, 1.0);
            float shapeCov = uUseMask > 0 ? min(analyticCov, mask.r) : analyticCov;
            if (shapeCov <= 0.0 && sd > 0.0 && mask.g <= 0.0) return vec4(0.0);

            vec2 uv = clamp(local, vec2(0.0), vec2(1.0));
            if (uMirror > 0) uv.x = 1.0 - uv.x;
            vec2 p = uCrop.xy + uv * uCrop.zw;
            vec2 rp = p;
            if (uRotationDeg == 90) rp = vec2(p.y, 1.0 - p.x);
            else if (uRotationDeg == 180) rp = vec2(1.0 - p.x, 1.0 - p.y);
            else if (uRotationDeg == 270) rp = vec2(1.0 - p.y, p.x);
            vec2 tc = (uWebcamTransform * vec4(rp.x, 1.0 - rp.y, 0.0, 1.0)).xy;
            vec4 cam = texture(uWebcam, tc);

            float outside = clamp(sd + 0.5, 0.0, 1.0);
            float shadowA = uShadowAlpha * mask.g * outside;
            vec4 shadowC = vec4(0.0, 0.0, 0.0, shadowA);
            vec4 bubbleC = vec4(cam.rgb * shapeCov, shapeCov);
            float rimA = uRimAlpha * mask.b * shapeCov;
            vec4 rimC = vec4(vec3(1.0) * rimA, rimA);

            vec4 res = bubbleC + (1.0 - bubbleC.a) * shadowC;
            res = rimC + (1.0 - rimC.a) * res;
            return res;
        }

        void main() {
            vec2 p = vec2(gl_FragCoord.x, viewport.y - gl_FragCoord.y);
            vec4 acc = vec4(0.0);
            int steps = clamp(uShutterSteps, 1, 8);
            for (int i = 0; i < 8; i++) {
                if (i >= steps) break;
                float t = steps > 1 ? (float(i) + 0.5) / float(steps) : 0.0;
                vec4 rect = mix(uPrevRect, uCamRect, t);
                float radius = mix(uPrevRadius, uRadius, t);
                acc += sampleBubble(p, rect, radius);
            }
            color = acc / float(steps);
        }
    """
}
