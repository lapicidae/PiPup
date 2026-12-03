package nl.rogro82.pipup.core.modules

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.core.net.toUri
import nl.rogro82.pipup.PopupProps
import nl.rogro82.pipup.R
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private val NOTIFICATION_AUDIO_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
    .build()

private val TTS_AUDIO_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
    .build()

private inline fun ignoreErrors(block: () -> Unit) {
    try {
        block()
    } catch (_: Exception) {
        // Best-effort OEM audio/TTS cleanup or configuration.
    }
}

private fun applyTtsLanguageOrSystemDefault(engine: TextToSpeech, language: String?) {
    if (language != null) {
        ignoreErrors { engine.language = Locale.forLanguageTag(language) }
    } else {
        ignoreErrors {
            val systemDefault = engine.defaultVoice
            if (systemDefault != null && engine.voice != systemDefault) {
                engine.voice = systemDefault
            }
        }
    }
}

private const val TTS_UTTERANCE_PREFIX = "pipup-tts-"
private const val TTS_TEMP_FILE_SUFFIX = ".wav"
private const val TTS_COMPLETION_WATCHDOG_MS = 30_000L

private fun cleanupStaleTtsCacheFiles(cacheDir: File, keep: File?) {
    ignoreErrors {
        cacheDir.listFiles { file ->
            file.name.startsWith(TTS_UTTERANCE_PREFIX) && file.name.endsWith(TTS_TEMP_FILE_SUFFIX)
        }?.forEach { stale ->
            if (stale != keep) {
                stale.delete()
            }
        }
    }
}

private fun deleteFileQuietly(file: File?) {
    if (file != null) {
        ignoreErrors { if (file.exists()) file.delete() }
    }
}

private fun Handler.rearmTtsWatchdog(runnable: Runnable) {
    removeCallbacks(runnable)
    postDelayed(runnable, TTS_COMPLETION_WATCHDOG_MS)
}

/**
 * Shared one-shot [MediaPlayer] wrapper with safe async preparation, single completion callback,
 * and immediate resource release on completion, error, or stop.
 */
private class OneShotMediaPlayer(private val logTag: String) {

    private var player: MediaPlayer? = null

    fun play(
        attributes: AudioAttributes,
        volume: Float,
        configureSource: (MediaPlayer) -> Unit,
        onFinished: () -> Unit,
    ) {
        release()
        val mp = MediaPlayer()
        player = mp
        val finished = AtomicBoolean(false)
        val notifyOnce = {
            if (finished.compareAndSet(false, true)) {
                if (player === mp) {
                    release()
                } else {
                    ignoreErrors { mp.release() }
                }
                onFinished()
            }
        }

        try {
            mp.setAudioAttributes(attributes)
            configureSource(mp)
            mp.setVolume(volume, volume)
            mp.setOnPreparedListener { prepared ->
                if (player === prepared) {
                    prepared.start()
                }
            }
            mp.setOnCompletionListener { notifyOnce() }
            mp.setOnErrorListener { _, what, extra ->
                Log.w(logTag, "Audio playback error ($what/$extra)")
                notifyOnce()
                true
            }
            mp.prepareAsync()
        } catch (ex: IOException) {
            Log.w(logTag, "Cannot play audio: ${ex.message}")
            notifyOnce()
        } catch (ex: IllegalArgumentException) {
            Log.w(logTag, "Invalid audio source: ${ex.message}")
            notifyOnce()
        } catch (ex: SecurityException) {
            Log.w(logTag, "Permission denied for audio: ${ex.message}")
            notifyOnce()
        } catch (ex: IllegalStateException) {
            Log.w(logTag, "MediaPlayer state error: ${ex.message}")
            notifyOnce()
        }
    }

    fun release() {
        val current = player ?: return
        player = null
        ignoreErrors { current.stop() }
        ignoreErrors { current.release() }
    }
}

/**
 * Android [AudioManager] transient ducking focus handle (`minSdk 26`).
 */
internal class AndroidAudioFocusHandle(context: Context) : AudioFocusHandle {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var activeRequest: AudioFocusRequest? = null

