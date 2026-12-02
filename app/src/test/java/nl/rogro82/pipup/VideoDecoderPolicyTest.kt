package nl.rogro82.pipup

import android.media.MediaCodec
import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import nl.rogro82.pipup.core.VideoDecoderPolicy
import nl.rogro82.pipup.core.VideoDecoderPolicy.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for [VideoDecoderPolicy] decoder selection, error classification, and stall timeouts. */
class VideoDecoderPolicyTest {

    @Test
    fun testParseModeAndSettingOverride() {
        assertEquals(VideoDecoderPolicy.MODE_AUTO, VideoDecoderPolicy.parseMode("auto"))
        assertEquals(VideoDecoderPolicy.MODE_SOFTWARE, VideoDecoderPolicy.parseMode(" SOFTWARE "))
        assertEquals(VideoDecoderPolicy.MODE_HARDWARE, VideoDecoderPolicy.parseMode("Hardware"))
        assertNull(VideoDecoderPolicy.parseMode("invalid"))
        assertNull(VideoDecoderPolicy.parseMode(null))

        assertNull(VideoDecoderPolicy.settingToOverride(VideoDecoderPolicy.MODE_AUTO))
        assertEquals(true, VideoDecoderPolicy.settingToOverride(VideoDecoderPolicy.MODE_SOFTWARE))
        assertEquals(false, VideoDecoderPolicy.settingToOverride(VideoDecoderPolicy.MODE_HARDWARE))
        assertNull(VideoDecoderPolicy.settingToOverride("unknown"))
    }

    @Test
    fun testIsSoftwareDecoderName() {
        assertTrue(VideoDecoderPolicy.isSoftwareDecoderName("c2.android.avc.decoder"))
        assertTrue(VideoDecoderPolicy.isSoftwareDecoderName("OMX.google.h264.decoder"))
        assertTrue(VideoDecoderPolicy.isSoftwareDecoderName("c2.google.hevc.decoder"))
        assertTrue(VideoDecoderPolicy.isSoftwareDecoderName("OMX.vendor.avc.sw.decoder"))

        assertFalse(VideoDecoderPolicy.isSoftwareDecoderName("OMX.amlogic.avc.decoder.awesome"))
        assertFalse(VideoDecoderPolicy.isSoftwareDecoderName("OMX.MTK.VIDEO.DECODER.AVC"))
        assertFalse(VideoDecoderPolicy.isSoftwareDecoderName("c2.qti.avc.decoder"))
    }

    @Test
    fun testShouldAutoUseSoftware() {
        // Android < 8 (API 26) always uses software
        assertTrue(VideoDecoderPolicy.shouldAutoUseSoftware(23, listOf("OMX.MTK.VIDEO.DECODER.AVC")))
        assertTrue(VideoDecoderPolicy.shouldAutoUseSoftware(25, emptyList()))

        // Android 8+ with Amlogic codec uses software
        assertTrue(
            VideoDecoderPolicy.shouldAutoUseSoftware(
                28,
                listOf("OMX.amlogic.avc.decoder.awesome", "OMX.google.h264.decoder"),
            ),
        )
        assertTrue(VideoDecoderPolicy.shouldAutoUseSoftware(33, listOf("c2.AMLOGIC.avc.decoder")))

        // Android 8+ with non-Amlogic codec uses hardware
        assertFalse(
            VideoDecoderPolicy.shouldAutoUseSoftware(
                26,
                listOf("OMX.MTK.VIDEO.DECODER.AVC", "c2.android.avc.decoder"),
            ),
        )
        assertFalse(VideoDecoderPolicy.shouldAutoUseSoftware(34, listOf("c2.qti.avc.decoder")))
    }

    @Test
    fun testResolveDecision() {
        // Explicit softwareDecoder = true -> software-only, no further fallback
        assertDecision(
            expected = Decision(useSoftware = true, softwareOnly = true, allowRuntimeFallback = false),
            softwareDecoder = true,
            fallbackAttempt = false,
            autoSoftware = false,
        )

        // Explicit softwareDecoder = false -> hardware, disables auto & runtime fallback
        assertDecision(
            expected = Decision(useSoftware = false, softwareOnly = false, allowRuntimeFallback = false),
            softwareDecoder = false,
            fallbackAttempt = false,
            autoSoftware = true,
        )

        // Auto mode on affected chipset (autoSoftware = true) -> software-preferred
        assertDecision(
            expected = Decision(useSoftware = true, softwareOnly = false, allowRuntimeFallback = false),
            softwareDecoder = null,
            fallbackAttempt = false,
            autoSoftware = true,
        )

        // Auto mode on normal device -> hardware with one-shot runtime fallback enabled
        assertDecision(
            expected = Decision(useSoftware = false, softwareOnly = false, allowRuntimeFallback = true),
            softwareDecoder = null,
            fallbackAttempt = false,
            autoSoftware = false,
        )

        // Runtime fallback attempt -> strictly software-only, no second fallback loop
        assertDecision(
            expected = Decision(useSoftware = true, softwareOnly = true, allowRuntimeFallback = false),
            softwareDecoder = null,
            fallbackAttempt = true,
            autoSoftware = false,
        )
    }

    private fun assertDecision(
        expected: Decision,
        softwareDecoder: Boolean?,
        fallbackAttempt: Boolean,
        autoSoftware: Boolean,
    ) {
        val actual = VideoDecoderPolicy.resolveDecision(
            softwareDecoder = softwareDecoder,
            fallbackAttempt = fallbackAttempt,
            autoSoftware = autoSoftware,
        )
        assertEquals(expected, actual)
    }

    @OptIn(UnstableApi::class)
    @Test
    fun testIsVideoDecoderError() {
        assertTrue(VideoDecoderPolicy.isVideoDecoderError(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, null))
        assertTrue(VideoDecoderPolicy.isVideoDecoderError(PlaybackException.ERROR_CODE_DECODING_FAILED, null))
        assertTrue(VideoDecoderPolicy.isVideoDecoderError(PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED, null))
        assertTrue(VideoDecoderPolicy.isVideoDecoderError(PlaybackException.ERROR_CODE_TIMEOUT, null))
        assertTrue(
            VideoDecoderPolicy.isVideoDecoderError(
                PlaybackException.ERROR_CODE_UNSPECIFIED,
                MediaCodec.CodecException::class.java.name,
            ),
        )
        assertTrue(
            VideoDecoderPolicy.isVideoDecoderError(
                PlaybackException.ERROR_CODE_UNSPECIFIED,
                MediaCodecRenderer.DecoderInitializationException::class.java.name,
            ),
        )

        assertFalse(
            VideoDecoderPolicy.isVideoDecoderError(
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                "java.net.SocketTimeoutException",
            ),
        )
        assertFalse(
            VideoDecoderPolicy.isVideoDecoderError(
                PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
                null,
            ),
        )
    }

    @Test
    fun testHardwareStallTimeoutMs() {
        assertEquals(10_500L, VideoDecoderPolicy.hardwareStallTimeoutMs(null))
        assertEquals(10_000L, VideoDecoderPolicy.hardwareStallTimeoutMs(150))
        assertEquals(10_000L, VideoDecoderPolicy.hardwareStallTimeoutMs(2_000))
        assertEquals(14_000L, VideoDecoderPolicy.hardwareStallTimeoutMs(6_000))
    }
}
