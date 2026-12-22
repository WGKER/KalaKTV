package com.kalaktv.tv.play

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import com.kalaktv.tv.audio.KaraokeMixAudioProcessor
import com.kalaktv.tv.gate.GateOptions
import com.kalaktv.tv.gate.GateRenderersFactory
import com.kalaktv.tv.net.Api
import com.kalaktv.tv.net.Item
import com.kalaktv.tv.net.Settings
import com.kalaktv.tv.pan.PanStreamType
import org.json.JSONObject

/**
 * 按服务端的 `current` 播放一首歌：先取 meta.json（声道落位、字幕类别）和歌词，再用
 * MergingMediaSource 把 video.mp4（仅画面）和 audio.m4a（多声道）放在同一个播放器时钟下。
 * 混音沿用解码闸的 [KaraokeMixAudioProcessor]：伴唱 = 只出伴奏对，原唱 = 叠人声 / 切到原唱对。
 *
 * 只做“播什么、怎么播”，不碰网络协议；上报由 [Listener] 交给调用方。所有方法在主线程调用。
 */
@UnstableApi
class PlaybackController(ctx: Context, private val api: Api, private val listener: Listener) {

    interface Listener {
        /** 新歌的 meta/歌词就绪（或取失败时 meta=null），界面据此换画面。 */
        fun onLoaded(item: Item, meta: SongMeta?, lrc: Lrc)
        /** 状态变化或每秒一次。status ∈ loading/playing/paused/buffering/error。 */
        fun onProgress(qid: Long, status: String, positionMs: Long, durationMs: Long)
        fun onEnded(qid: Long)
        fun onError(qid: Long, message: String)
        /** 网络读取中断、正在重试（true）/ 重试成功恢复（false）。 */
        fun onRetrying(qid: Long, retrying: Boolean) {}
        /**
         * 起播后混音器的结论：[problem]=null 表示原/伴唱混音生效；否则是没生效的原因
         * （放的是原唱：立体声直通或多声道缩混），[decodedChannels] 是解码输出声道数。
         */
        fun onMix(qid: Long, problem: String?, decodedChannels: Int?) {}
        /** 唱完后又被拖回去 / 重唱（又在放了）：之前没送达的 ended 作废。 */
        fun onUnended(qid: Long) {}
        /** 播放中重取了 meta.json（meta_rev 变大，如对调音轨）：落位已实时切换，界面据此刷新。 */
        fun onMetaUpdated(item: Item, meta: SongMeta) {}
    }

    /** 控制 WebSocket 是否连着。断着的时候读不到媒体多半是整个网络断了，不报 play_error，一直重试。 */
    var online: () -> Boolean = { true }

    private val appCtx = ctx.applicationContext
    val mixer = KaraokeMixAudioProcessor()
    val player: ExoPlayer = ExoPlayer.Builder(ctx, GateRenderersFactory(ctx, mixer, GateOptions())).build()
    private val sources = DefaultMediaSourceFactory(ctx)
    private val main = Handler(Looper.getMainLooper())

    /** 正在放（或正在加载）的队列项。 */
    var item: Item? = null
        private set
    var meta: SongMeta? = null
        private set
    var lrc: Lrc = Lrc(emptyList())
        private set
    private var loadGen = 0
    /** 当前 meta 对应的 meta_rev，以及要追的最新值（加载中收到更大的，等加载完再取）。 */
    private var metaRev = 0
    private var wantMetaRev = 0
    private var metaFetchGen = 0
    /** 本次播放对应的 current.restarts（重唱次数）；ended / play_error 带上它，服务端据此拒收重唱之前的旧消息。 */
    var restarts = 0
    private var endedSent = false
    private var errorSent = false
    private var settings = Settings()
    private var lastStatus = ""

    /** 当前直连流信息（null 表示走 NAS 4.0 封装路径）。 */
    var directMedia: DirectMedia? = null
        private set
    private var directSwapped = false
    private var directTrackMode = TrackMode.MULTI_CHANNEL
    private var audioTrackGroups: List<Tracks.Group> = emptyList()

