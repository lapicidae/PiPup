package nl.rogro82.pipup.core

import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import nl.rogro82.pipup.PopupProps
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import javax.net.SocketFactory

/**
 * Single source of truth for RTSP playback timeouts, buffering, socket connection bounds,
 * and transient error classification.
 */
object RtspPlaybackPolicy {

    /** Short TCP handshake timeout (ms) so unreachable RTSP hosts fail fast. */
    const val RTSP_CONNECT_TIMEOUT_MS = 5_000

    /** Minimum app-level media timeout (seconds) for RTSP streams to allow camera wake-up. */
    const val RTSP_MIN_APP_TIMEOUT_SEC = 20

    /** Minimum Media3 RTP packet inactivity timeout (ms) preventing silent 8s TCP stalls. */
    const val RTSP_MIN_PACKET_TIMEOUT_MS = 20_000L

    /** Base delay (ms) before retrying a transient RTSP playback error. */
    const val RTSP_RETRY_BASE_DELAY_MS = 1_000L

    /** Incremental backoff step (ms) added per retry attempt. */
    const val RTSP_RETRY_STEP_MS = 500L

    /** Maximum delay (ms) between bounded RTSP reconnect attempts. */
    const val RTSP_MAX_RETRY_BACKOFF_MS = 2_000L

    /** Minimum buffer duration (ms) for RTSP instant-start LoadControl. */
    const val RTSP_MIN_BUFFER_MS = 500

    /** Maximum buffer duration (ms) for RTSP instant-start LoadControl. */
    const val RTSP_MAX_BUFFER_MS = 2_000

    /** Playback start buffer (ms) so a single pre-roll keyframe reaches STATE_READY immediately. */
    const val RTSP_START_BUFFER_MS = 0

    /** Rebuffer threshold (ms) so RTSP resumes immediately on the next arriving frame. */
    const val RTSP_REBUFFER_MS = 0

    /** Headroom (ms) added above media timeout for slot preparation watchdogs. */
    const val PREP_TIMEOUT_BUFFER_MS = 15_000L

    private const val MS_PER_SECOND = 1_000L

    private val RTSP_PREFIXES = listOf("rtsp://", "rtsps://", "rtspt://")
    private val AUDIO_HINTS = listOf("audio", "aac", "mp4a", "opus", "pcma", "pcmu")
    private val TRANSIENT_IO_ERROR_CODES = setOf(
        PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
        PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_TIMEOUT,
    )
    private val AUDIO_ERROR_CODES = setOf(
        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED,
    )

    /** Returns `true` if [uri] uses an RTSP scheme (`rtsp://`, `rtsps://`, or `rtspt://`). */
    fun isRtspUri(uri: String?): Boolean {
        val trimmed = uri?.trim() ?: return false
        return RTSP_PREFIXES.any { trimmed.startsWith(it, ignoreCase = true) }
    }

    /**
     * Returns the effective app-level media timeout in seconds. For RTSP video streams when a finite
     * timeout (`> 0`) is configured, enforces at least [RTSP_MIN_APP_TIMEOUT_SEC] seconds.
     */
    fun effectiveMediaTimeoutSec(media: PopupProps.Media?, configuredTimeoutSec: Int): Int {
        val isRtsp = (media is PopupProps.Media.Video) && isRtspUri(media.uri)
        return if (configuredTimeoutSec > 0 && isRtsp) {
            maxOf(configuredTimeoutSec, RTSP_MIN_APP_TIMEOUT_SEC)
        } else {
            configuredTimeoutSec
        }
    }

    /** Computes the Media3 RTP packet inactivity timeout in milliseconds for [effectiveTimeoutSec]. */
    fun rtspPacketTimeoutMs(effectiveTimeoutSec: Int): Long =
        if (effectiveTimeoutSec > 0) {
            maxOf(RTSP_MIN_PACKET_TIMEOUT_MS, effectiveTimeoutSec * MS_PER_SECOND)
        } else {
            RTSP_MIN_PACKET_TIMEOUT_MS
        }

    /** Computes bounded retry backoff delay in milliseconds for zero-based [attemptIndex]. */
    fun retryDelayMs(attemptIndex: Int): Long {
        val delay = RTSP_RETRY_BASE_DELAY_MS + attemptIndex.coerceAtLeast(0) * RTSP_RETRY_STEP_MS
        return delay.coerceAtMost(RTSP_MAX_RETRY_BACKOFF_MS)
    }

