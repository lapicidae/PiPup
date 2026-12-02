package nl.rogro82.pipup.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import nl.rogro82.pipup.AppSettings
import nl.rogro82.pipup.PopupProps
import nl.rogro82.pipup.R
import nl.rogro82.pipup.core.PiPupModule
import nl.rogro82.pipup.core.PopupAudioProvider
import nl.rogro82.pipup.core.modules.AudioModule
import nl.rogro82.pipup.service.PipUpService
import nl.rogro82.pipup.showToast
import java.util.Locale

/**
 * Parses the Android `tts_default_locale` secure setting (comma-separated `package:locale` entries)
 * and returns the [Locale] configured for [enginePackage], or `null` if unset / system default.
 */
internal fun parseSystemTtsLocale(rawDefaultLocales: String?, enginePackage: String?): Locale? {
    val entries = rawDefaultLocales
        ?.split(',')
        ?.mapNotNull { entry ->
            val sep = entry.indexOf(':')
            if (sep <= 0) null else entry.substring(0, sep).trim() to entry.substring(sep + 1).trim()
        }
        .orEmpty()
    val localeToken = entries.firstOrNull { (pkg, _) ->
        enginePackage != null && pkg == enginePackage
    }?.second ?: entries.firstOrNull()?.second
    val normalized = localeToken?.takeIf { it.isNotEmpty() }?.replace('_', '-') ?: return null
    return Locale.forLanguageTag(normalized).takeIf { it.language.isNotEmpty() }
}

private fun buildTtsSampleTextIntent(context: android.content.Context): Intent {
    val enginePkg = runCatching {
        Settings.Secure.getString(context.contentResolver, "tts_default_synth")
    }.getOrNull()?.takeIf { it.isNotBlank() }
    val rawLocales = runCatching {
        Settings.Secure.getString(context.contentResolver, "tts_default_locale")
    }.getOrNull()
    val locale = parseSystemTtsLocale(rawLocales, enginePkg) ?: Locale.getDefault()

    return Intent(TextToSpeech.Engine.ACTION_GET_SAMPLE_TEXT).apply {
        if (enginePkg != null) setPackage(enginePkg)
        putExtra("language", locale.language)
        putExtra("country", locale.country)
        putExtra("variant", locale.variant)
    }
}

private fun speakTtsSample(provider: PopupAudioProvider, text: String) {
    provider.playForPopup(sound = null, soundVolume = null, tts = text, ttsLanguage = null)
}

/**
 * Specialized submenu for [AudioModule].
 * Groups settings into Notification Sound, Text-to-Speech (TTS), and General cards,
 * with on-TV test triggers and a shortcut to Android System TTS Settings.
 */
