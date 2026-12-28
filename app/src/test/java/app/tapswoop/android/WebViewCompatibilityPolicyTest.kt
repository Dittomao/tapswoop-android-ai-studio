package app.tapswoop.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Pure WebView compatibility gate policy, driven without Android or WebView. */
class WebViewCompatibilityPolicyTest {

    private val goodProbe = WebViewCompatibilityPolicy.CapabilityProbe(
        videoEncoder = true,
        audioEncoder = true,
        webgl2 = true,
        cssColorMix = true,
        h264 = true,
        aac = true,
    )

    @Test
    fun parseMajor_readsChromiumVersionNames() {
        assertEquals(159, WebViewCompatibilityPolicy.parseMajor("159.0.8154.107"))
        assertEquals(91, WebViewCompatibilityPolicy.parseMajor("91.0.4472.114"))
        assertEquals(130, WebViewCompatibilityPolicy.parseMajor("130"))
        assertEquals(111, WebViewCompatibilityPolicy.parseMajor("  111.0.0.0  "))
        assertNull(WebViewCompatibilityPolicy.parseMajor(null))
        assertNull(WebViewCompatibilityPolicy.parseMajor(""))
        assertNull(WebViewCompatibilityPolicy.parseMajor("   "))
        assertNull(WebViewCompatibilityPolicy.parseMajor("abc"))
        assertNull(WebViewCompatibilityPolicy.parseMajor("v159.0"))
        assertNull(WebViewCompatibilityPolicy.parseMajor("-1.0"))
    }

    @Test
    fun missingProvider_isBlocked() {
        assertEquals(
            WebViewCompatibilityPolicy.Verdict.BLOCK,
            WebViewCompatibilityPolicy.evaluateProvider(null, "159.0.0.0"),
        )
        assertEquals(
            WebViewCompatibilityPolicy.Verdict.BLOCK,
            WebViewCompatibilityPolicy.evaluateProvider("", "159.0.0.0"),
        )
    }

    @Test
    fun knownChromiumProviderVersionThresholds() {
        val pkg = "com.google.android.webview"
        assertEquals(
            WebViewCompatibilityPolicy.Verdict.BLOCK,
            WebViewCompatibilityPolicy.evaluateProvider(pkg, "93.0.4577.82"),
        )
        assertEquals(
            WebViewCompatibilityPolicy.Verdict.BLOCK_WITH_CONTINUE,
            WebViewCompatibilityPolicy.evaluateProvider(pkg, "94.0.4606.71"),
        )
        assertEquals(
            WebViewCompatibilityPolicy.Verdict.BLOCK_WITH_CONTINUE,
            WebViewCompatibilityPolicy.evaluateProvider(pkg, "110.0.5481.153"),
        )
        assertEquals(
            WebViewCompatibilityPolicy.Verdict.COMPATIBLE,
            WebViewCompatibilityPolicy.evaluateProvider(pkg, "111.0.5563.58"),
        )
        assertEquals(
            WebViewCompatibilityPolicy.Verdict.COMPATIBLE,
            WebViewCompatibilityPolicy.evaluateProvider(pkg, "159.0.8154.107"),
        )
    }

    @Test
    fun everyKnownChromiumProviderUsesTheSameThresholds() {
        for (pkg in listOf(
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
        )) {
            assertEquals(
                "pkg=$pkg old",
                WebViewCompatibilityPolicy.Verdict.BLOCK,
                WebViewCompatibilityPolicy.evaluateProvider(pkg, "93.0.0.0"),
            )
            assertEquals(
                "pkg=$pkg mid",
                WebViewCompatibilityPolicy.Verdict.BLOCK_WITH_CONTINUE,
                WebViewCompatibilityPolicy.evaluateProvider(pkg, "100.0.0.0"),
            )
            assertEquals(
                "pkg=$pkg new",
                WebViewCompatibilityPolicy.Verdict.COMPATIBLE,
                WebViewCompatibilityPolicy.evaluateProvider(pkg, "111.0.0.0"),
            )
        }
    }

