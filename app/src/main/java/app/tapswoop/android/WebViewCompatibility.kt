package app.tapswoop.android

/**
 * WebView compatibility policy kept free of Android types so JVM tests can
 * drive every verdict without a device.
 *
 * TapSwoop's editor is a modern React/PixiJS web app and WebCodecs export
 * requires a secure-context WebCodecs implementation. WebCodecs shipped in
 * Chromium 94 (including Android WebView), while the packaged Cut Room CSS
 * relies on `color-mix()` (Chromium 111) and `:has()` (105); older engines
 * silently drop styles and cannot export. Vendor WebView builds can report
 * non-Chromium version names, so version parsing only applies to known
 * Chromium providers; unknown providers pass pre-load and the post-load
 * JavaScript capability probe decides.
 */
internal object WebViewCompatibilityPolicy {

    /** First Chromium version with WebCodecs `VideoEncoder`/`AudioEncoder`. */
    const val MIN_WEBCODECS_MAJOR = 94

    /** First Chromium version with `color-mix()`, needed for the Cut Room CSS. */
    const val MIN_FULL_UI_MAJOR = 111

    private val KNOWN_CHROMIUM_PROVIDERS = setOf(
        "com.google.android.webview",
        "com.google.android.webview.beta",
        "com.google.android.webview.dev",
        "com.google.android.webview.canary",
        "com.google.android.webview.debug",
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
        "com.android.webview",
    )

    /** Packages whose updates are delivered by the Google Play Store. */
    private val PLAY_DISTRIBUTED_PROVIDERS = setOf(
        "com.google.android.webview",
        "com.google.android.webview.beta",
        "com.google.android.webview.dev",
        "com.google.android.webview.canary",
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
    )

    /** Where the update screen should send the user for this provider. */
    enum class UpdateRoute {
        /** Google Play listing for the provider (or Google WebView when missing). */
        PLAY_STORE,

        /** Huawei AppGallery, with app info as the fallback. */
        HUAWEI_APPGALLERY,

        /** Vendor/AOSP WebView with no Play listing: open its app info page. */
        APP_INFO,
    }

    /**
     * Ordered by severity: COMPATIBLE < BLOCK_WITH_CONTINUE < BLOCK. Keeping
     * the order meaningful lets [combine] pick the stricter verdict.
     */
    enum class Verdict {
        COMPATIBLE,
        BLOCK_WITH_CONTINUE,
        BLOCK,
    }

    /** Result of the post-load JavaScript feature probe. */
    data class CapabilityProbe(
        val videoEncoder: Boolean,
        val audioEncoder: Boolean,
        val webgl2: Boolean,
        val cssColorMix: Boolean,
        val h264: Boolean,
        val aac: Boolean,
    ) {
        val sufficient: Boolean
            get() = videoEncoder && audioEncoder && webgl2 && cssColorMix && h264 && aac
    }

    /**
     * Parses the Chromium major version from a provider versionName such as
     * `159.0.8154.107`. Returns null for blank, non-numeric or vendor-style
     * names (`28.0.4.71` is a Samsung Internet provider version, not Chromium).
     */
    fun parseMajor(versionName: String?): Int? {
        val head = versionName?.trim()?.substringBefore('.') ?: return null
        if (head.isEmpty() || head.any { !it.isDigit() }) return null
        return head.toIntOrNull()?.takeIf { it >= 0 }
    }

    fun isKnownChromiumProvider(packageName: String?): Boolean =
        packageName != null && packageName in KNOWN_CHROMIUM_PROVIDERS

    /** Pre-load check using the WebView provider package and version. */
    fun evaluateProvider(packageName: String?, versionName: String?): Verdict {
        if (packageName.isNullOrBlank()) return Verdict.BLOCK
        if (!isKnownChromiumProvider(packageName)) return Verdict.COMPATIBLE
        val major = parseMajor(versionName) ?: return Verdict.COMPATIBLE
        return when {
            major < MIN_WEBCODECS_MAJOR -> Verdict.BLOCK
            major < MIN_FULL_UI_MAJOR -> Verdict.BLOCK_WITH_CONTINUE
            else -> Verdict.COMPATIBLE
        }
    }

    /** Post-load check from the JavaScript capability probe. */
    fun evaluateProbe(probe: CapabilityProbe?): Verdict =
        when {
            probe == null -> Verdict.COMPATIBLE
            probe.sufficient -> Verdict.COMPATIBLE
            else -> Verdict.BLOCK_WITH_CONTINUE
        }

    fun combine(first: Verdict, second: Verdict): Verdict =
        if (first.ordinal >= second.ordinal) first else second

    fun evaluate(
        packageName: String?,
        versionName: String?,
        probe: CapabilityProbe? = null,
    ): Verdict = combine(evaluateProvider(packageName, versionName), evaluateProbe(probe))

    /** Play Store listing that can deliver an update for this WebView provider. */
    fun playStoreIdFor(packageName: String?): String =
        when (packageName) {
            "com.google.android.webview",
            "com.google.android.webview.beta",
            "com.google.android.webview.dev",
            "com.google.android.webview.canary",
            "com.android.chrome",
            "com.chrome.beta",
            "com.chrome.dev",
            "com.chrome.canary",
            -> packageName
            // AOSP WebView has no Play listing; Google's WebView replaces it on
            // Play-certified devices, and the browser page covers the rest.
            else -> "com.google.android.webview"
        }

    fun isPlayDistributedProvider(packageName: String?): Boolean =
        packageName != null && packageName in PLAY_DISTRIBUTED_PROVIDERS

    fun updateRouteFor(packageName: String?): UpdateRoute =
        when {
            packageName == null -> UpdateRoute.PLAY_STORE
            isPlayDistributedProvider(packageName) -> UpdateRoute.PLAY_STORE
            packageName == "com.huawei.webview" -> UpdateRoute.HUAWEI_APPGALLERY
            else -> UpdateRoute.APP_INFO
        }

    fun updateButtonLabelFor(packageName: String?): String =
        when (updateRouteFor(packageName)) {
            UpdateRoute.PLAY_STORE -> "Update in Google Play"
            UpdateRoute.HUAWEI_APPGALLERY -> "Update in AppGallery"
            UpdateRoute.APP_INFO -> "Open WebView app info"
        }
}