    @Synchronized
    override fun request() {
        val am = audioManager ?: return
        if (activeRequest != null) return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(NOTIFICATION_AUDIO_ATTRIBUTES)
            .build()
        activeRequest = req
        am.requestAudioFocus(req)
    }

    @Synchronized
    override fun abandon() {
        val req = activeRequest ?: return
        activeRequest = null
        audioManager?.abandonAudioFocusRequest(req)
    }
}

/**
 * Android [MediaPlayer] backend for playing either the bundled chime (`"default"`)
 * or an external audio URL/URI with immediate release on completion or failure.
 */
internal class AndroidSoundBackend(
    private val context: Context,
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
) : SoundBackend {

    companion object {
        private const val TAG = "PiPupSound"
    }

    private val mediaPlayer = OneShotMediaPlayer(TAG)

    override fun play(sound: String, volume: Float, onFinished: () -> Unit) {
        mainHandler.post {
            mediaPlayer.play(
                attributes = NOTIFICATION_AUDIO_ATTRIBUTES,
                volume = volume,
                configureSource = { mp -> setMediaDataSource(mp, sound) },
                onFinished = onFinished,
            )
        }
    }

    override fun stop() {
        mainHandler.post { mediaPlayer.release() }
    }

    private fun setMediaDataSource(mp: MediaPlayer, sound: String) {
        if (sound.equals(PopupProps.SOUND_DEFAULT, ignoreCase = true)) {
            context.resources.openRawResourceFd(R.raw.chime).use { afd ->
                mp.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            }
        } else {
            mp.setDataSource(context, sound.toUri())
        }
    }
}

/**
 * Android [TextToSpeech] backend with strict lazy initialization, optional buffered
 * playback via [MediaPlayer] (with automatic fallback to direct streaming), utterance
 * completion tracking, and a safety watchdog for OEM TTS engines.
 */
