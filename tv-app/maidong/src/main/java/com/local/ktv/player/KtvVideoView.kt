package com.local.ktv.player

import android.content.Context
import android.graphics.Color
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.util.AttributeSet
import android.util.Log
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import tv.danmaku.ijk.media.player.IMediaPlayer
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlayer
import tv.danmaku.ijk.media.player.misc.IMediaDataSource
import tv.danmaku.ijk.media.player.IjkMediaPlayer
import tv.danmaku.ijk.media.player.misc.ITrackInfo

/**
 * Kotlin port of the original MuseVideoView display structure: a FrameLayout
 * containing a ResizeSurfaceView. Playback lives in one shared engine, so page
 * and fullscreen changes only redirect the decoder output surface.
 */
class KtvVideoView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {
    private var surfaceView = KtvSurfaceView(context)
    private var mediaOverlay = false
    private var engine: KtvPlaybackEngine? = null
    private var surfaceCallback: SurfaceHolder.Callback? = null

    init {
        setBackgroundColor(Color.BLACK)
        addView(
            surfaceView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER),
        )
    }

    fun bind(engine: KtvPlaybackEngine) {
        this.engine = engine
    }

    fun setMediaOverlay(enabled: Boolean) {
        mediaOverlay = enabled
        surfaceView.setZOrderMediaOverlay(enabled)
    }

    // IJK 软件渲染用 CPU 锁过的 Surface 不能再交给 MediaCodec（already connected）。
    internal fun renewSurface() {
        val params = surfaceView.layoutParams
        removeView(surfaceView)
        surfaceView = KtvSurfaceView(context)
        surfaceView.setZOrderMediaOverlay(mediaOverlay)
        surfaceCallback?.let(surfaceView.holder::addCallback)
        addView(surfaceView, params)
    }

    fun setVideoURI(uri: Uri) = engine?.setVideoUri(uri) ?: Unit
    fun setOnPreparedListener(listener: MediaPlayer.OnPreparedListener?) = engine?.setOnPreparedListener(listener) ?: Unit
    fun setOnCompletionListener(listener: MediaPlayer.OnCompletionListener?) = engine?.setOnCompletionListener(listener) ?: Unit
    fun setOnErrorListener(listener: MediaPlayer.OnErrorListener?) = engine?.setOnErrorListener(listener) ?: Unit
    fun start() = engine?.start() ?: Unit
    fun pause() = engine?.pause() ?: Unit
    fun seekTo(positionMs: Int) = engine?.seekTo(positionMs) ?: Unit
    fun stopPlayback() = engine?.stop() ?: Unit
    fun setPlaybackVolume(left: Float, right: Float) = engine?.setVolume(left, right) ?: Unit
    fun setTone(step: Int) = engine?.setTone(step) ?: Unit
    fun selectAudioTrack(original: Boolean): Boolean = engine?.selectAudioTrack(original) == true
    fun audioTrackCount(): Int = engine?.audioTrackCount() ?: 0

    /** 当前播放的音频会话 id（供均衡器等音效挂载）；未知返回 0。 */
    fun audioSessionId(): Int = engine?.audioSessionId() ?: 0
    fun selectAudioChannel(channel: Int, volume: Float) = engine?.selectAudioChannel(channel, volume) ?: Unit
    val isPlaying: Boolean get() = engine?.isPlaying == true
    val currentPosition: Int get() = engine?.currentPosition ?: 0
    val duration: Int get() = engine?.duration ?: 0

    internal fun updateVideoSize(width: Int, height: Int) {
        surfaceView.setVideoSize(width, height)
    }

    internal fun installSurfaceCallback(callback: SurfaceHolder.Callback) {
        surfaceCallback?.let(surfaceView.holder::removeCallback)
        surfaceCallback = callback
        surfaceView.holder.addCallback(callback)
    }

    internal fun currentHolder(): SurfaceHolder = surfaceView.holder
}

/** Resize behavior ported from the original ResizeSurfaceView, scale mode 1. */
private class KtvSurfaceView(context: Context) : SurfaceView(context) {
    private var videoWidth = 0
    private var videoHeight = 0