    @Test
    fun unknownVendorProviderFailsOpenToTheProbe() {
        // Vendor WebViews can use non-Chromium version numbers (e.g. Samsung
        // Internet 28.0.4.71); never parse those against Chromium thresholds.
        assertEquals(
            WebViewCompatibilityPolicy.Verdict.COMPATIBLE,
            WebViewCompatibilityPolicy.evaluateProvider("com.samsung.android.webview", "28.0.4.71"),
        )
        assertEquals(
            WebViewCompatibilityPolicy.Verdict.COMPATIBLE,
            WebViewCompatibilityPolicy.evaluateProvider("com.vendor.webview", null),
        )
        // Huawei and Amazon use vendor version schemes (15.0.4.326 and
        // 142-7444) that are not Chromium milestones; pre-load must not parse
        // them as Chromium and must defer to the post-load probe.
        assertEquals(
            WebViewCompatibilityPolicy.Verdict.COMPATIBLE,
            WebViewCompatibilityPolicy.evaluateProvider("com.huawei.webview", "15.0.4.326"),
        )
        assertEquals(
            WebViewCompatibilityPolicy.Verdict.COMPATIBLE,
            WebViewCompatibilityPolicy.evaluateProvider("com.amazon.webview.chromium", "142-7444"),
        )
    }

    @Test
    fun knownProviderWithUnparseableVersionFailsOpenToTheProbe() {
        assertEquals(
            WebViewCompatibilityPolicy.Verdict.COMPATIBLE,
            WebViewCompatibilityPolicy.evaluateProvider("com.google.android.webview", "unknown"),
        )
        assertEquals(
            WebViewCompatibilityPolicy.Verdict.COMPATIBLE,
            WebViewCompatibilityPolicy.evaluateProvider("com.google.android.webview", null),
        )
    }

    @Test
    fun probeRequiresEveryCapability() {
        assertEquals(
            WebViewCompatibilityPolicy.Verdict.COMPATIBLE,
            WebViewCompatibilityPolicy.evaluateProbe(goodProbe),
        )
        assertEquals(
            WebViewCompatibilityPolicy.Verdict.COMPATIBLE,
            WebViewCompatibilityPolicy.evaluateProbe(null),
        )
        val failures = listOf(
            goodProbe.copy(videoEncoder = false),
            goodProbe.copy(audioEncoder = false),
            goodProbe.copy(webgl2 = false),
            goodProbe.copy(cssColorMix = false),
            goodProbe.copy(h264 = false),
            goodProbe.copy(aac = false),
        )
        failures.forEach { probe ->
            assertEquals(
                "probe=$probe",
                WebViewCompatibilityPolicy.Verdict.BLOCK_WITH_CONTINUE,
                WebViewCompatibilityPolicy.evaluateProbe(probe),
            )
        }
    }

    @Test
    fun combinedVerdictKeepsTheStricterResult() {
        assertEquals(
            WebViewCompatibilityPolicy.Verdict.BLOCK,
            WebViewCompatibilityPolicy.combine(
                WebViewCompatibilityPolicy.Verdict.BLOCK,
                WebViewCompatibilityPolicy.Verdict.BLOCK_WITH_CONTINUE,
            ),
        )
        assertEquals(
            WebViewCompatibilityPolicy.Verdict.BLOCK_WITH_CONTINUE,
            WebViewCompatibilityPolicy.combine(
                WebViewCompatibilityPolicy.Verdict.COMPATIBLE,
                WebViewCompatibilityPolicy.Verdict.BLOCK_WITH_CONTINUE,
            ),
        )
        assertEquals(
            WebViewCompatibilityPolicy.Verdict.BLOCK,
            WebViewCompatibilityPolicy.evaluate(
                "com.google.android.webview",
                "93.0.0.0",
                goodProbe,
            ),
        )
        assertEquals(
            WebViewCompatibilityPolicy.Verdict.BLOCK_WITH_CONTINUE,
            WebViewCompatibilityPolicy.evaluate(
                "com.google.android.webview",
                "159.0.8154.107",
                goodProbe.copy(h264 = false),
            ),
        )
        assertEquals(
            WebViewCompatibilityPolicy.Verdict.BLOCK_WITH_CONTINUE,
            WebViewCompatibilityPolicy.evaluate(
                "com.vendor.webview",
                "28.0.4.71",
                goodProbe.copy(webgl2 = false),
            ),
        )
    }

