package nl.rogro82.pipup.core.modules

import nl.rogro82.pipup.PopupProps

/**
 * Payload parameters describing optional audio and speech output for a popup.
 */
data class AudioPlaybackRequest(
    val sound: String?,
    val soundVolume: Float?,
    val tts: String?,
    val ttsLanguage: String?,
)

/**
 * Effective runtime configuration derived from [AudioModule] settings and mode.
 */
data class AudioPlaybackConfig(
    val duckingEnabled: Boolean,
    val defaultVolume: Float,
    val ecoMode: Boolean,
    val bufferedTts: Boolean = AudioModule.DEFAULT_TTS_BUFFERED_PLAYBACK,
)

/**
 * Abstraction for transient audio focus ducking, allowing deterministic unit testing.
 */
interface AudioFocusHandle {
    /** Requests transient ducking audio focus. */
    fun request()

    /** Releases previously requested audio focus if held. */
    fun abandon()
}

/**
 * Abstraction for one-shot popup notification sound playback.
 */
interface SoundBackend {
    /** Plays [sound] at relative [volume] (`0f..1f`) and invokes [onFinished] once on completion or failure. */
    fun play(sound: String, volume: Float, onFinished: () -> Unit)

    /** Stops and releases any active sound player immediately. */
    fun stop()
}

/**
 * Abstraction for on-demand Text-to-Speech synthesis with explicit lifecycle control.
 */
interface TtsBackend {
    /** Whether the underlying TTS engine is currently initialized and ready. */
    val isReady: Boolean

    /** Initializes the TTS engine proactively (used in Performance / `ON` mode). */
    fun warmUp()

    /**
     * Speaks [text] in optional BCP-47 [language], invoking [onFinished] once on completion or failure.
     * When [buffered] is true, implementations may pre-render speech before playback to avoid underruns.
     */
    fun speak(
        text: String,
        language: String?,
        buffered: Boolean = AudioModule.DEFAULT_TTS_BUFFERED_PLAYBACK,
        onFinished: () -> Unit,
    )

    /** Stops any ongoing speech without tearing down the engine. */
    fun stop()

    /** Stops speech and completely releases the TTS engine process to reclaim RAM. */
    fun shutdown()
}

/**
 * Coordinates popup notification sounds, Text-to-Speech, transient audio focus ducking,
 * and Eco-mode engine teardown.
 *
 * When a popup requests both `sound` and `tts`, the sound plays first and TTS speaks
 * immediately after under a single audio-focus session to avoid overlap and double ducking.
 */
class PopupAudioEngine(
    private val focus: AudioFocusHandle,
    private val soundBackend: SoundBackend,
    private val ttsBackend: TtsBackend,
) {
    private var generation: Long = 0L
    private var isActiveSession: Boolean = false
    private var activeSessionCallback: (() -> Unit)? = null

    /** Whether the underlying TTS engine is currently initialized and ready. */
    val isTtsReady: Boolean
        get() = ttsBackend.isReady

    /**
     * Plays the resolved notification sound and/or TTS utterance according to [config].
     *
     * @param request Popup audio/TTS payload fields to evaluate.
     * @param config Effective runtime audio module configuration and mode.
     * @param onSessionFinished Optional callback invoked once when this session completes,
     *   is superseded by a newer session, or is stopped.
     * @return `true` if a playback session was started (meaning [onSessionFinished] will be invoked).
     */
    fun play(
        request: AudioPlaybackRequest,
        config: AudioPlaybackConfig,
        onSessionFinished: (() -> Unit)? = null,
    ): Boolean {
        val effectiveVolume = (request.soundVolume ?: config.defaultVolume)
            .coerceIn(PopupProps.SOUND_VOLUME_MIN, PopupProps.SOUND_VOLUME_MAX)
        val effectiveSound = request.sound?.trim()
            ?.takeIf { it.isNotEmpty() && effectiveVolume > 0f }
        val effectiveTts = request.tts?.trim()
            ?.takeIf { it.isNotEmpty() }

        if (effectiveSound == null && effectiveTts == null) return false

        val gen: Long
        val supersededCallback: (() -> Unit)?
        synchronized(this) {
            gen = ++generation
            supersededCallback = activeSessionCallback
            activeSessionCallback = onSessionFinished
            soundBackend.stop()
            ttsBackend.stop()
            isActiveSession = true

            if (config.duckingEnabled) {
                focus.request()
            } else {
                focus.abandon()
            }
        }
        supersededCallback?.invoke()

        if (effectiveSound != null) {
            soundBackend.play(effectiveSound, effectiveVolume) {
                onSoundFinished(gen, effectiveTts, request.ttsLanguage, config.bufferedTts, config.ecoMode)
            }
        } else if (effectiveTts != null) {
            speakForGeneration(gen, effectiveTts, request.ttsLanguage, config.bufferedTts, config.ecoMode)
        }
        return true
    }

    /** Proactively initializes the TTS engine (Performance / `ON` mode). */
    @Synchronized
    fun warmUp() {
        ttsBackend.warmUp()
    }

    /** Releases the TTS engine when no playback session is currently active (Eco idle cleanup). */
    @Synchronized
    fun releaseIdleTts() {
        if (!isActiveSession) {
            ttsBackend.shutdown()
        }
    }

    /**
     * Immediately stops any active sound or speech output and abandons audio focus.
     *
     * @return `true` if an active audio/TTS session was stopped, `false` if already idle.
     */
    fun stop(): Boolean {
        val wasActive: Boolean
        val callback: (() -> Unit)?
        synchronized(this) {
            wasActive = isActiveSession
            generation++
            isActiveSession = false
            callback = activeSessionCallback
            activeSessionCallback = null
            soundBackend.stop()
            ttsBackend.stop()
            focus.abandon()
        }
        callback?.invoke()
        return wasActive
    }

    /** Stops all audio, shuts down the TTS engine, and releases audio focus. */
    fun shutdown() {
        val callback: (() -> Unit)?
        synchronized(this) {
            generation++
            isActiveSession = false
            callback = activeSessionCallback
            activeSessionCallback = null
            soundBackend.stop()
            ttsBackend.shutdown()
            focus.abandon()
        }
        callback?.invoke()
    }

    private fun onSoundFinished(
        gen: Long,
        chainedTts: String?,
        ttsLanguage: String?,
        bufferedTts: Boolean,
        ecoMode: Boolean,
    ) {
        val stillActive = synchronized(this) { gen == generation }
        if (!stillActive) return
        if (chainedTts != null) {
            speakForGeneration(gen, chainedTts, ttsLanguage, bufferedTts, ecoMode)
        } else {
            finishSession(gen, releaseTts = false)
        }
    }

    private fun speakForGeneration(
        gen: Long,
        text: String,
        language: String?,
        bufferedTts: Boolean,
        ecoMode: Boolean,
    ) {
        ttsBackend.speak(text, language, bufferedTts) {
            finishSession(gen, releaseTts = ecoMode)
        }
    }

    private fun finishSession(gen: Long, releaseTts: Boolean) {
        val callback: (() -> Unit)?
        synchronized(this) {
            if (gen != generation) return
            isActiveSession = false
            callback = activeSessionCallback
            activeSessionCallback = null
            focus.abandon()
            if (releaseTts) {
                ttsBackend.shutdown()
            }
        }
        callback?.invoke()
    }
}