internal class AndroidTtsBackend(
    private val context: Context,
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
) : TtsBackend {

    companion object {
        private const val TAG = "PiPupTts"
    }

    private data class PendingSpeech(
        val text: String,
        val language: String?,
        val buffered: Boolean,
        val onFinished: () -> Unit,
    )

    private val utteranceSeq = AtomicLong(0)
    private val bufferedPlayer = OneShotMediaPlayer(TAG)
    private var tts: TextToSpeech? = null
    @Volatile
    private var ready: Boolean = false
    private var pending: PendingSpeech? = null
    private var activeUtteranceId: String? = null
    private var activeCallback: (() -> Unit)? = null
    private var activeBuffered: Boolean = false
    private var activeTempFile: File? = null

    private val completionWatchdog = Runnable {
        Log.w(TAG, "TTS completion watchdog fired; releasing active session")
        completeActiveUtterance(activeUtteranceId)
    }

    override val isReady: Boolean
        get() = ready

    override fun warmUp() {
        mainHandler.post { ensureInitialized() }
    }

    override fun speak(text: String, language: String?, buffered: Boolean, onFinished: () -> Unit) {
        mainHandler.post {
            mainHandler.removeCallbacks(completionWatchdog)
            if (ready && tts != null) {
                speakNow(text, language, buffered, onFinished)
            } else {
                pending = PendingSpeech(text, language, buffered, onFinished)
                ensureInitialized()
            }
        }
    }

    override fun stop() {
        mainHandler.post {
            clearActiveSession()
            ignoreErrors { tts?.stop() }
        }
    }

    override fun shutdown() {
        mainHandler.post {
            clearActiveSession()
            ready = false
            val engine = tts ?: return@post
            tts = null
            ignoreErrors { engine.stop() }
            ignoreErrors { engine.shutdown() }
            Log.d(TAG, "TTS engine released")
        }
    }

    private fun ensureInitialized() {
        if (tts != null) return
        cleanupStaleTtsCacheFiles(context.cacheDir, activeTempFile)
        try {
            val engine = TextToSpeech(context.applicationContext) { status ->
                mainHandler.post { onTtsInitResult(status) }
            }
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    // Nothing needed on start; watchdog is already armed.
                }

                override fun onDone(utteranceId: String?) {
                    mainHandler.post { onUtteranceDone(utteranceId) }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    mainHandler.post { completeActiveUtterance(utteranceId) }
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    Log.w(TAG, "TTS synthesis error ($errorCode) for utterance $utteranceId")
                    mainHandler.post { completeActiveUtterance(utteranceId) }
                }
            })
            tts = engine
        } catch (ex: SecurityException) {
            Log.e(TAG, "TTS unavailable: ${ex.message}")
            pending.also { pending = null }?.onFinished?.invoke()
        } catch (ex: IllegalArgumentException) {
            Log.e(TAG, "TTS initialization failed: ${ex.message}")
            pending.also { pending = null }?.onFinished?.invoke()
        }
    }

    private fun onTtsInitResult(status: Int) {
        val engine = tts ?: return
        ready = status == TextToSpeech.SUCCESS
        if (!ready) {
            Log.e(TAG, "TTS init failed (status=$status)")
            val failedPending = pending
            clearActiveSession()
            tts = null
            ignoreErrors { engine.stop() }
            ignoreErrors { engine.shutdown() }
            failedPending?.onFinished?.invoke()
            return
        }
        ignoreErrors { engine.setAudioAttributes(TTS_AUDIO_ATTRIBUTES) }
        val queued = pending
        pending = null
        if (queued != null) {
            speakNow(queued.text, queued.language, queued.buffered, queued.onFinished)
        }
    }

    private fun speakNow(text: String, language: String?, buffered: Boolean, onFinished: () -> Unit) {
        val engine = tts ?: run {
            onFinished()
            return
        }
        bufferedPlayer.release()
        deleteFileQuietly(activeTempFile.also { activeTempFile = null })
        val utteranceId = "$TTS_UTTERANCE_PREFIX${utteranceSeq.incrementAndGet()}"
        activeUtteranceId = utteranceId
        activeCallback = onFinished
        applyTtsLanguageOrSystemDefault(engine, language)

        val synthesized = if (buffered) {
            val tempFile = File(context.cacheDir, "$utteranceId$TTS_TEMP_FILE_SUFFIX")
            activeTempFile = tempFile
            activeBuffered = true
            val res = runCatching {
                engine.synthesizeToFile(text, null, tempFile, utteranceId)
            }.getOrDefault(TextToSpeech.ERROR)
            if (res == TextToSpeech.SUCCESS) {
                true
            } else {
                Log.w(TAG, "TTS synthesizeToFile returned ERROR; falling back to direct speak")
                deleteFileQuietly(activeTempFile.also { activeTempFile = null })
                activeBuffered = false
                false
            }
        } else {
            activeBuffered = false
            false
        }

        val started = synthesized || runCatching {
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId) == TextToSpeech.SUCCESS
        }.getOrDefault(false)

        if (!started) {
            Log.w(TAG, "TextToSpeech.speak returned ERROR")
            completeActiveUtterance(utteranceId)
        } else {
            mainHandler.rearmTtsWatchdog(completionWatchdog)
        }
    }

    private fun onUtteranceDone(utteranceId: String?) {
        if (utteranceId == null || utteranceId != activeUtteranceId) return
        val file = activeTempFile.takeIf { activeBuffered }
        if (file != null && file.exists() && file.length() > 0L) {
            mainHandler.rearmTtsWatchdog(completionWatchdog)
            bufferedPlayer.play(
                attributes = TTS_AUDIO_ATTRIBUTES,
                volume = PopupProps.SOUND_VOLUME_MAX,
                configureSource = { mp -> mp.setDataSource(file.absolutePath) },
                onFinished = { completeActiveUtterance(utteranceId) },
            )
        } else {
            if (activeBuffered) {
                Log.w(TAG, "Synthesized TTS file missing or empty")
            }
            completeActiveUtterance(utteranceId)
        }
    }

    private fun completeActiveUtterance(utteranceId: String?) {
        if (utteranceId == null || utteranceId != activeUtteranceId) return
        val callback = activeCallback
        clearActiveSession()
        callback?.invoke()
    }

    private fun clearActiveSession() {
        mainHandler.removeCallbacks(completionWatchdog)
        pending = null
        activeUtteranceId = null
        activeCallback = null
        activeBuffered = false
        bufferedPlayer.release()
        deleteFileQuietly(activeTempFile.also { activeTempFile = null })
    }
}
