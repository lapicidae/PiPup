package nl.rogro82.pipup.ui

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.view.isEmpty
import androidx.core.view.isVisible
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import nl.rogro82.pipup.PopupProps
import nl.rogro82.pipup.core.RtspDiagnostics
import nl.rogro82.pipup.core.RtspPlaybackPolicy
import nl.rogro82.pipup.core.VideoDecoderPolicy
import java.lang.ref.WeakReference

/**
 * Handles Media3 ExoPlayer video and RTSP stream rendering inside [MediaRenderer],
 * including chipset-aware software decoder selection, RTSP wake-up resilience,
 * audio/transport fallbacks, and hardware stall detection.
 */
@UnstableApi
internal class VideoMediaRenderer(private val host: MediaRenderer) {

    internal enum class FallbackMode { NONE, ERROR, STALL, DISABLE_AUDIO, FORCE_UDP }

    internal data class VideoListenerSpec(
        val tw: Int,
        val th: Int,
        val video: PopupProps.Media.Video,
        val retryCount: Int,
        val bufferMs: Int?,
    )

    internal var player: ExoPlayer? = null
        private set
    internal var videoView: View? = null
        private set
    internal var mediaStarted: Boolean = false
    internal var firstFrameRenderedForPlayer: Boolean = false
    internal var activeDecoderIsSoftware: Boolean = false
    internal var currentIsRtsp: Boolean = false
        private set
    internal var currentUseTcp: Boolean = false
        private set
    internal var currentAudioDisabled: Boolean = false
        private set
    internal var audioFallbackUsed: Boolean = false
        private set
    internal var transportFallbackUsed: Boolean = false
        private set
    internal var currentPlaybackState: Int = Player.STATE_IDLE
    internal var selectedTrackSummary: String = ""
        private set
    internal var lastErrorSummary: String? = null

    private var stallWatchdog: Runnable? = null
    private var softwareFallbackUsed: Boolean = false
    private var activeDecision = VideoDecoderPolicy.Decision(
        useSoftware = false,
        softwareOnly = false,
        allowRuntimeFallback = false,
    )

    fun renderVideo(
        frame: FrameLayout,
        video: PopupProps.Media.Video,
        retryCount: Int = 0,
        videoContext: Context,
    ) {
        renderVideoAttempt(frame, video, retryCount, videoContext, FallbackMode.NONE)
    }

    internal fun triggerFallback(
        frame: FrameLayout,
        spec: VideoListenerSpec,
        uiContext: Context,
        mode: FallbackMode,
    ) {
        if (host.callback?.isCleanedUp() == true) return
        val alreadyUsed = when (mode) {
            FallbackMode.ERROR, FallbackMode.STALL -> softwareFallbackUsed
            FallbackMode.DISABLE_AUDIO -> audioFallbackUsed
            FallbackMode.FORCE_UDP -> transportFallbackUsed
            FallbackMode.NONE -> false
        }
        if (alreadyUsed) return
        renderVideoAttempt(frame, spec.video, spec.retryCount, uiContext, mode)
    }

    fun startMedia() {
        mediaStarted = true
        videoView?.isVisible = true
        player?.play()
    }

    fun syncTextureViewMatchParent() {
        videoView?.let { tv ->
            val lp = tv.layoutParams as? FrameLayout.LayoutParams
            val needsMatchParent = lp != null && (
                lp.width != FrameLayout.LayoutParams.MATCH_PARENT ||
                    lp.height != FrameLayout.LayoutParams.MATCH_PARENT
                )
            if (needsMatchParent) {
                lp.width = FrameLayout.LayoutParams.MATCH_PARENT
                lp.height = FrameLayout.LayoutParams.MATCH_PARENT
                lp.gravity = Gravity.CENTER
                tv.requestLayout()
            }
        }
    }

    fun releaseIfNotKept(keepView: View) {
        if (keepView !is TextureView) {
            cleanup()
        }
    }

