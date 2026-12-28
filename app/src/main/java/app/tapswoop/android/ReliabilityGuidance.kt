package app.tapswoop.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import org.json.JSONObject

/**
 * OEM background-reliability guidance and Play-safe settings shortcuts.
 *
 * Phones from Xiaomi/HyperOS, OPPO/realme/OnePlus, Samsung, vivo and
 * Huawei/Honor aggressively suspend background apps. The renderer shows
 * brand-specific steps using the identity fields below; this object also
 * opens the closest available system screen. It never writes secure settings
 * and never asks for a direct battery-optimization exemption
 * (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`); every intent is a normal settings
 * screen or a best-effort vendor autostart page with stock fallbacks.
 */
internal object ReliabilityGuidance {
    data class Identity(
        val brand: String,
        val manufacturer: String,
        val family: String,
        val profile: String,
    )

    data class AutostartTarget(val packageName: String, val className: String)

    fun identity(): Identity = identityFor(Build.BRAND.orEmpty(), Build.MANUFACTURER.orEmpty())

    fun identityFor(brand: String, manufacturer: String): Identity {
        val normalizedBrand = brand.trim().lowercase()
        val normalizedManufacturer = manufacturer.trim().lowercase()
        val family = familyFor(normalizedBrand, normalizedManufacturer)
        return Identity(
            brand = normalizedBrand,
            manufacturer = manufacturer.trim(),
            family = family,
            profile = profileFor(normalizedBrand, normalizedManufacturer, family),
        )
    }

    fun familyFor(brand: String, manufacturer: String): String {
        val haystack = "${brand.trim().lowercase()} ${manufacturer.trim().lowercase()}"
        return when {
            haystack.contains("samsung") -> "samsung"
            listOf("xiaomi", "redmi", "poco").any { haystack.contains(it) } -> "xiaomi"
            listOf("oppo", "realme", "oneplus").any { haystack.contains(it) } -> "oplus"
            listOf("vivo", "iqoo").any { haystack.contains(it) } -> "vivo"
            haystack.contains("huawei") -> "huawei"
            listOf("honor", "hihonor").any { haystack.contains(it) } -> "honor"
            // Transsion (HiOS/XOS): TECNO, Infinix and itel ship Phone Master
            // with an aggressive auto-start manager, common on budget phones.
            listOf("tecno", "infinix", "itel", "transsion").any { haystack.contains(it) } -> "transsion"
            else -> "other"
        }
    }

    fun profileFor(brand: String, manufacturer: String, family: String): String {
        val haystack = "${brand.trim().lowercase()} ${manufacturer.trim().lowercase()}"
        return when (family) {
            "oplus" -> when {
                haystack.contains("oneplus") -> "oneplus"
                haystack.contains("realme") -> "realme"
                else -> "oppo"
            }
            "xiaomi", "samsung", "vivo", "huawei", "honor", "transsion" -> family
            else -> "other"
        }
    }