    // 网络类错误的重试（保留位置重新 prepare）。只在 WebSocket 连着时累计时长，超过 RETRY_BUDGET_MS 才算真的失败
    var retrying = false
        private set
    private var retryCount = 0
    private var retryOnlineMs = 0L
    private var lastRetryAt = 0L
    /** 出错时的播放位置：出错后播放器停在 IDLE，界面和上报都按这个位置，不跳回 0。 */
    private var retryPosMs = 0L
    private val retryRunnable = Runnable { retryNow() }

    // 起播后检查混音器是否对这首生效（configureSeq 变了才说明 status 是这首的）
    private var seqAtStart = -1
    private var mixChecked = false
    private var mixChecks = 0
    private val mixRunnable = Runnable { checkMix() }

    val qid: Long? get() = item?.qid
    /** meta.json / 歌词已经取过（成功或失败都算），区分“还在加载”和“加载完但没拿到 meta”。 */
    var loaded = false
        private set

    init {
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                val it = item ?: return
                if (state == Player.STATE_READY) checkMix()
                if (state == Player.STATE_READY && retrying) {
                    Log.i(TAG, "重试成功 qid=${it.qid}（第 $retryCount 次）")
                    retrying = false
                    listener.onRetrying(it.qid, false)
                }
                if (state == Player.STATE_ENDED && !endedSent && !errorSent) {
                    endedSent = true
                    report(force = true)
                    listener.onEnded(it.qid)
                    return
                }
                report(force = true)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) = report(force = true)

