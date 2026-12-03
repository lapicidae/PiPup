package nl.rogro82.pipup

import nl.rogro82.pipup.ui.PopupButtonController
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [PopupProps.ButtonLayout] parsing, settings serialization, and adaptive stacking.
 */
class ButtonLayoutTest {

    @Test
    fun testButtonLayoutParsingAndPopupPropsRoundTrip() {
        assertEquals(PopupProps.ButtonLayout.AUTO, PopupProps.ButtonLayout.parse("AUTO"))
        assertEquals(PopupProps.ButtonLayout.PROPORTIONAL, PopupProps.ButtonLayout.parse("proportional"))
        assertEquals(PopupProps.ButtonLayout.CONTENT, PopupProps.ButtonLayout.parse("content"))
        assertEquals(PopupProps.ButtonLayout.EQUAL, PopupProps.ButtonLayout.parse("equal"))
        assertNull(PopupProps.ButtonLayout.parse("invalid"))
        assertNull(PopupProps.ButtonLayout.parse(123))

        val propsDefault = PopupProps.fromJson("""{"title":"Update"}""")
        assertNull(propsDefault.buttonLayout)
        assertFalse(JSONObject(propsDefault.toJson()).has("buttonLayout"))

        val propsContent = PopupProps.fromJson("""{"buttonLayout":"CONTENT"}""")
        assertEquals(PopupProps.ButtonLayout.CONTENT, propsContent.buttonLayout)
        assertEquals(PopupProps.ButtonLayout.CONTENT, PopupProps.fromJson(propsContent.toJson()).buttonLayout)
    }

    @Test
    fun testSettingsDataButtonLayoutDefaultAndRoundTrip() {
        val settingsDefault = AppSettings.SettingsData.fromJson("{}")
        assertEquals(PopupProps.ButtonLayout.DEFAULT, settingsDefault.buttonLayout)

        val settingsEqual = AppSettings.SettingsData.fromJson("""{"buttonLayout":"equal"}""")
        assertEquals(PopupProps.ButtonLayout.EQUAL, settingsEqual.buttonLayout)
        assertEquals(PopupProps.ButtonLayout.EQUAL, settingsEqual.toJSONObject().getString("buttonLayout"))

        val settingsInvalid = AppSettings.SettingsData.fromJson("""{"buttonLayout":"bogus"}""")
        assertEquals(PopupProps.ButtonLayout.DEFAULT, settingsInvalid.buttonLayout)
    }

    @Test
    fun testShouldStackButtonsDecision() {
        assertFalse(
            PopupButtonController.shouldStackButtons(
                PopupProps.ButtonLayout.AUTO,
                listOf(180),
                120,
            ),
        )
        assertFalse(
            PopupButtonController.shouldStackButtons(
                PopupProps.ButtonLayout.AUTO,
                listOf(100, 120),
                240,
            ),
        )
        assertTrue(
            PopupButtonController.shouldStackButtons(
                PopupProps.ButtonLayout.AUTO,
                listOf(160, 120),
                240,
            ),
        )
        assertFalse(
            PopupButtonController.shouldStackButtons(
                PopupProps.ButtonLayout.PROPORTIONAL,
                listOf(160, 120),
                240,
            ),
        )
        assertFalse(
            PopupButtonController.shouldStackButtons(
                PopupProps.ButtonLayout.CONTENT,
                listOf(160, 120),
                240,
            ),
        )
        assertFalse(
            PopupButtonController.shouldStackButtons(
                PopupProps.ButtonLayout.EQUAL,
                listOf(110, 120),
                240,
            ),
        )
        assertTrue(
            PopupButtonController.shouldStackButtons(
                PopupProps.ButtonLayout.EQUAL,
                listOf(80, 140),
                240,
            ),
        )
    }
}