    /** Best-effort vendor autostart targets in preference order; callers keep stock fallbacks. */
    fun autostartTargets(profile: String): List<AutostartTarget> = when (profile) {
        "xiaomi" -> listOf(
            AutostartTarget(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity",
            ),
        )
        "oppo", "realme" -> listOf(
            AutostartTarget(
                "com.coloros.safecenter",
                "com.coloros.safecenter.permission.startup.StartupAppListActivity",
            ),
            AutostartTarget(
                "com.coloros.safecenter",
                "com.coloros.safecenter.startupapp.StartupAppListActivity",
            ),
            AutostartTarget(
                "com.oppo.safe",
                "com.oppo.safe.permission.startup.StartupAppListActivity",
            ),
            AutostartTarget(
                "com.oplus.battery",
                "com.oplus.startupapp.view.StartupAppListActivity",
            ),
        )
        "oneplus" -> listOf(
            AutostartTarget(
                "com.oneplus.security",
                "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity",
            ),
            AutostartTarget(
                "com.coloros.safecenter",
                "com.coloros.safecenter.permission.startup.StartupAppListActivity",
            ),
            AutostartTarget(
                "com.coloros.safecenter",
                "com.coloros.safecenter.startupapp.StartupAppListActivity",
            ),
            AutostartTarget(
                "com.oplus.battery",
                "com.oplus.startupapp.view.StartupAppListActivity",
            ),
        )
        "vivo" -> listOf(
            AutostartTarget(
                "com.vivo.permissionmanager",
                "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
            ),
            AutostartTarget(
                "com.iqoo.secure",
                "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity",
            ),
            AutostartTarget(
                "com.iqoo.secure",
                "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager",
            ),
        )
        "huawei" -> listOf(
            AutostartTarget(
                "com.huawei.systemmanager",
                "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            ),
            AutostartTarget(
                "com.huawei.systemmanager",
                "com.huawei.systemmanager.optimize.process.ProtectActivity",
            ),
        )
        "honor" -> listOf(
            AutostartTarget(
                "com.hihonor.systemmanager",
                "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            ),
            AutostartTarget(
                "com.hihonor.systemmanager",
                "com.hihonor.systemmanager.optimize.process.ProtectActivity",
            ),
            AutostartTarget(
                "com.huawei.systemmanager",
                "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            ),
        )
        "transsion" -> listOf(
            AutostartTarget(
                "com.transsion.phonemaster",
                "com.cyin.himgr.autostart.AutoStartActivity",
            ),
            AutostartTarget(
                "com.transsion.phonemaster",
                "com.transsion.phonemaster.startupmanager.StartupManagerActivity",
            ),
        )
        else -> emptyList()
    }

    /** First best-effort autostart page for [profile], or null when none is known. */
    fun autostartTarget(profile: String): AutostartTarget? = autostartTargets(profile).firstOrNull()

    /** Appends brand/status fields to an existing permission-status payload. */
    fun appendStatus(json: JSONObject, context: Context) {
        val identity = identity()
        json.put("brand", identity.brand)
        json.put("manufacturer", identity.manufacturer)
        json.put("reliabilityFamily", identity.family)
        json.put("guidanceProfile", identity.profile)
        val power = context.getSystemService(PowerManager::class.java)
        json.put(
            "batteryIgnored",
            runCatching {
                power?.isIgnoringBatteryOptimizations(context.packageName) ?: false
            }.getOrDefault(false),
        )
        json.put("powerSaverOn", runCatching { power?.isPowerSaveMode ?: false }.getOrDefault(false))
        json.put("overlayAllowed", runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false))
        if (identity.family == "oplus") {
            // Oplus ScreenProtectionController reads Settings.Secure.screen_sharing_protection
            // (missing/unreadable defaults to 1 = on); best-effort, read-only.
            json.put(
                "screenSharingProtected",
                runCatching {
                    Settings.Secure.getInt(context.contentResolver, "screen_sharing_protection", 1) != 0
                }.getOrDefault(true),
            )
        }
    }

    /**
     * Opens a reliability settings screen for [target]:
     * `"app" | "battery" | "autostart" | "overlay" | "sleeping"`.
     * Returns `{ success, opened }` where `opened` is one of
     * `"vendor" | "system" | "appDetails" | "failed"`.
     */
    fun open(context: Context, target: String): JSONObject {
        val profile = identity().profile
        val opened: String? = when (target) {
            "app" -> openAppDetails(context) ?: openSystemSettings(context)
            "overlay" -> openOverlaySettings(context)
            "battery" -> if (profile == "samsung") {
                openSamsungSleeping(context) ?: openBatteryOptimizationSettings(context)
            } else {
                openBatteryOptimizationSettings(context)
            } ?: openAppDetails(context)
            "sleeping" -> if (profile == "samsung") {
                openSamsungSleeping(context) ?: openAppDetails(context)
            } else {
                openAppDetails(context)
            }
            "autostart" -> openVendorAutostart(context, profile)
                ?: openBatteryOptimizationSettings(context)
                ?: openAppDetails(context)
            else -> null
        }
        return JSONObject().apply {
            put("success", opened != null)
            put("opened", opened ?: "failed")
        }
    }

    private fun openVendorAutostart(context: Context, profile: String): String? {
        for (target in autostartTargets(profile)) {
            openComponent(context, target)?.let { return it }
        }
        return null
    }

    private fun openComponent(context: Context, target: AutostartTarget): String? = tryStart(
        context,
        Intent().setComponent(ComponentName(target.packageName, target.className)),
        "vendor",
    )

    private fun openSamsungSleeping(context: Context): String? {
        // Samsung's documented never-sleeping list deep link (One UI 6+).
        tryStart(
            context,
            Intent().apply {
                action = "com.samsung.android.sm.ACTION_OPEN_CHECKABLE_LISTACTIVITY"
                setPackage("com.samsung.android.lool")
                putExtra("activity_type", 2)
            },
            "vendor",
        )?.let { return it }
        // Older One UI builds expose battery activities directly; try the
        // common components and the China package before the stock fallback.
        val components = listOf(
            AutostartTarget(
                "com.samsung.android.lool",
                "com.samsung.android.sm.ui.battery.BatteryActivity",
            ),
            AutostartTarget(
                "com.samsung.android.lool",
                "com.samsung.android.sm.battery.ui.usage.CheckableAppListActivity",
            ),
            AutostartTarget(
                "com.samsung.android.lool",
                "com.samsung.android.sm.battery.ui.BatteryActivity",
            ),
            AutostartTarget(
                "com.samsung.android.sm_cn",
                "com.samsung.android.sm.ui.battery.BatteryActivity",
            ),
        )
        for (target in components) {
            openComponent(context, target)?.let { return it }
        }
        return null
    }

    private fun openOverlaySettings(context: Context): String? =
        tryStart(
            context,
            Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.fromParts("package", context.packageName, null),
            ),
            "system",
        ) ?: tryStart(
            context,
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION),
            "system",
        ) ?: openAppDetails(context)

    private fun openAppDetails(context: Context): String? = tryStart(
        context,
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        ),
        "appDetails",
    )

    private fun openBatteryOptimizationSettings(context: Context): String? = tryStart(
        context,
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
        "system",
    )

    private fun openSystemSettings(context: Context): String? = tryStart(
        context,
        Intent(Settings.ACTION_SETTINGS),
        "system",
    )

    private fun tryStart(context: Context, intent: Intent, opened: String): String? = try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        opened
    } catch (_: Exception) {
        null
    }
}
