package nl.rogro82.pipup

import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import nl.rogro82.pipup.core.RtspDiagnostics
import nl.rogro82.pipup.core.RtspPlaybackPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException

/**
 * Unit tests for [RtspPlaybackPolicy] and [RtspDiagnostics].
 */
@OptIn(UnstableApi::class)
class RtspPlaybackPolicyTest {

    @Test
    fun testIsRtspUri() {
        assertTrue(RtspPlaybackPolicy.isRtspUri("rtsp://192.168.1.10:8554/cam"))
        assertTrue(RtspPlaybackPolicy.isRtspUri("  RTSPS://cam.local/live  "))
        assertTrue(RtspPlaybackPolicy.isRtspUri("rtspt://10.0.0.5/stream"))
        assertFalse(RtspPlaybackPolicy.isRtspUri("https://example.com/video.mp4"))
        assertFalse(RtspPlaybackPolicy.isRtspUri("http://192.168.1.10/stream"))
        assertFalse(RtspPlaybackPolicy.isRtspUri(""))
        assertFalse(RtspPlaybackPolicy.isRtspUri(null))
    }

    @Test
    fun testEffectiveMediaTimeoutSec() {
        val rtspVideo = PopupProps.Media.Video(uri = "rtsp://127.0.0.1:8554/eufy")
        val httpVideo = PopupProps.Media.Video(uri = "http://127.0.0.1/clip.mp4")
        val image = PopupProps.Media.Image(uri = "http://127.0.0.1/snap.jpg")

        assertEquals(20, RtspPlaybackPolicy.effectiveMediaTimeoutSec(rtspVideo, 10))
        assertEquals(35, RtspPlaybackPolicy.effectiveMediaTimeoutSec(rtspVideo, 35))
        assertEquals(0, RtspPlaybackPolicy.effectiveMediaTimeoutSec(rtspVideo, 0))
        assertEquals(10, RtspPlaybackPolicy.effectiveMediaTimeoutSec(httpVideo, 10))
        assertEquals(10, RtspPlaybackPolicy.effectiveMediaTimeoutSec(image, 10))
        assertEquals(10, RtspPlaybackPolicy.effectiveMediaTimeoutSec(null, 10))
    }

    @Test
    fun testRtspPacketTimeoutMsAndRetryBackoff() {
        assertEquals(20_000L, RtspPlaybackPolicy.rtspPacketTimeoutMs(0))
        assertEquals(20_000L, RtspPlaybackPolicy.rtspPacketTimeoutMs(10))
        assertEquals(20_000L, RtspPlaybackPolicy.rtspPacketTimeoutMs(20))
        assertEquals(45_000L, RtspPlaybackPolicy.rtspPacketTimeoutMs(45))

        assertEquals(1_000L, RtspPlaybackPolicy.retryDelayMs(-1))
        assertEquals(1_000L, RtspPlaybackPolicy.retryDelayMs(0))
        assertEquals(1_500L, RtspPlaybackPolicy.retryDelayMs(1))
        assertEquals(2_000L, RtspPlaybackPolicy.retryDelayMs(2))
        assertEquals(2_000L, RtspPlaybackPolicy.retryDelayMs(5))
    }

