package nl.rogro82.pipup.core

import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.rtsp.RtspMediaSource

/**
 * Diagnostic formatting, credential redaction, and RTSP cause-chain inspection helpers.
 */
object RtspDiagnostics {

    /** Prefix used by detailed RTSP diagnostic messages preserved verbatim in the UI. */
    const val RTSP_MESSAGE_PREFIX = "RTSP "

    internal const val RTSP_STATUS_UNAUTHORIZED = 401
    internal const val RTSP_STATUS_NOT_FOUND = 404
    internal const val RTSP_STATUS_UNSUPPORTED_TRANSPORT = 461
    internal const val RTSP_STATUS_SERVICE_UNAVAILABLE = 503
    private const val MAX_CAUSE_DEPTH = 8
    private const val MAX_SUMMARY_LENGTH = 140

    private val RTSP_STATUS_REGEX = Regex(
        """(?:OPTIONS|DESCRIBE|SETUP|PLAY|PAUSE|TEARDOWN|GET_PARAMETER|ANNOUNCE|RTSP(?:/1\.0)?)\s+(\d{3})\b""",
        RegexOption.IGNORE_CASE,
    )
    private val GENERIC_STATUS_REGEX = Regex("""\b([45]\d{2})\b""")
    private val URI_CREDENTIAL_REGEX = Regex("""(rtsp[st]?://)([^/\s@]+)@""", RegexOption.IGNORE_CASE)

    /** Returns `true` when [message] is a detailed RTSP diagnostic message. */
    fun isDetailedRtspMessage(message: String): Boolean =
        message.startsWith(RTSP_MESSAGE_PREFIX, ignoreCase = true)

    /** Returns human-readable transport protocol label (`"TCP"` or `"UDP"`). */
    fun transportLabel(useTcp: Boolean): String = if (useTcp) "TCP" else "UDP"

    /** Returns human-readable ExoPlayer playback state name for logging and diagnostics. */
    fun playbackStateLabel(state: Int): String = when (state) {
        Player.STATE_IDLE -> "IDLE"
        Player.STATE_BUFFERING -> "BUFFERING"
        Player.STATE_READY -> "READY"
        Player.STATE_ENDED -> "ENDED"
        else -> "UNKNOWN($state)"
    }

    /** Redacts embedded `user:pass@` credentials from RTSP URIs in log/error strings. */
    fun redactUriCredentials(text: String): String =
        URI_CREDENTIAL_REGEX.replace(text) { match -> "${match.groupValues[1]}***@" }

    /** Enumerates up to [MAX_CAUSE_DEPTH] unique throwables in [error]'s cause chain. */
    fun causeSequence(error: Throwable?): Sequence<Throwable> {
        val visited = HashSet<Throwable>()
        return generateSequence(error) { it.cause }
            .takeWhile { visited.add(it) }
            .take(MAX_CAUSE_DEPTH)
    }

    /** Formats the full cause chain of [error] into a concise single-line diagnostic string. */
    fun buildCauseChain(error: Throwable?): String =
        if (error == null) {
            "none"
        } else {
            causeSequence(error).joinToString(" -> ") { node ->
                val name = node.javaClass.simpleName.ifEmpty { node.javaClass.name }
                val msg = node.message?.trim()?.takeIf { it.isNotEmpty() }?.let(::redactUriCredentials)
                if (msg != null) "$name: $msg" else name
            }
        }

    /** Extracts an RTSP status code (e.g. `404`, `401`, `461`, `503`) from [error]'s cause chain. */
    @OptIn(UnstableApi::class)
    fun extractRtspStatusCode(error: Throwable?): Int? =
        causeSequence(error).firstNotNullOfOrNull { node ->
            when {
                node is RtspMediaSource.RtspUdpUnsupportedTransportException ->
                    RTSP_STATUS_UNSUPPORTED_TRANSPORT
                node.message != null -> {
                    val msg = node.message.orEmpty()
                    RTSP_STATUS_REGEX.find(msg)?.groupValues?.getOrNull(1)?.toIntOrNull()
                        ?: if (node is RtspMediaSource.RtspPlaybackException) {
                            GENERIC_STATUS_REGEX.find(msg)?.groupValues?.getOrNull(1)?.toIntOrNull()
                        } else {
                            null
                        }
                }
                else -> null
            }
        }

    /** Builds a concise, informative RTSP error summary suitable for overlay UI and `/state`. */
    fun formatRtspError(
        useTcp: Boolean,
        errorCodeName: String,
        cause: Throwable?,
    ): String {
        val transport = transportLabel(useTcp)
        val detail = when (extractRtspStatusCode(cause)) {
            RTSP_STATUS_UNAUTHORIZED -> "401: Unauthorized (check stream credentials)"
            RTSP_STATUS_NOT_FOUND -> "404: Stream not found (camera may still be waking up)"
            RTSP_STATUS_UNSUPPORTED_TRANSPORT -> "461: Unsupported transport"
            RTSP_STATUS_SERVICE_UNAVAILABLE -> "503: Stream temporarily unavailable"
            else -> {
                val leaf = deepestMeaningfulMessage(cause)
                if (leaf != null) "$errorCodeName: $leaf" else errorCodeName
            }
        }
        return "RTSP ($transport) $detail"
    }

    /** Formats an informative RTSP timeout diagnostic string including transport, state, and tracks. */
    fun formatRtspTimeout(
        timeoutSec: Int,
        useTcp: Boolean,
        state: Int,
        trackSummary: String?,
        lastError: String?,
    ): String {
        val parts = mutableListOf(transportLabel(useTcp), "state=${playbackStateLabel(state)}")
        if (!trackSummary.isNullOrBlank()) parts += trackSummary
        if (!lastError.isNullOrBlank()) parts += "lastError=${redactUriCredentials(lastError)}"
        return "RTSP timeout after ${timeoutSec}s (${parts.joinToString(", ")})"
    }

    private fun deepestMeaningfulMessage(error: Throwable?): String? {
        val lastMessage = causeSequence(error)
            .mapNotNull { it.message?.trim()?.takeIf { msg -> msg.isNotEmpty() } }
            .lastOrNull()
            ?.let(::redactUriCredentials)
        val chosen = lastMessage ?: error?.javaClass?.simpleName?.takeIf { it.isNotEmpty() }
        return chosen?.let {
            if (it.length > MAX_SUMMARY_LENGTH) it.take(MAX_SUMMARY_LENGTH - 1) + "…" else it
        }
    }
}
