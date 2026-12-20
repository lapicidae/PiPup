package nl.rogro82.pipup.core.modules

import android.content.Context
import android.util.Log
import nl.rogro82.pipup.R
import nl.rogro82.pipup.core.ModuleContext
import nl.rogro82.pipup.core.ModuleMenuDefinition
import nl.rogro82.pipup.core.ModuleMode
import nl.rogro82.pipup.core.ModuleSettingDefinition
import nl.rogro82.pipup.core.PiPupModule
import nl.rogro82.pipup.core.PopupAudioProvider
import nl.rogro82.pipup.core.SettingCategory
import nl.rogro82.pipup.core.SettingType

/**
 * Optional module responsible for popup notification sounds and Text-to-Speech announcements.
 *
 * In [ModuleMode.ON] (Performance, default), the TTS engine stays warm for low-latency
 * announcements. In [ModuleMode.ECO], the TTS engine is initialized strictly on demand and shut
 * down immediately after speech completes to preserve RAM.
 */
class AudioModule(
    private val engineFactory: (Context) -> PopupAudioEngine = { ctx ->
        PopupAudioEngine(
            focus = AndroidAudioFocusHandle(ctx),
            soundBackend = AndroidSoundBackend(ctx),
            ttsBackend = AndroidTtsBackend(ctx),
        )
    },
) : PiPupModule, PopupAudioProvider {

    /** Settings keys, slider bounds, and constants for [AudioModule]. */
    companion object {
        private const val TAG = "AudioModule"
        /** Module identifier used for persistence and registration. */
        const val MODULE_ID = "audio"
        /** Boolean module setting enabling/disabling transient audio focus ducking. */
        const val KEY_AUDIO_DUCKING = "audio_ducking"
        /** Boolean module setting enabling pre-rendered buffered TTS playback via MediaPlayer. */
        const val KEY_TTS_BUFFERED_PLAYBACK = "tts_buffered_playback"
        /** Boolean module setting extending popup auto-dismiss until TTS playback finishes. */
        const val KEY_EXTEND_DURATION_FOR_TTS = "extend_duration_for_tts"
        /** Integer module setting storing default sound volume in percent (`0..100`). */
        const val KEY_DEFAULT_VOLUME_PERCENT = "default_volume_percent"
        /** Step increment in percent for the default volume SeekBar. */
        const val VOLUME_STEP_PERCENT = 5
        /** Maximum volume in percent (`100`). */
        const val VOLUME_MAX_PERCENT = 100
        /** Default notification sound volume in percent (`100`, matching device volume). */
        const val DEFAULT_VOLUME_PERCENT = 100
        /** Default value for buffered TTS playback (`false` = direct low-latency streaming). */
        const val DEFAULT_TTS_BUFFERED_PLAYBACK = false
        /** SeekBar maximum progress (`0..20` mapping to `0..100%` in 5% steps). */
        const val VOLUME_SEEKBAR_MAX = VOLUME_MAX_PERCENT / VOLUME_STEP_PERCENT
        private const val AUDIO_MENU_PRIORITY = 76
    }

    override val id: String = MODULE_ID
    override val nameRes: Int = R.string.settings_module_audio
    override val descriptionRes: Int = R.string.settings_module_audio_desc
    override val supportedModes: List<ModuleMode> = listOf(ModuleMode.OFF, ModuleMode.ECO, ModuleMode.ON)
    override val defaultMode: ModuleMode = ModuleMode.ON
    override val isUserConfigurable: Boolean = true
    override val supportedRoutes: List<String> = emptyList()

    private var moduleContext: ModuleContext? = null
    private var engine: PopupAudioEngine? = null

    override fun onEnable(context: ModuleContext) {
        Log.d(TAG, "Audio module enabled")
        moduleContext = context
        val audioEngine = engine ?: engineFactory(context.androidContext).also { engine = it }
        if (context.settings.getModuleMode(id) == ModuleMode.ON) {
            audioEngine.warmUp()
        }
    }

    override fun onIdle() {
        engine?.releaseIdleTts()
    }

    override fun onDisable() {
        Log.d(TAG, "Audio module disabled")
        engine?.shutdown()
        engine = null
        moduleContext = null
    }

    override fun onModeToggled(context: Context, newMode: ModuleMode) {
        when (newMode) {
            ModuleMode.ECO -> engine?.releaseIdleTts()
            ModuleMode.ON -> engine?.warmUp()
            ModuleMode.OFF -> engine?.shutdown()
        }
    }

    override fun playForPopup(
        sound: String?,
        soundVolume: Float?,
        tts: String?,
        ttsLanguage: String?,
        onSessionFinished: (() -> Unit)?,
    ): Boolean {
        val ctx = moduleContext
        val audioEngine = engine
        if (ctx == null || audioEngine == null) return false
        val settings = ctx.settings
        val volumePercent = settings.getModuleSetting(id, KEY_DEFAULT_VOLUME_PERCENT, DEFAULT_VOLUME_PERCENT)
            .coerceIn(0, VOLUME_MAX_PERCENT)
        val config = AudioPlaybackConfig(
            duckingEnabled = settings.getModuleSetting(id, KEY_AUDIO_DUCKING, true),
            defaultVolume = volumePercent / VOLUME_MAX_PERCENT.toFloat(),
            ecoMode = settings.getModuleMode(id) == ModuleMode.ECO,
            bufferedTts = settings.getModuleSetting(id, KEY_TTS_BUFFERED_PLAYBACK, DEFAULT_TTS_BUFFERED_PLAYBACK),
        )
        return audioEngine.play(
            request = AudioPlaybackRequest(
                sound = sound,
                soundVolume = soundVolume,
                tts = tts,
                ttsLanguage = ttsLanguage,
            ),
            config = config,
            onSessionFinished = onSessionFinished,
        )
    }

    override fun shouldExtendPopupDuration(tts: String?, override: Boolean?): Boolean {
        val ctx = moduleContext
        return ctx != null &&
            !tts.isNullOrBlank() &&
            (override ?: ctx.settings.getModuleSetting(id, KEY_EXTEND_DURATION_FOR_TTS, true))
    }

    override fun stopAudio(): Boolean = engine?.stop() == true

    override fun getSettingsMetadata(): List<ModuleSettingDefinition> = listOf(
        ModuleSettingDefinition(
            key = KEY_EXTEND_DURATION_FOR_TTS,
            type = SettingType.BOOLEAN,
            labelRes = R.string.settings_audio_extend_duration_tts,
            descriptionRes = R.string.settings_audio_extend_duration_tts_desc,
            defaultValue = true,
        ),
        ModuleSettingDefinition(
            key = KEY_TTS_BUFFERED_PLAYBACK,
            type = SettingType.BOOLEAN,
            labelRes = R.string.settings_audio_buffered_tts,
            descriptionRes = R.string.settings_audio_buffered_tts_desc,
            defaultValue = DEFAULT_TTS_BUFFERED_PLAYBACK,
        ),
        ModuleSettingDefinition(
            key = KEY_AUDIO_DUCKING,
            type = SettingType.BOOLEAN,
            labelRes = R.string.settings_audio_ducking,
            descriptionRes = R.string.settings_audio_ducking_desc,
            defaultValue = true,
        ),
        ModuleSettingDefinition(
            key = "resource_mode",
            type = SettingType.STRING_SELECT,
            labelRes = R.string.settings_module_audio_resource_mode,
            descriptionRes = R.string.settings_module_audio_resource_mode_desc,
            defaultValue = "performance",
            options = mapOf(
                "eco" to R.string.settings_module_media_resource_mode_eco,
                "performance" to R.string.settings_module_media_resource_mode_performance,
            ),
            category = SettingCategory.PERFORMANCE,
        ),
    )

    override fun getSettingsMenu(): ModuleMenuDefinition = ModuleMenuDefinition(
        iconRes = R.drawable.ic_module_audio,
        labelRes = R.string.settings_module_audio,
        priority = AUDIO_MENU_PRIORITY,
        layoutRes = R.layout.submenu_audio,
    )

    override fun augmentState(state: MutableMap<String, Any?>) {
        state["audio"] = mapOf(
            "active" to (moduleContext != null),
            "ttsReady" to (engine?.isTtsReady == true),
        )
    }
}