    @Test
    fun testConnectTimeoutSocketFactory() {
        val factory = RtspPlaybackPolicy.createConnectTimeoutSocketFactory(connectTimeoutMs = 1_500)
        val unconnected = factory.createSocket()
        assertFalse(unconnected.isConnected)
        unconnected.close()

        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            factory.createSocket("127.0.0.1", server.localPort).use { client ->
                assertTrue(client.isConnected)
            }
        }
    }

    @Test
    fun testStatusExtractionAndTransportFallback() {
        val notFound = RtspMediaSource.RtspPlaybackException("DESCRIBE 404")
        val unauthorized = RtspMediaSource.RtspPlaybackException("DESCRIBE 401")
        val unavailable = RtspMediaSource.RtspPlaybackException("PLAY 503")
        val unsupportedTcp = RtspMediaSource.RtspPlaybackException("SETUP 461")
        val unsupportedUdp = RtspMediaSource.RtspUdpUnsupportedTransportException("SETUP 461")

        assertEquals(404, RtspDiagnostics.extractRtspStatusCode(notFound))
        assertEquals(401, RtspDiagnostics.extractRtspStatusCode(unauthorized))
        assertEquals(503, RtspDiagnostics.extractRtspStatusCode(unavailable))
        assertEquals(461, RtspDiagnostics.extractRtspStatusCode(unsupportedTcp))
        assertEquals(461, RtspDiagnostics.extractRtspStatusCode(unsupportedUdp))
        assertNull(RtspDiagnostics.extractRtspStatusCode(IOException("plain error")))

        assertTrue(RtspPlaybackPolicy.isTransientRtspError(PlaybackException.ERROR_CODE_IO_UNSPECIFIED, notFound))
        assertTrue(RtspPlaybackPolicy.isTransientRtspError(PlaybackException.ERROR_CODE_IO_UNSPECIFIED, unavailable))
        assertFalse(
            RtspPlaybackPolicy.isTransientRtspError(
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                unauthorized,
            ),
        )
        assertTrue(
            RtspPlaybackPolicy.isTransientRtspError(
                PlaybackException.ERROR_CODE_UNSPECIFIED,
                SocketTimeoutException("read timed out"),
            ),
        )

        assertTrue(
            RtspPlaybackPolicy.shouldFallbackTcpToUdp(
                unsupportedTcp,
                currentlyUsingTcp = true,
                transportFallbackUsed = false,
            ),
        )
        assertFalse(
            RtspPlaybackPolicy.shouldFallbackTcpToUdp(
                unsupportedTcp,
                currentlyUsingTcp = false,
                transportFallbackUsed = false,
            ),
        )
        assertFalse(
            RtspPlaybackPolicy.shouldFallbackTcpToUdp(
                unsupportedTcp,
                currentlyUsingTcp = true,
                transportFallbackUsed = true,
            ),
        )
        assertFalse(
            RtspPlaybackPolicy.shouldFallbackTcpToUdp(
                notFound,
                currentlyUsingTcp = true,
                transportFallbackUsed = false,
            ),
        )
    }

    @Test
    fun testIsAudioTrackFailure() {
        assertTrue(
            RtspPlaybackPolicy.isAudioTrackFailure(
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                rendererName = "MediaCodecAudioRenderer",
                cause = null,
                audioDisabled = false,
            ),
        )
        assertFalse(
            RtspPlaybackPolicy.isAudioTrackFailure(
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                rendererName = "MediaCodecAudioRenderer",
                cause = null,
                audioDisabled = true,
            ),
        )
        assertTrue(
            RtspPlaybackPolicy.isAudioTrackFailure(
                errorCode = PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
                rendererName = null,
                cause = null,
                audioDisabled = false,
            ),
        )
        assertTrue(
            RtspPlaybackPolicy.isAudioTrackFailure(
                errorCode = PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                rendererName = null,
                cause = RtspMediaSource.RtspPlaybackException(
                    "rtsp://host/stream/trackID=1",
                    EOFException("Unexpected EOF in AAC audio stream"),
                ),
                audioDisabled = false,
            ),
        )
        assertFalse(
            RtspPlaybackPolicy.isAudioTrackFailure(
                errorCode = PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                rendererName = "MediaCodecVideoRenderer",
                cause = RtspMediaSource.RtspPlaybackException(
                    "rtsp://host/stream/trackID=0",
                    EOFException("Unexpected EOF"),
                ),
                audioDisabled = false,
            ),
        )
    }

    @Test
    fun testDiagnosticFormattingAndCredentialRedaction() {
        val raw = "Failed connecting to rtsp://admin:supersecret@192.168.1.50:8554/frontdoor"
        assertEquals(
            "Failed connecting to rtsp://***@192.168.1.50:8554/frontdoor",
            RtspDiagnostics.redactUriCredentials(raw),
        )

        val nested = IllegalStateException(
            "outer",
            RtspMediaSource.RtspPlaybackException("rtsp://user:pw@10.0.0.1/cam", EOFException("unexpected EOF")),
        )
        val chain = RtspDiagnostics.buildCauseChain(nested)
        assertTrue(chain.contains("IllegalStateException: outer"))
        assertTrue(chain.contains("rtsp://***@10.0.0.1/cam"))
        assertTrue(chain.contains("EOFException: unexpected EOF"))

        val err404 = RtspDiagnostics.formatRtspError(
            useTcp = true,
            errorCodeName = "ERROR_CODE_IO_UNSPECIFIED",
            cause = RtspMediaSource.RtspPlaybackException("DESCRIBE 404"),
        )
        assertTrue(err404.startsWith("RTSP (TCP) 404:"))
        assertTrue(RtspDiagnostics.isDetailedRtspMessage(err404))

        val timeoutMsg = RtspDiagnostics.formatRtspTimeout(
            timeoutSec = 20,
            useTcp = false,
            state = Player.STATE_BUFFERING,
            trackSummary = "video=avc1(1920x1080,selected,ok)",
            lastError = "rtsp://u:p@10.0.0.2/cam failed",
        )
        assertNotNull(timeoutMsg)
        assertTrue(timeoutMsg.contains("RTSP timeout after 20s"))
        assertTrue(timeoutMsg.contains("UDP"))
        assertTrue(timeoutMsg.contains("state=BUFFERING"))
        assertTrue(timeoutMsg.contains("video=avc1(1920x1080,selected,ok)"))
        assertTrue(timeoutMsg.contains("rtsp://***@10.0.0.2/cam failed"))
        assertTrue(RtspDiagnostics.isDetailedRtspMessage(timeoutMsg))
        assertFalse(RtspDiagnostics.isDetailedRtspMessage("Media loading timed out"))
    }
}
