package nl.rogro82.pipup

import nl.rogro82.pipup.core.ModuleMode
import nl.rogro82.pipup.core.SettingCategory
import nl.rogro82.pipup.core.modules.AudioFocusHandle
import nl.rogro82.pipup.core.modules.AudioModule
import nl.rogro82.pipup.core.modules.AudioPlaybackConfig
import nl.rogro82.pipup.core.modules.AudioPlaybackRequest
import nl.rogro82.pipup.core.modules.PopupAudioEngine
import nl.rogro82.pipup.core.modules.SoundBackend
import nl.rogro82.pipup.core.modules.TtsBackend
import nl.rogro82.pipup.ui.parseSystemTtsLocale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * Unit tests for [AudioModule] metadata and [PopupAudioEngine] coordination logic.
 */
class AudioModuleTest {

    private class FakeFocus : AudioFocusHandle {
        var requests = 0
        var abandons = 0
        var held = false

        override fun request() {
            requests++
            held = true
        }

        override fun abandon() {
            if (held) {
                abandons++
                held = false
            }
        }
    }

    private class FakeSound : SoundBackend {
        val played = mutableListOf<Pair<String, Float>>()
        var stops = 0
        var lastOnFinished: (() -> Unit)? = null

        override fun play(sound: String, volume: Float, onFinished: () -> Unit) {
            played.add(sound to volume)
            lastOnFinished = onFinished
        }

        override fun stop() {
            stops++
        }
    }

    private class FakeTts : TtsBackend {
        override var isReady: Boolean = false
        val spoken = mutableListOf<Triple<String, String?, Boolean>>()
        var warmUps = 0
        var stops = 0
        var shutdowns = 0
        var lastOnFinished: (() -> Unit)? = null

        override fun warmUp() {
            warmUps++
            isReady = true
        }

        override fun speak(text: String, language: String?, buffered: Boolean, onFinished: () -> Unit) {
            isReady = true
            spoken.add(Triple(text, language, buffered))
            lastOnFinished = onFinished
        }

        override fun stop() {
            stops++
        }

        override fun shutdown() {
            shutdowns++
            isReady = false
        }
    }

    private fun defaultConfig(
        duckingEnabled: Boolean = true,
        defaultVolume: Float = 1f,
        ecoMode: Boolean = true,
        bufferedTts: Boolean = AudioModule.DEFAULT_TTS_BUFFERED_PLAYBACK,
    ) = AudioPlaybackConfig(
        duckingEnabled = duckingEnabled,
        defaultVolume = defaultVolume,
        ecoMode = ecoMode,
        bufferedTts = bufferedTts,
    )

    @Test
    fun testAudioModuleMetadataAndMenu() {
        val module = AudioModule()
        assertEquals(AudioModule.MODULE_ID, module.id)
        assertEquals(listOf(ModuleMode.OFF, ModuleMode.ECO, ModuleMode.ON), module.supportedModes)
        assertEquals(ModuleMode.ON, module.defaultMode)
        assertTrue(module.isUserConfigurable)

        val meta = module.getSettingsMetadata()
        assertEquals(
            setOf(
                AudioModule.KEY_AUDIO_DUCKING,
                AudioModule.KEY_TTS_BUFFERED_PLAYBACK,
                AudioModule.KEY_EXTEND_DURATION_FOR_TTS,
                "resource_mode",
            ),
            meta.map { it.key }.toSet(),
        )
        val resourceMode = meta.first { it.key == "resource_mode" }
        assertEquals(SettingCategory.PERFORMANCE, resourceMode.category)
        assertEquals("performance", resourceMode.defaultValue)
        assertTrue(meta.filter { it.key != "resource_mode" }.all { it.category == null })
        assertEquals(
            AudioModule.DEFAULT_TTS_BUFFERED_PLAYBACK,
            meta.first { it.key == AudioModule.KEY_TTS_BUFFERED_PLAYBACK }.defaultValue,
        )

        val menu = module.getSettingsMenu()
        assertNotNull(menu)
        assertEquals(R.layout.submenu_audio, menu.layoutRes)
    }

