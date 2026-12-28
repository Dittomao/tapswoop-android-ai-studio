package app.tapswoop.android

import android.content.Context
import android.content.res.Configuration

/**
 * Cut Room colour tokens shared by native surfaces (the Tap focus disclosure
 * and the WebView update screen) so they match the web app in light and dark
 * themes. Values mirror `.cut-room` in the packaged renderer CSS and the
 * `cut_room_*_ground` resources; explicit colours keep native text legible
 * regardless of the platform theme.
 */
internal data class CutRoomPalette(
    val ground: Int,
    val sheet: Int,
    val inset: Int,
    val rule: Int,
    val ink: Int,
    val muted: Int,
    val accent: Int,
    val primary: Int,
    val primaryInk: Int,
)

internal fun cutRoomIsLightTheme(context: Context): Boolean {
    val preference = runCatching {
        SettingsStore(context.applicationContext).get(SettingsStore.PREF_THEME)
    }.getOrNull()
    return when (preference) {
        "light" -> true
        "dark" -> false
        else -> context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK !=
            Configuration.UI_MODE_NIGHT_YES
    }
}

internal fun cutRoomPalette(context: Context, light: Boolean = cutRoomIsLightTheme(context)): CutRoomPalette =
    if (light) {
        CutRoomPalette(
            ground = 0xFFF0F0F0.toInt(),
            sheet = 0xFFFFFFFF.toInt(),
            inset = 0xFFF0F5F5.toInt(),
            rule = 0xFFD5E0E2.toInt(),
            ink = 0xFF152429.toInt(),
            muted = 0xFF4B6269.toInt(),
            accent = 0xFF165D6B.toInt(),
            primary = 0xFF163940.toInt(),
            primaryInk = 0xFFFFFFFF.toInt(),
        )
    } else {
        CutRoomPalette(
            ground = 0xFF1C1C1C.toInt(),
            sheet = 0xFF222F34.toInt(),
            inset = 0xFF2B3B41.toInt(),
            rule = 0xFF40545B.toInt(),
            ink = 0xFFEBF3F4.toInt(),
            muted = 0xFFB2C7CC.toInt(),
            accent = 0xFF9AD4DD.toInt(),
            primary = 0xFFB2DCE1.toInt(),
            primaryInk = 0xFF112C32.toInt(),
        )
    }