    fun cleanup() {
        cancelStallWatchdog()
        releasePlayer(fastTeardown = false)
        videoView = null
        firstFrameRenderedForPlayer = false
        softwareFallbackUsed = false
        audioFallbackUsed = false
        transportFallbackUsed = false
        currentIsRtsp = false
        currentPlaybackState = Player.STATE_IDLE
        selectedTrackSummary = ""
        lastErrorSummary = null
    }

    internal fun buildTimeoutDiagnostic(timeoutSec: Int): String? =
        if (!currentIsRtsp || player == null) {
            null
        } else {
            RtspDiagnostics.formatRtspTimeout(
                timeoutSec = timeoutSec,
                useTcp = currentUseTcp,
                state = currentPlaybackState,
                trackSummary = selectedTrackSummary.takeIf { it.isNotEmpty() },
                lastError = lastErrorSummary,
            )
        }

    internal fun updateSelectedTracks(tracks: Tracks) {
        val summaryParts = mutableListOf<String>()
        for (group in tracks.groups) {
            val typeLabel = when (group.type) {
                C.TRACK_TYPE_VIDEO -> "video"
                C.TRACK_TYPE_AUDIO -> "audio"
                else -> continue
            }
            for (i in 0 until group.length) {
                val fmt = group.getTrackFormat(i)
                val codec = fmt.codecs ?: fmt.sampleMimeType ?: "unknown"
                val detail = if (group.type == C.TRACK_TYPE_VIDEO) {
                    "${fmt.width}x${fmt.height}"
                } else {
                    "${fmt.sampleRate}Hz/${fmt.channelCount}ch"
                }
                val selected = if (group.isTrackSelected(i)) "selected" else "unselected"
                val supported = if (group.isTrackSupported(i)) "ok" else "unsupported"
                summaryParts += "$typeLabel=$codec($detail,$selected,$supported)"
            }
        }
        selectedTrackSummary = summaryParts.joinToString("; ")
        if (currentIsRtsp && selectedTrackSummary.isNotEmpty()) {
            Log.i(
                TAG,
                "RTSP tracks (transport=${RtspDiagnostics.transportLabel(currentUseTcp)}): " +
                    selectedTrackSummary,
            )
        }
    }

    internal fun canFallbackToSoftware(expectedPlayer: ExoPlayer): Boolean =
        player === expectedPlayer &&
            !softwareFallbackUsed &&
            !activeDecoderIsSoftware &&
            activeDecision.allowRuntimeFallback &&
            host.callback?.isCleanedUp() == false

    internal fun armStallWatchdog(
        expectedPlayer: ExoPlayer,
        timeoutMs: Long,
        reason: String,
        onTrigger: () -> Unit,
    ) {
        if (!canFallbackToSoftware(expectedPlayer) || firstFrameRenderedForPlayer) return
        cancelStallWatchdog()
        val runnable = Runnable {
            stallWatchdog = null
            if (!canFallbackToSoftware(expectedPlayer) || firstFrameRenderedForPlayer) return@Runnable
            Log.w(
                TAG,
                "Hardware video stall ($timeoutMs ms): $reason; falling back to software decoder",
            )
            onTrigger()
        }
        stallWatchdog = runnable
        host.mainHandler.postAtTime(runnable, host.rendererToken, SystemClock.uptimeMillis() + timeoutMs)
    }

    internal fun cancelStallWatchdog() {
        stallWatchdog?.let { host.mainHandler.removeCallbacks(it) }
        stallWatchdog = null
    }

    private fun updateFallbackState(fallbackMode: FallbackMode, retryCount: Int) {
        when (fallbackMode) {
            FallbackMode.ERROR, FallbackMode.STALL -> softwareFallbackUsed = true
            FallbackMode.DISABLE_AUDIO -> audioFallbackUsed = true
            FallbackMode.FORCE_UDP -> transportFallbackUsed = true
            FallbackMode.NONE -> if (retryCount == 0) {
                softwareFallbackUsed = false
                audioFallbackUsed = false
                transportFallbackUsed = false
                lastErrorSummary = null
            }
        }
    }