    @Test
    fun testSoundOnlyPlaysAndReleasesFocusWithoutTouchingTts() {
        val focus = FakeFocus()
        val sound = FakeSound()
        val tts = FakeTts()
        val engine = PopupAudioEngine(focus, sound, tts)

        engine.play(
            AudioPlaybackRequest(sound = "default", soundVolume = null, tts = null, ttsLanguage = null),
            defaultConfig(defaultVolume = 0.7f),
        )

        assertEquals(1, focus.requests)
        assertTrue(focus.held)
        assertEquals(listOf("default" to 0.7f), sound.played)
        assertTrue(tts.spoken.isEmpty())
        assertEquals(0, tts.shutdowns)

        sound.lastOnFinished?.invoke()
        assertFalse(focus.held)
        assertEquals(1, focus.abandons)
        assertEquals(0, tts.shutdowns)
    }

    @Test
    fun testTtsEcoModeShutsDownImmediatelyAfterSpeaking() {
        val focus = FakeFocus()
        val sound = FakeSound()
        val tts = FakeTts()
        val engine = PopupAudioEngine(focus, sound, tts)

        engine.play(
            AudioPlaybackRequest(sound = null, soundVolume = null, tts = "Front door", ttsLanguage = "en-US"),
            defaultConfig(ecoMode = true),
        )

        assertTrue(focus.held)
        assertTrue(engine.isTtsReady)
        assertEquals(listOf(Triple("Front door", "en-US", false)), tts.spoken)

        tts.lastOnFinished?.invoke()
        assertFalse(focus.held)
        assertFalse(engine.isTtsReady)
        assertEquals(1, tts.shutdowns)
    }

    @Test
    fun testTtsPerformanceModeKeepsEngineWarmAfterSpeaking() {
        val focus = FakeFocus()
        val sound = FakeSound()
        val tts = FakeTts()
        val engine = PopupAudioEngine(focus, sound, tts)

        engine.warmUp()
        assertTrue(engine.isTtsReady)

        engine.play(
            AudioPlaybackRequest(sound = null, soundVolume = null, tts = "Mail arrived", ttsLanguage = null),
            defaultConfig(ecoMode = false),
        )
        tts.lastOnFinished?.invoke()

        assertFalse(focus.held)
        assertTrue(engine.isTtsReady)
        assertEquals(0, tts.shutdowns)
    }

    @Test
    fun testCombinedSoundAndTtsChainsSequentiallyUnderSingleFocusSession() {
        val focus = FakeFocus()
        val sound = FakeSound()
        val tts = FakeTts()
        val engine = PopupAudioEngine(focus, sound, tts)

        engine.play(
            AudioPlaybackRequest(
                sound = "default",
                soundVolume = 0.5f,
                tts = "Package delivered",
                ttsLanguage = "en-US",
            ),
            defaultConfig(ecoMode = true),
        )

        assertEquals(1, focus.requests)
        assertEquals(listOf("default" to 0.5f), sound.played)
        assertTrue("TTS must wait for chime to complete", tts.spoken.isEmpty())

        // Chime completes -> TTS starts under the same focus session
        sound.lastOnFinished?.invoke()
        assertEquals(1, focus.requests)
        assertTrue(focus.held)
        assertEquals(listOf(Triple("Package delivered", "en-US", false)), tts.spoken)

        // TTS completes -> focus abandoned and TTS shut down in Eco mode
        tts.lastOnFinished?.invoke()
        assertFalse(focus.held)
        assertEquals(1, focus.abandons)
        assertEquals(1, tts.shutdowns)
    }

