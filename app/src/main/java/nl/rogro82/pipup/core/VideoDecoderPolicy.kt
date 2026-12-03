package nl.rogro82.pipup.core

import android.os.Build
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Video decoder selection policy, chipset auto-detection, and runtime fallback classification
 * for Media3 ExoPlayer streams.
 *
 * Some Android TV SoCs (notably Amlogic) share a single video compositor layer between HDMI
 * input and hardware `MediaCodec` decoders, causing HDMI video to freeze when a popup closes.
 * This policy detects affected devices off the main thread, classifies software decoders and
 * decoder errors, and computes hardware stall watchdog timeouts.
 */
object VideoDecoderPolicy {

    /** Automatic mode: detects problematic chipsets/SDKs and falls back to software on failure or stall. */
    const val MODE_AUTO = "auto"

    /** Always forces software video decoding and never initializes a hardware video codec. */
    const val MODE_SOFTWARE = "software"

    /** Always uses the system default (hardware-first) decoder without auto-override or fallback. */
    const val MODE_HARDWARE = "hardware"

    /** Default global video decoder mode persisted in settings. */
    const val DEFAULT_MODE = MODE_AUTO

    /** Shortened stall timeout (ms) once ExoPlayer reaches `STATE_READY` without rendering a frame. */
    const val HARDWARE_READY_STALL_MS = 3_500L

    /** Reduced startup buffer (ms) used after a hardware failure/stall when no explicit `bufferMs` was set. */
    const val FALLBACK_BUFFER_MS = 500

    private const val TAG = "PiPup-VideoDecoder"
    private const val PRIME_WAIT_MS = 1_500L
    private const val DEFAULT_BUFFER_FALLBACK_MS = 2_500
    private const val STALL_GRACE_MS = 8_000L
    private const val STALL_FLOOR_MS = 10_000L

    private val SOFTWARE_DECODER_PREFIXES = listOf("c2.android.", "omx.google.", "c2.google.")

    private val DECODER_ERROR_CODES = setOf(
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_TIMEOUT,
    )

    private val primeStarted = AtomicBoolean(false)
    private val primeLatch = CountDownLatch(1)

    @Volatile
    private var cachedAutoSoftware: Boolean? = null

    /** Resolved decoder selection for a single video playback attempt. */
    data class Decision(
        val useSoftware: Boolean,
        val softwareOnly: Boolean,
        val allowRuntimeFallback: Boolean,
    ) {
        /**
         * Returns the [MediaCodecSelector] matching this decision.
         * Non-video MIME types (such as audio) always use [MediaCodecSelector.DEFAULT].
         */
        @UnstableApi
        fun selector(): MediaCodecSelector = when {
            softwareOnly -> SOFTWARE_ONLY_SELECTOR
            useSoftware -> SOFTWARE_FIRST_SELECTOR
            else -> MediaCodecSelector.DEFAULT
        }
    }

    /** Parses a video decoder mode string (`"auto"`, `"software"`, `"hardware"`), or null if invalid. */
    fun parseMode(raw: String?): String? = when (raw?.trim()?.lowercase()) {
        MODE_AUTO -> MODE_AUTO
        MODE_SOFTWARE -> MODE_SOFTWARE
        MODE_HARDWARE -> MODE_HARDWARE
        else -> null
    }

    /** Maps a persisted decoder mode setting to a tri-state `softwareDecoder` override (`null` for auto). */
    fun settingToOverride(mode: String?): Boolean? = when (parseMode(mode)) {
        MODE_SOFTWARE -> true
        MODE_HARDWARE -> false
        else -> null
    }

    /**
     * Resolves decoder behavior for a video playback attempt given the effective [softwareDecoder]
     * override (`true` = force software, `false` = force hardware, `null` = auto), whether this
     * attempt is already a runtime [fallbackAttempt], and whether the device triggers [autoSoftware].
     */
    fun resolveDecision(
        softwareDecoder: Boolean?,
        fallbackAttempt: Boolean,
        autoSoftware: Boolean,
    ): Decision = when {
        fallbackAttempt || softwareDecoder == true -> Decision(
            useSoftware = true,
            softwareOnly = true,
            allowRuntimeFallback = false,
        )
        softwareDecoder == false -> Decision(
            useSoftware = false,
            softwareOnly = false,
            allowRuntimeFallback = false,
        )
        autoSoftware -> Decision(
            useSoftware = true,
            softwareOnly = false,
            allowRuntimeFallback = false,
        )
        else -> Decision(
            useSoftware = false,
            softwareOnly = false,
            allowRuntimeFallback = true,
        )
    }

