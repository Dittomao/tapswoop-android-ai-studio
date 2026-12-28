package app.tapswoop.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.min

/** What the compatibility gate knows when it builds the update screen. */
internal data class WebViewGateInfo(
    val verdict: WebViewCompatibilityPolicy.Verdict,
    val providerPackage: String?,
    val versionName: String?,
    /** True when the post-load JavaScript capability probe triggered the gate. */
    val postLoadProbe: Boolean = false,
    /** True when constructing/starting the WebView itself failed before load. */
    val initFailed: Boolean = false,
    /** True when the post-load probe did not respond before its deadline. */
    val probeTimedOut: Boolean = false,
)

/**
 * Native Cut Room-themed screen shown when Android System WebView is missing,
 * too old, or missing a feature TapSwoop needs. Native Views (not HTML) are
 * deliberate: the broken component being replaced is the WebView itself, so
 * the update screen must render even when WebView is unavailable or too old
 * to understand the Cut Room CSS.
 *
 * Styling mirrors [TapFocusDisclosure]: explicit Cut Room palette colours,
 * rounded sheet card, 52dp primary / 48dp secondary buttons, safe-area insets,
 * and a scrollable page so 200% font scaling stays usable.
 */
internal class WebViewUpdateScreenController(val view: View) {
    private var statusView: TextView? = null

    internal fun attachStatus(view: TextView) {
        statusView = view
    }

    fun showMessage(message: String) {
        val status = statusView ?: return
        status.text = message
        status.visibility = View.VISIBLE
    }
}

internal object WebViewUpdateScreen {

    fun build(
        activity: Activity,
        info: WebViewGateInfo,
        onUpdate: () -> Boolean,
        onRecheck: () -> Unit,
        onContinue: (() -> Unit)?,
    ): WebViewUpdateScreenController {
        val palette = cutRoomPalette(activity)
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val root = FrameLayout(activity).apply {
            setBackgroundColor(palette.ground)
            isClickable = true
            isFocusable = true
            setOnClickListener { /* consume touches outside the card */ }
        }
        val controller = WebViewUpdateScreenController(root)

        val scroll = ScrollView(activity).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        root.addView(
            scroll,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(24), dp(20), dp(24))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        scroll.addView(column)

        val card = MaxWidthLinearLayout(activity, maxWidthPx = dp(440)).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(26).toFloat()
                setColor(palette.sheet)
                setStroke(dp(1).coerceAtLeast(1), palette.rule)
            }
            elevation = dp(16).toFloat()
            setPadding(dp(24), dp(22), dp(24), dp(18))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        column.addView(card)

        val eyebrow = TextView(activity).apply {
            text = "ANDROID SYSTEM WEBVIEW"
            setTextColor(palette.accent)
            textSize = 11f
            letterSpacing = 0.1f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
        }
        card.addView(eyebrow)

        val title = TextView(activity).apply {
            text = "Update Android System WebView"
            setTextColor(palette.ink)
            textSize = 22f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
            setPadding(0, dp(6), 0, dp(12))
        }
        card.addView(title)