    @Test
    fun playStoreListingMapping() {
        assertEquals(
            "com.google.android.webview",
            WebViewCompatibilityPolicy.playStoreIdFor("com.google.android.webview"),
        )
        assertEquals(
            "com.google.android.webview.beta",
            WebViewCompatibilityPolicy.playStoreIdFor("com.google.android.webview.beta"),
        )
        assertEquals(
            "com.android.chrome",
            WebViewCompatibilityPolicy.playStoreIdFor("com.android.chrome"),
        )
        assertEquals(
            "com.google.android.webview",
            WebViewCompatibilityPolicy.playStoreIdFor("com.android.webview"),
        )
        assertEquals(
            "com.google.android.webview",
            WebViewCompatibilityPolicy.playStoreIdFor("com.samsung.android.webview"),
        )
        assertEquals(
            "com.google.android.webview",
            WebViewCompatibilityPolicy.playStoreIdFor(null),
        )
        assertEquals(
            "com.google.android.webview",
            WebViewCompatibilityPolicy.playStoreIdFor("com.google.android.webview.debug"),
        )
        assertEquals(
            "com.chrome.beta",
            WebViewCompatibilityPolicy.playStoreIdFor("com.chrome.beta"),
        )
    }

    @Test
    fun updateRoutesStayStoreAwareForVendorWebViews() {
        for (pkg in listOf(
            "com.google.android.webview",
            "com.google.android.webview.beta",
            "com.android.chrome",
            "com.chrome.dev",
        )) {
            assertEquals(pkg, WebViewCompatibilityPolicy.UpdateRoute.PLAY_STORE, WebViewCompatibilityPolicy.updateRouteFor(pkg))
            assertEquals("Update in Google Play", WebViewCompatibilityPolicy.updateButtonLabelFor(pkg))
        }
        assertEquals(
            WebViewCompatibilityPolicy.UpdateRoute.PLAY_STORE,
            WebViewCompatibilityPolicy.updateRouteFor(null),
        )
        assertEquals(
            WebViewCompatibilityPolicy.UpdateRoute.HUAWEI_APPGALLERY,
            WebViewCompatibilityPolicy.updateRouteFor("com.huawei.webview"),
        )
        assertEquals(
            "Update in AppGallery",
            WebViewCompatibilityPolicy.updateButtonLabelFor("com.huawei.webview"),
        )
        for (pkg in listOf(
            "com.amazon.webview.chromium",
            "com.android.webview",
            "com.google.android.webview.debug",
            "com.vendor.webview",
        )) {
            assertEquals(pkg, WebViewCompatibilityPolicy.UpdateRoute.APP_INFO, WebViewCompatibilityPolicy.updateRouteFor(pkg))
            assertEquals("Open WebView app info", WebViewCompatibilityPolicy.updateButtonLabelFor(pkg))
        }
        assertEquals(false, WebViewCompatibilityPolicy.isPlayDistributedProvider("com.huawei.webview"))
        assertEquals(false, WebViewCompatibilityPolicy.isPlayDistributedProvider("com.android.webview"))
        assertEquals(true, WebViewCompatibilityPolicy.isPlayDistributedProvider("com.google.android.webview"))
    }
}