    @Test
    fun testSupersededPlaybackIgnoresStaleCallbacks() {
        val focus = FakeFocus()
        val sound = FakeSound()
        val tts = FakeTts()
        val engine = PopupAudioEngine(focus, sound, tts)

        engine.play(
            AudioPlaybackRequest(sound = "default", soundVolume = 1f, tts = "Old message", ttsLanguage = null),
            defaultConfig(ecoMode = true),
        )
        val staleChimeFinished = sound.lastOnFinished

        // New popup supersedes the previous sound
        engine.play(
            AudioPlaybackRequest(sound = "https://host/alert.mp3", soundVolume = 0.8f, tts = null, ttsLanguage = null),
            defaultConfig(ecoMode = true),
        )

        // Firing the stale callback must NOT trigger "Old message" or abandon focus
        staleChimeFinished?.invoke()
        assertTrue(tts.spoken.isEmpty())
        assertTrue(focus.held)

        // Completing the current sound cleanly finishes the session
        sound.lastOnFinished?.invoke()
        assertFalse(focus.held)
    }

    @Test
    fun testDuckingZeroVolumeAndIdleRelease() {
        val focus = FakeFocus()
        val sound = FakeSound()
        val tts = FakeTts()
        val engine = PopupAudioEngine(focus, sound, tts)

        // Blank payload and zero volume produce no playback or focus requests
        engine.play(
            AudioPlaybackRequest(sound = "   ", soundVolume = null, tts = "   ", ttsLanguage = null),
            defaultConfig(),
        )
        engine.play(
            AudioPlaybackRequest(sound = "default", soundVolume = 0f, tts = null, ttsLanguage = null),
            defaultConfig(),
        )
        engine.play(
            AudioPlaybackRequest(sound = "default", soundVolume = null, tts = null, ttsLanguage = null),
            defaultConfig(defaultVolume = 0f),
        )
        assertEquals(0, focus.requests)
        assertTrue(sound.played.isEmpty())
        assertTrue(tts.spoken.isEmpty())

        // Ducking disabled skips AudioFocusRequest completely
        engine.play(
            AudioPlaybackRequest(sound = null, soundVolume = null, tts = "No duck", ttsLanguage = null),
            defaultConfig(duckingEnabled = false, ecoMode = false),
        )
        assertEquals(0, focus.requests)
        assertEquals(1, tts.spoken.size)

        // releaseIdleTts must NOT interrupt an active session
        engine.releaseIdleTts()
        assertEquals(0, tts.shutdowns)

        tts.lastOnFinished?.invoke()
        engine.releaseIdleTts()
        assertEquals(1, tts.shutdowns)
    }

    @Test
    fun testAudioAndTtsJsonParsingAndRoundTrip() {
        val unset = PopupProps.fromJson("""{"title":"Silent"}""")
        assertNull(unset.sound)
        assertNull(unset.soundVolume)
        assertNull(unset.tts)
        assertNull(unset.ttsLanguage)
        assertNull(unset.ttsExtendDuration)

        val full = PopupProps.fromJson(
            """{
                "title": "Doorbell",
                "sound": " default ",
                "soundVolume": 0.65,
                "tts": "  Someone is at the front door  ",
                "ttsLanguage": " en-US ",
                "ttsExtendDuration": false
            }""",
        )
        assertEquals("default", full.sound)
        assertEquals(0.65f, full.soundVolume)
        assertEquals("Someone is at the front door", full.tts)
        assertEquals("en-US", full.ttsLanguage)
        assertEquals(false, full.ttsExtendDuration)

        val rt = PopupProps.fromJson(full.toJson())
        assertEquals("default", rt.sound)
        assertEquals(0.65f, rt.soundVolume)
        assertEquals("Someone is at the front door", rt.tts)
        assertEquals("en-US", rt.ttsLanguage)
        assertEquals(false, rt.ttsExtendDuration)

        val forceExtend = PopupProps.fromJson("""{"tts":"Keep open","ttsExtendDuration":true}""")
        assertEquals(true, forceExtend.ttsExtendDuration)

        val blank = PopupProps.fromJson("""{"sound":"   ","tts":"\t","ttsLanguage":""}""")
        assertNull(blank.sound)
        assertNull(blank.tts)
        assertNull(blank.ttsLanguage)

        assertEquals(0f, PopupProps.parseUnitFloat(-0.4f))
        assertEquals(1f, PopupProps.parseUnitFloat(2.5))
        assertEquals(0.5f, PopupProps.parseUnitFloat("0.5"))
        assertNull(PopupProps.parseUnitFloat("loud"))
        assertNull(PopupProps.parseUnitFloat(Float.NaN))
        assertNull(PopupProps.parseUnitFloat(Float.POSITIVE_INFINITY))
    }