    fun setVideoSize(width: Int, height: Int) {
        videoWidth = width
        videoHeight = height
        if (width > 0 && height > 0) holder.setFixedSize(width, height)
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxWidth = getDefaultSize(videoWidth, widthMeasureSpec).coerceAtLeast(1)
        val maxHeight = getDefaultSize(videoHeight, heightMeasureSpec).coerceAtLeast(1)
        // 保持麦动原版 scale mode 1 的行为: 画面拉伸铺满 16:9 画布并居中。
        // 不要按片源真实比例缩放 —— 3:2/4:3 片源会在 16:9 窗口里产生黑边、画面变小。
        var measuredWidth = maxWidth
        var measuredHeight = measuredWidth * 9 / 16
        if (measuredHeight > maxHeight) {
            measuredHeight = maxHeight
            measuredWidth = measuredHeight * 16 / 9
        }
        setMeasuredDimension(measuredWidth.coerceAtLeast(1), measuredHeight.coerceAtLeast(1))
    }
}

class KtvPlaybackEngine(private val context: Context) {
    private companion object {
        const val TAG = "KtvPlaybackEngine"
        const val FFP_PROP_FLOAT_PLAYBACK_PITCH = 10008
    }

    // 网络曲库沿用 Kala 多声道播放器，和 IJK 共用麦动的画面及遥控操作。
    internal var stream: com.kalaktv.tv.play.PlaybackController? = null
        private set

    // 扫码页在 HTTP 工作线程轮询状态，Media3 的 getter 只能从播放器线程调用。
    @Volatile private var streamPlaying = false