        val body = TextView(activity).apply {
            text = bodyText(info)
            setTextColor(palette.ink)
            textSize = 15f
            setLineSpacing(dp(3).toFloat(), 1f)
            includeFontPadding = false
        }
        card.addView(
            body,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        val status = TextView(activity).apply {
            setTextColor(palette.muted)
            textSize = 13f
            includeFontPadding = false
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        controller.attachStatus(status)

        val primary = screenButton(
            activity = activity,
            label = WebViewCompatibilityPolicy.updateButtonLabelFor(info.providerPackage),
            textColor = palette.primaryInk,
            background = roundedBackground(palette.primary, dp(16)),
            rippleColor = palette.primaryInk,
            minHeightDp = 52,
        ) {
            if (!onUpdate()) {
                controller.showMessage(
                    "Couldn't open the update screen. Open your device's app store or " +
                        "Settings → Apps → Android System WebView.",
                )
            }
        }
        card.addView(
            primary,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(16) },
        )

        val recheck = screenButton(
            activity = activity,
            label = "Check again",
            textColor = palette.ink,
            background = roundedBackground(palette.inset, dp(16)),
            rippleColor = palette.ink,
            minHeightDp = 48,
        ) {
            onRecheck()
        }
        card.addView(
            recheck,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) },
        )

        if (onContinue != null) {
            val continueButton = screenButton(
                activity = activity,
                label = "Continue anyway",
                textColor = palette.ink,
                background = roundedBackground(palette.inset, dp(16)),
                rippleColor = palette.ink,
                minHeightDp = 48,
            ) { onContinue() }
            card.addView(
                continueButton,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(8) },
            )
        }

        card.addView(
            status,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) },
        )

        val footnote = TextView(activity).apply {
            text = "Your recordings stay on this device."
            setTextColor(palette.muted)
            textSize = 12f
            includeFontPadding = false
            setPadding(0, dp(12), 0, 0)
        }
        card.addView(
            footnote,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            scroll.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)
        ViewCompat.setAccessibilityPaneTitle(root, "Update Android System WebView")
        return controller
    }

    /**
     * Opens the right update destination for the installed WebView provider:
     * Google Play for Play-distributed WebViews, Huawei AppGallery for
     * `com.huawei.webview`, and app info for vendor/AOSP providers without a
     * store listing. Every route falls back to the provider's app info page
     * and finally general Settings. Returns false only when nothing could be
     * opened so the screen can show actionable guidance.
     */
    fun openUpdate(activity: Activity, providerPackage: String?): Boolean {
        val route = WebViewCompatibilityPolicy.updateRouteFor(providerPackage)
        val appInfo = providerPackage?.let { appInfoIntent(it) }
        val attempts = mutableListOf<Intent>()
        when (route) {
            WebViewCompatibilityPolicy.UpdateRoute.PLAY_STORE -> {
                val id = WebViewCompatibilityPolicy.playStoreIdFor(providerPackage)
                // Target the Play Store explicitly first: a bare market:// link
                // can pop an "Open with" chooser on OEMs with their own app
                // market.
                attempts += Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$id"))
                    .setPackage("com.android.vending")
                attempts += Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://play.google.com/store/apps/details?id=$id"),
                )
                appInfo?.let { attempts += it }
            }
            WebViewCompatibilityPolicy.UpdateRoute.HUAWEI_APPGALLERY -> {
                attempts += Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("appmarket://details?id=${providerPackage ?: "com.huawei.webview"}"),
                ).setPackage("com.huawei.appmarket")
                appInfo?.let { attempts += it }
            }
            WebViewCompatibilityPolicy.UpdateRoute.APP_INFO -> {
                appInfo?.let { attempts += it }
                attempts += Intent(Settings.ACTION_SETTINGS)
            }
        }
        for (intent in attempts) {
            val opened = runCatching { activity.startActivity(intent) }.isSuccess
            if (opened) return true
        }
        return false
    }

    private fun appInfoIntent(packageName: String): Intent =
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null),
        )

    private fun bodyText(info: WebViewGateInfo): String {
        val version = info.versionName?.trim()?.takeIf { it.isNotEmpty() }
        val named = if (version != null) "Android System WebView $version" else "Android System WebView"
        val route = WebViewCompatibilityPolicy.updateRouteFor(info.providerPackage)
        val updatePlace = when (route) {
            WebViewCompatibilityPolicy.UpdateRoute.PLAY_STORE ->
                "Update it in Google Play, then come back and TapSwoop will check again."
            WebViewCompatibilityPolicy.UpdateRoute.HUAWEI_APPGALLERY ->
                "Update it in AppGallery or System Update, then come back and TapSwoop will check again."
            WebViewCompatibilityPolicy.UpdateRoute.APP_INFO ->
                "Update it through your device's app store or system update, then come back and " +
                    "TapSwoop will check again."
        }
        return when {
            info.initFailed && info.providerPackage == null ->
                "Android System WebView failed to start on this device, so TapSwoop's editor " +
                    "cannot open. Install or re-enable Android System WebView (or your device's " +
                    "WebView provider) from your device's app store or Settings, then come back and " +
                    "TapSwoop will check again."
            info.initFailed ->
                "$named failed to start on this device, so TapSwoop's editor cannot open. " +
                    "Update or reinstall Android System WebView from your device's app store or " +
                    "Settings → Apps, then come back and TapSwoop will check again."
            info.verdict == WebViewCompatibilityPolicy.Verdict.BLOCK && info.providerPackage == null ->
                "This device doesn't have a usable Android System WebView, so TapSwoop's editor " +
                    "cannot start. Install or enable Android System WebView from your device's app " +
                    "store, then come back and TapSwoop will check again."
            info.verdict == WebViewCompatibilityPolicy.Verdict.BLOCK ->
                "$named is too old for TapSwoop. The editor needs Android System WebView " +
                    "${WebViewCompatibilityPolicy.MIN_FULL_UI_MAJOR} or newer to preview and export video. " +
                    updatePlace
            info.postLoadProbe && info.probeTimedOut ->
                "$named didn't respond to TapSwoop's capability check. It may be busy, very old, or " +
                    "unable to run the editor. Check for an update, then try again. You can continue " +
                    "anyway, but some editing or export options may not work."
            info.postLoadProbe ->
                "$named is missing features TapSwoop needs to preview or export video. Check for an " +
                    "update, then try again. You can continue anyway, but some editing " +
                    "or export options may not work."
            else ->
                "$named is older than TapSwoop recommends. Version " +
                    "${WebViewCompatibilityPolicy.MIN_FULL_UI_MAJOR} or newer gives the best editor and " +
                    "export experience. $updatePlace You can continue anyway, but some screens or " +
                    "export options may not work."
        }
    }

    private fun screenButton(
        activity: Activity,
        label: String,
        textColor: Int,
        background: GradientDrawable,
        rippleColor: Int,
        minHeightDp: Int,
        onClick: () -> Unit,
    ): Button {
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()
        val ripple = RippleDrawable(
            ColorStateList.valueOf((rippleColor and 0x00FFFFFF) or 0x33000000),
            background,
            null,
        )
        return Button(activity).apply {
            text = label
            isAllCaps = false
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(textColor)
            includeFontPadding = false
            minHeight = dp(minHeightDp)
            minWidth = 0
            minimumHeight = dp(minHeightDp)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            this.background = ripple
            stateListAnimator = null
            isFocusable = true
            ellipsize = TextUtils.TruncateAt.END
            maxLines = 2
            setOnClickListener { onClick() }
        }
    }

    private fun roundedBackground(color: Int, radiusPx: Int): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = radiusPx.toFloat()
            setColor(color)
        }

    /** Card container capped to a comfortable reading width on tablets. */
    private class MaxWidthLinearLayout(
        context: Context,
        private val maxWidthPx: Int,
    ) : LinearLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val mode = MeasureSpec.getMode(widthMeasureSpec)
            val width = if (mode == MeasureSpec.UNSPECIFIED) {
                MeasureSpec.makeMeasureSpec(maxWidthPx, MeasureSpec.AT_MOST)
            } else {
                MeasureSpec.makeMeasureSpec(
                    min(MeasureSpec.getSize(widthMeasureSpec), maxWidthPx),
                    mode,
                )
            }
            super.onMeasure(width, heightMeasureSpec)
        }
    }
}
