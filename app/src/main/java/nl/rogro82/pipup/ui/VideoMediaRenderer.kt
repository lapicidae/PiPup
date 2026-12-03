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
import nl.rogro82.pipup.core.VideoDecoderPolicy
import java.lang.ref.WeakReference

/**
 * Handles Media3 ExoPlayer video and RTSP stream rendering inside [MediaRenderer],
 * including chipset-aware software decoder selection, error fallback, and hardware stall detection.
 */
@UnstableApi
internal class VideoMediaRenderer(private val host: MediaRenderer) {

    internal enum class FallbackMode { NONE, ERROR, STALL }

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

    internal fun triggerSoftwareFallback(
        frame: FrameLayout,
        spec: VideoListenerSpec,
        uiContext: Context,
        mode: FallbackMode,
    ) {
        if (softwareFallbackUsed || host.callback?.isCleanedUp() == true) return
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
                "PiPup-Media",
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

    private fun renderVideoAttempt(
        frame: FrameLayout,
        video: PopupProps.Media.Video,
        retryCount: Int,
        videoContext: Context,
        fallbackMode: FallbackMode,
    ) {
        val isFallback = fallbackMode != FallbackMode.NONE
        if (isFallback) {
            softwareFallbackUsed = true
        } else if (retryCount == 0) {
            softwareFallbackUsed = false
        }
        firstFrameRenderedForPlayer = false
        cancelStallWatchdog()

        val size = host.resolveStreamFrameDimensions(video.width, video.height, video.scale)
        host.callback?.onDimensionsUpdated(size.first, size.second)
        frame.layoutParams.width = size.first
        frame.layoutParams.height = size.second

        releasePlayer(fastTeardown = fallbackMode == FallbackMode.STALL)
        videoView?.let { (it.parent as? ViewGroup)?.removeView(it) }

        val configuredBufferMs = video.bufferMs ?: host.appSettings.defaultBufferMs.takeIf { it > 0 }
        val bufferMs = configuredBufferMs ?: if (isFallback) VideoDecoderPolicy.FALLBACK_BUFFER_MS else null

        val tv = TextureView(videoContext).also {
            videoView = it
            // Use 0.01f (> 0f) so Android's RenderNode does not skip TextureView.draw(),
            // ensuring SurfaceTexture is created while remaining invisible during buffering.
            it.alpha = MediaRenderer.INVISIBLE_SURFACE_ALPHA
            it.isVisible = false
        }
        val p = createConfiguredPlayer(video, tv, bufferMs, isFallback).also { player = it }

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
        isFallback: Boolean,
    ): ExoPlayer {
        val effectiveOverride = video.softwareDecoder
            ?: VideoDecoderPolicy.settingToOverride(host.appSettings.videoDecoderMode)
        val decision = VideoDecoderPolicy.resolveDecision(
            softwareDecoder = effectiveOverride,
            fallbackAttempt = isFallback,
            autoSoftware = VideoDecoderPolicy.autoSoftware(),
        )
        activeDecision = decision
        activeDecoderIsSoftware = decision.useSoftware
        val modeLabel = when {
            isFallback -> "software (fallback)"
            decision.softwareOnly -> "software (forced)"
            decision.useSoftware -> "software (auto)"
            else -> "hardware"
        }
        Log.i(
            "PiPup-Media",
            "Video decoder mode: $modeLabel (effective=$effectiveOverride, " +
                "setting=${host.appSettings.videoDecoderMode})",
        )

        val renderersFactory = DefaultRenderersFactory(host.appContext)
            .setEnableDecoderFallback(true)
            .setMediaCodecSelector(decision.selector())
        val p = ExoPlayer.Builder(host.appContext, renderersFactory)
            .setLoadControl(buildVideoLoadControl(bufferMs))
            .build()
        if (video.muted) {
            // Disable audio entirely: avoids audio-codec failures (e.g. RTSP Opus) and keeps TV audio untouched.
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                .build()
            p.volume = 0f
        } else {
            p.volume = 1f
        }
        p.setVideoTextureView(tv)
        p.repeatMode = Player.REPEAT_MODE_ONE
        val mediaItem = MediaItem.fromUri(video.uri)
        val isRtsp = video.uri.startsWith("rtsp://", ignoreCase = true) ||
            video.uri.startsWith("rtsps://", ignoreCase = true)
        if (isRtsp) {
            p.setMediaSource(RtspMediaSource.Factory().setForceUseRtpTcp(!video.udp).createMediaSource(mediaItem))
        } else {
            p.setMediaItem(mediaItem)
        }
        p.prepare()
        return p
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
                    vr.triggerSoftwareFallback(f, spec, ui, FallbackMode.STALL)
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
                "PiPup-Media",
                "Video decoder initialized: $decoderName (sw=$isSw, initMs=$initializationDurationMs)",
            )
            if (isSw) {
                vr.activeDecoderIsSoftware = true
                vr.cancelStallWatchdog()
            } else if (!vr.firstFrameRenderedForPlayer) {
                armStallFallback(
                    vr,
                    VideoDecoderPolicy.hardwareStallTimeoutMs(spec.bufferMs),
                    "decoder $decoderName produced no first frame",
                )
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            val vr = videoRendererRef.get()?.takeIf { it.player === expectedPlayer }
            if (vr != null && !vr.firstFrameRenderedForPlayer && tracks.containsType(C.TRACK_TYPE_VIDEO)) {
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
            Log.d("PiPup-Media", "onRenderedFirstFrame after $elapsed ms (isPlayerReady=$playerReady)")
            if (playerReady) {
                revealVideo(videoRenderer, f)
            }
        }

        override fun onPlaybackStateChanged(state: Int) {
            val videoRenderer = videoRendererRef.get()?.takeIf { it.player === expectedPlayer }
            val f = frame.get()
            if (videoRenderer == null || f == null) return
            isPlayerReady = (state == Player.STATE_READY)
            if (isPlayerReady && !videoRenderer.firstFrameRenderedForPlayer) {
                armStallFallback(
                    videoRenderer,
                    VideoDecoderPolicy.HARDWARE_READY_STALL_MS,
                    "reached STATE_READY without rendering a frame",
                )
            }
            if (!ready && isPlayerReady) {
                val elapsed = SystemClock.elapsedRealtime() - startTimeMs
                val popupAlreadyVisible = videoRenderer.host.callback?.isReadyCalled() == true
                Log.d(
                    "PiPup-Media",
                    "ExoPlayer reached STATE_READY after $elapsed ms " +
                        "(hasRenderedFirstFrame=$hasRenderedFirstFrame, popupAlreadyVisible=$popupAlreadyVisible)",
                )
                if (hasRenderedFirstFrame || !popupAlreadyVisible) {
                    revealVideo(videoRenderer, f)
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val videoRenderer = videoRendererRef.get()?.takeIf { it.player === expectedPlayer }
            val f = frame.get()
            val ui = uiContextRef.get()
            if (videoRenderer == null || f == null || ui == null) return

            videoRenderer.cancelStallWatchdog()
            if (trySoftwareDecoderFallback(videoRenderer, f, ui, error) || ready) return

            val renderer = videoRenderer.host
            if (spec.retryCount < renderer.appSettings.mediaRetries && renderer.callback?.isCleanedUp() == false) {
                renderer.mainHandler.postAtTime({
                    val vr = videoRendererRef.get() ?: return@postAtTime
                    if (vr.host.callback?.isCleanedUp() == false) {
                        f.removeAllViews()
                        vr.renderVideo(f, spec.video, spec.retryCount + 1, ui)
                    }
                }, renderer.rendererToken, SystemClock.uptimeMillis() + VIDEO_RETRY_DELAY_MS * (spec.retryCount + 1))
            } else {
                renderer.callback?.showPlaceholder(error.errorCodeName)
                renderer.callback?.notifyReady()
                renderer.callback?.adjustHeights()
            }
        }

        private fun trySoftwareDecoderFallback(
            vr: VideoMediaRenderer,
            f: FrameLayout,
            ui: Context,
            error: PlaybackException,
        ): Boolean {
            val isAudioRenderer = (error as? ExoPlaybackException)?.rendererName
                ?.contains("Audio", ignoreCase = true) == true
            val canFallback = !isAudioRenderer &&
                !vr.firstFrameRenderedForPlayer &&
                vr.canFallbackToSoftware(expectedPlayer) &&
                VideoDecoderPolicy.isVideoDecoderError(error.errorCode, error.cause?.javaClass?.name)
            if (!canFallback) return false

            Log.w(
                "PiPup-Media",
                "Hardware video decoder failed (${error.errorCodeName}); falling back to software decoder",
            )
            vr.host.mainHandler.postAtTime({
                vr.triggerSoftwareFallback(f, spec, ui, FallbackMode.ERROR)
            }, vr.host.rendererToken, SystemClock.uptimeMillis())
            return true
        }
    }

    companion object {
        private const val VIDEO_RETRY_DELAY_MS = 1000L
        private const val DEFAULT_MIN_BUF_MS = 500
        private const val DEFAULT_MAX_BUF_MS = 1000
        private const val DEFAULT_START_BUF_MS = 250
        private const val DEFAULT_REBUFFER_MS = 500

        private fun buildVideoLoadControl(bufferMs: Int?): DefaultLoadControl {
            val buf = MediaRenderer.lowLatencyBufferDurations(bufferMs)
            return if (buf != null) {
                Log.d(
                    "PiPup-Media",
                    "Configuring ExoPlayer LoadControl with custom bufferMs=$bufferMs " +
                        "(minBuf=${buf.minMs}, maxBuf=${buf.maxMs}, " +
                        "playbackBuf=${buf.startMs}, rebufferBuf=${buf.rebufferMs})",
                )
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(buf.minMs, buf.maxMs, buf.startMs, buf.rebufferMs)
                    .setPrioritizeTimeOverSizeThresholds(true)
                    .build()
            } else {
                Log.d("PiPup-Media", "Configuring ExoPlayer LoadControl with defaults (500, 1000, 250, 500)")
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(
                        DEFAULT_MIN_BUF_MS,
                        DEFAULT_MAX_BUF_MS,
                        DEFAULT_START_BUF_MS,
                        DEFAULT_REBUFFER_MS,
                    )
                    .setPrioritizeTimeOverSizeThresholds(true)
                    .build()
            }
        }
    }
}