    /** Creates a [SocketFactory] enforcing [connectTimeoutMs] on TCP socket connects. */
    fun createConnectTimeoutSocketFactory(connectTimeoutMs: Int = RTSP_CONNECT_TIMEOUT_MS): SocketFactory =
        ConnectTimeoutSocketFactory(connectTimeoutMs.coerceAtLeast(1))

    /** Returns `true` if [rendererName] identifies an ExoPlayer audio renderer. */
    fun isAudioRendererName(rendererName: String?): Boolean =
        rendererName?.contains("Audio", ignoreCase = true) == true

    /** Returns `true` when [error] indicates TCP transport was rejected with RTSP 461 and UDP fallback is unused. */
    @OptIn(UnstableApi::class)
    fun shouldFallbackTcpToUdp(
        error: Throwable?,
        currentlyUsingTcp: Boolean,
        transportFallbackUsed: Boolean,
    ): Boolean =
        currentlyUsingTcp &&
            !transportFallbackUsed &&
            (
                RtspDiagnostics.extractRtspStatusCode(error) == RtspDiagnostics.RTSP_STATUS_UNSUPPORTED_TRANSPORT ||
                    RtspDiagnostics.causeSequence(error).any { node ->
                        node is RtspMediaSource.RtspUdpUnsupportedTransportException ||
                            node.message?.contains("Unsupported Transport", ignoreCase = true) == true
                    }
                )

    /**
     * Returns `true` when [errorCode], [rendererName], or [cause] points to an audio track failure
     * and audio is not already disabled (`!audioDisabled`).
     */
    fun isAudioTrackFailure(
        errorCode: Int,
        rendererName: String?,
        cause: Throwable?,
        audioDisabled: Boolean,
    ): Boolean =
        !audioDisabled && (
            isAudioRendererName(rendererName) ||
                errorCode in AUDIO_ERROR_CODES ||
                RtspDiagnostics.causeSequence(cause).any { node ->
                    val msg = node.message.orEmpty()
                    node.javaClass.simpleName.contains("Audio", ignoreCase = true) ||
                        AUDIO_HINTS.any { hint -> msg.contains(hint, ignoreCase = true) }
                }
            )

    /**
     * Returns `true` when an RTSP error should be retried within the bounded retry budget
     * (e.g. cold-start `404`/`503`, early `EOFException`, socket timeouts, or stream resets).
     */
    @OptIn(UnstableApi::class)
    fun isTransientRtspError(errorCode: Int, error: Throwable?): Boolean =
        when (RtspDiagnostics.extractRtspStatusCode(error)) {
            RtspDiagnostics.RTSP_STATUS_UNAUTHORIZED -> false
            RtspDiagnostics.RTSP_STATUS_NOT_FOUND,
            RtspDiagnostics.RTSP_STATUS_SERVICE_UNAVAILABLE,
            -> true
            else -> errorCode in TRANSIENT_IO_ERROR_CODES || RtspDiagnostics.causeSequence(error).any { node ->
                node is RtspMediaSource.RtspPlaybackException ||
                    node is EOFException ||
                    node is SocketTimeoutException ||
                    node is ConnectException ||
                    node is SocketException ||
                    (node is IOException && hasTransientMessage(node.message))
            }
        }

    private fun hasTransientMessage(message: String?): Boolean {
        val msg = message ?: return false
        return msg.contains("eof", ignoreCase = true) ||
            msg.contains("unexpected end of stream", ignoreCase = true) ||
            msg.contains("reset", ignoreCase = true) ||
            msg.contains("timed out", ignoreCase = true) ||
            msg.contains("timeout", ignoreCase = true)
    }

    private class ConnectTimeoutSocketFactory(private val connectTimeoutMs: Int) : SocketFactory() {
        override fun createSocket(): Socket = Socket()

        override fun createSocket(host: String, port: Int): Socket =
            connectSocket(InetSocketAddress(host, port), local = null)

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            connectSocket(InetSocketAddress(host, port), InetSocketAddress(localHost, localPort))

        override fun createSocket(host: InetAddress, port: Int): Socket =
            connectSocket(InetSocketAddress(host, port), local = null)

        override fun createSocket(
            address: InetAddress,
            port: Int,
            localAddress: InetAddress,
            localPort: Int,
        ): Socket = connectSocket(InetSocketAddress(address, port), InetSocketAddress(localAddress, localPort))

        private fun connectSocket(remote: InetSocketAddress, local: InetSocketAddress?): Socket {
            val socket = Socket()
            try {
                local?.let(socket::bind)
                socket.connect(remote, connectTimeoutMs)
            } catch (e: IOException) {
                try {
                    socket.close()
                } catch (_: IOException) {
                }
                throw e
            }
            return socket
        }
    }
}