    private fun renderVideoAttempt(
        frame: FrameLayout,
        video: PopupProps.Media.Video,
        retryCount: Int,
        videoContext: Context,
        fallbackMode: FallbackMode,
    ) {
        updateFallbackState(fallbackMode, retryCount)
        val isFallback = fallbackMode != FallbackMode.NONE
        val isSoftwareFallback = fallbackMode == FallbackMode.ERROR || fallbackMode == FallbackMode.STALL
        firstFrameRenderedForPlayer = false
        cancelStallWatchdog()

        val size = host.resolveStreamFrameDimensions(video.width, video.height, video.scale)
        host.callback?.onDimensionsUpdated(size.first, size.second)
        frame.layoutParams.width = size.first
        frame.layoutParams.height = size.second

        releasePlayer(fastTeardown = fallbackMode == FallbackMode.STALL)
        videoView?.let { (it.parent as? ViewGroup)?.removeView(it) }

        val configuredBufferMs = video.bufferMs ?: host.appSettings.defaultBufferMs.takeIf { it > 0 }
        val bufferMs = configuredBufferMs ?: if (isSoftwareFallback) VideoDecoderPolicy.FALLBACK_BUFFER_MS else null

        val tv = TextureView(videoContext).also {
            videoView = it
            // Use 0.01f (> 0f) so Android's RenderNode does not skip TextureView.draw(),
            // ensuring SurfaceTexture is created while remaining invisible during buffering.
            it.alpha = MediaRenderer.INVISIBLE_SURFACE_ALPHA
            it.isVisible = false
        }
        val p = createConfiguredPlayer(video, tv, bufferMs, isSoftwareFallback, retryCount).also { player = it }

        val spec = VideoListenerSpec(size.first, size.second, video, retryCount, bufferMs)
        val listener = VideoPlayerListener(this, WeakReference(frame), spec, videoContext, p)
        p.addAnalyticsListener(listener)
        p.addListener(listener)

        if (!isFallback || frame.isEmpty()) {
            host.imageRenderer.attachPosterOrPlaceholder(videoContext, frame, video.poster, video.posterMode)
        }
        frame.addView(
            tv,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            ),
        )
        if (mediaStarted) {
            tv.isVisible = true
            p.play()
        }
    }

    private fun releasePlayer(fastTeardown: Boolean) {
        val current = player ?: return
        player = null
        if (!fastTeardown) {
            current.stop()
            (videoView as? TextureView)?.let { current.clearVideoTextureView(it) }
        }
        current.release()
    }

    private fun createConfiguredPlayer(
        video: PopupProps.Media.Video,
        tv: TextureView,
        bufferMs: Int?,
        isSoftwareFallback: Boolean,
        retryCount: Int,
    ): ExoPlayer {
        val decision = resolveDecoderDecision(video, isSoftwareFallback)
        val isRtsp = RtspPlaybackPolicy.isRtspUri(video.uri)
        val useTcp = !video.udp && !transportFallbackUsed
        val audioDisabled = video.muted || audioFallbackUsed
        currentIsRtsp = isRtsp
        currentUseTcp = useTcp
        currentAudioDisabled = audioDisabled
        currentPlaybackState = Player.STATE_IDLE
        selectedTrackSummary = ""

        val renderersFactory = DefaultRenderersFactory(host.appContext)
            .setEnableDecoderFallback(true)
            .setMediaCodecSelector(decision.selector())
        val p = ExoPlayer.Builder(host.appContext, renderersFactory)
            .setLoadControl(buildVideoLoadControl(bufferMs, isRtsp))
            .build()
        if (audioDisabled) {
            // Disable audio entirely: avoids audio-codec failures (e.g. RTSP AAC/Opus) and keeps TV audio untouched.
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                .build()
            p.volume = 0f
        } else {
            p.volume = 1f
        }
        p.setVideoTextureView(tv)
        p.repeatMode = if (isRtsp) Player.REPEAT_MODE_OFF else Player.REPEAT_MODE_ONE
        configureMediaSource(p, video, retryCount)
        p.prepare()
        return p
    }

    private fun resolveDecoderDecision(
        video: PopupProps.Media.Video,
        isSoftwareFallback: Boolean,
    ): VideoDecoderPolicy.Decision {
        val effectiveOverride = video.softwareDecoder
            ?: VideoDecoderPolicy.settingToOverride(host.appSettings.videoDecoderMode)
        val decision = VideoDecoderPolicy.resolveDecision(
            softwareDecoder = effectiveOverride,
            fallbackAttempt = isSoftwareFallback,
            autoSoftware = VideoDecoderPolicy.autoSoftware(),
        )
        activeDecision = decision
        activeDecoderIsSoftware = decision.useSoftware
        val modeLabel = when {
            isSoftwareFallback -> "software (fallback)"
            decision.softwareOnly -> "software (forced)"
            decision.useSoftware -> "software (auto)"
            else -> "hardware"
        }
        Log.i(
            TAG,
            "Video decoder mode: $modeLabel (effective=$effectiveOverride, " +
                "setting=${host.appSettings.videoDecoderMode})",
        )
        return decision
    }

    private fun configureMediaSource(
        player: ExoPlayer,
        video: PopupProps.Media.Video,
        retryCount: Int,
    ) {
        val mediaItem = MediaItem.fromUri(video.uri)
        if (!currentIsRtsp) {
            player.setMediaItem(mediaItem)
            return
        }
        val effectiveTimeoutSec = RtspPlaybackPolicy.effectiveMediaTimeoutSec(video, host.appSettings.mediaTimeout)
        val packetTimeoutMs = RtspPlaybackPolicy.rtspPacketTimeoutMs(effectiveTimeoutSec)
        Log.i(
            TAG,
            "Starting RTSP playback: uri=${RtspDiagnostics.redactUriCredentials(video.uri)}, " +
                "transport=${RtspDiagnostics.transportLabel(currentUseTcp)}, " +
                "packetTimeoutMs=$packetTimeoutMs, " +
                "connectTimeoutMs=${RtspPlaybackPolicy.RTSP_CONNECT_TIMEOUT_MS}, " +
                "audioDisabled=$currentAudioDisabled, retry=$retryCount",
        )
        val factory = RtspMediaSource.Factory()
            .setForceUseRtpTcp(currentUseTcp)
            .setTimeoutMs(packetTimeoutMs)
            .setSocketFactory(RtspPlaybackPolicy.createConnectTimeoutSocketFactory())
        player.setMediaSource(factory.createMediaSource(mediaItem))
    }

    internal class VideoPlayerListener(
        videoRenderer: VideoMediaRenderer,
        private val frame: WeakReference<FrameLayout>,
        private val spec: VideoListenerSpec,
        uiContext: Context,
        private val expectedPlayer: ExoPlayer,
    ) : Player.Listener, AnalyticsListener {
        private val videoRendererRef = WeakReference(videoRenderer)
        private val uiContextRef = WeakReference(uiContext)
        private var ready = false
        private var hasRenderedFirstFrame = false
        private var isPlayerReady = false
        private val startTimeMs = SystemClock.elapsedRealtime()

        private fun armStallFallback(vr: VideoMediaRenderer, timeoutMs: Long, reason: String) {
            val f = frame.get()
            val ui = uiContextRef.get()
            if (f != null && ui != null) {
                vr.armStallWatchdog(expectedPlayer, timeoutMs, reason) {
                    vr.triggerFallback(f, spec, ui, FallbackMode.STALL)
                }
            }
        }

        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            val vr = videoRendererRef.get()?.takeIf { it.player === expectedPlayer } ?: return
            val isSw = VideoDecoderPolicy.isSoftwareDecoderName(decoderName)
            Log.i(
                TAG,
                "Video decoder initialized: $decoderName (sw=$isSw, initMs=$initializationDurationMs)",
            )
            if (isSw) {
                vr.activeDecoderIsSoftware = true
                vr.cancelStallWatchdog()
            } else if (!vr.currentIsRtsp && !vr.firstFrameRenderedForPlayer) {
                // RTSP streams may spend several seconds waking up before RTP media arrives;
                // defer hardware stall detection until ExoPlayer enters STATE_READY.
                armStallFallback(
                    vr,
                    VideoDecoderPolicy.hardwareStallTimeoutMs(spec.bufferMs),
                    "decoder $decoderName produced no first frame",
                )
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            val vr = videoRendererRef.get()?.takeIf { it.player === expectedPlayer } ?: return
            vr.updateSelectedTracks(tracks)
            // For RTSP, tracks arrive from SDP before RTP samples; defer stall detection until decoder/ready.
            if (!vr.currentIsRtsp && !vr.firstFrameRenderedForPlayer && tracks.containsType(C.TRACK_TYPE_VIDEO)) {
                armStallFallback(
                    vr,
                    VideoDecoderPolicy.hardwareStallTimeoutMs(spec.bufferMs),
                    "video track selected with no first frame",
                )
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            val vr = videoRendererRef.get()?.takeIf { it.player === expectedPlayer }
            val f = frame.get()
            val hasValidSize = videoSize.width > 0 && videoSize.height > 0
            if (!hasValidSize || vr == null || f == null) return

            val renderer = vr.host
            renderer.updateSourceDimensions(videoSize.width, videoSize.height, videoSize.pixelWidthHeightRatio)
            if (renderer.currentCoversScreen) {
                renderer.applyFullscreenMediaFrameSize(f)
                renderer.callback?.adjustHeights()
            } else {
                val finalHeight = MediaRenderer.heightForDisplayAspect(
                    spec.tw,
                    videoSize.width,
                    videoSize.height,
                    videoSize.pixelWidthHeightRatio,
                )
                if (finalHeight > 0 && f.layoutParams.height != finalHeight) {
                    f.layoutParams.height = finalHeight
                    f.requestLayout()
                    renderer.callback?.onDimensionsUpdated(spec.tw, finalHeight)
                    renderer.callback?.adjustHeights()
                }
            }
        }

        private fun syncVideoSizeBeforeReveal(videoRenderer: VideoMediaRenderer, f: FrameLayout) {
            val renderer = videoRenderer.host
            val vs = videoRenderer.player?.videoSize?.takeIf { it.width > 0 && it.height > 0 }
            if (renderer.currentCoversScreen) {
                vs?.let { renderer.updateSourceDimensions(it.width, it.height, it.pixelWidthHeightRatio) }
                renderer.applyFullscreenMediaFrameSize(f)
                return
            }
            val finalHeight = vs?.let {
                MediaRenderer.heightForDisplayAspect(spec.tw, it.width, it.height, it.pixelWidthHeightRatio)
            } ?: f.layoutParams.height.takeIf { it > 0 } ?: spec.th
            if (finalHeight > 0 && f.layoutParams.height != finalHeight) {
                f.layoutParams.height = finalHeight
                f.requestLayout()
                renderer.callback?.onDimensionsUpdated(spec.tw, finalHeight)
            }
        }

        private fun revealVideo(videoRenderer: VideoMediaRenderer, f: FrameLayout) {
            val renderer = videoRenderer.host
            if (ready || renderer.callback?.isCleanedUp() == true) return
            ready = true
            val revealStartElapsed = SystemClock.elapsedRealtime() - startTimeMs
            syncVideoSizeBeforeReveal(videoRenderer, f)
            videoRenderer.videoView?.let { keepView ->
                renderer.crossfadeRevealStream(f, keepView, revealStartElapsed)
            } ?: run {
                renderer.callback?.onFirstFrameRendered(revealStartElapsed)
                renderer.callback?.notifyReady()
                renderer.callback?.adjustHeights()
            }
        }

        override fun onRenderedFirstFrame() {
            val videoRenderer = videoRendererRef.get()?.takeIf { it.player === expectedPlayer }
            val f = frame.get()
            if (videoRenderer == null || f == null) return
            hasRenderedFirstFrame = true
            videoRenderer.firstFrameRenderedForPlayer = true
            videoRenderer.cancelStallWatchdog()
            val elapsed = SystemClock.elapsedRealtime() - startTimeMs
            val playerReady = isPlayerReady || videoRenderer.player?.playbackState == Player.STATE_READY
            Log.d(TAG, "onRenderedFirstFrame after $elapsed ms (isPlayerReady=$playerReady)")
            if (playerReady) {
                revealVideo(videoRenderer, f)
            }
        }

        override fun onPlaybackStateChanged(state: Int) {
            val vr = videoRendererRef.get()?.takeIf { it.player === expectedPlayer }
            val f = frame.get()
            if (vr == null || f == null) return
            vr.currentPlaybackState = state
            val elapsed = SystemClock.elapsedRealtime() - startTimeMs
            if (vr.currentIsRtsp) {
                Log.d(
                    TAG,
                    "RTSP state -> ${RtspDiagnostics.playbackStateLabel(state)} after $elapsed ms " +
                        "(transport=${RtspDiagnostics.transportLabel(vr.currentUseTcp)}, " +
                        "audioDisabled=${vr.currentAudioDisabled})",
                )
            }
            if (state == Player.STATE_ENDED && vr.currentIsRtsp) {
                handleRtspStreamEnded(vr, f)
                return
            }
            isPlayerReady = (state == Player.STATE_READY)
            if (isPlayerReady && !vr.firstFrameRenderedForPlayer) {
                armStallFallback(
                    vr,
                    VideoDecoderPolicy.HARDWARE_READY_STALL_MS,
                    "reached STATE_READY without rendering a frame",
                )
            } else if (vr.currentIsRtsp) {
                vr.cancelStallWatchdog()
            }
            if (!ready && isPlayerReady) {
                val popupAlreadyVisible = vr.host.callback?.isReadyCalled() == true
                Log.d(
                    TAG,
                    "ExoPlayer reached STATE_READY after $elapsed ms " +
                        "(hasRenderedFirstFrame=$hasRenderedFirstFrame, popupAlreadyVisible=$popupAlreadyVisible)",
                )
                if (hasRenderedFirstFrame || !popupAlreadyVisible) {
                    revealVideo(vr, f)
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val vr = videoRendererRef.get()?.takeIf { it.player === expectedPlayer }
            val f = frame.get()
            val ui = uiContextRef.get()
            if (vr == null || f == null || ui == null) return

            vr.cancelStallWatchdog()
            val formattedError = recordAndLogError(vr, error)
            if (tryRtspFallbacks(vr, f, ui, error) || trySoftwareDecoderFallback(vr, f, ui, error)) {
                return
            }
            val renderer = vr.host
            val allowRetry = if (vr.currentIsRtsp) {
                spec.retryCount < renderer.appSettings.mediaRetries &&
                    RtspPlaybackPolicy.isTransientRtspError(error.errorCode, error)
            } else {
                !ready && spec.retryCount < renderer.appSettings.mediaRetries
            }
            if (allowRetry && renderer.callback?.isCleanedUp() == false) {
                scheduleRetry(vr, f, ui, spec.retryCount + 1, formattedError)
            } else if (!ready || vr.currentIsRtsp) {
                showTerminalError(renderer, formattedError)
            }
        }

        private fun handleRtspStreamEnded(vr: VideoMediaRenderer, f: FrameLayout) {
            val ui = uiContextRef.get() ?: return
            val renderer = vr.host
            val transport = RtspDiagnostics.transportLabel(vr.currentUseTcp)
            val endedMessage = "RTSP ($transport): Stream ended"
            Log.w(
                TAG,
                "$endedMessage (ready=$ready, retry=${spec.retryCount}/${renderer.appSettings.mediaRetries})",
            )
            vr.lastErrorSummary = endedMessage
            renderer.callback?.onMediaErrorOccurred(endedMessage)
            if (spec.retryCount < renderer.appSettings.mediaRetries && renderer.callback?.isCleanedUp() == false) {
                scheduleRetry(vr, f, ui, spec.retryCount + 1, endedMessage)
            } else {
                showTerminalError(renderer, endedMessage)
            }
        }

        private fun showTerminalError(renderer: MediaRenderer, message: String) {
            renderer.callback?.showPlaceholder(message)
            renderer.callback?.notifyReady()
        }

        private fun recordAndLogError(vr: VideoMediaRenderer, error: PlaybackException): String {
            val statusCode = RtspDiagnostics.extractRtspStatusCode(error)
            val causeChain = RtspDiagnostics.buildCauseChain(error)
            val formattedError = if (vr.currentIsRtsp) {
                RtspDiagnostics.formatRtspError(vr.currentUseTcp, error.errorCodeName, error)
            } else {
                error.errorCodeName
            }
            vr.lastErrorSummary = formattedError
            vr.host.callback?.onMediaErrorOccurred(formattedError)
            Log.e(
                TAG,
                "Playback error [rtsp=${vr.currentIsRtsp}, " +
                    "transport=${RtspDiagnostics.transportLabel(vr.currentUseTcp)}, " +
                    "state=${RtspDiagnostics.playbackStateLabel(vr.currentPlaybackState)}, " +
                    "code=${error.errorCodeName}(${error.errorCode}), status=$statusCode, " +
                    "ready=$ready, firstFrame=${vr.firstFrameRenderedForPlayer}, " +
                    "sw=${vr.activeDecoderIsSoftware}, audioDisabled=${vr.currentAudioDisabled}, " +
                    "tracks=${vr.selectedTrackSummary.ifEmpty { "none" }}]: $causeChain",
                error,
            )
            return formattedError
        }

        private fun tryRtspFallbacks(
            vr: VideoMediaRenderer,
            f: FrameLayout,
            ui: Context,
            error: PlaybackException,
        ): Boolean {
            val rendererName = (error as? ExoPlaybackException)?.rendererName
            val audioFailure = RtspPlaybackPolicy.isAudioTrackFailure(
                error.errorCode,
                rendererName,
                error,
                vr.currentAudioDisabled,
            )
            val postFrameAudioSuspect = vr.currentIsRtsp &&
                !vr.currentAudioDisabled &&
                !vr.audioFallbackUsed &&
                vr.firstFrameRenderedForPlayer &&
                RtspPlaybackPolicy.isTransientRtspError(error.errorCode, error)

            val mode = when {
                vr.currentIsRtsp &&
                    RtspPlaybackPolicy.shouldFallbackTcpToUdp(error, vr.currentUseTcp, vr.transportFallbackUsed) -> {
                    Log.w(TAG, "RTSP TCP rejected (461); falling back to UDP transport")
                    FallbackMode.FORCE_UDP
                }
                audioFailure || postFrameAudioSuspect -> {
                    Log.w(TAG, "Audio track failure or post-frame EOF; retrying with audio disabled")
                    FallbackMode.DISABLE_AUDIO
                }
                else -> null
            }
            mode?.let { postFallback(vr, f, ui, it) }
            return mode != null
        }

        private fun postFallback(
            vr: VideoMediaRenderer,
            f: FrameLayout,
            ui: Context,
            mode: FallbackMode,
        ) {
            vr.host.mainHandler.postAtTime(
                { vr.triggerFallback(f, spec, ui, mode) },
                vr.host.rendererToken,
                SystemClock.uptimeMillis(),
            )
        }

        private fun scheduleRetry(
            vr: VideoMediaRenderer,
            f: FrameLayout,
            ui: Context,
            nextRetry: Int,
            reason: String,
        ) {
            val renderer = vr.host
            val delayMs = if (vr.currentIsRtsp) {
                RtspPlaybackPolicy.retryDelayMs(spec.retryCount)
            } else {
                VIDEO_RETRY_DELAY_MS * (spec.retryCount + 1)
            }
            Log.i(
                TAG,
                "Scheduling video retry $nextRetry/${renderer.appSettings.mediaRetries} in ${delayMs}ms ($reason)",
            )
            renderer.mainHandler.postAtTime({
                val currentVr = videoRendererRef.get() ?: return@postAtTime
                if (currentVr.host.callback?.isCleanedUp() == false) {
                    currentVr.renderVideo(f, spec.video, nextRetry, ui)
                }
            }, renderer.rendererToken, SystemClock.uptimeMillis() + delayMs)
        }

        private fun trySoftwareDecoderFallback(
            vr: VideoMediaRenderer,
            f: FrameLayout,
            ui: Context,
            error: PlaybackException,
        ): Boolean {
            val isAudioRenderer = RtspPlaybackPolicy.isAudioRendererName(
                (error as? ExoPlaybackException)?.rendererName,
            )
            val allowAfterFirstFrame = vr.currentIsRtsp || !vr.firstFrameRenderedForPlayer
            val canFallback = !isAudioRenderer &&
                allowAfterFirstFrame &&
                vr.canFallbackToSoftware(expectedPlayer) &&
                VideoDecoderPolicy.isVideoDecoderError(error.errorCode, error.cause?.javaClass?.name)
            if (!canFallback) return false

            Log.w(
                TAG,
                "Hardware video decoder failed (${error.errorCodeName}); falling back to software decoder",
            )
            postFallback(vr, f, ui, FallbackMode.ERROR)
            return true
        }
    }

    companion object {
        private const val TAG = "PiPup-Media"
        private const val VIDEO_RETRY_DELAY_MS = 1000L
        private const val DEFAULT_MIN_BUF_MS = 500
        private const val DEFAULT_MAX_BUF_MS = 1000
        private const val DEFAULT_START_BUF_MS = 250
        private const val DEFAULT_REBUFFER_MS = 500

        private fun buildVideoLoadControl(bufferMs: Int?, isRtsp: Boolean): DefaultLoadControl {
            val customBuf = MediaRenderer.lowLatencyBufferDurations(bufferMs)
            val loadConfig = when {
                customBuf != null -> "custom bufferMs=$bufferMs" to customBuf
                isRtsp -> "RTSP instant-start" to MediaRenderer.BufferDurations(
                    RtspPlaybackPolicy.RTSP_MIN_BUFFER_MS,
                    RtspPlaybackPolicy.RTSP_MAX_BUFFER_MS,
                    RtspPlaybackPolicy.RTSP_START_BUFFER_MS,
                    RtspPlaybackPolicy.RTSP_REBUFFER_MS,
                )
                else -> "defaults" to MediaRenderer.BufferDurations(
                    DEFAULT_MIN_BUF_MS,
                    DEFAULT_MAX_BUF_MS,
                    DEFAULT_START_BUF_MS,
                    DEFAULT_REBUFFER_MS,
                )
            }
            val durations = loadConfig.second
            Log.d(
                TAG,
                "Configuring ${loadConfig.first} LoadControl " +
                    "(${durations.minMs}, ${durations.maxMs}, ${durations.startMs}, ${durations.rebufferMs})",
            )
            return DefaultLoadControl.Builder()
                .setBufferDurationsMs(durations.minMs, durations.maxMs, durations.startMs, durations.rebufferMs)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build()
        }
    }
}
