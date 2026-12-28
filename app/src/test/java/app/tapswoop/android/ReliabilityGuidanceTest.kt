package app.tapswoop.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReliabilityGuidanceTest {
    @Test
    fun mapsOemBrandsToFamiliesAndProfiles() {
        val cases = listOf(
            Triple("OnePlus", "OnePlus", Pair("oplus", "oneplus")),
            Triple("OPPO", "OPPO", Pair("oplus", "oppo")),
            Triple("realme", "realme", Pair("oplus", "realme")),
            Triple("Redmi", "Xiaomi", Pair("xiaomi", "xiaomi")),
            Triple("POCO", "Xiaomi", Pair("xiaomi", "xiaomi")),
            Triple("Xiaomi", "Xiaomi", Pair("xiaomi", "xiaomi")),
            Triple("samsung", "samsung", Pair("samsung", "samsung")),
            Triple("vivo", "vivo", Pair("vivo", "vivo")),
            Triple("iQOO", "vivo", Pair("vivo", "vivo")),
            Triple("HUAWEI", "HUAWEI", Pair("huawei", "huawei")),
            Triple("HONOR", "HONOR", Pair("honor", "honor")),
            Triple("Pixel", "Google", Pair("other", "other")),
        )
        for ((brand, manufacturer, expected) in cases) {
            val identity = ReliabilityGuidance.identityFor(brand, manufacturer)
            assertEquals("$brand/$manufacturer family", expected.first, identity.family)
            assertEquals("$brand/$manufacturer profile", expected.second, identity.profile)
        }
        assertEquals("honor", ReliabilityGuidance.identityFor("", "Hihonor").family)
        assertEquals("oneplus", ReliabilityGuidance.identityFor("", "OnePlus").profile)
    }

    @Test
    fun exposesVendorAutostartTargetsForEachFamily() {
        assertEquals(
            ReliabilityGuidance.AutostartTarget(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity",
            ),
            ReliabilityGuidance.autostartTarget("xiaomi"),
        )
        assertEquals(
            ReliabilityGuidance.AutostartTarget(
                "com.coloros.safecenter",
                "com.coloros.safecenter.permission.startup.StartupAppListActivity",
            ),
            ReliabilityGuidance.autostartTarget("oppo"),
        )
        assertEquals(
            ReliabilityGuidance.AutostartTarget(
                "com.coloros.safecenter",
                "com.coloros.safecenter.permission.startup.StartupAppListActivity",
            ),
            ReliabilityGuidance.autostartTarget("realme"),
        )
        assertEquals(
            ReliabilityGuidance.AutostartTarget(
                "com.oneplus.security",
                "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity",
            ),
            ReliabilityGuidance.autostartTarget("oneplus"),
        )
        assertEquals(
            ReliabilityGuidance.AutostartTarget(
                "com.vivo.permissionmanager",
                "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
            ),
            ReliabilityGuidance.autostartTarget("vivo"),
        )
        assertEquals(
            ReliabilityGuidance.AutostartTarget(
                "com.huawei.systemmanager",
                "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            ),
            ReliabilityGuidance.autostartTarget("huawei"),
        )
        assertEquals(
            ReliabilityGuidance.AutostartTarget(
                "com.hihonor.systemmanager",
                "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            ),
            ReliabilityGuidance.autostartTarget("honor"),
        )
        assertNull(ReliabilityGuidance.autostartTarget("samsung"))
        assertNull(ReliabilityGuidance.autostartTarget("other"))
    }
}