    internal fun useStream(controller: com.kalaktv.tv.play.PlaybackController) {
        releaseIjk()
        // stop() 可能已释放 IJK，但旧 Surface 仍绑定软件渲染器。
        targetView?.renewSurface()
        stream = controller
        controller.player.addListener(object : androidx.media3.common.Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                streamPlaying = isPlaying
            }

            override fun onVideoSizeChanged(size: androidx.media3.common.VideoSize) {
                videoWidth = size.width
                videoHeight = size.height
                targetView?.updateVideoSize(videoWidth, videoHeight)
            }
        })
        controller.player.setVideoSurfaceHolder(targetView?.currentHolder())
    }

    private fun releaseStream() {
        stream?.stop()
        stream?.release()
        stream = null
        streamPlaying = false
    }

    private var programSource: IMediaDataSource? = null
    // DVD 双 AC3：由 Media3 单播放器在同一 period 内切轨，不再准备 ijk 副播放器。
    private var dvdPair = false
    internal val splitDvd get() = dvdPair
    internal fun alternateSource() = if (dvdPair) null else (programSource as? QuarkMediaSource)?.alternate()
    internal val alternateReady get() = (programSource as? QuarkMediaSource)?.windowReady != false
    private var dvd: ExoPlayer? = null
    internal val usingProgramStream get() = programSource != null

    internal fun prepareProgramStream(source: IMediaDataSource, audioOnly: Boolean = false, dvdPair: Boolean = false) {
        releaseStream()
        releaseIjk()
        programSource = source
        this.dvdPair = dvdPair
        prepared = false
        startWhenPrepared = false
        if (dvdPair) {
            targetView?.renewSurface()
            val exo = newDvdPlayer(context, source)
            dvd = exo
            exo.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (dvd === exo) streamPlaying = isPlaying
                }

                override fun onVideoSizeChanged(size: androidx.media3.common.VideoSize) {
                    if (dvd !== exo) return
                    videoWidth = size.width
                    videoHeight = size.height
                    targetView?.updateVideoSize(videoWidth, videoHeight)
                }

                override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                    if (dvd !== exo) return
                    val audio = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                    Log.i(TAG, "DVD tracks=" + audio.size + " selected=" + audio.indexOfFirst { it.isSelected } +
                        " ids=" + audio.joinToString(",") { it.getTrackFormat(0).id.orEmpty() })
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (dvd !== exo) return
                    Log.e(TAG, "DVD playback error=" + error.errorCodeName)
                    errorListener?.onError(null, MediaPlayer.MEDIA_ERROR_UNKNOWN, error.errorCode)
                }

                override fun onPlaybackStateChanged(state: Int) {
                    if (dvd !== exo) return
                    if (state == Player.STATE_ENDED) completionListener?.onCompletion(null)
                    if (state != Player.STATE_READY || prepared) return
                    val audio = exo.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO)
                    Log.i(TAG, "DVD audio selected=$audio")
                    if (!audio) {
                        errorListener?.onError(null, MediaPlayer.MEDIA_ERROR_UNSUPPORTED, 0)
                        return
                    }
                    prepared = true
                    preparedListener?.onPrepared(null)
                    if (dvd === exo && startWhenPrepared) exo.play()
                }
            })
            exo.setVideoSurfaceHolder(targetView?.currentHolder())
            exo.prepare()
            return
        }
        val player = checkNotNull(ensureIjkPlayer()).also {
            configure(it)
            it.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "max-buffer-size", if (audioOnly) 98_304L else 6_291_456L)
            if (audioOnly) {
                it.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "vn", 1L)
            }
        }
        targetView?.currentHolder()?.takeIf { it.surface?.isValid == true }?.let(player::setDisplay)
        player.setDataSource(source)
        player.prepareAsync()
    }

    private var ijkPlayer: IjkMediaPlayer? = null
    private var targetView: KtvVideoView? = null
    @Volatile private var prepared = false
    private var startWhenPrepared = false
    private var preparedListener: MediaPlayer.OnPreparedListener? = null
    private var completionListener: MediaPlayer.OnCompletionListener? = null
    private var errorListener: MediaPlayer.OnErrorListener? = null
    /** 网盘双音轨的主播放器开始、结束缓冲。 */
    internal var bufferingListener: ((Boolean) -> Unit)? = null
    private var videoWidth = 0
    private var videoHeight = 0
    private var toneStep = 0

    val isPlaying: Boolean get() = streamPlaying || prepared && runCatching { ijkPlayer?.isPlaying == true }.getOrDefault(false)
    val currentPosition: Int get() = if (stream == null && !prepared) 0 else runCatching {
        (stream?.positionMs() ?: dvd?.currentPosition ?: ijkPlayer?.currentPosition ?: 0L)
            .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    }.getOrDefault(0)
    val duration: Int get() = if (stream == null && !prepared) 0 else runCatching {
        (stream?.durationMs() ?: dvd?.duration ?: ijkPlayer?.duration ?: 0L)
            .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    }.getOrDefault(0)

    fun setOnPreparedListener(listener: MediaPlayer.OnPreparedListener?) {
        preparedListener = listener
    }

    fun setOnCompletionListener(listener: MediaPlayer.OnCompletionListener?) {
        completionListener = listener
    }

    fun setOnErrorListener(listener: MediaPlayer.OnErrorListener?) {
        errorListener = listener
    }

    fun attach(view: KtvVideoView) {
        targetView = view
        stream?.player?.setVideoSurfaceHolder(view.currentHolder())
        dvd?.setVideoSurfaceHolder(view.currentHolder())
        view.bind(this)
        view.keepScreenOn = true
        view.updateVideoSize(videoWidth, videoHeight)
        view.installSurfaceCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                if (targetView === view) {
                    Log.i(TAG, "surfaceCreated valid=${holder.surface?.isValid == true}")
                    setOutputHolder(holder)
                }
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                if (targetView === view) {
                    Log.i(TAG, "surfaceDestroyed")
                    runCatching { ijkPlayer?.setDisplay(null) }
                }
            }
        })
        view.currentHolder().takeIf { it.surface?.isValid == true }?.let(::setOutputHolder)
    }

    /** [audioOnly] 给常驻静音的原伴唱副播放器用，不解码画面。 */
    fun setVideoUri(uri: Uri, audioOnly: Boolean = false) {
        if (usingProgramStream) releaseIjk()
        releaseStream()
        prepared = false
        startWhenPrepared = false
        Log.i(TAG, "setVideoUri uri=$uri surface=${targetView?.currentHolder()?.surface?.isValid == true}")
        val ijk = ensureIjkPlayer()
        if (ijk != null) {
            val firstAttempt = runCatching { prepareIjkPlayer(ijk, uri, audioOnly) }
            if (firstAttempt.isFailure) {
                Log.e(TAG, "IJK prepare failed; recreating player", firstAttempt.exceptionOrNull())
                releaseIjk()
                val retry = ensureIjkPlayer()
                val retryAttempt = retry?.let { runCatching { prepareIjkPlayer(it, uri, audioOnly) } }
                if (retryAttempt == null || retryAttempt.isFailure) {
                    Log.e(
                        TAG,
                        "IJK recreate failed; platform fallback is disabled",
                        retryAttempt?.exceptionOrNull(),
                    )
                    prepared = false
                    errorListener?.onError(null, MediaPlayer.MEDIA_ERROR_UNKNOWN, 0)
                }
            }
        } else {
            prepared = false
            Log.e(TAG, "IJK unavailable; platform fallback is disabled")
            errorListener?.onError(null, MediaPlayer.MEDIA_ERROR_UNKNOWN, 0)
        }
    }

    private fun prepareIjkPlayer(player: IjkMediaPlayer, uri: Uri, audioOnly: Boolean) {
        player.reset()
        configure(player)
        if (audioOnly) {
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "max-buffer-size", 98_304L)
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "vn", 1L)
        }
        targetView?.currentHolder()?.takeIf { it.surface?.isValid == true }?.let(player::setDisplay)
        val source = if (uri.scheme.equals("file", true)) uri.path.orEmpty() else uri.toString()
        Log.i(TAG, "prepare source=$source surface=${targetView?.currentHolder()?.surface?.isValid == true}")
        player.setDataSource(source)
        player.prepareAsync()
    }

    fun start() {
        stream?.let { it.player.play(); return }
        if (!prepared) {
            startWhenPrepared = true
            Log.i(TAG, "start deferred until prepared")
            return
        }
        dvd?.let { it.play(); return }
        Log.i(TAG, "start prepared player")
        runCatching { ijkPlayer?.start() }
    }

    fun pause() {
        stream?.let { it.player.pause(); return }
        dvd?.let { it.pause(); return }
        startWhenPrepared = false
        runCatching {
            if (ijkPlayer?.isPlaying == true) ijkPlayer?.pause()
        }
    }

    fun seekTo(positionMs: Int) {
        stream?.let { if (positionMs == 0) it.restart() else it.player.seekTo(positionMs.toLong()); return }
        val target = positionMs.coerceAtLeast(0)
        dvd?.let { it.seekTo(target.toLong()); return }
        runCatching {
            ijkPlayer?.seekTo(target.toLong())
        }
    }

    fun stop() {
        releaseStream()
        if (usingProgramStream) releaseIjk()
        startWhenPrepared = false
        prepared = false
        runCatching { ijkPlayer?.stop() }
    }

    fun setVolume(left: Float, right: Float) {
        val safeLeft = left.coerceIn(0f, 1f)
        val safeRight = right.coerceIn(0f, 1f)
        dvd?.let { it.volume = safeLeft; return }
        runCatching { ijkPlayer?.setVolume(safeLeft, safeRight) }
    }

    /** Matches the original 32-bit backend: -5..5 steps, 8% per step. */
    fun setTone(step: Int) {
        toneStep = step.coerceIn(-5, 5)
        ijkPlayer?.let(::applyTone)
    }

    private fun applyTone(player: IjkMediaPlayer) {
        val pitch = 1.0f + toneStep * 0.08f
        runCatching {
            val method = IjkMediaPlayer::class.java.getDeclaredMethod(
                "_setPropertyFloat",
                Int::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
            )
            method.isAccessible = true
            method.invoke(player, FFP_PROP_FLOAT_PLAYBACK_PITCH, pitch)
            Log.i(TAG, "tone step=$toneStep pitch=$pitch")
        }.onFailure { Log.e(TAG, "Cannot apply tone step=$toneStep", it) }
    }

    fun selectAudioTrack(original: Boolean): Boolean = runCatching {
        dvd?.let { return@runCatching it.chooseDvdTrack(original) }
        val ijk = ijkPlayer
        if (ijk != null) {
            val audioTracks = ijk.trackInfo.indices.filter {
                ijk.trackInfo[it].trackType == ITrackInfo.MEDIA_TRACK_TYPE_AUDIO
            }
            if (audioTracks.size < 2) {
                Log.i(TAG, "audio track switch unavailable tracks=$audioTracks original=$original")
                return@runCatching false
            }
            // 原版在没有明确轨道索引时按“第一条音轨=原唱、第二条音轨=伴唱”回退。
            // trackInfo 还可能含有视频轨，所以使用筛选后的音轨顺序。
            val targetTrack = if (original) audioTracks[0] else audioTracks[1]
            val selectedTrack = ijk.getSelectedTrack(ITrackInfo.MEDIA_TRACK_TYPE_AUDIO)
            if (selectedTrack != targetTrack) {
                ijk.selectTrack(targetTrack)
            }
            Log.i(
                TAG,
                "audio track switch tracks=$audioTracks selected=$selectedTrack target=$targetTrack original=$original",
            )
            return@runCatching true
        }
        false
    }.getOrDefault(false)

    fun audioTrackCount(): Int = runCatching {
        ijkPlayer?.trackInfo?.count { it.trackType == ITrackInfo.MEDIA_TRACK_TYPE_AUDIO } ?: 0
    }.getOrDefault(0)

    /**
     * IJK 原生返回的真实 AudioTrack 会话 id（`IjkMediaPlayer_getAudioSessionId`）。
     * 音频均衡器需要它才能把音效挂到本播放器上；播放器尚未建立音轨时返回 0。
     */
    fun audioSessionId(): Int = runCatching { dvd?.audioSessionId ?: ijkPlayer?.audioSessionId ?: 0 }.getOrDefault(0)

    fun selectAudioChannel(channel: Int, volume: Float) {
        val safeVolume = volume.coerceIn(0f, 1f)
        val ijk = ijkPlayer
        if (ijk != null) {
            runCatching {
                ijk.setVolume(safeVolume, safeVolume)
                ijk.seletcAudioChannel(channel)
                Log.i(TAG, "audio channel=$channel volume=$safeVolume")
            }.onFailure { Log.e(TAG, "Cannot select audio channel=$channel", it) }
            return
        }
        when (channel) {
            IjkMediaPlayer.AUDIO_CHANNEL_LEFT -> setVolume(safeVolume, 0f)
            IjkMediaPlayer.AUDIO_CHANNEL_RIGHT -> setVolume(0f, safeVolume)
            else -> setVolume(safeVolume, safeVolume)
        }
    }

    fun release() {
        releasePlayers()
        targetView = null
    }

    /** 释放全部解码器和音频输出，保留画面绑定，之后可直接重新起播。 */
    fun releasePlayers() {
        releaseStream()
        startWhenPrepared = false
        releaseIjk()
    }

    private fun ensureIjkPlayer(): IjkMediaPlayer? {
        ijkPlayer?.let { return it }
        // 必须在播放器启动之前记下目录在不在。
        val logDir = com.local.ktv.AppPaths.nativeLegacyLogDirectory()
        val logDirExisted = logDir.exists()
        return runCatching {
            IjkMediaPlayer().also {
                ijkPlayer = it
                val cleanUp = Runnable { com.local.ktv.AppPaths.removeNativeLegacyLogDirectory(logDir, logDirExisted) }
                cleanUp.run()
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(cleanUp, 1_500L)
            }
        }
            .onFailure { Log.e(TAG, "Cannot create IJK player", it) }
            .getOrNull()
    }

    private fun configure(player: IjkMediaPlayer) {
        player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "start-on-prepared", 0L)
        player.setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "skip_loop_filter", 48L)
        // The switch path seeks the newly opened audio stream back to the
        // rendered position, so audio can remain the A/V master without making
        // the MV chase a future packet after a track change.
        player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "sync-type", 0L)
        player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "framedrop", 0L)
        player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "opensles", 0L)
        player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "soundtouch", 1L)
        player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "overlay-format", IjkMediaPlayer.SDL_FCC_RV16.toLong())
        player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "packet-buffering", 1L)
        player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "max-buffer-size", 6_291_456L)
        player.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "http-detect-range-support", 0L)
        player.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "analyzemaxduration", 100L)
        player.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "probesize", 1_048_576L)
        // Old KTV MPEG-TS files corrupt reference frames in emulator/device OMX decoders.
        // Keep the whole playback path on IJK's bundled FFmpeg decoder.
        player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec", 0L)
        player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-all-videos", 0L)
        player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-auto-rotate", 0L)
        player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-handle-resolution-change", 0L)
        player.setAudioStreamType(AudioManager.STREAM_MUSIC)
        player.setScreenOnWhilePlaying(true)
        applyTone(player)
        bindListeners(player)
    }

    private fun bindListeners(player: IMediaPlayer) {
        player.setOnPreparedListener { preparedPlayer: IMediaPlayer ->
            if (ijkPlayer !== player) return@setOnPreparedListener
            if (usingProgramStream) {
                val selected = runCatching { preparedPlayer.getSelectedTrack(ITrackInfo.MEDIA_TRACK_TYPE_AUDIO) }.getOrDefault(-1)
                Log.i(TAG, "Program prepared audioTracks=${audioTrackCount()} selected=$selected")
                if (selected < 0) {
                    errorListener?.onError(null, MediaPlayer.MEDIA_ERROR_UNSUPPORTED, 0)
                    return@setOnPreparedListener
                }
            }
            prepared = true
            videoWidth = preparedPlayer.videoWidth
            videoHeight = preparedPlayer.videoHeight
            targetView?.updateVideoSize(videoWidth, videoHeight)
            Log.i(TAG, "onPrepared size=${videoWidth}x$videoHeight deferred=$startWhenPrepared")
            preparedListener?.onPrepared(null)
            if (startWhenPrepared && !preparedPlayer.isPlaying) {
                Log.i(TAG, "starting deferred player")
                runCatching { preparedPlayer.start() }
            }
        }
        player.setOnVideoSizeChangedListener { _, width, height, _, _ ->
            if (ijkPlayer !== player) return@setOnVideoSizeChangedListener
            videoWidth = width
            videoHeight = height
            targetView?.updateVideoSize(width, height)
        }
        player.setOnInfoListener { _, what, _ ->
            if (ijkPlayer === player && usingProgramStream) when (what) {
                IMediaPlayer.MEDIA_INFO_BUFFERING_START -> bufferingListener?.invoke(true)
                IMediaPlayer.MEDIA_INFO_BUFFERING_END -> bufferingListener?.invoke(false)
            }
            false
        }
        player.setOnCompletionListener { if (ijkPlayer === player) completionListener?.onCompletion(null) }
        player.setOnErrorListener { _, what, extra ->
            if (ijkPlayer !== player) return@setOnErrorListener true
            prepared = false
            Log.e(TAG, "onError what=$what extra=$extra")
            errorListener?.onError(null, what, extra) ?: true
        }
    }

    private fun setOutputHolder(holder: SurfaceHolder) {
        Log.i(TAG, "setOutputHolder valid=${holder.surface?.isValid == true}")
        runCatching { ijkPlayer?.setDisplay(holder) }
    }

    private fun releaseIjk() {
        prepared = false
        programSource?.close()
        programSource = null
        dvdPair = false
        val previous = dvd
        dvd = null
        previous?.release()
        if (previous != null) streamPlaying = false
        val old = ijkPlayer ?: return
        ijkPlayer = null
        runCatching { old.setDisplay(null) }
        runCatching { old.release() }
    }
}