    /**
     * Pure decision rule for automatic software decoding: returns `true` on Android < 8 (API 26)
     * or when any available H.264 decoder name identifies an Amlogic hardware codec.
     */
    fun shouldAutoUseSoftware(sdkInt: Int, h264DecoderNames: List<String>): Boolean =
        sdkInt < Build.VERSION_CODES.O ||
            h264DecoderNames.any { it.contains("amlogic", ignoreCase = true) }

    /** Returns `true` when [name] matches a known Android/Google software MediaCodec decoder. */
    fun isSoftwareDecoderName(name: String): Boolean {
        val lower = name.lowercase()
        return SOFTWARE_DECODER_PREFIXES.any { lower.startsWith(it) } || lower.contains(".sw.")
    }

    /**
     * Returns `true` when an ExoPlayer failure with [errorCode] and optional [causeClassName]
     * indicates a video decoder error eligible for software fallback.
     */
    fun isVideoDecoderError(errorCode: Int, causeClassName: String?): Boolean {
        val isDecoderCode = errorCode in DECODER_ERROR_CODES
        val isCodecCause = causeClassName?.contains("MediaCodec") == true ||
            causeClassName?.contains("Decoder") == true
        return isDecoderCode || isCodecCause
    }

    /**
     * Computes the hardware decoder stall watchdog timeout in milliseconds for an optional
     * stream [bufferMs], guaranteeing a minimum floor of 10 seconds plus buffer headroom.
     */
    fun hardwareStallTimeoutMs(bufferMs: Int?): Long =
        maxOf(STALL_FLOOR_MS, (bufferMs ?: DEFAULT_BUFFER_FALLBACK_MS).toLong() + STALL_GRACE_MS)

    /**
     * Queries the H.264 decoder list once on a background daemon thread so [autoSoftware]
     * never stalls the main thread on slow TV SoCs.
     */
    @OptIn(UnstableApi::class)
    fun prime() {
        if (!primeStarted.compareAndSet(false, true)) return
        Thread(
            {
                cachedAutoSoftware = try {
                    val names = MediaCodecUtil
                        .getDecoderInfos(MimeTypes.VIDEO_H264, false, false)
                        .map { it.name }
                    val result = shouldAutoUseSoftware(Build.VERSION.SDK_INT, names)
                    Log.d(
                        TAG,
                        "Primed decoder policy: sdk=${Build.VERSION.SDK_INT}, autoSoftware=$result, h264=$names",
                    )
                    result
                } catch (e: MediaCodecUtil.DecoderQueryException) {
                    Log.w(TAG, "Decoder query failed during priming; using SDK fallback", e)
                    shouldAutoUseSoftware(Build.VERSION.SDK_INT, emptyList())
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "MediaCodecList unavailable during priming; using SDK fallback", e)
                    shouldAutoUseSoftware(Build.VERSION.SDK_INT, emptyList())
                } finally {
                    primeLatch.countDown()
                }
            },
            "pipup-decoder-prime",
        ).apply { isDaemon = true }.start()
    }

    /**
     * Returns whether automatic mode should prefer software decoding on this device.
     * Waits up to 1.5 seconds for background priming before falling back to SDK-based detection.
     */
    fun autoSoftware(): Boolean {
        val cached = cachedAutoSoftware
        if (cached != null) return cached
        prime()
        try {
            primeLatch.await(PRIME_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return cachedAutoSoftware ?: shouldAutoUseSoftware(Build.VERSION.SDK_INT, emptyList())
    }

    @UnstableApi
    private fun isSoftwareCodec(info: MediaCodecInfo): Boolean =
        info.softwareOnly || isSoftwareDecoderName(info.name)

    @UnstableApi
    private val SOFTWARE_FIRST_SELECTOR = MediaCodecSelector { mimeType, requiresSecure, requiresTunneling ->
        val all = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, requiresSecure, requiresTunneling)
        if (!MimeTypes.isVideo(mimeType)) {
            all
        } else {
            val parts = all.partition { isSoftwareCodec(it) }
            parts.first + parts.second
        }
    }

    @UnstableApi
    private val SOFTWARE_ONLY_SELECTOR = MediaCodecSelector { mimeType, requiresSecure, requiresTunneling ->
        val all = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, requiresSecure, requiresTunneling)
        if (!MimeTypes.isVideo(mimeType)) {
            all
        } else {
            all.filter { isSoftwareCodec(it) }
        }
    }
}