            override fun onTracksChanged(tracks: Tracks) {
                audioTrackGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                if (directTrackMode == TrackMode.DUAL_TRACK) {
                    applyDualTrackSelection()
                    checkMix()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val it = item ?: return
                if (errorSent) return
                if (isTransient(error) && scheduleRetry(error)) return
                retrying = false
                errorSent = true
                Log.w(TAG, "播放失败 qid=${it.qid}", error)
                listener.onProgress(it.qid, "error", player.currentPosition, durationMs())
                listener.onError(it.qid, describe(error))
            }
        })
        tick()
    }

    /**
     * 网络 / 读取类错误：Media3 自己已经重试过（1.11.1 DefaultLoadErrorHandlingPolicy：最少 3 次，
     * 间隔 min((n-1)×1 s, 5 s)，约 3 秒就放弃）。这里再保留位置重新 prepare，间隔 RETRY_DELAYS 递增。
     * WebSocket 断着时不计时、不报错，一直等；连着时累计超过 RETRY_BUDGET_MS 才报 play_error。
     * 返回 false = 预算用完，按真失败处理。
     */
    private fun scheduleRetry(error: PlaybackException): Boolean {
        val it = item ?: return false
        val now = SystemClock.elapsedRealtime()
        if (!retrying) {
            retrying = true; retryCount = 0; retryOnlineMs = 0
            retryPosMs = player.currentPosition.coerceAtLeast(0)
            listener.onRetrying(it.qid, true)
        } else if (online()) retryOnlineMs += now - lastRetryAt
        lastRetryAt = now
        if (online() && retryOnlineMs >= RETRY_BUDGET_MS) {
            Log.w(TAG, "重试 ${retryCount} 次、联网状态下 ${retryOnlineMs / 1000}s 仍失败，放弃")
            return false
        }
        val delay = RETRY_DELAYS[minOf(retryCount, RETRY_DELAYS.size - 1)]
        retryCount++
        Log.w(TAG, "读取失败（${error.errorCodeName}），${delay / 1000}s 后第 $retryCount 次重试；WebSocket ${if (online()) "连着" else "断着"}")
        listener.onProgress(it.qid, status(), positionMs(), durationMs())
        main.removeCallbacks(retryRunnable)
        main.postDelayed(retryRunnable, delay)
        return true
    }

    private fun retryNow() {
        if (!retrying || item == null) return
        player.prepare()            // 出错后播放器停在 IDLE、位置保留；prepare 从原位置接着读
    }

    /** WebSocket 重新连上：网多半恢复了，正在等的重试立刻做。 */
    fun onOnline() {
        if (!retrying) return
        main.removeCallbacks(retryRunnable)
        lastRetryAt = SystemClock.elapsedRealtime()     // 断网期间不计入预算
        retryNow()
    }

    /** 加载并从头播放。[item] 必须带 media（ready）。 */
    fun load(item: Item) {
        val my = ++loadGen
        main.removeCallbacks(retryRunnable)
        main.removeCallbacks(mixRunnable)
        retrying = false
        this.item = item
        directMedia = null
        directSwapped = false
        directTrackMode = TrackMode.MULTI_CHANNEL
        audioTrackGroups = emptyList()
        clearAudioTrackOverride()
        restarts = item.restarts
        metaRev = item.metaRev
        wantMetaRev = item.metaRev
        meta = null
        lrc = Lrc(emptyList())
        endedSent = false
        errorSent = false
        loaded = false
        lastStatus = ""
        player.stop()
        player.clearMediaItems()
        listener.onProgress(item.qid, "loading", 0, 0)
        val media = item.media
        if (media?.audio == null) {
            errorSent = true
            listener.onError(item.qid, "这首歌没有可播放的媒体")
            return
        }
        api.backgroundPlay {
            // meta 决定声道落位：网络抖动时多试几次（status<=0 = 没连上），别因为一次超时就放成原唱
            var metaRes = media.meta?.let { api.callBlocking("GET", it, emptyMap(), null) }
            var tries = 1
            while (metaRes != null && metaRes.status <= 0 && tries < 4 && my == loadGen) {
                Thread.sleep(1000L shl (tries - 1)); tries++
                metaRes = api.callBlocking("GET", media.meta!!, emptyMap(), null)
            }
            val m = metaRes?.json?.takeIf { metaRes.ok }?.let { runCatching { SongMeta.parse(it) }.getOrNull() }
            if (my != loadGen) return@backgroundPlay       // 已经换歌：不再取这首的歌词
            val text = if (item.hasLyrics && media.lyrics != null) api.textBlocking(media.lyrics) else null
            val parsed = Lrc.parse(text)
            main.post {
                if (my != loadGen) return@post
                meta = m
                lrc = parsed
                loaded = true
                start(item, m)
                listener.onLoaded(item, m, parsed)
                if (wantMetaRev > metaRev) fetchMeta()
            }
        }
    }

    /**
     * 直连播放（网盘原画流 / maidong 边下边解密流 / 本地 U 盘文件），不经 NAS 封装。
     * 支持自定义 HTTP Headers、自定义 DataSource.Factory、双音轨切换与 2 声道左右分轨。
     */
    fun loadDirect(item: Item, direct: DirectMedia) {
        val my = ++loadGen
        main.removeCallbacks(retryRunnable)
        main.removeCallbacks(mixRunnable)
        retrying = false
        this.item = item
        directMedia = direct
        directSwapped = false
        directTrackMode = direct.trackMode
        audioTrackGroups = emptyList()
        clearAudioTrackOverride()
        restarts = item.restarts
        metaRev = item.metaRev
        wantMetaRev = item.metaRev
        meta = null
        lrc = Lrc.parse(direct.lyricsText)
        endedSent = false
        errorSent = false
        loaded = true
        lastStatus = ""
        player.stop()
        player.clearMediaItems()
        listener.onProgress(item.qid, "loading", 0, 0)

        val routing = direct.initialRouting(swapped = false)
        mixer.setRouting(routing)
        applyVocal()
        seqAtStart = mixer.configureSeq
        mixChecked = false
        mixChecks = 0

        val dsFactory = direct.dataSourceFactory ?: run {
            val httpFactory = DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15_000)
                .setReadTimeoutMs(20_000)
                .apply {
                    if (direct.headers.isNotEmpty()) setDefaultRequestProperties(direct.headers)
                }
            DefaultDataSource.Factory(appCtx, httpFactory)
        }
        // 百度的播放地址没有 .m3u8 后缀，播放器猜不出是 HLS，类型要显式给
        val mediaItem = MediaItem.Builder()
            .setUri(Uri.parse(direct.uri))
            .setMimeType(PanStreamType.mimeTypeOf(direct.uri))
            .build()
        val src = DefaultMediaSourceFactory(dsFactory).createMediaSource(mediaItem)
        player.setMediaSource(src)
        player.prepare()
        player.playWhenReady = !settings.paused && !suspended
        player.volume = settings.musicVolume / 100f
        if (my == loadGen) listener.onLoaded(item, null, lrc)
    }

    /** 对调当前直连流的原/伴唱轨（支持 DUAL_TRACK 与 LR_SPLIT）。返回 null = 已对调，否则是做不了的原因。 */
    fun swapDirectTracks(): String? {
        val dm = directMedia
        swapBlockReason(dm?.let { directTrackMode }, audioTrackGroups.size)?.let { return it }
        if (dm == null) return null
        directSwapped = !directSwapped
        if (directTrackMode == TrackMode.LR_SPLIT) {
            mixer.setRouting(dm.initialRouting(swapped = directSwapped))
        } else {
            applyDualTrackSelection()
        }
        return null
    }

    /**
     * 第 7.2 节 #38：当前这首的 meta_rev 变大 → 重取 meta.json，实时切换声道落位
     * （混音器内部先淡出、换落位、再淡入），不重新加载媒体、不从头播。
     */
    fun onMetaRev(qid: Long, rev: Int) {
        wantMetaRev = MetaRevRule.next(qid, rev, item?.qid, wantMetaRev) ?: return
        if (loaded) fetchMeta()          // 还在加载：加载完再取（load 的 meta 可能是改写前的）
    }

    private fun fetchMeta() {
        val it = item ?: return
        val path = it.media?.meta ?: return
        val my = loadGen
        val fetch = ++metaFetchGen
        val rev = wantMetaRev
        api.backgroundPlay {
            var res = api.callBlocking("GET", path, emptyMap(), null)
            var tries = 1
            while (res.status <= 0 && tries < 4 && my == loadGen && fetch == metaFetchGen) {
                Thread.sleep(1000L shl (tries - 1)); tries++
                res = api.callBlocking("GET", path, emptyMap(), null)
            }
            val m = res.json?.takeIf { res.ok }?.let { j -> runCatching { SongMeta.parse(j) }.getOrNull() }
            main.post {
                if (my != loadGen || fetch != metaFetchGen) return@post      // 换歌了或有更新的一次
                if (m == null) {
                    // 回退到已生效的版本：之后（如重连 snapshot）再看到同一个 meta_rev 还会重取
                    wantMetaRev = metaRev
                    Log.w(TAG, "重取 meta.json 失败（meta_rev $rev）：${res.userMessage}")
                    return@post
                }
                metaRev = rev
                meta = m
                val r = m.routing
                if (r != null) mixer.setRouting(r) else Log.w(TAG, "新 meta 没有可用落位（${m.routingError}），保持原落位")
                // 起播时没落位（直通 / 缩混）混音器里没有混音核，只能等下次加载才生效；不重载媒体
                if (r != null && mixer.activeRouting == null) Log.w(TAG, "这首起播时没有声道落位，新落位要下次播放才生效")
                Log.i(TAG, "meta_rev → $rev，请求声道落位：伴奏 ${r?.let { "${it.instrumentalLeft},${it.instrumentalRight}" }} 人声 ${r?.let { "${it.vocalLeft},${it.vocalRight}" }}")
                listener.onMetaUpdated(it, m)
                // 斜坡几十毫秒；半秒后记一下音频线程上实际生效的落位（诊断用）
                main.postDelayed({ if (my == loadGen) Log.i(TAG, "生效落位：${mixer.activeRouting?.let { a -> "伴奏 ${a.instrumentalLeft},${a.instrumentalRight} 人声 ${a.vocalLeft},${a.vocalRight}" } ?: "无（直通 / 缩混）"}") }, 500)
            }
        }
    }

    private fun start(item: Item, m: SongMeta?) {
        val media = item.media ?: return
        val audioUrl = api.url(media.audio!!) ?: return
        val routing = m?.routing
        if (routing == null) Log.w(TAG, "没有声道落位（${m?.routingError ?: "meta.json 取不到"}），混音直通")
        mixer.setRouting(routing)
        applyVocal()
        seqAtStart = mixer.configureSeq
        mixChecked = false
        mixChecks = 0
        val audio: MediaSource = sources.createMediaSource(MediaItem.fromUri(Uri.parse(audioUrl)))
        val hasVideo = (m?.hasVideo ?: true) && media.video != null
        val src = if (hasVideo) {
            val video = sources.createMediaSource(MediaItem.fromUri(Uri.parse(api.url(media.video!!))))
            MergingMediaSource(false, false, video, audio)
        } else audio
        player.setMediaSource(src)
        player.prepare()
        player.playWhenReady = !settings.paused && !suspended
        player.volume = settings.musicVolume / 100f
    }

    private fun checkMix() {
        val it = item ?: return
        if (mixChecked || !loaded) return
        main.removeCallbacks(mixRunnable)
        if (directTrackMode == TrackMode.DUAL_TRACK) {
            if (audioTrackGroups.isEmpty()) {
                if (++mixChecks < 20) main.postDelayed(mixRunnable, 500)
                return
            }
            mixChecked = true
            val problem = if (audioTrackGroups.size >= 2) null else "只有 ${audioTrackGroups.size} 条音轨，无法切换原/伴唱"
            listener.onMix(it.qid, problem, null)
            return
        }
        if (directTrackMode == TrackMode.SINGLE) {
            mixChecked = true
            listener.onMix(it.qid, "单轨片源，不支持原/伴唱切换", null)
            return
        }
        if (mixer.configureSeq == seqAtStart) {
            // 音频还没配置到这首（视频先就绪等情况），过一会再看；10 秒还没有就不管了
            if (++mixChecks < 20) main.postDelayed(mixRunnable, 500)
            return
        }
        mixChecked = true
        val st = mixer.status
        val problem = if (st.active) null else (st.reason ?: "混音未生效")
        if (problem != null) Log.w(TAG, "混音未生效 qid=${it.qid}：$problem（解码输出 ${st.input?.channelCount} 声道，${if (mixer.foldingDown) "缩混成立体声原唱" else "直通"}）")
        else Log.i(TAG, "混音生效 qid=${it.qid}：解码输出 ${st.input?.channelCount} 声道")
        listener.onMix(it.qid, problem, st.input?.channelCount)
    }

    /** 回到待机：停止播放，清空。 */
    fun stop() {
        loadGen++
        main.removeCallbacks(retryRunnable)
        retrying = false
        item = null
        directMedia = null
        directSwapped = false
        directTrackMode = TrackMode.MULTI_CHANNEL
        audioTrackGroups = emptyList()
        clearAudioTrackOverride()
        meta = null
        lrc = Lrc(emptyList())
        player.stop()
        player.clearMediaItems()
    }

    /**
     * 本机暂停（切到后台、进诊断页）：不改服务端的 paused，只是这台不出声；回来时按服务端设置恢复。
     * 期间照常上报，状态是 paused，手机上看得到。
     */
    var suspended = false
        set(v) {
            if (field == v) return
            field = v
            if (item != null) player.playWhenReady = !v && !settings.paused
            report(force = true)
        }

    fun applySettings(s: Settings) {
        val pausedChanged = s.paused != settings.paused
        settings = s
        applyVocal()
        player.volume = s.musicVolume / 100f
        val want = !s.paused && !suspended
        if (item != null && (pausedChanged || player.playWhenReady != want)) player.playWhenReady = want
    }

    private fun applyVocal() {
        if (directTrackMode == TrackMode.DUAL_TRACK) {
            applyDualTrackSelection()
        } else {
            mixer.vocalLevel = if (settings.original) 1f else 0f
        }
    }

    private fun applyDualTrackSelection() {
        val dm = directMedia ?: return
        val idx = DualTrackSelector.targetTrackIndex(
            audioTrackCount = audioTrackGroups.size,
            accompIndex = dm.accompIndex,
            wantOriginal = settings.original,
            swapped = directSwapped,
        ) ?: return
        val group = audioTrackGroups.getOrNull(idx)?.mediaTrackGroup ?: return
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .addOverride(TrackSelectionOverride(group, 0))
            .build()
    }

    private fun clearAudioTrackOverride() {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .build()
    }

    /** 已经报过 play_error（播放器停在出错状态，restart 不能让它重放，要重新 load）。 */
    val failed: Boolean get() = errorSent

    /** 重唱：从 0 开始并退出暂停（服务端同时会把 paused 设为 false）。 */
    fun restart() {
        if (item == null) return
        if (errorSent) return
        unend()
        player.seekTo(0)
        player.playWhenReady = !suspended
        report(force = true)
    }

    fun seekBy(deltaMs: Long) {
        if (item == null || player.playbackState == Player.STATE_IDLE) return
        val d = durationMs()
        var p = player.currentPosition + deltaMs
        if (d > 0) p = p.coerceAtMost(d - 500)
        player.seekTo(p.coerceAtLeast(0))
        unend()                         // 拖到 d-500 以内，又在放了
        report(force = true)
    }

    private fun unend() {
        if (!endedSent) return
        endedSent = false
        item?.let { listener.onUnended(it.qid) }
    }

    /** 加载中（IDLE，含刚 stop 还留着上一首位置的那一刻）报 0；唱完时不超过总长。 */
    fun positionMs(): Long {
        if (retrying && player.playbackState == Player.STATE_IDLE) return retryPosMs
        if (player.playbackState == Player.STATE_IDLE) return 0
        val p = player.currentPosition.coerceAtLeast(0)
        val d = durationMs()
        return if (d > 0) p.coerceAtMost(d) else p
    }

    fun durationMs(): Long {
        val d = player.duration
        if (d > 0) return d
        return ((item?.durationS ?: 0.0) * 1000).toLong()
    }

    fun status(): String = when {
        item == null -> "loading"
        errorSent -> "error"
        retrying -> if (settings.paused || suspended) "paused" else "buffering"
        player.playbackState == Player.STATE_IDLE -> "loading"
        player.playbackState == Player.STATE_BUFFERING -> if (lastStatus == "" || lastStatus == "loading") "loading" else "buffering"
        player.playbackState == Player.STATE_ENDED -> "paused"
        player.isPlaying -> "playing"
        else -> "paused"
    }

    /** 曾经唱完但 ended 没能送达时（断线），重连后需要重发。 */

    private fun report(force: Boolean) {
        val it = item ?: return
        if (errorSent) return
        val st = status()
        if (!force && st == lastStatus && st != "playing") { /* 状态没变也按秒报，保证手机进度条走 */ }
        lastStatus = st
        listener.onProgress(it.qid, st, positionMs(), durationMs())
    }

    private fun tick() {
        main.postDelayed({
            if (item != null && !errorSent) report(force = false)
            tick()
        }, 1000)
    }

    fun release() {
        main.removeCallbacksAndMessages(null)
        player.release()
    }

    /** 网络断、超时、服务端 5xx：值得重试；404、格式、解码错误：重试也没用。 */
    private fun isTransient(e: PlaybackException): Boolean {
        val causes = generateSequence(e.cause) { it.cause }.take(10).toList()
        val code = causes.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode
        return when (e.errorCode) {
            // IO_UNSPECIFIED 也可能是文件截断（EOFException）：只有原因链里是网络异常才算可重试
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED -> causes.none { it is java.io.EOFException || it is androidx.media3.common.ParserException } &&
                causes.any { it is java.net.SocketException || it is java.net.SocketTimeoutException || it is java.net.UnknownHostException ||
                    it is java.io.InterruptedIOException || (it is HttpDataSource.HttpDataSourceException && it !is HttpDataSource.InvalidResponseCodeException) }
            PlaybackException.ERROR_CODE_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> true
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> code != null && code >= 500
            else -> false
        }
    }

    private fun describe(e: PlaybackException): String {
        val c = e.cause
        return when {
            e.errorCode in 2000..2999 -> "网络或文件读取失败（${e.errorCodeName}）"
            e.errorCode in 3000..3999 -> "文件格式解析失败（${e.errorCodeName}）"
            e.errorCode in 4000..4999 -> "解码失败（${e.errorCodeName}）"
            e.errorCode in 5000..5999 -> "音频输出失败（${e.errorCodeName}）"
            else -> e.errorCodeName + (c?.message?.let { "：$it" } ?: "")
        }.take(200)
    }

    companion object {
        private const val TAG = "KalaPlay"
        /** 重试间隔：2、4、8、15、15… 秒。 */
        private val RETRY_DELAYS = longArrayOf(2_000, 4_000, 8_000, 15_000)
        /** WebSocket 连着的情况下最多重试这么久（约 6–7 次），仍读不到才报 play_error。 */
        const val RETRY_BUDGET_MS = 60_000L

        fun playbackMsg(qid: Long, status: String, pos: Long, dur: Long): JSONObject = JSONObject()
            .put("type", "playback").put("qid", qid).put("status", status)
            .put("position_ms", pos.coerceAtLeast(0)).put("duration_ms", dur.coerceAtLeast(0))
    }
}