@OptIn(UnstableApi::class)
class AudioSubmenu(
    activity: SettingsActivity,
    settings: AppSettings,
    private val module: PiPupModule,
    onPreviewUpdate: (Boolean) -> Unit,
    previewContainer: ViewGroup,
) : SubmenuBase(activity, settings, onPreviewUpdate, previewContainer as FrameLayout) {

    private var activeSampleLauncher: ActivityResultLauncher<Intent>? = null

    override fun onBind(root: View) {
        val rootContainer = root.findViewById<LinearLayout>(R.id.module_settings_container) ?: return
        rootContainer.removeAllViews()

        val content = LayoutInflater.from(context).inflate(R.layout.submenu_audio, rootContainer, false)
        rootContainer.addView(content)

        renderToggleMetadata(content)
        bindVolumeSeekBar(content)
        bindActionButtons(content)

        settingsActivity?.setupSubmenuFocus()
    }

    override fun onBackPress(): Boolean {
        clearSampleLauncher()
        return super.onBackPress()
    }

    private fun renderToggleMetadata(content: View) {
        val ttsContainer = content.findViewById<LinearLayout>(R.id.audio_tts_toggles_container)
        val generalContainer = content.findViewById<LinearLayout>(R.id.audio_general_toggles_container)
        module.getSettingsMetadata()
            .filter { it.category == null }
            .forEach { def ->
                val target = if (def.key in TTS_SETTING_KEYS) ttsContainer else generalContainer
                if (target != null) {
                    renderSetting(target, module, def)
                }
            }
    }

    private fun bindVolumeSeekBar(content: View) {
        val savedPercent = settings.getModuleSetting(
            module.id,
            AudioModule.KEY_DEFAULT_VOLUME_PERCENT,
            AudioModule.DEFAULT_VOLUME_PERCENT,
        ).coerceIn(0, AudioModule.VOLUME_MAX_PERCENT)
        val initialProgress = (savedPercent / AudioModule.VOLUME_STEP_PERCENT)
            .coerceIn(0, AudioModule.VOLUME_SEEKBAR_MAX)

        setupSeekBar(
            root = content,
            resId = R.id.seekbar_audio_default_volume,
            valueResId = R.id.text_audio_default_volume_value,
            initialValue = initialProgress,
            max = AudioModule.VOLUME_SEEKBAR_MAX,
        ) { progress ->
            val percent = (progress * AudioModule.VOLUME_STEP_PERCENT)
                .coerceIn(0, AudioModule.VOLUME_MAX_PERCENT)
            settings.setModuleSetting(module.id, AudioModule.KEY_DEFAULT_VOLUME_PERCENT, percent)
        }
    }

    private fun bindActionButtons(content: View) {
        val focusListener = View.OnFocusChangeListener { v, f -> if (f) updatePreviewPosition(v) }
        content.findViewById<Button>(R.id.btn_test_audio_sound)?.apply {
            setOnClickListener { triggerSoundTest() }
            onFocusChangeListener = focusListener
        }
        content.findViewById<Button>(R.id.btn_test_audio_tts)?.apply {
            setOnClickListener { triggerTtsTest() }
            onFocusChangeListener = focusListener
        }
        content.findViewById<Button>(R.id.btn_open_tts_settings)?.apply {
            setOnClickListener { openSystemTtsSettings() }
            onFocusChangeListener = focusListener
        }
    }

    private fun triggerSoundTest() {
        val provider = resolveAudioProvider() ?: return
        provider.playForPopup(
            sound = PopupProps.SOUND_DEFAULT,
            soundVolume = null,
            tts = null,
            ttsLanguage = null,
        )
    }

    private fun triggerTtsTest() {
        val provider = resolveAudioProvider() ?: return
        val fallbackText = context.getString(R.string.settings_audio_test_tts_sample)
        val registry = settingsActivity?.activityResultRegistry
        if (registry == null) {
            speakTtsSample(provider, fallbackText)
        } else {
            clearSampleLauncher()
            val launcher = registry.register(
                TTS_SAMPLE_RESULT_KEY,
                ActivityResultContracts.StartActivityForResult(),
            ) { result ->
                clearSampleLauncher()
                val sampleText = result.data
                    ?.getStringExtra(TextToSpeech.Engine.EXTRA_SAMPLE_TEXT)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: fallbackText
                speakTtsSample(provider, sampleText)
            }
            activeSampleLauncher = launcher

            val intent = buildTtsSampleTextIntent(context)
            try {
                launcher.launch(intent)
            } catch (ex: ActivityNotFoundException) {
                clearSampleLauncher()
                Log.d(TAG, "GET_SAMPLE_TEXT unavailable: ${ex.message}")
                speakTtsSample(provider, fallbackText)
            } catch (ex: SecurityException) {
                clearSampleLauncher()
                Log.w(TAG, "GET_SAMPLE_TEXT blocked: ${ex.message}")
                speakTtsSample(provider, fallbackText)
            }
        }
    }

    private fun clearSampleLauncher() {
        activeSampleLauncher?.unregister()
        activeSampleLauncher = null
    }

    private fun openSystemTtsSettings() {
        val launched = TTS_SETTINGS_ACTIONS.any { action ->
            try {
                context.startActivity(Intent(action))
                true
            } catch (ex: ActivityNotFoundException) {
                Log.d(TAG, "TTS settings action $action not found: ${ex.message}")
                false
            } catch (ex: SecurityException) {
                Log.w(TAG, "TTS settings action $action blocked: ${ex.message}")
                false
            }
        }
        if (!launched) {
            context.showToast(context.getString(R.string.settings_audio_tts_settings_unavailable_toast))
        }
    }

    private fun resolveAudioProvider(): PopupAudioProvider? {
        val provider = PipUpService.getInstance()?.moduleManager?.getActiveCapability<PopupAudioProvider>()
        if (provider == null) {
            context.showToast(context.getString(R.string.settings_audio_service_unavailable_toast))
        }
        return provider
    }

    private companion object {
        private const val TAG = "AudioSubmenu"
        private const val TTS_SAMPLE_RESULT_KEY = "pipup_tts_sample_text"
        private const val ACTION_TV_TTS_SETTINGS = "android.settings.TTS_SETTINGS"
        private const val ACTION_AOSP_TTS_SETTINGS = "com.android.settings.TTS_SETTINGS"
        private val TTS_SETTING_KEYS = setOf(
            AudioModule.KEY_EXTEND_DURATION_FOR_TTS,
            AudioModule.KEY_TTS_BUFFERED_PLAYBACK,
        )
        private val TTS_SETTINGS_ACTIONS = listOf(
            ACTION_TV_TTS_SETTINGS,
            ACTION_AOSP_TTS_SETTINGS,
            Settings.ACTION_ACCESSIBILITY_SETTINGS,
        )
    }
}
