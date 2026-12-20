package nl.rogro82.pipup

import nl.rogro82.pipup.core.modules.SystemModule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateManagerTest {

    @Test
    fun testCompareVersions() {
        // Standard versions
        assertTrue(UpdateManager.compareVersions("1.2.4", "1.2.3") > 0)
        assertTrue(UpdateManager.compareVersions("1.3.0", "1.2.9") > 0)
        assertTrue(UpdateManager.compareVersions("2.0.0", "1.9.9") > 0)
        assertEquals(0, UpdateManager.compareVersions("1.1.1", "1.1.1"))

        // Stable vs Beta
        assertTrue(UpdateManager.compareVersions("1.2.3", "1.2.3-beta1") > 0)
        assertTrue(UpdateManager.compareVersions("1.2.3-beta1", "1.2.3") < 0)

        // Beta vs Beta & numeric token ordering
        assertTrue(UpdateManager.compareVersions("1.2.3-beta2", "1.2.3-beta1") > 0)
        assertTrue(UpdateManager.compareVersions("1.2.3-beta.10", "1.2.3-beta.2") > 0)
        assertTrue(UpdateManager.compareVersions("1.2.3-beta.1", "1.2.3-beta.alpha") < 0)

        // Different lengths & prefix/metadata normalization
        assertTrue(UpdateManager.compareVersions("1.2", "1.1.9") > 0)
        assertEquals(0, UpdateManager.compareVersions("1.2.0", "1.2"))
        assertEquals(0, UpdateManager.compareVersions("v1.2.3-dev+42", "1.2.3-dev"))

        // Timestamped builds (both dot-separated CI tags and legacy dash-separated local builds)
        assertTrue(UpdateManager.compareVersions("0.2.5-20260524.2243", "0.2.5-20260524.1437") > 0)
        assertTrue(UpdateManager.compareVersions("0.2.6-20260525.0000", "0.2.5-20260524.2243") > 0)
        assertTrue(UpdateManager.compareVersions("0.2.5", "0.2.5-20260524.2243") > 0)
        assertTrue(UpdateManager.compareVersions("0.17.5-beta.20261207.0050", "0.17.5-beta-20261214.0413") < 0)
        assertTrue(UpdateManager.compareVersions("0.17.5-beta.20261207.0050", "0.17.5-beta.20261214.0413") < 0)
        assertTrue(UpdateManager.compareVersions("0.17.5-beta.20261214.0500", "0.17.5-beta.20261214.0413") > 0)
        assertEquals(0, UpdateManager.compareVersions("0.17.5-beta.20261214.0413", "0.17.5-beta-20261214.0413"))
        assertTrue(UpdateManager.compareVersions("0.17.5", "0.17.5-beta.20261214.0413") > 0)
    }

    @Test
    fun testResolvePopupDuration() {
        assertEquals(0, UpdateManager.resolvePopupDuration(persistent = true))
        assertEquals(PopupProps.DEFAULT_DURATION_SEC, UpdateManager.resolvePopupDuration(persistent = false))
    }

    @Test
    fun testUpdateNotificationStyleSettingsAndClamping() {
        val defaultData = AppSettings.SettingsData.fromJson("{}")
        assertEquals(AppSettings.UPDATE_STYLE_POPUP, defaultData.updateNotificationStyle)

        val interactive = AppSettings.SettingsData.fromJson("""{"updateNotificationStyle": 3}""")
        assertEquals(AppSettings.UPDATE_STYLE_INTERACTIVE_POPUP, interactive.updateNotificationStyle)

        assertEquals(AppSettings.UPDATE_STYLE_SILENT, AppSettings.normalizeUpdateNotificationStyle(-1))
        assertEquals(AppSettings.UPDATE_STYLE_SILENT, AppSettings.normalizeUpdateNotificationStyle(0))
        assertEquals(AppSettings.UPDATE_STYLE_INTERACTIVE_POPUP, AppSettings.normalizeUpdateNotificationStyle(3))
        assertEquals(AppSettings.UPDATE_STYLE_INTERACTIVE_POPUP, AppSettings.normalizeUpdateNotificationStyle(99))
    }

    @Test
    fun testSystemModuleNotifyOnlyUpdateParam() {
        assertFalse(SystemModule.isNotifyOnlyUpdateRequest(emptyMap()))
        assertFalse(SystemModule.isNotifyOnlyUpdateRequest(mapOf("notify" to listOf("false"))))
        assertTrue(SystemModule.isNotifyOnlyUpdateRequest(mapOf("notify" to listOf("true"))))
        assertTrue(SystemModule.isNotifyOnlyUpdateRequest(mapOf("notify" to listOf("1"))))
    }
}