    @Test
    fun testBufferedTtsToggleAndSystemTtsLocaleParsing() {
        val focus = FakeFocus()
        val sound = FakeSound()
        val tts = FakeTts()
        val engine = PopupAudioEngine(focus, sound, tts)

        engine.play(
            AudioPlaybackRequest(sound = null, soundVolume = null, tts = "Buffered stream", ttsLanguage = "de-DE"),
            defaultConfig(bufferedTts = true, ecoMode = false),
        )
        assertEquals(listOf(Triple("Buffered stream", "de-DE", true)), tts.spoken)

        assertEquals(
            Locale.forLanguageTag("de-DE"),
            parseSystemTtsLocale("com.google.android.tts:de_DE", "com.google.android.tts"),
        )
        assertEquals(
            Locale.forLanguageTag("de-DE"),
            parseSystemTtsLocale("com.other.tts:fr_FR,com.google.android.tts:de_DE", "com.google.android.tts"),
        )
        assertNull(parseSystemTtsLocale("com.google.android.tts:", "com.google.android.tts"))
        assertNull(parseSystemTtsLocale(null, "com.google.android.tts"))
    }

    @Test
    fun testSessionFinishedCallbackInvokedExactlyOnceAcrossCompletionSupersedeAndStop() {
        val focus = FakeFocus()
        val sound = FakeSound()
        val tts = FakeTts()
        val engine = PopupAudioEngine(focus, sound, tts)

        // Empty payload -> returns false and never invokes callback
        var ignoredCallbacks = 0
        val startedIgnored = engine.play(
            AudioPlaybackRequest(sound = null, soundVolume = null, tts = "   ", ttsLanguage = null),
            defaultConfig(),
        ) { ignoredCallbacks++ }
        assertFalse(startedIgnored)
        assertEquals(0, ignoredCallbacks)

        // Normal completion invokes callback once
        var firstFinished = 0
        val startedFirst = engine.play(
            AudioPlaybackRequest(sound = null, soundVolume = null, tts = "First", ttsLanguage = null),
            defaultConfig(ecoMode = false),
        ) { firstFinished++ }
        assertTrue(startedFirst)
        assertEquals(0, firstFinished)
        tts.lastOnFinished?.invoke()
        assertEquals(1, firstFinished)

        // Superseding an active session releases the superseded callback immediately
        var secondFinished = 0
        var thirdFinished = 0
        engine.play(
            AudioPlaybackRequest(sound = null, soundVolume = null, tts = "Second", ttsLanguage = null),
            defaultConfig(ecoMode = false),
        ) { secondFinished++ }
        engine.play(
            AudioPlaybackRequest(sound = null, soundVolume = null, tts = "Third", ttsLanguage = null),
            defaultConfig(ecoMode = false),
        ) { thirdFinished++ }
        assertEquals(1, secondFinished)
        assertEquals(0, thirdFinished)

        // Manual stop invokes the active callback once and reports true only while active
        assertTrue(engine.stop())
        assertEquals(1, thirdFinished)
        assertFalse(focus.held)
        assertFalse(engine.stop())
    }
}
