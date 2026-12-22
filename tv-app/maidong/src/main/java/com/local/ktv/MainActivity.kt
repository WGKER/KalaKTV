package com.local.ktv

import com.kalaktv.tv.net.Item
import com.kalaktv.tv.net.ServerConfig
import com.kalaktv.tv.pan.PanDrive
import com.kalaktv.tv.pan.PanException
import com.kalaktv.tv.pan.PanShare
import com.kalaktv.tv.pan.PanSongDir
import com.kalaktv.tv.pan.PanSongIndex
import com.kalaktv.tv.pan.PanQrPoller
import com.kalaktv.tv.pan.QrStatus
import com.kalaktv.tv.play.Lrc
import com.kalaktv.tv.play.SongMeta
import com.kalaktv.tv.play.PlaybackController

import android.Manifest
import android.app.AlertDialog
import android.content.DialogInterface
import android.content.DialogInterface.OnShowListener
import android.content.Intent
import android.content.Context
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.MediaPlayer.OnCompletionListener
import android.media.MediaPlayer.OnPreparedListener
import android.media.MediaPlayer.TrackInfo
import android.net.ConnectivityManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.View.OnFocusChangeListener
import android.view.View.OnTouchListener
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.AdapterView.OnItemClickListener
import android.widget.AdapterView.OnItemLongClickListener
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.SeekBar.OnSeekBarChangeListener
import android.widget.Space
import android.widget.TextView
import android.widget.TextView.OnEditorActionListener
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.widget.ImageViewCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.local.ktv.KtvStore.Companion.stableId
import com.local.ktv.Song.Companion.local
import com.local.ktv.SongApiClient.init
import com.local.ktv.SongOkDownloadManager.DownloadCallback
import com.local.ktv.SongOkDownloadManager.download
import com.local.ktv.SongOkDownloadManager.getLocalFile
import com.local.ktv.SongOkDownloadManager.isDownloaded
import com.local.ktv.player.PlayerControllerView
import com.local.ktv.player.PlayerControllerView.OnControlListener
import com.local.ktv.player.KtvPlaybackEngine
import com.local.ktv.player.KtvVideoView
import com.local.ktv.player.VocalSwitchHelper
import com.local.ktv.player.VocalSwitchHelper.switchVocal
import tv.danmaku.ijk.media.player.IjkMediaPlayer
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.ArrayDeque
import java.util.Locale
import java.util.LinkedHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.Any
import kotlin.Array
import kotlin.Boolean
import kotlin.ByteArray
import kotlin.Comparator
import kotlin.Exception
import kotlin.Float
import kotlin.FloatArray
import kotlin.Int
import kotlin.IntArray
import kotlin.String
import kotlin.Throws
import kotlin.also
import kotlin.arrayOf
import kotlin.arrayOfNulls
import kotlin.check
import kotlin.floatArrayOf
import kotlin.intArrayOf
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.plus
import kotlin.toString

class MainActivity : AppCompatActivity() {
    private var phoneMic: PhoneMic? = null
    private val main = Handler(Looper.getMainLooper())
    private val keyboardSearchRunnable = Runnable { performSearch() }
    private val io: ExecutorService = Executors.newFixedThreadPool(4)
    private val stateIo: ExecutorService = Executors.newSingleThreadExecutor()

    /**
     * 「切歌 → 公放」专用单线程执行器。
     *
     * ⚠️ **绝不能用 [io] 池**：它只有 4 个线程，"点歌即下即播"这类
     * 几十秒的长任务也在里面。极米 H1S 上并发点几首歌就能把池占满，切歌任务于是一直排队 ——
     * 旧歌播完后彻底没声、按什么都没反应（用户报的"老设备卡死"，新设备因下载快而看不出来）。
     */
    private val randomPlayExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ktv-random-play").apply { isDaemon = true }
    }

    /**
     * 公放候选缓存（本机可播放歌曲）：启动时后台预热一次，下载完成后增量更新。
     *
     * ⚠️ **切歌时不能现扫**：候选来自 `localSongInventory()` + `library.scanLocal()`，
     * 代价是「每个文件在头尾各读约 4.3MB 做 TS 校验」+「遍历 `/storage/ 各挂载点`
     * （老 ROM 上的失效挂载点会让 `File.listFiles()` 永久阻塞）」。新设备上很快，
     * 极米 H1S 上足以让切歌看起来卡死。
     */
    private val randomCandidates = java.util.concurrent.ConcurrentHashMap<String, Song>()
    @Volatile private var randomCandidatesPrimed = false
    @Volatile private var randomCandidatesPriming = false
    private val library = SongLibrary()
    private lateinit var stateDatabase: KtvStateDatabase
    private lateinit var playbackEngine: KtvPlaybackEngine

    /**
     * 获取 KTV 状态存储对象(供 Fragment 访问已点/已唱/收藏/歌单数据)。
     * 
     * @return 全局 KtvStore 实例
     */
    val store: KtvStore = KtvStore()
    private val remoteServer by lazy { LocalRemoteServer(this) }
    @Volatile private var remoteStateVersion = 1L
    @Volatile private var catalogRevision = System.currentTimeMillis()
    private val remoteSongCache = Collections.synchronizedMap(LinkedHashMap<String, Song>())

    private var qrUrl = ""
    private var fullScreenQrOverlay: View? = null
    /** 播放页面右上角「网络未连接」提示。 */
    private var fullScreenNetworkBadge: TextView? = null
    private var updateCheckStarted = false
    private var compactUi = false
    private val remoteNetworkMonitor = object : Runnable {
        override fun run() {
            val ip = localIp().takeIf { LocalRemoteServer.isPrivateIpv4(it) }
            // 无可用局域网 IP 时撤下旧码，不重复重启服务（网络恢复由
            // KtvNetworkMonitor 的回调负责）。
            if (ip.isNullOrEmpty()) {
                if (qrUrl.isNotEmpty()) updateMobileQrOverlay(false)
                main.postDelayed(this, 5000)
                return
            }
            if (ip != remoteServer.address()) {
                remoteServer.stop()
                startRemoteServer()
                // 换网/换 IP 后出口 IP 可能变化, 歌曲源会话必须重建(见 refreshNetworkState)。
                refreshNetworkState("ip-change:$ip", notify = false)
            } else if (qrUrl.isEmpty()) updateMobileQrOverlay()
            main.postDelayed(this, 5000)
        }
    }

    /** 周期向 hbeat.ktvsky.com 上报设备身份,维持歌曲源对"合法设备"的判定。 */
    private var heartbeatTicks = 0

    private val ktvHeartbeatRunnable = object : Runnable {
        override fun run() {
            if (SongApiClient.officialUsed) sendDeviceHeartbeat(boot = false)
            autoCheckUpdate()
            // 每 6 小时留一条健康快照：日志此前只有"事件"(点歌/失败/升级)，
            // 没有"状态样本"，现场排查空间/曲库/网络随时间的变化时缺参照。
            heartbeatTicks++
            if (heartbeatTicks % 6 == 0) logHealthSnapshot()
            scheduleHeartbeat(HEARTBEAT_INTERVAL_MS)
        }
    }

    private fun scheduleHeartbeat(delayMs: Long) {
        heartbeatDueAt = android.os.SystemClock.elapsedRealtime() + delayMs
        main.removeCallbacks(ktvHeartbeatRunnable)
        main.postDelayed(ktvHeartbeatRunnable, delayMs)
    }

    /** 健康快照：版本 / 在线 / 可用空间 / 曲库文件 —— 单行，便于按 HEALTH 检索。 */
    private fun logHealthSnapshot() {
        runCatching {
            val db = AppPaths.databaseFile
            val freeGb = AppPaths.databaseDir.usableSpace / 1024.0 / 1024.0 / 1024.0
            MiliLog.notice(
                "HEALTH ver=${BuildConfig.VERSION_NAME} online=${KtvNetworkMonitor.online}" +
                    " free=${String.format(Locale.ROOT, "%.2f", freeGb)}GB" +
                    " dbExist=${db.exists()} dbMB=${db.length() / 1024 / 1024}" +
                    " root=${AppPaths.root.absolutePath}",
            )
        }
    }
    private val visibleSongs: MutableList<Song> = ArrayList<Song>()
    private val visibleSingers: MutableList<Array<String?>?> = ArrayList<Array<String?>?>()
    private val visiblePlaylists: MutableList<Array<String?>> = ArrayList()
    private val orderQueue: MutableList<Song>? = store.orderQueue
    private val sangHistory = store.sangHistory

    /**
     * 获取当前下载任务列表(供 DownloadListFragment 展示下载队列)。
     * 
     * @return 全局下载任务列表
     */
    val downloads: MutableList<DownloadTask> = ArrayList<DownloadTask>()

    private var content: LinearLayout? = null
    private var header: TextView? = null
    private var status: TextView? = null
    private var progress: ProgressBar? = null
    @Volatile private var databaseBootstrapRunning = false
    private var player: KtvVideoView? = null

    /** 播放器控制层(叠加在 player 之上)  */
    private var playerController: PlayerControllerView? = null
    private var currentMediaPlayer: MediaPlayer? = null
    private var vocalPlayer: MediaPlayer? = null
    private var embeddedVocalEngine: KtvPlaybackEngine? = null
    private var vocalPlayerPrepared = false
    private var pendingVocalPosition = 0
    private var embeddedDualTrackMode = false
    private var embeddedMainTrackOriginal = true

    /**
     * 获取当前正在播放的歌曲(供已点列表标记播放状态)。
     * 
     * @return 当前播放的歌曲,未播放时返回 null
     */
    var currentSong: Song? = null
        private set
    private var currentVocalPath = ""
    private var lyricCurrent: TextView? = null
    private var lyricNext: TextView? = null
    private val lyricLines: MutableList<LyricLine?> = ArrayList<LyricLine?>()
    private val lyricTicker: Runnable = object : Runnable {
        override fun run() {
            updateFullScreenProgress()
            updateLyricView()
            // 播放会话会随歌曲变化，均衡器需要周期性对齐到当前实际播放的会话。
            syncEqualizerSessions()
            if (embeddedDualTrackMode && playWhenPrepared && vocalPlayerPrepared) {
                syncProgramAudio()
            }
            // 播放界面左上角的「当前播放 / 下一首」实时刷新: 无论队列是本地点歌、
            // 手机扫码点歌还是自动切歌而变化, 500ms 内必然同步到界面。
            refreshNowPlayingLabels()
            refreshQuickStates()
            main.postDelayed(this, 500)
        }
    }
    private var search: EditText? = null
    private var songList: ListView? = null
    private var modernSongAdapter: SongListAdapter? = null
    private var queueList: ListView? = null
    private var songAdapter: ArrayAdapter<String?>? = null
    private var queueAdapter: ArrayAdapter<String?>? = null
    private var audioManager: AudioManager? = null
    private var currentPage = "首页"

    private data class FocusBookmark(
        val resourceName: String?,
        val marker: String?,
        val text: String?,
        val groupText: String?,
    )

    private data class FocusReturnPoint(
        val restorePage: () -> Unit,
        val focus: FocusBookmark?,
        val directFocus: View?,
    )

    private val focusReturnStack = ArrayDeque<FocusReturnPoint>()
    private var restoringFocusRoute = false
    private var focusRestoreSerial = 0

    /** 导航按钮列表,用于维护选中态视觉  */

    /** 当前选中的导航索引(-1 表示未选中,如初始主页)  */

    // ===== 分页浏览状态(用于数据库驱动的曲库浏览) =====
    /** 当前浏览模式的页码(从0开始)  */
    private var browsePage = 0

    /** 当前浏览模式的总页数  */
    private var browseTotalPages = 0

    /** 歌曲和排行每页六行，歌手每页两行。 */
    private fun browsePageSize(): Int = when (browseMode) {
        "rank" -> 6
        "singer_list" -> 8
        else -> MuseDatabase.PAGE_SIZE
    }

    /** 当前浏览类型:"hot"/"language"/"wordcount"/"singer"/"search"  */
    private var browseMode = "hot"

    /** 当前浏览的筛选参数(如语种名、歌手ID、搜索关键词等)  */
    private var browseParam: String? = ""

    /** 当前浏览的总记录数  */
    private var browseTotalCount = 0
    private var browseRequestVersion = 0
    private data class BrowseCacheKey(
        val mode: String,
        val param: String,
        val language: String,
        val searchQuery: String,
        val page: Int,
        val pageSize: Int,
    )
    private data class BrowsePageResult(val songs: List<Song>, val total: Int)
    private val browsePageCache = object : LinkedHashMap<BrowseCacheKey, BrowsePageResult>(48, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<BrowseCacheKey, BrowsePageResult>?): Boolean =
            size > 48
    }
    private val browseCountCache = object : LinkedHashMap<String, Int>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?): Boolean = size > 24
    }
    private val browseRequestsInFlight = HashSet<BrowseCacheKey>()
    private val browseDisplayRequests = HashMap<BrowseCacheKey, Int>()
    private var searchScope = "song"
    private var activeSettingsEntries: List<SettingsEntry> = emptyList()
    private var activeSettingsAdapter: SettingsListAdapter? = null
    private var activeSearchQuery = ""
    private var searchLanguage = "全部"
    private var searchContextId = ""
    private var suppressSearchWatcher = false

    /** 用户在大曲库打开前进入了曲库页面，打开完成后需要重放该次查询。 */
    private var pendingCatalogAction: (() -> Unit)? = null

    /** 退到后台期间的播放账本，见 [enterBackground]。 */
    private val background = BackgroundHold<Song>()
    /** 当前这首的起播位置。准备完成前播放器报 0，这时退到后台按它恢复。 */
    private var playbackStartMs = 0
    private var backgroundServerAddress: String? = null
    private var networkChangedInBackground = false
    private var heartbeatDueAt = 0L

    /** 显示分页信息的 TextView  */
    private var pageInfo: TextView? = null
    private var loopOne = false
    private var autoNext = true
    private var songRetryCount = 0 // 播放错误重试计数
    private var playbackPreparing = false
    private var playWhenPrepared = true
    private var playbackGeneration = 0L
    private val pendingQueueSongIds = LinkedHashSet<String>()
    private var suppressCompletionUntil = 0L
    private val autoFullscreenRunnable = Runnable {
        val eligible = hasWindowFocus() && autoFullscreenSeconds > 0 && currentSong != null && playWhenPrepared && !isFullScreen
        Log.d(TAG, "autoFullscreen fired eligible=$eligible seconds=$autoFullscreenSeconds " +
            "song=${currentSong?.let(::stableId)} playing=$playWhenPrepared full=$isFullScreen")
        if (eligible) {
            showFullScreenPlayer()
        }
    }
    private var originalVocal = true
    private var vocalChannelMode = "自动"
    private var musicVolume = KtvStore.DEFAULT_MUSIC_VOLUME
    private var micVolume = 70
    private var tone = 0
    private var atmosphere = "标准"
    private var singMode = "普通演唱"
    private var scoreEnabled = true
    private var marqueeEnabled = true
    private var marqueeText: String? = "欢迎使用 KalaKTV"
    private var playWhileDownloading = false
    private var clearDownloadsOnBoot = false
    private var autoFullscreenSeconds = 30
    private var showUsbSongs = true
    private var autoDeleteSongs = true
    private var reserveStorageGb = 1.0
    private var floatingButtonEnabled = true
    private var songTitleSubtitleEnabled = true
    private var voiceEngineEnabled = true
    private var voiceEngineVolume = 70
    private var lightMode: String? = "自动"
    private var audioDelayMs = 0
    private var screenBrightness = 80
    private var screenMode = "适应屏幕"
    private var doubleScreenEnabled = false
    private var tableBroadcastEnabled = true
    private var tableBroadcastSeconds = 8
    private var tableBroadcastText: String? = "欢迎光临"

    private class LyricLine(val timeMs: Int, val text: String?)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        getWindow().getDecorView().setSystemUiVisibility(
            (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
        )
        if (!hasStoragePermission()) {
            // 授权前不要渲染尚未绑定主题和播放器的首页。
            setContentView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = glass.ui.windowBackground()
                addView(ImageView(context).apply { setImageResource(R.drawable.kala_logo) }, dp(80), dp(80))
                addView(label("KalaKTV", 28, glass.skin.text).apply { gravity = Gravity.CENTER })
                addView(label("允许访问文件后，即可读取本地歌曲和保存曲库", 16, glass.skin.muted).apply {
                    gravity = Gravity.CENTER
                })
                addView(label("允许访问", 17, glass.skin.text).apply {
                    gravity = Gravity.CENTER
                    isFocusable = true
                    glass.action(this)
                    setOnClickListener { requestStorage() }
                }, LinearLayout.LayoutParams(dp(156), dp(44)).apply { topMargin = dp(24) })
            })
            requestStorage()
            return
        }
        setContentView(R.layout.activity_main)
        applyResponsiveLayout()
        // 存储目录建不出来时**不再闪退**（极米 H1S / Android 5.1.1 的历史崩溃点），
        // AppPaths.init 已在 Application.attachBaseContext 里挑好可写根目录。
        if (!AppPaths.ensureDirectories()) {
            Log.w(TAG, "存储目录创建失败: ${AppPaths.storageFacts(this)}")
        }
        store.load()
        loadStateFromStore()
        phoneMic = PhoneMic(applicationContext).also { it.start(micVolume) }
        warmCloudSearchIndexOnce()
        stateDatabase = KtvStateDatabase(applicationContext)
        // 有值说明上次是在后台被系统杀掉的，这次接着放，不算重新打开。
        val saved = SavedPlayback.take(this)
        if (clearDownloadsOnBoot && saved == null) clearDownloadedFilesOnBoot()
        val restoredState = runCatching {
            stateDatabase.restoreOrSeed(orderQueue!!, sangHistory)
        }.getOrElse { KtvStateDatabase.RestoredState(null, "idle") }
        currentSong = restoredState.currentSong
        playWhenPrepared = restoredState.playbackState != "paused"
        runCatching {
            stateDatabase.restoreDownloads().forEach { snapshot ->
                if (snapshot.status == "completed") return@forEach
                // 旧版本会把找不到文件的本地歌曲也记成下载任务。
                if (!OfficialSong.canDownload(snapshot.song)) {
                    stateDatabase.removeDownload(snapshot.song)
                    return@forEach
                }
                snapshot.localPath?.let { snapshot.song.path = it }
                downloads += DownloadTask(snapshot.song).apply {
                    progress = snapshot.progress
                    state = when (snapshot.status) {
                        "queued", "downloading" -> "下载中断，可重试"
                        "completed" -> "完成"
                        "failed" -> "失败：${snapshot.error.orEmpty()}"
                        else -> snapshot.status
                    }
                }
                if (snapshot.status == "queued" || snapshot.status == "downloading") {
                    stateDatabase.updateDownload(
                        snapshot.song,
                        "failed",
                        snapshot.progress,
                        snapshot.localPath,
                        "应用重启，等待重试",
                    )
                }
            }
        }
        applyScreenBrightness()
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager?
        // 初始化 API 客户端 (歌曲下载链接)
        init("abe235a87118f6de", "080027deed4f")
        playbackEngine = KtvPlaybackEngine(applicationContext)
        // ⚠️ STORAGE 探测含真实建目录/写盘与 /proc/mounts 读取，**不能放在主线程**。
        logDeviceBootInfo()
        // 歌曲源窗口/风控到期守卫: 源对陌生出口 IP 可能在短暂窗口后返回 403,
        // 换公网 IP 即恢复。到期时弹一次提示引导用户重启光猫/路由器(重拨换 IP)。
        Eac19WindowGuard.onBlocked = {
            main.post {
                if (isFinishing || isDestroyed) return@post
                tvDialog()
                    .setTitle("歌曲源临时受限")
                    .setMessage(
                        "歌曲源在当前网络(公网 IP)下暂时无法获取新歌播放地址(风控/试用窗口)。\n\n" +
                            "解决办法：重启光猫/路由器重新拨号更换公网 IP，恢复后即可继续点歌。\n\n" +
                            "已缓存的歌曲不受影响，可正常播放。",
                    )
                    .setPositiveButton("知道了", null)
                    .create()
                    .showForTv(DialogInterface.BUTTON_POSITIVE)
            }
        }
        // 初始化新布局的 UI 组件
        initTvLayout()
        // 离开时放的是随机歌曲时不在已点里；已点另有歌就以已点为准。
        val resumeSong = saved?.let { state ->
            orderQueue!!.firstOrNull { stableId(it) == stableId(state.song) } ?: state.song.takeIf { orderQueue.isEmpty() }
        }
        val startupSong = resumeSong ?: restoredState.currentSong ?: orderQueue!!.firstOrNull()
        waitForDiskUntil = android.os.SystemClock.elapsedRealtime() + 15_000L
        startupSong?.let { restoredSong ->
            val playing = resumeSong == null || saved.playing
            if (resumeSong != null && saved.random) RandomPlayQueue.markStarted(resumeSong)
            play(restoredSong, if (resumeSong == null) 0 else saved.positionMs, playing)
            updateBottomBar(restoredSong, playing)
            if (!playing) showPlaybackModeNotice("暂停", true)
        } ?: run {
            // 启动时没有恢复的播放与已点歌曲: 曲库就绪后自动随机播放本地已下载歌曲
            // (与"点歌列表播放完毕自动随机本地歌曲"同一逻辑), 避免开机后空白等待。
            startupRandomPending = true
        }
        // 首页、本地文件、手机麦和扫码服务都不依赖官方曲库。
        showHomePage()
        refreshLibrary {
            if (browseMode == "local") loadLocalCatalogPage()
            sourceReady(CatalogGroup.LOCAL)
            if (startupRandomPending) {
                startupRandomPending = false
                if (autoNext && orderQueue!!.isEmpty() && currentSong == null) {
                    main.postDelayed({ playRandomLocalSong(startup = true) }, 600L)
                }
            }
        }
        SongApiClient.init(this)  // 主线程初始化 JS Bridge
        initializeDatabase()
        startRemoteServer()
        updateMobileQrOverlay()
        // 广告过滤已按需求全部移除: 启动时不再清理任何"注入广告副本"本地文件。
        // 预热公放候选缓存（独立守护线程 + 内部超时），让之后的「切歌 → 公放」零 I/O。
        // 延后一点避开曲库加载/启动高峰，但不影响正确性：预热完成前切歌会走安全兜底路径。
        // 这时已退到后台就不扫盘，切歌时会按需预热。
        main.postDelayed({ if (!background.active) primeRandomCandidates() }, 5_000L)
        main.postDelayed(remoteNetworkMonitor, 5000)
        // 网络状态监测: 断网提示 + 恢复后重建歌曲源会话/重试下载。
        KtvNetworkMonitor.start(applicationContext) { online, initial ->
            onNetworkStateChanged(online, initial)
        }
        // 设备心跳只给官方歌源用：第一次取址前发一次(boot=1)，之后在前台每 3600s 保活。
        SongApiClient.beforeFirstOfficialUse = {
            // 最多等 3 秒，心跳地址不通时不拖住取歌。
            runCatching { sendDeviceHeartbeat(boot = true).join(3_000L) }
            main.post {
                if (!background.active) scheduleHeartbeat(HEARTBEAT_INTERVAL_MS)
            }
        }
        scheduleHeartbeat(HEARTBEAT_INTERVAL_MS)
        main.post(lyricTicker)
        main.postDelayed({ autoCheckUpdate() }, 2500L)
    }

    private fun initializeDatabase(manual: Boolean = false, reset: Boolean = false) {
        if (databaseBootstrapRunning) {
            if (manual) toast("官方曲库正在同步")
            return
        }
        databaseBootstrapRunning = true
        if (manual) toast("正在后台更新官方曲库")
        io.execute {
            var downloaded = false
            val result = runCatching {
                val db = library.muse
                if (reset) {
                    db.close()
                    MuseDatabase.defaultDbFile().delete()
                }
                val available = db.open()
                if (manual || !available || DatabaseBootstrapper.isSyncDue()) {
                    val version = if (reset) null else DatabaseBootstrapper.fetchRemoteVersion()
                        ?: error("无法连接官方曲库")
                    if (!reset && available && version == DatabaseBootstrapper.getLocalDbVersion()) {
                        DatabaseBootstrapper.markSynced()
                    } else {
                        // 下载用临时文件，替换成功再切换读库，失败时仍可使用已有曲库。
                        DatabaseBootstrapper.download { percent, message ->
                            if (manual) main.post {
                                activeSettingsAdapter?.updateSubtitle("曲库", message ?: "正在下载官方曲库 $percent%")
                            }
                        }.getOrThrow()
                        db.close()
                        check(db.open()) { "无法打开官方曲库" }
                        downloaded = true
                    }
                }
            }
            val available = library.muse.isAvailable()
            if (downloaded) {
                synchronized(browsePageCache) { browsePageCache.clear() }
                synchronized(browseCountCache) { browseCountCache.clear() }
            }
            if (available) runCatching { warmRemoteBrowseCache(library.muse.songCount()) }
                .onFailure { Log.w(TAG, "曲库预加载失败", it) }
            main.post {
                if (isDestroyed || isFinishing) return@post
                databaseBootstrapRunning = false
                if (result.isFailure) {
                    Log.w(TAG, "官方曲库同步失败", result.exceptionOrNull())
                    if (manual || !available) toast(if (available) "同步失败，继续使用已有曲库" else
                        "官方曲库暂不可用，可在设置 → 数据设置中重试")
                } else if (manual) toast(if (downloaded) "曲库同步完成" else "曲库已是最新版本")
                activeSettingsAdapter?.let { refreshLibraryStatsAsync(it) }
                val retry = pendingCatalogAction
                pendingCatalogAction = null
                if (available) {
                    sourceReady(CatalogGroup.OFFICIAL)
                    retry?.invoke()
                } else {
                    busy(false, "官方曲库未就绪")
                }
            }
        }
    }

    /** 雲端曲庫暖機是否已啟動。 */
    private val cloudWarmupStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 背景暖機雲端曲庫。
     *
     * 首次查詢要打開 1 GB 的 muse.db 並掃索引, 冷啟動實測可達 50 秒以上。
     * 這裡在介面載入後、以最低優先級線程預跑一次歌名與歌手查詢,
     * 讓使用者第一次真正搜尋時直接命中已載入的資料頁。
     */
    private fun warmCloudSearchIndexOnce() {
        if (!cloudWarmupStarted.compareAndSet(false, true)) return
        main.postDelayed({
            if (background.active) {
                cloudWarmupStarted.set(false) // 回到前台再暖
                return@postDelayed
            }
            Thread({
                runCatching {
                    if (!library.muse.isAvailable()) return@runCatching
                    library.muse.searchSongs("\u7231", 0, 1)
                    library.muse.searchSongsBySingerKeyword("\u5468\u6770\u4f26", 0, 1)
                    Log.i(TAG, "雲端曲庫暖機完成")
                }.onFailure { Log.w(TAG, "雲端曲庫暖機失敗", it) }
            }, "muse-warmup").apply {
                priority = Thread.MIN_PRIORITY
                isDaemon = true
            }.start()
        }, 8_000L)
    }

    private fun warmRemoteBrowseCache(count: Int) {
        val pageSize = MuseDatabase.PAGE_SIZE
        val songs = library.muse.hotSongs(0, pageSize * 2)
        synchronized(browseCountCache) { browseCountCache["hot\u0001\u0001全部\u0001"] = count }
        songs.chunked(pageSize).forEachIndexed { page, pageSongs ->
            val key = BrowseCacheKey("hot", "", "全部", "", page, pageSize)
            synchronized(browsePageCache) { browsePageCache[key] = BrowsePageResult(pageSongs, count) }
        }
    }

    override fun onStart() {
        super.onStart()
        enterForeground()
    }

    /** 按主页键、切到别的应用、息屏都会到这里；弹窗和权限框只触发 onPause，不停歌。 */
    override fun onStop() {
        enterBackground()
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) trimCaches()
    }

    private fun trimCaches() {
        SingerAvatarLoader.trim()
        synchronized(browsePageCache) { browsePageCache.clear() }
    }

    /**
     * 退到后台：停声，释放播放器和手机麦，停掉周期任务和局域网服务。进程留着但保持安静。
     * 正在下载的歌继续下完，界面、已点列表和全屏状态都留在内存里。
     */
    private fun enterBackground() {
        if (!::playbackEngine.isInitialized || background.active) return
        persistRuntimeState()
        val song = currentSong
        val resume = when {
            song != null -> BackgroundHold.Action.Play(
                song, if (playbackPreparing) playbackStartMs else playbackPosition, playWhenPrepared)
            playbackPreparing && playWhenPrepared -> BackgroundHold.Action.Random
            else -> null
        }
        background.enter(resume)
        if (resume is BackgroundHold.Action.Play) SavedPlayback.save(this, SavedPlayback(
            resume.song, resume.positionMs, resume.playing, RandomPlayQueue.isCurrentTrack(resume.song)))
        else SavedPlayback.clear(this)
        Log.i(TAG, "enterBackground $resume")
        // 作废所有在途的准备、播完、出错、取址和随机选歌回调。
        playbackGeneration++
        randomLocalRequestSerial++
        releaseVocalPlayer()
        currentMediaPlayer = null
        playbackEngine.releasePlayers()
        KtvEqualizer.releaseAll()
        main.removeCallbacks(lyricTicker)
        main.removeCallbacks(autoFullscreenRunnable)
        main.removeCallbacks(remoteNetworkMonitor)
        main.removeCallbacks(ktvHeartbeatRunnable)
        backgroundServerAddress = remoteServer.address()
        remoteServer.stop()
        quickSession?.pause()
        closePhoneSearches()
        phoneMic?.release()
        SongApiClient.setBackground(true)
        trimCaches()
    }

    private fun enterForeground() {
        if (!::playbackEngine.isInitialized || !background.active) return
        val action = background.leave()
        SavedPlayback.clear(this)
        Log.i(TAG, "enterForeground $action")
        SongApiClient.setBackground(false)
        phoneMic?.start(micVolume)
        startRemoteServer()
        val address = remoteServer.address()
        val moved = address != null && backgroundServerAddress != null && address != backgroundServerAddress
        if (moved || networkChangedInBackground) refreshNetworkState("foreground", notify = false)
        else if (remoteUrl() != qrUrl) updateMobileQrOverlay()
        networkChangedInBackground = false
        main.postDelayed(remoteNetworkMonitor, 5000)
        scheduleHeartbeat((heartbeatDueAt - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L))
        main.post(lyricTicker)
        warmCloudSearchIndexOnce()
        autoCheckUpdate()
        quickSession?.resume()
        when (action) {
            is BackgroundHold.Action.Play -> play(action.song, action.positionMs, action.playing)
            // 单曲循环走原播放器回到开头，而播放器已经释放，要重新起播。
            is BackgroundHold.Action.Next -> currentSong.takeIf { action.fromCompletion && loopOne }
                ?.let { play(it) } ?: playNext(action.fromCompletion)
            BackgroundHold.Action.Random -> playRandomLocalSong()
            null -> Unit
        }
    }

    @Deprecated("Deprecated in Android")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onDestroy() {
        main.removeCallbacks(keyboardSearchRunnable)
        resetQuickSearch()
        closePhoneSearches()
        phoneMic?.release()
        updateDownload?.cancel()
        super.onDestroy()
        io.shutdownNow()
        main.removeCallbacks(lyricTicker)
        main.removeCallbacks(autoFullscreenRunnable)
        main.removeCallbacks(remoteNetworkMonitor)
        main.removeCallbacks(ktvHeartbeatRunnable)
        KtvNetworkMonitor.stop()
        releaseVocalPlayer()
        if (::playbackEngine.isInitialized) playbackEngine.release()
        if (catalogDelegate.isInitialized()) catalogs.close()
        KtvEqualizer.releaseAll()
        if (isFinishing) {
            // 公放随机清单只在内存中，App 退出即清理（不属于已点清单，也不落盘）。
            RandomPlayQueue.clear()
            // 主动退出不算被系统杀掉，下次打开从头开始。
            SavedPlayback.clear(this)
            MiliLog.info("RANDOM-CLEAR app exit")
        }
        remoteServer.stop()
        library.muse.close()
        stateIo.shutdown()
        runCatching { stateIo.awaitTermination(2, TimeUnit.SECONDS) }
        if (::stateDatabase.isInitialized) stateDatabase.close()
    }

    private var updateDownload: AppUpdateManager.Download? = null

    /** 自动检查：打开应用、网络恢复、回到前台和每小时各看一次到没到时间。没网时不查，也不算查过。 */
    private fun autoCheckUpdate() {
        if (background.active || !KtvNetworkMonitor.online || !AppUpdateManager.autoCheckDue(this)) return
        checkAppUpdate(false)
    }

    private fun checkAppUpdate(manual: Boolean) {
        if (updateCheckStarted) return
        updateCheckStarted = true
        if (manual) toast("正在检查更新...")
        AppUpdateManager.check(BuildConfig.VERSION_NAME) { result ->
            main.post {
                updateCheckStarted = false
                if (isFinishing || isDestroyed) return@post
                // 有新版但这时在后台、没法告诉用户，留到回来再查。
                val unseen = !manual && background.active && result.getOrNull() is AppUpdateManager.Check.Available
                if (!unseen) AppUpdateManager.recordCheck(this, result.isSuccess)
                result.onSuccess { check ->
                    when (check) {
                        is AppUpdateManager.Check.Available -> {
                            // 自动检查的结果晚到时，界面可能已经销毁或退到后台。
                            if (!isFinishing && !isDestroyed && (manual || !background.active)) {
                                showAppUpdateDialog(check.release)
                            }
                        }
                        AppUpdateManager.Check.NotPublished -> if (manual) toast("还没有发布新版本")
                        AppUpdateManager.Check.UpToDate ->
                            if (manual) toast("当前已是最新版本 ${BuildConfig.VERSION_NAME}")
                    }
                }.onFailure { error ->
                    Log.w(TAG, "Update check failed", error)
                    if (manual) toast(error.message ?: "检查更新失败")
                }
            }
        }
    }

    private fun showAppUpdateDialog(release: AppUpdateManager.Release) {
        val notes = release.notes.trim().ifBlank { "发现新版本，建议立即更新。" }
        tvDialog()
            .setTitle("KalaKTV 发现新版本 ${release.version}")
            .setMessage("${release.title}\n\n$notes")
            .setNegativeButton("稍后", null)
            .setPositiveButton("下载并安装") { _, _ -> downloadAppUpdate(release) }
            .create().showForTv(DialogInterface.BUTTON_NEGATIVE)
    }

    private fun downloadAppUpdate(release: AppUpdateManager.Release) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(18), dp(24), dp(12))
        }
        if (!AppUpdateManager.hasDigest(release)) {
            tvDialog().setTitle("不能在线更新")
                .setMessage("这个版本没有提供校验值，无法确认安装包是否完整。请在电脑上下载后用 U 盘安装。")
                .setPositiveButton("确定", null).showForTv(DialogInterface.BUTTON_POSITIVE)
            return
        }
        val value = label("正在下载 ${release.apkName}…", 16, Color.WHITE).apply { gravity = Gravity.CENTER }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        box.addView(value, LinearLayout.LayoutParams(-1, dp(44)))
        box.addView(bar, LinearLayout.LayoutParams(-1, dp(24)))
        val dialog = tvDialog()
            .setTitle("应用更新")
            .setView(box)
            .setNegativeButton("后台下载", null)
            .create()
        dialog.showForTv()
        updateDownload?.cancel()
        updateDownload = AppUpdateManager.download(applicationContext, release, { progress ->
            main.post {
                bar.progress = progress
                value.text = "正在下载 ${release.apkName}… $progress%"
            }
        }) { result ->
            main.post {
                if (isFinishing || isDestroyed) return@post
                dialog.dismiss()
                result.onSuccess { apk ->
                    tvDialog()
                        .setTitle("下载完成")
                        .setMessage("版本 ${release.version} 已下载，是否现在安装？")
                        .setNegativeButton("稍后", null)
                        .setPositiveButton("安装") { _, _ -> AppUpdateManager.install(this, apk) }
                        .create().showForTv(DialogInterface.BUTTON_POSITIVE)
                }.onFailure { error ->
                    tvDialog().setTitle("更新失败")
                        .setMessage(error.message ?: "下载安装包失败")
                        .setPositiveButton("确定", null).showForTv()
                }
            }
        }
    }

    /**
     * XML 保留电视端的大触控/遥控焦点尺寸；窄屏横屏设备在运行时切换紧凑尺寸。
     * 平板及电视继续使用原始布局，手机不会再因固定 370dp 左栏和顶部按钮而溢出。
     */
    private fun applyResponsiveLayout() {
        val config = resources.configuration
        compactUi = config.screenWidthDp < 1000 || config.screenHeightDp < 600
        if (!compactUi) return
        val widthDp = config.screenWidthDp.coerceAtLeast(480)
        val barHeight = dp(52)
        findViewById<ViewGroup?>(R.id.top_bar)?.apply {
            layoutParams = layoutParams.apply { height = barHeight }
            setPadding(dp(10), 0, dp(8), 0)
        }
        findViewById<ViewGroup?>(R.id.bottom_bar)?.apply {
            layoutParams = layoutParams.apply { height = barHeight }
            setPadding(dp(10), 0, dp(10), 0)
        }
        findViewById<View?>(R.id.text_logo)?.layoutParams =
            findViewById<View>(R.id.text_logo).layoutParams.apply { width = dp(34); height = dp(34) }
        findViewById<TextView?>(R.id.top_brand_name)?.apply { textSize = 16f }
        if (widthDp < 760) {
            findViewById<View?>(R.id.top_brand_name)?.visibility = View.GONE
            findViewById<View?>(R.id.btn_top_search)?.visibility = View.GONE
        }
        listOf(
            R.id.btn_top_search, R.id.text_top_order_label, R.id.btn_top_vocal,
            R.id.btn_top_next, R.id.btn_top_pause, R.id.btn_top_replay, R.id.btn_top_tone,
        ).forEach { id ->
            findViewById<TextView?>(id)?.apply {
                textSize = 11f
                setPadding(dp(5), paddingTop, dp(6), paddingBottom)
            }
        }
        findViewById<FrameLayout?>(R.id.content_frame)?.let { frame ->
            (frame.layoutParams as? FrameLayout.LayoutParams)?.apply {
                topMargin = barHeight
                bottomMargin = barHeight
                frame.layoutParams = this
            }
        }
        findViewById<LinearLayout?>(R.id.main_layout)?.setPadding(dp(12), dp(10), dp(12), dp(8))
        findViewById<LinearLayout?>(R.id.home_layout)?.setPadding(dp(12), dp(10), dp(12), dp(8))
        findViewById<LinearLayout?>(R.id.left_column)?.let { left ->
            val desiredWidthDp = (widthDp * 0.34f).toInt().coerceIn(230, 340)
            left.layoutParams = left.layoutParams.apply { width = dp(desiredWidthDp) }
            findViewById<View?>(R.id.player_container)?.layoutParams =
                findViewById<View>(R.id.player_container).layoutParams.apply {
                    height = dp((desiredWidthDp * 9f / 16f).toInt())
                }
        }
        listOf(
            R.id.home_card_regular, R.id.home_card_favorite, R.id.home_card_category,
            R.id.home_card_rank, R.id.home_card_song, R.id.home_card_singer, R.id.home_card_local,
        ).forEach { id ->
            findViewById<TextView?>(id)?.apply { textSize = 15f; setPadding(dp(8), dp(8), dp(8), dp(8)) }
        }
    }

    private fun chromeBarHeight(): Int = dp(if (compactUi) 52 else 64)

    /**
     * 首页视频窗锁定 16:9（全分辨率/屏幕尺寸自适应）。
     *
     * 背景: 首页左列宽度由 layout_weight、高度由剩余空间决定，XML 里没有任何比例约束，
     * 不同分辨率/密度下窗体比例会漂移（实测窄屏设备 2.34:1、TV 1.21:1），而 MV 画面是
     * 16:9 —— 画面填不满窗体，左右(或上下)出现大块黑边，与卡片行/中列宽度互相错位。
     *
     * 做法（纯运行时计算，不写死任何 dp）:
     *   1. 可用高度 = 列高 - 卡片行高 - 列间距；
     *   2. 目标宽度 = 可用高度 × 16/9，上限为行宽的 62%（避免挤占中列/海报列）；
     *   3. 左列宽度改为固定目标宽（剩余宽度按权重还给中列/海报列）；
     *   4. 容器高度 = 目标宽 × 9/16；若受上限约束导致高度有富余，用 spacer 吸收，
     *      卡片行保持贴底，与中列/海报列底边对齐。
     * 通过 GlobalLayout 监听挂载，布局变化（首次布局/切页返回/旋转）时自动重算，
     * 目标值已满足时不做任何改动，不会引发布局抖动。
     */
    private var homeAspectSpacer: View? = null

    private fun applyHomePlayerAspect() {
        val host = findViewById<FrameLayout?>(R.id.home_player_container) ?: return
        val column = host.parent as? LinearLayout ?: return
        val row = column.parent as? LinearLayout ?: return
        if (column.childCount < 2 || column.visibility != View.VISIBLE) return
        if (column.width <= 0 || column.height <= 0 || row.width <= 0) return
        val cards = column.getChildAt(column.childCount - 1)
        val hostLp = host.layoutParams as? LinearLayout.LayoutParams ?: return
        val colLp = column.layoutParams as? LinearLayout.LayoutParams ?: return
        val gap = hostLp.bottomMargin.takeIf { it > 0 } ?: dp(8)
        val cardsH = if (cards.visibility == View.GONE) 0 else cards.height
        val availH = column.height - cardsH - gap
        if (availH <= 0) return
        val rowInner = row.width - row.paddingLeft - row.paddingRight
        val capW = ((rowInner - colLp.leftMargin - colLp.rightMargin) * 0.62f).toInt()
        val targetW = ((availH * 16f) / 9f).toInt().coerceIn(dp(120), capW.coerceAtLeast(dp(120)))
        val targetH = ((targetW * 9f) / 16f).toInt()
        val tolerance = dp(2)
        if (colLp.weight != 0f || kotlin.math.abs(colLp.width - targetW) > tolerance) {
            colLp.weight = 0f
            colLp.width = targetW
            column.layoutParams = colLp
        }
        if (hostLp.weight != 0f || kotlin.math.abs(hostLp.height - targetH) > tolerance) {
            hostLp.weight = 0f
            hostLp.height = targetH
            host.layoutParams = hostLp
        }
        val spacerH = availH - targetH
        val spacer = homeAspectSpacer
        if (spacerH > tolerance) {
            if (spacer == null) {
                val created = Space(this)
                column.addView(
                    created,
                    column.indexOfChild(cards),
                    LinearLayout.LayoutParams(0, 0, 1f),
                )
                homeAspectSpacer = created
            }
        } else if (spacer != null) {
            column.removeView(spacer)
            homeAspectSpacer = null
        }
    }

    /** 在首页列上挂布局监听，驱动 [applyHomePlayerAspect] 自适应。 */
    private fun installHomePlayerAspectGuard() {
        val host = findViewById<FrameLayout?>(R.id.home_player_container) ?: return
        val column = host.parent as? View ?: return
        column.viewTreeObserver.addOnGlobalLayoutListener(
            object : ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    runCatching { applyHomePlayerAspect() }
                        .onFailure { Log.w(TAG, "home player aspect failed", it) }
                    runCatching { applyHomeBottomCardsScale() }
                        .onFailure { Log.w(TAG, "home bottom cards scale failed", it) }
                }
            },
        )
    }

    /**
     * 首页底部三卡(常唱/收藏/分类)与右列卡片同高自适应：
     * 行高直接取右列卡片(home_card_rank)的实际渲染高度，配图占满卡高、
     * 字号按卡高等比缩放 —— 无论分辨率/密度如何，左右两侧视觉一致。
     */
    private fun applyHomeBottomCardsScale() {
        val row = findViewById<LinearLayout?>(R.id.home_bottom_cards_row) ?: return
        val ref = findViewById<View?>(R.id.home_card_rank) ?: return
        if (row.visibility != View.VISIBLE || ref.height <= 0 || row.height <= 0) return
        val target = ref.height
        if (target > 0 && kotlin.math.abs(row.layoutParams.height - target) > dp(2)) {
            row.layoutParams = row.layoutParams.apply { height = target }
        }
    }

    private fun showSearch() {
        showSongs("全部")
    }

    fun showSongs(category: String?) {
        setPage("点歌")
        content!!.removeAllViews()
        val left = panel()
        content!!.addView(left, LinearLayout.LayoutParams(dp(230), -1))
        left.addView(sectionTitle("分类"))
        // 分类按钮:优先使用数据库语种,回退到本地分类
        val cats: MutableList<String?> = ArrayList<String?>()
        if (library.muse.isAvailable()) {
            cats.add("全部")
            cats.addAll(library.muse.languages())
            cats.add("本地")
            cats.add("网络")
        } else {
            cats.addAll(library.categories())
        }
        for (item in cats) {
            left.addView(button(item, View.OnClickListener { v: View? ->
                val cat = (v as TextView).getText().toString()
                if (library.muse.isAvailable() && ("本地" != cat) && ("网络" != cat)) {
                    browseMode = "language"
                    browseParam = cat
                    browsePage = 0
                    loadBrowsePage()
                } else {
                    filterSongs(cat, "")
                }
            }))
        }
        left.addView(button("网络同步", View.OnClickListener { v: View? -> fetchCatalog() }))

        val center = panel()
        content!!.addView(center, LinearLayout.LayoutParams(0, -1, 1f))
        val searchRow = LinearLayout(this)
        searchRow.setGravity(Gravity.CENTER_VERTICAL)
        search = EditText(this)
        search!!.setSingleLine(true)
        search!!.setHint("输入歌名 / 歌手 / 拼音简码")
        search!!.setTextColor(Color.WHITE)
        search!!.setHintTextColor(Color.GRAY)
        search!!.setInputType(InputType.TYPE_CLASS_TEXT)
        search!!.setOnEditorActionListener(OnEditorActionListener { v: TextView?, actionId: Int, event: KeyEvent? ->
            filterSongs(category, search!!.getText().toString())
            true
        })
        searchRow.addView(search, LinearLayout.LayoutParams(0, dp(54), 1f))
        searchRow.addView(
            button("键盘", View.OnClickListener { v: View? -> showKeyboardDialog() }),
            LinearLayout.LayoutParams(dp(110), dp(54))
        )
        searchRow.addView(
            button(
                "搜索",
                View.OnClickListener { v: View? ->
                    filterSongs(
                        category,
                        search!!.getText().toString()
                    )
                }), LinearLayout.LayoutParams(dp(110), dp(54))
        )
        center.addView(searchRow)
        // 分页控制栏
        val pageBar = LinearLayout(this)
        pageBar.setGravity(Gravity.CENTER_VERTICAL)
        pageBar.addView(
            button("上一页", View.OnClickListener { v: View? -> prevPage() }),
            LinearLayout.LayoutParams(dp(110), dp(44))
        )
        pageInfo = label("", 14, GOLD)
        pageInfo!!.setGravity(Gravity.CENTER)
        pageBar.addView(pageInfo, LinearLayout.LayoutParams(0, dp(44), 1f))
        pageBar.addView(
            button("下一页", View.OnClickListener { v: View? -> nextPage() }),
            LinearLayout.LayoutParams(dp(110), dp(44))
        )
        center.addView(pageBar)
        songList = listView()
        songAdapter = tvAdapter()
        songList!!.setAdapter(songAdapter)
        songList!!.setOnItemClickListener(OnItemClickListener { p: AdapterView<*>?, v: View?, pos: Int, id: Long ->
            handleSong(
                visibleSongs.get(pos)
            )
        })
        songList!!.setOnItemLongClickListener(OnItemLongClickListener { p: AdapterView<*>?, v: View?, pos: Int, id: Long ->
            showSongActions(visibleSongs.get(pos))
            true
        })
        center.addView(songList, LinearLayout.LayoutParams(-1, 0, 1f))
        // 默认加载热门歌曲第一页
        if (library.muse.isAvailable()) {
            browseMode = "hot"
            browseParam = ""
            browsePage = 0
            loadBrowsePage()
        } else {
            filterSongs(category, "")
        }
    }

    private fun showSingers() {
        setPage("歌星")
        content!!.removeAllViews()
        val groupPanel = panel()
        content!!.addView(groupPanel, LinearLayout.LayoutParams(dp(190), -1))
        groupPanel.addView(sectionTitle("歌手分类"))

        val singerPanel = panel()
        content!!.addView(singerPanel, LinearLayout.LayoutParams(dp(340), -1))
        singerPanel.addView(sectionTitle("歌星列表"))
        val singers = listView()
        val adapter = tvAdapter()
        singers.setAdapter(adapter)
        singerPanel.addView(singers, LinearLayout.LayoutParams(-1, 0, 1f))

        val songs = panel()
        content!!.addView(songs, LinearLayout.LayoutParams(0, -1, 1f))
        songs.addView(sectionTitle("歌星歌曲"))
        // 分页控制栏
        val pageBar = LinearLayout(this)
        pageBar.setGravity(Gravity.CENTER_VERTICAL)
        pageBar.addView(
            button("上一页", View.OnClickListener { v: View? -> prevPage() }),
            LinearLayout.LayoutParams(dp(100), dp(44))
        )
        pageInfo = label("", 13, GOLD)
        pageInfo!!.setGravity(Gravity.CENTER)
        pageBar.addView(pageInfo, LinearLayout.LayoutParams(0, dp(44), 1f))
        pageBar.addView(
            button("下一页", View.OnClickListener { v: View? -> nextPage() }),
            LinearLayout.LayoutParams(dp(100), dp(44))
        )
        songs.addView(pageBar)
        songList = listView()
        songAdapter = tvAdapter()
        songList!!.setAdapter(songAdapter)
        songList!!.setOnItemClickListener(OnItemClickListener { p: AdapterView<*>?, v: View?, pos: Int, id: Long ->
            handleSong(
                visibleSongs.get(pos)
            )
        })
        songList!!.setOnItemLongClickListener(OnItemLongClickListener { p: AdapterView<*>?, v: View?, pos: Int, id: Long ->
            showSongActions(visibleSongs.get(pos))
            true
        })
        songs.addView(songList, LinearLayout.LayoutParams(-1, 0, 1f))
        singers.setOnItemClickListener(OnItemClickListener { p: AdapterView<*>?, v: View?, pos: Int, id: Long ->
            val singer = adapter.getItem(pos)
            if (library.muse.isAvailable()) {
                browseMode = "singer"
                browseParam = singer
                browsePage = 0
                loadBrowsePage()
            } else {
                visibleSongs.clear()
                for (song in library.allSongs()) {
                    if (isVisibleSong(song) && singerName(song) == singer) visibleSongs.add(song)
                }
                renderSongs()
            }
        })
        // 歌手分类:优先使用数据库区域
        if (library.muse.isAvailable()) {
            val groups =
                arrayOf<String?>("全部歌手", "大陆", "港台", "外国", "中国", "男", "女", "组合")
            for (group in groups) {
                groupPanel.addView(
                    button(
                        group,
                        View.OnClickListener { v: View? ->
                            populateSingerListFromDb(
                                adapter,
                                (v as TextView).getText().toString()
                            )
                        })
                )
            }
            populateSingerListFromDb(adapter, "全部歌手")
        } else {
            val groups = arrayOf<String?>(
                "全部歌手",
                "热门歌手",
                "大陆/内地",
                "港台",
                "日韩",
                "欧美",
                "组合/乐队",
                "其他"
            )
            for (group in groups) {
                groupPanel.addView(
                    button(
                        group,
                        View.OnClickListener { v: View? ->
                            populateSingerList(
                                adapter,
                                (v as TextView).getText().toString()
                            )
                        })
                )
            }
            populateSingerList(adapter, "全部歌手")
        }
    }

    /**
     * 从数据库分页加载歌手列表。
     * 
     * @param adapter 歌手列表适配器
     * @param group   分类组名(全部歌手/大陆/港台/外国/中国/男/女/组合)
     */
    private fun populateSingerListFromDb(adapter: ArrayAdapter<String?>, group: String?) {
        if (!library.muse.isAvailable()) return
        adapter.clear()
        busy(true, "正在加载歌手...")
        io.execute(Runnable {
            var area: String? = null
            var type: String? = null
            if ("大陆" == group) area = "大陆"
            else if ("港台" == group) area = "港台"
            else if ("外国" == group) area = "外国"
            else if ("中国" == group) area = "中国"
            else if ("男" == group) type = "男"
            else if ("女" == group) type = "女"
            else if ("组合" == group) type = "组合"
            val result: MutableList<Array<String?>> = library.muse.singers(area, type, 0, 200)
            main.post(Runnable {
                for (s in result) adapter.add(s[1]) // s[1] 是歌手名
                busy(false, "加载了 " + result.size + " 位歌手")
            })
        })
    }

    private fun showLanguages() {
        setPage("语种")
        content!!.removeAllViews()
        val left = panel()
        content!!.addView(left, LinearLayout.LayoutParams(dp(230), -1))
        left.addView(sectionTitle("语种"))
        val langs: MutableList<String?> = ArrayList<String?>()
        if (library.muse.isAvailable()) {
            langs.add("全部")
            langs.addAll(library.muse.languages())
        } else {
            langs.addAll(library.languages())
        }
        for (language in langs) {
            left.addView(button(language, View.OnClickListener { v: View? ->
                val lang = (v as TextView).getText().toString()
                if (library.muse.isAvailable()) {
                    browseMode = "language"
                    browseParam = lang
                    browsePage = 0
                    loadBrowsePage()
                } else {
                    filterLanguage(lang)
                }
            }))
        }

        val right = panel()
        content!!.addView(right, LinearLayout.LayoutParams(0, -1, 1f))
        right.addView(sectionTitle("语种点歌"))
        // 分页控制栏
        val pageBar = LinearLayout(this)
        pageBar.setGravity(Gravity.CENTER_VERTICAL)
        pageBar.addView(
            button("上一页", View.OnClickListener { v: View? -> prevPage() }),
            LinearLayout.LayoutParams(dp(110), dp(44))
        )
        pageInfo = label("", 14, GOLD)
        pageInfo!!.setGravity(Gravity.CENTER)
        pageBar.addView(pageInfo, LinearLayout.LayoutParams(0, dp(44), 1f))
        pageBar.addView(
            button("下一页", View.OnClickListener { v: View? -> nextPage() }),
            LinearLayout.LayoutParams(dp(110), dp(44))
        )
        right.addView(pageBar)
        songList = listView()
        songAdapter = tvAdapter()
        songList!!.setAdapter(songAdapter)
        songList!!.setOnItemClickListener(OnItemClickListener { p: AdapterView<*>?, v: View?, pos: Int, id: Long ->
            handleSong(
                visibleSongs.get(pos)
            )
        })
        songList!!.setOnItemLongClickListener(OnItemLongClickListener { p: AdapterView<*>?, v: View?, pos: Int, id: Long ->
            showSongActions(visibleSongs.get(pos))
            true
        })
        right.addView(songList, LinearLayout.LayoutParams(-1, 0, 1f))
        if (library.muse.isAvailable()) {
            browseMode = "language"
            browseParam = "全部"
            browsePage = 0
            loadBrowsePage()
        } else {
            filterLanguage("全部")
        }
    }

    private fun showWordCounts() {
        setPage("字数")
        content!!.removeAllViews()
        val left = panel()
        content!!.addView(left, LinearLayout.LayoutParams(dp(230), -1))
        left.addView(sectionTitle("歌名字数"))
        val groups = arrayOf<String?>("全部", "一字", "二字", "三字", "四字", "五字", "六字以上")
        for (group in groups) {
            left.addView(button(group, View.OnClickListener { v: View? ->
                val g = (v as TextView).getText().toString()
                if (library.muse.isAvailable()) {
                    val wc = if ("一字" == g) 1 else if ("二字" == g) 2 else if ("三字" == g)
                        3
                    else
                        if ("四字" == g) 4 else if ("五字" == g) 5 else if ("六字以上" == g) 6 else 0
                    browseMode = "wordcount"
                    browseParam = wc.toString()
                    browsePage = 0
                    loadBrowsePage()
                } else {
                    filterWordCount(g)
                }
            }))
        }

        val right = panel()
        content!!.addView(right, LinearLayout.LayoutParams(0, -1, 1f))
        right.addView(sectionTitle("字数点歌"))
        // 分页控制栏
        val pageBar = LinearLayout(this)
        pageBar.setGravity(Gravity.CENTER_VERTICAL)
        pageBar.addView(
            button("上一页", View.OnClickListener { v: View? -> prevPage() }),
            LinearLayout.LayoutParams(dp(110), dp(44))
        )
        pageInfo = label("", 14, GOLD)
        pageInfo!!.setGravity(Gravity.CENTER)
        pageBar.addView(pageInfo, LinearLayout.LayoutParams(0, dp(44), 1f))
        pageBar.addView(
            button("下一页", View.OnClickListener { v: View? -> nextPage() }),
            LinearLayout.LayoutParams(dp(110), dp(44))
        )
        right.addView(pageBar)
        songList = listView()
        songAdapter = tvAdapter()
        songList!!.setAdapter(songAdapter)
        songList!!.setOnItemClickListener(OnItemClickListener { p: AdapterView<*>?, v: View?, pos: Int, id: Long ->
            handleSong(
                visibleSongs.get(pos)
            )
        })
        songList!!.setOnItemLongClickListener(OnItemLongClickListener { p: AdapterView<*>?, v: View?, pos: Int, id: Long ->
            showSongActions(visibleSongs.get(pos))
            true
        })
        right.addView(songList, LinearLayout.LayoutParams(-1, 0, 1f))
        if (library.muse.isAvailable()) {
            browseMode = "wordcount"
            browseParam = "0"
            browsePage = 0
            loadBrowsePage()
        } else {
            filterWordCount("全部")
        }
    }

    private fun showRank() {
        setPage("排行")
        content!!.removeAllViews()
        val panel = panel()
        content!!.addView(panel, LinearLayout.LayoutParams(-1, -1))
        panel.addView(sectionTitle("热门排行"))
        // 分页控制栏
        val pageBar = LinearLayout(this)
        pageBar.setGravity(Gravity.CENTER_VERTICAL)
        pageBar.addView(
            button("上一页", View.OnClickListener { v: View? -> prevPage() }),
            LinearLayout.LayoutParams(dp(110), dp(44))
        )
        pageInfo = label("", 14, GOLD)
        pageInfo!!.setGravity(Gravity.CENTER)
        pageBar.addView(pageInfo, LinearLayout.LayoutParams(0, dp(44), 1f))
        pageBar.addView(
            button("下一页", View.OnClickListener { v: View? -> nextPage() }),
            LinearLayout.LayoutParams(dp(110), dp(44))
        )
        panel.addView(pageBar)
        songList = listView()
        songAdapter = tvAdapter()
        songList!!.setAdapter(songAdapter)
        songList!!.setOnItemClickListener(OnItemClickListener { p: AdapterView<*>?, v: View?, pos: Int, id: Long ->
            handleSong(
                visibleSongs.get(pos)
            )
        })
        songList!!.setOnItemLongClickListener(OnItemLongClickListener { p: AdapterView<*>?, v: View?, pos: Int, id: Long ->
            showSongActions(visibleSongs.get(pos))
            true
        })
        panel.addView(songList, LinearLayout.LayoutParams(-1, 0, 1f))
        if (library.muse.isAvailable()) {
            browseMode = "hot"
            browseParam = ""
            browsePage = 0
            loadBrowsePage()
        } else {
            visibleSongs.clear()
            for (song in library.allSongs()) {
                if (isVisibleSong(song)) visibleSongs.add(song)
            }
            Collections.sort<Song?>(
                visibleSongs,
                Comparator { a: Song?, b: Song? -> Integer.compare(b!!.playCount, a!!.playCount) })
            renderSongs()
        }
    }

    private fun showQueue() {
        setPage("已点")
        content!!.removeAllViews()
        val panel = panel()
        content!!.addView(panel, LinearLayout.LayoutParams(-1, -1))
        val actions = LinearLayout(this)
        actions.addView(
            button(
                "播放第一首",
                View.OnClickListener { v: View? ->
                    if (!orderQueue!!.isEmpty()) play(
                        orderQueue.get(
                            0
                        )
                    )
                }), LinearLayout.LayoutParams(dp(150), dp(54))
        )
        actions.addView(
            button("切歌", View.OnClickListener { v: View? -> playNext() }),
            LinearLayout.LayoutParams(dp(110), dp(54))
        )
        actions.addView(
            button(
                "置顶",
                View.OnClickListener { v: View? -> moveSelectedQueueToTop() }),
            LinearLayout.LayoutParams(dp(110), dp(54))
        )
        actions.addView(
            button("删除", View.OnClickListener { v: View? -> removeSelectedQueue() }),
            LinearLayout.LayoutParams(dp(110), dp(54))
        )
        actions.addView(button("清空", View.OnClickListener { v: View? ->
            orderQueue!!.clear()
            renderQueue()
            saveState()
        }), LinearLayout.LayoutParams(dp(110), dp(54)))
        panel.addView(actions)
        queueList = listView()
        queueAdapter = tvAdapter()
        queueList!!.setAdapter(queueAdapter)
        queueList!!.setOnItemClickListener(OnItemClickListener { p: AdapterView<*>?, v: View?, pos: Int, id: Long ->
            play(
                orderQueue!!.get(pos)
            )
        })
        panel.addView(queueList, LinearLayout.LayoutParams(-1, 0, 1f))
        renderQueue()
    }

    private fun showSang() {
        setPage("已唱")
        content!!.removeAllViews()
        val panel = panel()
        content!!.addView(panel, LinearLayout.LayoutParams(-1, -1))
        panel.addView(sectionTitle("已唱记录"))
        val list = listView()
        val adapter = tvAdapter()
        for (song in sangHistory) adapter.add(song.displayTitle())
        list.setAdapter(adapter)
        panel.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun showDownloads() {
        setPage("下载")
        content!!.removeAllViews()
        val left = panel()
        content!!.addView(left, LinearLayout.LayoutParams(dp(280), -1))
        left.addView(sectionTitle("下载操作"))
        left.addView(button("同步网络曲库", View.OnClickListener { v: View? -> fetchCatalog() }))
        left.addView(button("设置网络源", View.OnClickListener { v: View? -> showCatalogDialog() }))
        left.addView(
            button(
                "重扫本地歌曲",
                View.OnClickListener { v: View? -> refreshLibrary(null) })
        )
        left.addView(
            button(
                "取消全部下载",
                View.OnClickListener { v: View? -> cancelAllDownloads() })
        )
        left.addView(button("清理已完成", View.OnClickListener { v: View? ->
            for (i in downloads.indices.reversed()) {
                if ("完成" == downloads.get(i).state) downloads.removeAt(i)
            }
            showDownloads()
        }))
        left.addView(button("清理失败任务", View.OnClickListener { v: View? ->
            for (i in downloads.indices.reversed()) {
                if (downloads.get(i).state.startsWith("失败") || "已取消" == downloads.get(i).state) downloads.removeAt(
                    i
                )
            }
            showDownloads()
        }))

        val right = panel()
        content!!.addView(right, LinearLayout.LayoutParams(0, -1, 1f))
        right.addView(sectionTitle("下载队列"))
        val list = listView()
        val adapter = tvAdapter()
        for (task in downloads) adapter.add(task.display())
        list.setAdapter(adapter)
        list.setOnItemClickListener(OnItemClickListener { p: AdapterView<*>?, v: View?, pos: Int, id: Long ->
            if (pos >= 0 && pos < downloads.size) {
                downloads.get(pos).cancelled = true
                downloads.get(pos).state = "正在取消"
                showDownloads()
            }
        })
        right.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun showUdisk() {
        setPage("U盘")
        content!!.removeAllViews()
        val panel = panel()
        content!!.addView(panel, LinearLayout.LayoutParams(-1, -1))
        panel.addView(sectionTitle("本地导入"))
        panel.addView(
            label(
                "请把歌曲放入 ${AppPaths.importDir.absolutePath}、${AppPaths.songsDir.absolutePath}、U盘/KTV 或 U盘/songs，支持 mp4/mkv/avi/mp3/flac/wav。",
                20,
                Color.LTGRAY
            )
        )
        panel.addView(button("扫描导入目录", View.OnClickListener { v: View? ->
            refreshLibrary(
                Runnable { showSongs("本地") })
        }), LinearLayout.LayoutParams(dp(180), dp(58)))
        songList = listView()
        songAdapter = tvAdapter()
        songList!!.setAdapter(songAdapter)
        songList!!.setOnItemClickListener(OnItemClickListener { p: AdapterView<*>?, v: View?, pos: Int, id: Long ->
            handleSong(
                visibleSongs.get(pos)
            )
        })
        panel.addView(songList, LinearLayout.LayoutParams(-1, 0, 1f))
        filterSongs("本地", "")
    }

    fun showSettings() {
        currentTabIndex = 8
        setupTabs()
        showSettingsPage()
    }

    /**
     * 退出确认弹窗(对齐原app风格)
     */
    private fun tvDialog() = AlertDialog.Builder(this, if (glass.skin.dark)
        android.R.style.Theme_Material_Dialog_Alert else android.R.style.Theme_Material_Light_Dialog_Alert)

    private fun AlertDialog.showForTv(
        preferredButton: Int = DialogInterface.BUTTON_NEGATIVE,
        afterShow: (() -> Unit)? = null,
    ): AlertDialog {
        // 异步结果回来时界面可能已经退出，这时弹窗会让应用崩溃。
        if (isFinishing || isDestroyed) return this
        val sourcePage = currentPage
        val sourceView = this@MainActivity.window.decorView.findFocus()
        val sourceFocus = captureFocusBookmark(sourceView)
        setOnShowListener {
            listView?.apply {
                selector = glass.choiceFocus()
                divider = ColorDrawable(glass.skin.line)
                dividerHeight = dp(1)
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    defaultFocusHighlightEnabled = false
                }
            }
            window?.setBackgroundDrawable(glass.dialogBackground())
            findViewById<TextView>(android.R.id.message)?.apply { setTextColor(glass.skin.text); textSize = 20f }
            window?.decorView?.let(TvFocusStyler::installTree)
            listOf(
                DialogInterface.BUTTON_NEGATIVE,
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEUTRAL,
            ).mapNotNull(::getButton).forEach {
                it.textSize = 19f
                glass.action(it, flat = true)
            }
            val preferred = getButton(preferredButton)
                ?: getButton(DialogInterface.BUTTON_NEGATIVE)
                ?: getButton(DialogInterface.BUTTON_POSITIVE)
            val choices = listView
            if (choices != null && choices.count > 0) {
                choices.requestFocusFromTouch()
                choices.setSelection(choices.checkedItemPosition.coerceAtLeast(0))
            }
            else preferred?.let {
                if (it.requestFocus() || it.requestFocusFromTouch()) {
                    it.refreshDrawableState()
                    it.jumpDrawablesToCurrentState()
                    it.invalidate()
                }
            }
            afterShow?.invoke()
        }
        setOnDismissListener {
            if (currentPage == sourcePage) restoreFocusBookmark(sourceFocus, sourceView)
        }
        show()
        return this
    }

    private fun AlertDialog.Builder.showForTv(
        preferredButton: Int = DialogInterface.BUTTON_NEGATIVE,
        afterShow: (() -> Unit)? = null,
    ): AlertDialog = create().showForTv(preferredButton, afterShow)

    /**
     * 弹窗分辨率自适应（在 [showForTv] 的 afterShow 里调用）。
     *
     * TV / 投影 / 盒子的分辨率与 density 差异很大（1280x720、1920x1080，density 1.0~2.0），
     * 固定 dp 尺寸在矮屏上会被屏幕裁掉。这里统一按当前屏幕可用区域收敛：
     * - 宽度取 `min(preferredWidthDp, 屏幕宽 * widthRatio)`；
     * - 高度不交给 `WRAP_CONTENT`，而是把内容所在的 [scroll] 高度限制为
     *   `屏幕高 * heightRatio - 24dp 边框余量`，内容更高时在弹窗内滚动。
     *
     * 这样内容放得下时窗口紧凑，放不下时滚动，任何分辨率下都不会被裁切。
     */
    private fun fitDialogToScreen(
        dialog: AlertDialog,
        scroll: View,
        content: View,
        preferredWidthDp: Int,
        widthRatio: Float = 0.94f,
        heightRatio: Float = 0.92f,
    ) {
        val metrics = resources.displayMetrics
        val availableWidth = (metrics.widthPixels * widthRatio).toInt()
        val availableHeight = (metrics.heightPixels * heightRatio).toInt()
        val width = if (preferredWidthDp > 0) {
            min(dp(preferredWidthDp), availableWidth)
        } else {
            availableWidth
        }

        // 先按最终宽度量一次内容的原始高度：放得下就紧凑，放不下才滚动。
        content.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        // 窗口高度 = 内容 + 24dp 边框余量(与下方显式窗口高度一致), 别再虚留 chrome 空间。
        val maxContentHeight = (availableHeight - dp(24)).coerceAtLeast(dp(120))
        val contentHeight = content.measuredHeight.coerceAtMost(maxContentHeight)
        val params = scroll.layoutParams
        if (params != null) {
            params.width = ViewGroup.LayoutParams.MATCH_PARENT
            params.height = contentHeight
            scroll.layoutParams = params
        } else {
            scroll.layoutParams = android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                contentHeight,
            )
        }
        // 显式设定窗口高度(内容+少量边框余量, 钳制在可用高度内):
        // 部分系统在 show() 后修改子 View 高度不会触发 WRAP_CONTENT 窗口重排,
        // 导致弹窗仍按原始内容高度摆位、底部被顶出屏幕 —— 显式高度可彻底规避。
        dialog.window?.apply {
            setGravity(Gravity.CENTER)
            setLayout(
                width,
                (contentHeight + dp(24)).coerceAtMost(availableHeight),
            )
        }
    }

    private fun AlertDialog.restoreSourceFocusOnDismiss(): AlertDialog {
        val sourcePage = currentPage
        val sourceView = this@MainActivity.window.decorView.findFocus()
        val sourceFocus = captureFocusBookmark(sourceView)
        setOnDismissListener {
            if (currentPage == sourcePage) restoreFocusBookmark(sourceFocus, sourceView)
        }
        return this
    }

    private fun showExitDialog() {
        tvDialog()
            .setTitle("退出确认")
            .setMessage("确定要退出 KalaKTV 吗?")
            .setPositiveButton(
                "确定退出",
                DialogInterface.OnClickListener { d: DialogInterface?, w: Int -> finish() })
            .setNegativeButton("取消", null)
            .create()
            .showForTv(DialogInterface.BUTTON_POSITIVE)
    }

    private fun toggleOriginalVocal() {
        setOriginalVocalMode(!originalVocal)
    }

    /** 按按钮表达的目标模式切换，提示框和实际声道使用同一个目标值。 */
    private fun setOriginalVocalMode(targetOriginal: Boolean) {
        val shouldPlay = playWhenPrepared
        originalVocal = targetOriginal
        applyPlaybackMode()
        saveState()
        showPlaybackModeNotice(if (targetOriginal) "原唱" else "伴唱")
        // 同步状态到控制层
        if (playerController != null) {
            playerController!!.setVocalMode(originalVocal)
        }
        // 更新 TV 布局底部控制栏
        if (textVocalMode != null) {
            textVocalMode.setText(vocalActionText())
        }
        updateBottomBar(currentSong, shouldPlay)
    }

    /** 控制按钮显示下一次动作；播放框提示显示本次切换后实际生效的模式。 */
    private fun vocalActionText(): String = if (originalVocal) "伴唱" else "原唱"

    private fun vocalActionIcon(): Int = if (originalVocal) {
        R.drawable.ott_ic_ctrl_music_accomp
    } else {
        R.drawable.ott_ic_ctrl_music_origin
    }

    /**
     * 初始化播放器控制层的回调。
     * 
     * 
     * 将 [PlayerControllerView] 的按钮事件路由到 MainActivity 的现有播放逻辑:
     * 
     *  * `onPlayPause` → [.togglePlay]
     *  * `onPrev` / `onNext` → [.playPrevSong] / [.playNext]
     *  * `onVocalSwitch` → 使用 [VocalSwitchHelper] 切换原唱/伴唱声道
     *  * `onVolume` → [.showTuningDialog]
     *  * `onFullScreen` → [.showFullScreenPlayer]
     * 
     */
    private fun initPlayerControllerCallbacks() {
        if (playerController == null) return
        playerController!!.setOnControlListener(object : OnControlListener {
            override fun onPlayPause() {
                togglePlay()
            }

            override fun onPrev() {
                playPrevSong()
            }

            override fun onNext() {
                playNext()
            }

            override fun onVocalSwitch(original: Boolean) {
                setOriginalVocalMode(original)
            }

            override fun onVolume() {
                showTuningDialog()
            }

            override fun onFullScreen() {
                showFullScreenPlayer()
            }
        })
    }

    /**
     * 进入全屏播放界面。
     * 
     * 
     * 加载 [FullScreenPlayerFragment] 到 `R.id.container` 容器,
     * 替换当前 MainFragment,并加入回退栈以便返回。
     */
    fun showFullScreenPlayer() {
        if (player == null) player = videoBackground
        if (isFullScreen || player == null || fullScreenContainer == null) return
        main.removeCallbacks(autoFullscreenRunnable)
        playerReturnSurface = player
        playerReturnHost = activePlayerHost
        playerTouchOverlay?.visibility = View.GONE

        fullScreenContainer!!.removeAllViews()
        fullScreenContainer!!.setBackgroundColor(Color.TRANSPARENT)
        fullScreenContainer!!.setOnClickListener {
            setFullScreenChromeVisible(!fullScreenChromeVisible)
        }

        val header = LinearLayout(this)
        header.setGravity(Gravity.CENTER_VERTICAL)
        header.setPadding(dp(12), dp(4), dp(12), dp(4))
        header.setBackgroundColor(Color.TRANSPARENT)
        val logo = ImageView(this)
        logo.setImageResource(R.drawable.kala_logo)
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER)
        header.addView(logo, LinearLayout.LayoutParams(dp(42), dp(42)))
        val song = label(currentAndNextText(), 18, Color.WHITE)
        fullScreenSongInfo = song
        header.addView(song, LinearLayout.LayoutParams(0, dp(48), 1f))
        // 播放页面右上角「网络未连接」提示(仅断网时显示, 网络恢复自动消失)。
        val networkBadge = label("● 网络未连接", 14, Color.WHITE).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(11).toFloat()
                setColor(Color.rgb(198, 40, 74))
                setStroke(dp(1), Color.argb(140, 255, 255, 255))
            }
            includeFontPadding = false
            visibility = if (KtvNetworkMonitor.online) View.GONE else View.VISIBLE
        }
        fullScreenNetworkBadge = networkBadge
        header.addView(
            networkBadge,
            LinearLayout.LayoutParams(dp(if (compactUi) 108 else 124), dp(28)).apply { marginEnd = dp(8) },
        )
        val back = label("返回", 15, Color.WHITE)
        back.setGravity(Gravity.CENTER)
        back.setBackgroundResource(R.drawable.bg_btn_glass)
        back.setOnClickListener(View.OnClickListener { v: View? -> exitFullScreenPlayer() })
        back.visibility = View.GONE
        header.addView(back, LinearLayout.LayoutParams(dp(76), dp(36)))
        val headerParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(52), Gravity.TOP
        )
        headerParams.marginEnd = playbackQrReserve()
        fullScreenContainer!!.addView(header, headerParams)

        val controls = LinearLayout(this)
        controls.orientation = LinearLayout.HORIZONTAL
        controls.gravity = Gravity.CENTER
        controls.clipChildren = false
        controls.clipToPadding = false
        controls.setPadding(dp(12), dp(5), dp(12), dp(5))
        // 半透明深色圆角底衬: 保证图标/文字压在明亮 MV 画面上也清晰可读。
        controls.background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(0xE6101E30.toInt())
            setStroke(dp(1), 0x55FFFFFF)
        }
        val controlItems = ArrayList<View>(7)

        // 与右上角常驻二维码使用同一份预留宽度。
        val qrReserve = playbackQrReserve()
        val screenW = fullScreenContainer?.width?.takeIf { it > 0 }
            ?: resources.displayMetrics.widthPixels
        val controlItemW = minOf(
            dp(78),
            (screenW - qrReserve * 2 - dp(40)) / 7,
        ).coerceAtLeast(dp(52))

        fun addControl(iconRes: Int, text: String, action: () -> Unit): Pair<TextView, ImageView> {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isFocusable = true
                isFocusableInTouchMode = true
                setBackgroundColor(Color.TRANSPARENT)
                id = View.generateViewId()
                clipChildren = false
                clipToPadding = false
            }
            val icon = ImageView(this).apply {
                setImageResource(iconRes)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                alpha = 0.95f
            }
            val caption = label(text, if (compactUi) 13 else 14, Color.WHITE).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                includeFontPadding = false
                setPadding(0, 0, 0, 0)
            }
            item.addView(icon, LinearLayout.LayoutParams(dp(28), dp(30)))
            item.addView(caption, LinearLayout.LayoutParams(-1, dp(24)))
            item.setOnClickListener {
                action()
                if (isFullScreen) setFullScreenChromeVisible(true)
            }
            installPressFeedback(item)
            item.isFocusableInTouchMode = true
            glass.videoControl(item)
            controlItems.add(item)
            val params = LinearLayout.LayoutParams(controlItemW, dp(68))
            params.setMargins(dp(2), 0, dp(2), 0)
            controls.addView(item, params)
            return caption to icon
        }

        addControl(R.drawable.ic_return_order, "返回点歌") { exitFullScreenPlayer() }
        addControl(R.drawable.ott_ic_ctrl_orderlist, "已点") {
            exitFullScreenPlayer()
            showOrderListPage()
        }
        addControl(
            vocalActionIcon(),
            vocalActionText()
        ) {
            toggleOriginalVocal()
        }.also { (text, icon) -> fullScreenVocalText = text; fullScreenVocalIcon = icon }
        addControl(R.drawable.ott_ic_ctrl_switch_song, "切歌") { playNext() }
        addControl(
            if (playWhenPrepared) R.drawable.ott_ic_ctrl_pause else R.drawable.ott_ic_ctrl_play,
            if (playWhenPrepared) "暂停" else "播放"
        ) { togglePlay() }.also { (text, icon) -> fullScreenPauseText = text; fullScreenPauseIcon = icon }
        addControl(R.drawable.ott_ic_ctrl_replay, "重唱") { replay() }
        addControl(R.drawable.ott_ic_ctrl_volume, "调音") { showTuningDialog() }

        controlItems.forEachIndexed { index, item ->
            item.nextFocusLeftId = controlItems.getOrNull(index - 1)?.id ?: item.id
            item.nextFocusRightId = controlItems.getOrNull(index + 1)?.id ?: item.id
            item.nextFocusUpId = item.id
            item.nextFocusDownId = item.id
        }

        val controlsParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(74), Gravity.TOP or Gravity.CENTER_HORIZONTAL
        )
        controlsParams.topMargin = dp(48)
        fullScreenContainer!!.addView(controls, controlsParams)
        fullScreenControls = controls

        val progressRow = LinearLayout(this)
        progressRow.orientation = LinearLayout.HORIZONTAL
        progressRow.gravity = Gravity.CENTER_VERTICAL
        progressRow.setPadding(dp(18), dp(4), dp(18), dp(4))
        progressRow.setBackgroundColor(0xD9101E30.toInt())

        fullScreenSeekBar = SeekBar(this).apply {
            progressTintList = ColorStateList.valueOf(0xFF85C5FF.toInt())
            thumbTintList = progressTintList
            max = 1
            isFocusable = true
            setOnSeekBarChangeListener(object : OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        fullScreenTime?.text = formatPlaybackTime(progress) + " / " +
                            formatPlaybackTime(seekBar?.max ?: 0)
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {
                    fullScreenSeeking = true
                }

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    val position = seekBar?.progress ?: 0
                    runCatching {
                        player?.seekTo(position)
                        prepareExternalVocal(currentSong, position)
                    }
                    fullScreenSeeking = false
                    updateLyricView()
                    persistRuntimeState()
                }
            })
        }
        progressRow.addView(fullScreenSeekBar, LinearLayout.LayoutParams(0, dp(48), 1f))
        fullScreenTime = label("00:00 / 00:00", 14, Color.WHITE).apply {
            gravity = Gravity.CENTER
        }
        progressRow.addView(fullScreenTime, LinearLayout.LayoutParams(dp(132), dp(48)))
        fullScreenContainer!!.addView(
            progressRow,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(58), Gravity.BOTTOM
            )
        )
        fullScreenProgressRow = progressRow

        isFullScreen = true
        videoBackground?.invalidateOutline()
        idleCover?.visibility = View.GONE
        fullScreenContainer!!.setVisibility(View.VISIBLE)
        expandPlayerToFullScreen()
        updateFullScreenQrOverlay()
        setFullScreenChromeVisible(true)
        updateFullScreenProgress()
    }

    private fun exitFullScreenPlayer() {
        if (!isFullScreen || player == null || fullScreenContainer == null) return
        fullScreenContainer!!.removeAllViews()
        fullScreenContainer!!.setOnClickListener(null)
        fullScreenContainer!!.setVisibility(View.GONE)
        isFullScreen = false
        videoBackground?.invalidateOutline()
        refreshNowPlayingLabels()
        playerReturnHost?.let {
            activePlayerHost = it
            applyPlayerBounds(it)
        }
        playerReturnSurface = null
        playerReturnHost = null
        fullScreenPauseText = null
        fullScreenVocalText = null
        fullScreenPauseIcon = null
        fullScreenVocalIcon = null
        fullScreenSongInfo = null
        fullScreenSeekBar = null
        fullScreenTime = null
        fullScreenSeeking = false
        fullScreenControls = null
        fullScreenProgressRow = null
        fullScreenQrOverlay = null
        fullScreenNetworkBadge = null
        fullScreenChromeVisible = false
        main.removeCallbacks(hideFullScreenChromeRunnable)
        scheduleAutoFullscreen()
    }

    private fun setFullScreenChromeVisible(visible: Boolean) {
        if (!isFullScreen && !visible) return
        fullScreenChromeVisible = visible
        fullScreenControls?.visibility = if (visible) View.VISIBLE else View.GONE
        fullScreenProgressRow?.visibility = if (visible) View.VISIBLE else View.GONE
        main.removeCallbacks(hideFullScreenChromeRunnable)
        if (visible && isFullScreen) {
            val controls = fullScreenControls
            if (controls != null && !controls.hasFocus()) {
                controls.getChildAt(0)?.requestFocus()
            }
            main.postDelayed(hideFullScreenChromeRunnable, 5000L)
        }
    }

    private fun updateFullScreenProgress() {
        if (!isFullScreen || player == null || fullScreenSeekBar == null) return
        runCatching {
            val duration = max(0, player!!.duration)
            val position = max(0, player!!.currentPosition)
            if (duration > 0) fullScreenSeekBar!!.max = duration
            if (!fullScreenSeeking) fullScreenSeekBar!!.progress = min(position, max(1, duration))
            fullScreenTime?.text = formatPlaybackTime(position) + " / " + formatPlaybackTime(duration)
        }
    }

    private fun formatPlaybackTime(milliseconds: Int): String {
        val totalSeconds = max(0, milliseconds) / 1000
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return (if (minutes < 10) "0" else "") + minutes + ":" +
            (if (seconds < 10) "0" else "") + seconds
    }

    /**
     * 供 [FullScreenPlayerFragment] 调用打开音量控制面板。
     */
    fun showAudioControlFromFragment() {
        showTuningDialog()
    }

    fun playPrevSong() {
        if (orderQueue!!.isEmpty() || currentSong == null) return
        val index = orderQueue.indexOf(currentSong!!)
        if (index <= 0) {
            // 当前歌曲不在队列或已是首曲,从已唱历史取上一首
            if (!sangHistory.isEmpty()) {
                val prev = sangHistory.get(0)
                orderQueue.add(0, prev)
                sangHistory.removeAt(0)
                saveState()
                play(prev)
            }
            return
        }
        val prev = orderQueue.get(index - 1)
        // 将当前歌曲放回队首
        orderQueue.removeAt(index)
        orderQueue.add(index, prev)
        play(prev)
    }

    private fun setSingMode(mode: String) {
        singMode = mode
        if ("练唱模式" == mode) {
            scoreEnabled = false
        } else if ("评分演唱" == mode) {
            scoreEnabled = true
        } else if ("静音练唱" == mode) {
            scoreEnabled = false
            atmosphere = "静音练唱"
        }
        applyPlaybackMode()
        saveState()
        toast("演唱模式：" + singMode)
    }

    private fun setVocalChannelMode(mode: String) {
        vocalChannelMode = mode
        applyPlaybackMode()
        saveState()
        toast("声道模式：" + vocalChannelMode)
    }
    // ===== 均衡器 =====

    /** 把持久化的 "1.0,-2.0,..." 解析成频段增益数组。 */
    private fun parseEqLevels(raw: String?): FloatArray {
        if (raw.isNullOrBlank()) return FloatArray(0)
        return raw.split(',').mapNotNull { it.trim().toFloatOrNull() }.toFloatArray()
    }

    /**
     * 均衡器滑杆的刻度数。
     *
     * 步进 = 设备增益范围 / 该刻度数，这样刻度会随设备自适应，同时保证 **0 dB 一定落在
     * 某个刻度上**（若写死 2 dB 步进，-15~+15 的范围里就没有 0 dB 这一档，无法调到"平坦"）。
     */
    private val eqSliderSteps = 30

    private fun eqLevelText(level: Float): String =
        (if (level > 0f) "+" else "") + String.format(Locale.ROOT, "%.1f", level)

    /**
     * 让均衡器挂到当前所有实际播放会话上。
     *
     * 会话 id 随歌曲变化(IJK 每次 prepare 都可能重建 AudioTrack)，因此由 500ms 的
     * `lyricTicker` 周期调用：新会话自动挂上，消失的会话延迟释放。
     */
    private fun syncEqualizerSessions() {
        if (KtvEqualizer.attachedSessionCount() == 0 && !KtvEqualizer.enabled) return
        KtvEqualizer.syncSessions(
            listOf(
                player?.audioSessionId() ?: 0,
                vocalPlayer?.audioSessionId ?: 0,
                embeddedVocalEngine?.audioSessionId() ?: 0,
            ),
        )
    }

    /** 均衡器开关/参数变化后的统一收尾：立刻挂载 + 落盘。 */
    private fun applyEqualizerSettings() {
        syncEqualizerSessions()
        saveState()
    }
    /**
     * 「调音」弹窗 —— 播放界面与主界面右上角共用的**唯一**调音入口。
     *
     * 自上而下（全部即时生效，所以没有「完成 / 确认」按钮）：
     *   1. 音量：横向控制杆 —— App 内部输出音量，不改动系统音量；
     *   2. 均衡器开关（默认关闭）；
     *   3. 均衡器预设：自定义（用户改动频段后自动保存）/ 流行 / 摇滚 / 舞曲；
     *   4. EQ 频段调节：竖向控制杆（频段数与增益范围取自设备真实能力）。
     */
    private fun showTuningDialog() {
        val caps = KtvEqualizer.capabilities(this)
        val bandLabels = KtvEqualizer.bandLabels(caps)
        val working = KtvEqualizer.levelsSnapshot().let { saved ->
            FloatArray(caps.bandCount) { saved.getOrElse(it) { 0f } }
        }
        // 分辨率自适应：**文字行全部 wrap_content**（高度由文本决定，永不被压扁/裁字），
        // 只有均衡器频段行是可伸缩的 —— 频段行高 = (可用高度 - 其余固定行) / 频段数，
        // 全部内容一次放下，不需要滚动。
        val metrics = resources.displayMetrics
        val screenHeightDp = metrics.heightPixels / metrics.density
        val compact = screenHeightDp < 620f
        // 紧凑屏固定行合计(dp)：上下边距18 + 标题23 + 分隔线(4+2) + 音量标题18 + 音量杆30 +
        // 开关(4+25) + 预设(4+25) ≈ 153；普通屏 ≈ 252。
        val fixedRowsDp = if (compact) 153f else 252f
        val dialogBudgetDp = screenHeightDp * (if (compact) 0.80f else 0.92f)
        val bandCount = caps.bandCount.coerceAtLeast(1)
        var bandRowHeight = dp(
            ((dialogBudgetDp - fixedRowsDp) / bandCount).coerceIn(if (compact) 24f else 38f, 56f).toInt(),
        )
        Log.i(
            TAG,
            "tuning dialog adaptive: screen=${screenHeightDp}dp compact=$compact " +
                "budget=${dialogBudgetDp}dp fixed=${fixedRowsDp}dp bandRows=$bandCount row=${bandRowHeight}px",
        )

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glass.ui.panelBg()
            setPadding(
                dp(if (compact) 16 else 26),
                dp(if (compact) 8 else 14),
                dp(if (compact) 16 else 26),
                dp(if (compact) 10 else 16),
            )
        }
        TvFocusStyler.suppressFill(panel)

        fun pill(text: String, action: () -> Unit): TextView = TextView(this).apply {
            this.text = text
            textSize = if (compact) 15f else 17f
            setTextColor(glass.skin.text)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setPadding(dp(10), dp(if (compact) 4 else 6), dp(10), dp(if (compact) 4 else 6))
            setOnClickListener { action() }
            glass.action(this)
        }

        // ── 标题 ──
        val titleRow = FrameLayout(this)
        titleRow.addView(
            label("调音", if (compact) 17 else 23, glass.skin.text).apply {
                gravity = Gravity.CENTER
                includeFontPadding = false
                typeface = Typeface.DEFAULT_BOLD
            },
            FrameLayout.LayoutParams(-1, -2),
        )
        val close = label("×", 22, glass.skin.muted).apply {
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            // 圆形底衬让关闭按钮更像可点目标, 而不是一行漂浮的字符。
            glass.action(this)
        }
        titleRow.addView(
            close,
            FrameLayout.LayoutParams(dp(44), dp(38), Gravity.END or Gravity.CENTER_VERTICAL),
        )
        titleRow.addView(pill("手机麦") { showPhoneMicDialog() },
            FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.CENTER_VERTICAL))
        panel.addView(titleRow, LinearLayout.LayoutParams(-1, -2))
        // 标题下的金色渐变分隔线: 两端淡出, 提升弹窗精致感且几乎不占高度。
        panel.addView(
            View(this).apply { setBackgroundColor(glass.skin.line) },
            LinearLayout.LayoutParams(-1, dp(2)).apply { topMargin = dp(if (compact) 4 else 6) },
        )

        // ── 1. 音量：横向控制杆（即时生效）──
        // 交互：遥控器按「确认」进入调节态后才能左右调；触控必须按住滑块才能拖动。
        val volumeTitle = label("音量  $musicVolume%", if (compact) 13 else 16, glass.skin.text).apply {
            typeface = Typeface.DEFAULT_BOLD
        }
        panel.addView(volumeTitle, LinearLayout.LayoutParams(-1, -2))
        var lastVolumeAppliedAt = 0L
        val volumeBar = EqSlider(this).apply {
            setRange(0f, 100f, 100)
            setLevel(musicVolume.toFloat())
            onLevelChanged = { value, fromUser ->
                if (fromUser) {
                    musicVolume = Math.round(value).coerceIn(0, 100)
                    volumeTitle.text = "音量  $musicVolume%"
                    // 按 100ms 节流即时生效，避免每一步都重建音轨。
                    val now = System.currentTimeMillis()
                    if (now - lastVolumeAppliedAt >= 100L) {
                        lastVolumeAppliedAt = now
                        applyPlaybackMode()
                    }
                }
            }
            onInteractionFinished = {
                applyPlaybackMode()
                saveState()
            }
        }
        panel.addView(volumeBar, LinearLayout.LayoutParams(-1, dp(if (compact) 30 else 44)))

        // ── 2. 均衡器开关（默认关闭）──
        lateinit var eqSwitch: TextView
        lateinit var eqArea: LinearLayout
        fun renderEqEnabled() {
            eqSwitch.text = if (KtvEqualizer.enabled) "均衡器：开启" else "均衡器：关闭"
            glass.action(eqSwitch, selected = KtvEqualizer.enabled)
            // 关闭时预设/频段整体降透明度，直观表达"当前不生效"。
            eqArea.alpha = if (KtvEqualizer.enabled) 1f else 0.45f
        }
        eqSwitch = pill(if (KtvEqualizer.enabled) "均衡器：开启" else "均衡器：关闭") {
            KtvEqualizer.setEnabled(!KtvEqualizer.enabled)
            renderEqEnabled()
            applyEqualizerSettings()
            toast(if (KtvEqualizer.enabled) "均衡器已开启" else "均衡器已关闭")
        }
        panel.addView(
            eqSwitch,
            LinearLayout.LayoutParams(dp(if (compact) 170 else 200), -2).apply {
                topMargin = dp(if (compact) 4 else 8)
            },
        )

        eqArea = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(eqArea, LinearLayout.LayoutParams(-1, -2))

        // ── 3. 均衡器预设 ──
        val presetButtons = LinkedHashMap<String, TextView>()
        fun renderPresets() {
            presetButtons.forEach { (name, view) ->
                val active = name == KtvEqualizer.preset
                glass.action(view, selected = active)
            }
        }
        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        eqArea.addView(presetRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(if (compact) 4 else 10) })

        // ── 4. EQ 频段：横向控制杆（每个频段一行：频率 | 滑杆 | 增益）──
        // 刻度文字用无内边距的 caption：高度由文本自身决定, 不会被固定 dp 裁掉。
        fun caption(text: String, sp: Int, color: Int): TextView = TextView(this).apply {
            this.text = text
            textSize = sp.toFloat()
            setTextColor(color)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(0, 0, 0, 0)
        }
        val bars = ArrayList<EqSlider>(bandCount)
        val valueViews = ArrayList<TextView>(bandCount)
        val bandRows = ArrayList<View>(bandCount)
        fun syncBars() {
            val applied = KtvEqualizer.levelsSnapshot()
            for (index in working.indices) {
                working[index] = applied.getOrElse(index) { 0f }
                bars.getOrNull(index)?.setLevel(working[index])
                valueViews.getOrNull(index)?.text = eqLevelText(working[index])
            }
        }
        caps.frequencies.forEachIndexed { index, _ ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(
                caption(
                    bandLabels.getOrElse(index) { "${index + 1}" } + "Hz",
                    if (compact) 12 else 13,
                    glass.skin.muted,
                ),
                LinearLayout.LayoutParams(dp(62), -1),
            )
            val value = caption(
                eqLevelText(working.getOrElse(index) { 0f }),
                if (compact) 12 else 13,
                glass.skin.muted,
            )
            valueViews.add(value)
            val bar = EqSlider(this).apply {
                setRange(caps.minDb, caps.maxDb, eqSliderSteps, zeroLine = true)
                setLevel(working.getOrElse(index) { 0f })
                onLevelChanged = { level, fromUser ->
                    if (fromUser) {
                        working[index] = level
                        value.text = eqLevelText(level)
                        value.setTextColor(
                            if (level == 0f) glass.skin.muted else glass.skin.accent,
                        )
                        // 用户手动改动 → 预设转为「自定义」并自动保存。
                        KtvEqualizer.setLevels(working.copyOf())
                        KtvEqualizer.markCustomPreset()
                        renderPresets()
                        applyEqualizerSettings()
                    }
                }
                onInteractionFinished = { applyEqualizerSettings() }
            }
            bars.add(bar)
            row.addView(bar, LinearLayout.LayoutParams(0, -1, 1f))
            row.addView(value, LinearLayout.LayoutParams(dp(58), -1))
            bandRows.add(row)
            eqArea.addView(row, LinearLayout.LayoutParams(-1, bandRowHeight))
        }

        KtvEqualizer.appPresetNames().forEach { name ->
            val presetButton = TextView(this).apply {
                text = name
                textSize = if (compact) 15f else 17f
                setTextColor(glass.skin.text)
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                includeFontPadding = false
                setPadding(dp(6), dp(if (compact) 4 else 7), dp(6), dp(if (compact) 4 else 7))
                glass.action(this)
                setOnClickListener {
                    if (name == KtvEqualizer.CUSTOM_PRESET) {
                        // 保留当前频段值，仅把预设标记为「自定义」。
                        KtvEqualizer.markCustomPreset()
                    } else {
                        KtvEqualizer.applyPreset(name)
                        syncBars()
                    }
                    renderPresets()
                    applyEqualizerSettings()
                }
            }
            presetButtons[name] = presetButton
            presetRow.addView(
                presetButton,
                LinearLayout.LayoutParams(0, -2, 1f).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                },
            )
        }
        renderEqEnabled()
        renderPresets()

        val scroll = android.widget.ScrollView(this).apply { addView(panel) }
        val dialog = tvDialog().setView(scroll).create()
        close.setOnClickListener { dialog.dismiss() }
        dialog.restoreSourceFocusOnDismiss()
        dialog.showForTv(afterShow = {
            dialog.window?.apply {
                setBackgroundDrawableResource(android.R.color.transparent)
                attributes = attributes.apply { dimAmount = 0.72f }
                addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            }
            // 两遍自适应：先按内容实测高度判断是否超出可用空间，超出就只压缩 EQ 频段区
            // （文字行 wrap_content 保持不变），最后再收敛窗口尺寸。
            val availableHeight = (metrics.heightPixels * 0.92f).toInt()
            val maxContentHeight = (availableHeight - dp(24)).coerceAtLeast(dp(150))
            val probeWidth = min(dp(760), (metrics.widthPixels * 0.94f).toInt())
            panel.measure(
                View.MeasureSpec.makeMeasureSpec(probeWidth, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            val overflow = panel.measuredHeight - maxContentHeight
            if (overflow > 0 && bandRows.isNotEmpty()) {
                val shrunk = (bandRowHeight - overflow / bandRows.size).coerceAtLeast(dp(26))
                Log.i(
                    TAG,
                    "tuning dialog shrink band rows: measured=${panel.measuredHeight}px " +
                        "max=${maxContentHeight}px row=$bandRowHeight->$shrunk",
                )
                if (shrunk < bandRowHeight) {
                    bandRowHeight = shrunk
                    bandRows.forEach { row ->
                        row.layoutParams = row.layoutParams.apply { height = bandRowHeight }
                    }
                }
            }
            // 最终兜底：宽度上限 + 内容区高度上限（仍放不下时弹窗内滚动，绝不裁切）。
            // 紧凑屏宽度比收到 0.72 —— 弹窗明显小于屏幕、四周留白，视觉更协调。
            fitDialogToScreen(
                dialog = dialog,
                scroll = scroll,
                content = panel,
                preferredWidthDp = 760,
                widthRatio = if (compact) 0.72f else 0.94f,
            )
            volumeBar.requestFocus()
        })
    }

    private fun showPhoneMicDialog() {
        val phones = phoneMic ?: return
        val scroll = android.widget.ScrollView(this)
        val dialog = tvDialog().setView(scroll).create()
        val content = phones.controls(this, dialog, localIp()) { panel ->
            fitDialogToScreen(dialog, scroll, panel, preferredWidthDp = 660)
        }
        scroll.addView(content)
        dialog.showForTv(afterShow = {
            dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
            fitDialogToScreen(dialog, scroll, content, preferredWidthDp = 660)
        })
    }

    private fun controlRow(
        left: String?,
        right: String?,
        leftAction: Runnable,
        rightAction: Runnable
    ): LinearLayout {
        val row = LinearLayout(this)
        row.setGravity(Gravity.CENTER_VERTICAL)
        row.addView(
            button(left, View.OnClickListener { v: View? -> leftAction.run() }),
            LinearLayout.LayoutParams(0, dp(54), 1f)
        )
        row.addView(
            button(right, View.OnClickListener { v: View? -> rightAction.run() }),
            LinearLayout.LayoutParams(0, dp(54), 1f)
        )
        return row
    }

    private fun showAtmosphereDialog() {
        val items = arrayOf<String>("标准", "热烈", "柔和", "派对", "静音练唱")
        tvDialog()
            .setTitle("气氛模式")
            .setItems(
                items,
                DialogInterface.OnClickListener { dialog: DialogInterface?, which: Int ->
                    atmosphere = items[which]
                    saveState()
                    toast("气氛模式：" + atmosphere)
                })
            .create().showForTv()
    }

    private fun showPlayerStatusDialog() {
        val now = if (orderQueue!!.isEmpty()) null else orderQueue.get(0)
        val message = ("当前歌曲：" + (if (now == null) "无" else now.displayTitle())
                + "\n已点：" + orderQueue.size
                + "\n已唱：" + sangHistory.size
                + "\n模式：" + (if (loopOne) "单曲循环" else (if (autoNext) "顺序播放" else "手动切歌"))
                + "\n声道：" + (if (originalVocal) "原唱" else "伴唱")
                + "\n声道模式：" + vocalChannelMode
                + "\n演唱模式：" + singMode
                + "\n音乐音量：" + musicVolume
                + "\n麦克风音量：" + micVolume
                + "\n音调：" + tone
                + "\n气氛：" + atmosphere
                + "\n评分：" + scoreSummary()
                + "\n灯光：" + lightMode
                + "\n跑马灯：" + (if (marqueeEnabled) marqueeText else "关闭")
                + "\n音画同步：" + audioDelayMs + "ms"
                + "\n包房广播：" + (if (tableBroadcastEnabled) tableBroadcastText else "关闭"))
        tvDialog().setTitle("播放状态").setMessage(message)
            .setPositiveButton("确定", null).create().showForTv(DialogInterface.BUTTON_POSITIVE)
    }

    private fun showStorageDialog() {
        val root = library.rootDir
        val importRoot = library.importDir
        val message = ("歌曲目录：" + root.getAbsolutePath()
                + "\n可用空间：" + formatSize(root.getFreeSpace())
                + "\n导入目录：" + importRoot.getAbsolutePath()
                + "\n曲库总数：" + library.allSongs().size
                + "\n下载任务：" + downloads.size)
        tvDialog().setTitle("存储信息").setMessage(message)
            .setPositiveButton("确定", null).create().showForTv(DialogInterface.BUTTON_POSITIVE)
    }

    private fun showNetworkDialog() {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager?
        val info = if (cm == null) null else cm.getActiveNetworkInfo()
        val message =
            ("网络状态：" + (if (info != null && info.isConnected()) "已连接" else "未连接")
                    + "\n网络类型：" + (if (info == null) "未知" else info.getTypeName())
                    + "\n曲库源：" + prefs()!!.getString(KEY_CATALOG_URL, "未设置")
                    + "\n本地曲库：" + library.allSongs().size + " 首")
        tvDialog()
            .setTitle("网络状态")
            .setMessage(message)
            .setPositiveButton(
                "同步曲库",
                DialogInterface.OnClickListener { d: DialogInterface?, w: Int -> fetchCatalog() })
            .setNegativeButton("关闭", null)
            .create().showForTv()
    }


    private fun showAppCenter() {
        setPage("应用")
        content!!.removeAllViews()
        val left = panel()
        content!!.addView(left, LinearLayout.LayoutParams(dp(320), -1))
        left.addView(sectionTitle("应用工具"))
        left.addView(button("网络设置", View.OnClickListener { v: View? -> showNetworkDialog() }))
        left.addView(button("屏幕设置", View.OnClickListener { v: View? -> showScreenDialog() }))
        left.addView(
            button(
                "曲库维护",
                View.OnClickListener { v: View? -> showLibraryMaintenance() })
        )
        left.addView(button("存储信息", View.OnClickListener { v: View? -> showStorageDialog() }))
        left.addView(button("配置备份", View.OnClickListener { v: View? -> showBackupTools() }))

        val right = panel()
        content!!.addView(right, LinearLayout.LayoutParams(0, -1, 1f))
        right.addView(sectionTitle("本地工具"))
        val tools = arrayOf<String?>(
            "点歌台",
            "语种点歌",
            "字数点歌",
            "歌星分类",
            "下载管理",
            "U盘加歌",
            "用户影片",
            "灯光迪斯科",
            "手机点歌",
            "演唱评分"
        )
        val grid = GridLayout(this)
        grid.setColumnCount(4)
        right.addView(grid)
        for (tool in tools) {
            addTile(
                grid,
                tool,
                "打开",
                View.OnClickListener { v: View? ->
                    openTool(
                        (v as TextView).getText().toString().split("\n".toRegex())
                            .dropLastWhile { it.isEmpty() }.toTypedArray()[0])
                })
        }
        right.addView(sectionTitle("本地 APK / 升级包"))
        val list = listView()
        val adapter = tvAdapter()
        val apks = localApks()
        for (apk in apks) adapter.add(apk.getName() + "    " + formatSize(apk.length()))
        if (adapter.isEmpty()) adapter.add("暂无 APK，请放入 ${AppPaths.appsDir.absolutePath} 或 U盘/apps")
        list.setAdapter(adapter)
        list.setOnItemClickListener(OnItemClickListener { p: AdapterView<*>?, v: View?, pos: Int, id: Long ->
            if (pos >= 0 && pos < apks.size) installApk(apks.get(pos))
        })
        right.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun showTableBroadcast() {
        setPage("广播")
        content!!.removeAllViews()
        val left = panel()
        content!!.addView(left, LinearLayout.LayoutParams(dp(340), -1))
        left.addView(sectionTitle("包房广播"))
        left.addView(
            button(
                if (tableBroadcastEnabled) "广播功能：开" else "广播功能：关",
                View.OnClickListener { v: View? ->
                    tableBroadcastEnabled = !tableBroadcastEnabled
                    saveState()
                    showTableBroadcast()
                })
        )
        left.addView(
            button(
                "发送当前广播",
                View.OnClickListener { v: View? -> sendTableBroadcast(tableBroadcastText) })
        )
        left.addView(controlRow("时长 -", "时长 +", Runnable {
            tableBroadcastSeconds = clamp(tableBroadcastSeconds - 1, 2, 60)
            saveState()
            showTableBroadcast()
        }, Runnable {
            tableBroadcastSeconds = clamp(tableBroadcastSeconds + 1, 2, 60)
            saveState()
            showTableBroadcast()
        }))

        val right = panel()
        content!!.addView(right, LinearLayout.LayoutParams(0, -1, 1f))
        right.addView(sectionTitle("广播内容"))
        val input = EditText(this)
        input.setSingleLine(true)
        input.setText(tableBroadcastText)
        input.setHint("输入包房广播内容")
        right.addView(input, LinearLayout.LayoutParams(-1, dp(58)))
        right.addView(button("保存并发送", View.OnClickListener { v: View? ->
            tableBroadcastText = input.getText().toString().trim { it <= ' ' }
            if (tableBroadcastText!!.isEmpty()) tableBroadcastText = "欢迎光临"
            saveState()
            sendTableBroadcast(tableBroadcastText)
            showTableBroadcast()
        }), LinearLayout.LayoutParams(dp(180), dp(58)))
        right.addView(label("显示时长：" + tableBroadcastSeconds + " 秒", 20, Color.WHITE))
        right.addView(sectionTitle("广播历史"))
        val list = listView()
        val adapter = tvAdapter()
        if (store.broadcastHistory.isEmpty()) adapter.add("暂无广播记录")
        else adapter.addAll(store.broadcastHistory)
        list.setAdapter(adapter)
        right.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun showBackupTools() {
        setPage("备份")
        content!!.removeAllViews()
        val left = panel()
        content!!.addView(left, LinearLayout.LayoutParams(dp(340), -1))
        left.addView(sectionTitle("配置备份"))
        left.addView(button("备份当前配置", View.OnClickListener { v: View? -> backupConfig() }))
        left.addView(button("从备份恢复", View.OnClickListener { v: View? -> restoreConfig() }))
        left.addView(
            button(
                "打开曲库维护",
                View.OnClickListener { v: View? -> showLibraryMaintenance() })
        )

        val right = panel()
        content!!.addView(right, LinearLayout.LayoutParams(0, -1, 1f))
        right.addView(sectionTitle("备份信息"))
        val backupDir = backupDir()
        right.addView(label("备份目录：" + backupDir.getAbsolutePath(), 20, Color.LTGRAY))
        val list = listView()
        val adapter = tvAdapter()
        val files = backupDir.listFiles()
        if (files != null) {
            val values: MutableList<File> = ArrayList<File>()
            for (file in files) if (file.isFile()) values.add(file)
            Collections.sort<File?>(
                values,
                Comparator { a: File?, b: File? ->
                    b!!.lastModified().compareTo(a!!.lastModified())
                })
            for (file in values) adapter.add(file.getName() + "    " + formatSize(file.length()))
        }
        if (adapter.isEmpty()) adapter.add("暂无备份")
        list.setAdapter(adapter)
        right.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun showLibraryMaintenance() {
        setPage("维护")
        content!!.removeAllViews()
        val left = panel()
        content!!.addView(left, LinearLayout.LayoutParams(dp(340), -1))
        left.addView(sectionTitle("曲库维护"))
        left.addView(button("重扫本地曲库", View.OnClickListener { v: View? ->
            refreshLibrary(
                Runnable { showLibraryMaintenance() })
        }))
        left.addView(button("同步网络曲库", View.OnClickListener { v: View? -> fetchCatalog() }))
        left.addView(button("清除网络缓存", View.OnClickListener { v: View? ->
            val deleted = library.clearRemoteCache()
            refreshLibrary(Runnable {
                toast(if (deleted) "网络曲库缓存已清除" else "没有可清除的网络缓存")
                showLibraryMaintenance()
            })
        }))
        left.addView(button("清空下载任务", View.OnClickListener { v: View? ->
            downloads.clear()
            showLibraryMaintenance()
        }))
        left.addView(button("清理失效已点", View.OnClickListener { v: View? ->
            removeMissingQueueItems()
            showLibraryMaintenance()
        }))
        left.addView(button("恢复隐藏歌曲", View.OnClickListener { v: View? ->
            store.hiddenSongIds.clear()
            saveState()
            refreshLibrary(Runnable {
                toast("已恢复隐藏歌曲")
                showLibraryMaintenance()
            })
        }))

        val right = panel()
        content!!.addView(right, LinearLayout.LayoutParams(0, -1, 1f))
        right.addView(sectionTitle("曲库概览"))
        right.addView(label("总曲库：" + library.allSongs().size + " 首", 22, Color.WHITE))
        right.addView(label("已点：" + orderQueue!!.size + " 首", 20, Color.LTGRAY))
        right.addView(label("已唱：" + sangHistory.size + " 首", 20, Color.LTGRAY))
        right.addView(label("下载任务：" + downloads.size, 20, Color.LTGRAY))
        right.addView(label("隐藏歌曲：" + store.hiddenSongIds.size + " 首", 20, Color.LTGRAY))
        right.addView(label("本地目录：" + library.rootDir.getAbsolutePath(), 18, Color.LTGRAY))
        right.addView(label("导入目录：" + library.importDir.getAbsolutePath(), 18, Color.LTGRAY))
    }

    internal fun showMobileRemoteDialog() {
        // 自愈:服务没在跑就先尝试启动(可能因网络切换/瞬时问题停止过)。
        if (!remoteServer.isRunning()) startRemoteServer()
        updateMobileQrOverlay()
        val url = qrUrl
        if (url.isBlank()) {
            val ip = localIp()
            val reason = remoteServer.error() ?: "请连接 Wi-Fi 或有线局域网后重试"
            val detected = when {
                ip.isEmpty() -> "未检测到局域网 IP"
                ip == "127.0.0.1" || ip.startsWith("169.254") -> "检测到不可用 IP：$ip"
                else -> "检测到 IP：$ip"
            }
            tvDialog()
                .setTitle("手机点歌")
                .setMessage("$reason\n$detected")
                .setNegativeButton("关闭", null)
                .setPositiveButton("重新检测") { _, _ -> restartRemoteServer() }
                .create().showForTv(DialogInterface.BUTTON_POSITIVE)
            return
        }
        val metrics = resources.displayMetrics
        val screenHeightDp = metrics.heightPixels / metrics.density
        val compact = screenHeightDp < 620f
        val qrSide = min((screenHeightDp * 0.58f).toInt(), 360)
        val skin = glass.skin
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = glass.ui.panelBg()
            setPadding(
                dp(if (compact) 14 else 20),
                dp(if (compact) 10 else 14),
                dp(if (compact) 16 else 22),
                dp(if (compact) 10 else 14),
            )
        }
        // 左：白色圆角卡片承载二维码，对比度更好、更精致。
        val qrCard = FrameLayout(this).apply {
            background = ContextCompat.getDrawable(context, R.drawable.bg_qr_card)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        // 位图按最终显示尺寸生成，保证任何分辨率下二维码都清晰可扫。
        val qr = ImageView(this)
        qr.setImageBitmap(qrBitmap(url, dp(qrSide)))
        qrCard.addView(qr, FrameLayout.LayoutParams(dp(qrSide), dp(qrSide)))
        panel.addView(qrCard, LinearLayout.LayoutParams(-2, -2))
        // 右：标题 + 分隔线 + 说明 + 地址 + 确定按钮。
        val lanAddress = remoteServer.address()
            ?.takeIf { remoteServer.port() > 0 }?.let { "${it}:${remoteServer.port()}" }.orEmpty()
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(if (compact) 14 else 18), 0, 0, 0)
        }
        // 右列固定宽度: 横版布局下避免被压缩导致地址/文案被截断。
        val infoWidth = dp(if (compact) 196 else 240)
        info.addView(
            label("点歌与手机麦", if (compact) 20 else 24, skin.text).apply {
                gravity = Gravity.CENTER
                includeFontPadding = false
                setTypeface(typeface, Typeface.BOLD)
            },
            LinearLayout.LayoutParams(-1, -2),
        )
        info.addView(
            View(this).apply {
                setBackgroundColor(skin.line)
            },
            LinearLayout.LayoutParams(-1, dp(2)).apply { topMargin = dp(5); bottomMargin = dp(6) },
        )
        val tip = label(
            "同一网络下扫码点歌\n点「手机当麦」配对",
            if (compact) 15 else 16,
            skin.muted,
        )
        tip.gravity = Gravity.CENTER
        info.addView(tip, LinearLayout.LayoutParams(-1, -2))
        if (lanAddress.isNotEmpty()) {
            val addressLine = label(lanAddress, if (compact) 15 else 16, skin.accent).apply {
                gravity = Gravity.CENTER
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                maxLines = 1
            }
            info.addView(
                addressLine,
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) },
            )
        }
        val confirm = TextView(this).apply {
            text = "确 定"
            textSize = if (compact) 13f else 15f
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setPadding(dp(30), dp(if (compact) 6 else 8), dp(30), dp(if (compact) 6 else 8))
        }
        info.addView(
            confirm,
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(if (compact) 8 else 12) },
        )
        panel.addView(info, LinearLayout.LayoutParams(infoWidth, -2))
        val scroll = android.widget.ScrollView(this).apply { addView(panel) }
        var dialogRef: AlertDialog? = null
        confirm.setOnClickListener { dialogRef?.dismiss() }
        val dialog = tvDialog()
            .setView(scroll)
            .create()
        dialogRef = dialog
        dialog.showForTv {
            dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
            fitDialogToScreen(
                dialog = dialog,
                scroll = scroll,
                content = panel,
                preferredWidthDp = qrSide + if (compact) 260 else 320,
                widthRatio = 0.9f,
            )
            glass.action(confirm)
            confirm.requestFocus()
        }
    }

    private fun restartRemoteServer() {
        remoteServer.stop()
        startRemoteServer()
        updateMobileQrOverlay()
        main.postDelayed({ showMobileRemoteDialog() }, 180)
    }

    private fun updateMobileQrOverlay(connected: Boolean = true) {
        qrUrl = if (connected) remoteUrl() else ""
        val ready = qrUrl.isNotBlank()
        val bitmap = if (ready) qrBitmap(qrUrl, dp(224)) else null
        findViewById<ImageView>(R.id.home_qr).apply {
            setImageBitmap(bitmap)
            visibility = if (ready) View.VISIBLE else View.INVISIBLE
        }
        findViewById<TextView>(R.id.qr_title).text = if (ready) "扫码点歌" else "等待连接"
        findViewById<TextView>(R.id.qr_hint).text = if (ready) "扫码配对，无需填地址" else "按确定重新检测"
        findViewById<ImageView>(R.id.sub_qr).apply {
            setImageBitmap(bitmap)
            visibility = if (ready && homeLayout?.visibility == View.GONE) View.VISIBLE else View.GONE
        }
        updateFullScreenQrOverlay()
    }

    // 与视频高度等比。1080p 的码边长为 216px，保留 ZXing 的白色静区。
    private fun playbackQrSize() = resources.displayMetrics.heightPixels / 5
    private fun playbackQrReserve() = if (qrUrl.isBlank()) 0 else playbackQrSize() + dp(34)

    private fun updateFullScreenQrOverlay() {
        val container = fullScreenContainer ?: return
        fullScreenQrOverlay?.let { container.removeView(it) }
        fullScreenQrOverlay = null
        if (!isFullScreen) return
        val url = qrUrl
        if (url.isBlank()) return
        val qrSize = playbackQrSize()
        val totalWidth = qrSize + dp(16)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(5))
            background = glass.ui.panelBg(dp(17).toFloat())
            UiCompat.setElevation(this, dp(12).toFloat())
            addView(ImageView(this@MainActivity).apply {
                setBackgroundResource(R.drawable.bg_qr_card)
                clipToOutline = true
                setImageBitmap(qrBitmap(url, qrSize))
                contentDescription = "扫码手机点歌"
            }, LinearLayout.LayoutParams(qrSize, qrSize))
            addView(TextView(this@MainActivity).apply {
                text = "点歌 · 手机麦"
                textSize = if (compactUi) 12f else 15f
                gravity = Gravity.CENTER
                setTextColor(glass.skin.text)
                includeFontPadding = false
            }, LinearLayout.LayoutParams(-1, dp(if (compactUi) 23 else 29)))
            setOnClickListener { showMobileRemoteDialog() }
        }
        val params = FrameLayout.LayoutParams(totalWidth, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.TOP).apply {
            topMargin = dp(8)
            rightMargin = dp(10)
        }
        container.addView(box, params)
        box.bringToFront()
        // 同手机点歌二维码: 展示型表面不做焦点填充。
        TvFocusStyler.suppressFill(box)
        fullScreenQrOverlay = box
    }

    private fun startRemoteServer() {
        val address = localIp().takeIf { LocalRemoteServer.isPrivateIpv4(it) }
        remoteServer.start(
            address,
            object : LocalRemoteServer.Callback {
            override fun handle(
                method: String,
                path: String,
                query: Map<String, String>,
                body: String
            ): LocalRemoteServer.ApiResponse = remoteApi(method, path, query, body)

            override fun statusJson(): String {
                try {
                    val json = JSONObject()
                    val now = if (orderQueue!!.isEmpty()) null else orderQueue.get(0)
                    json.put("ok", true)
                    json.put("current", if (now == null) "" else now.displayTitle())
                    json.put("queueSize", orderQueue.size)
                    json.put("historySize", sangHistory.size)
                    json.put("playing", player?.isPlaying == true)
                    json.put("score", scoreSummary())
                    json.put("vocal", if (originalVocal) "原唱" else "伴唱")
                    json.put("vocalChannelMode", vocalChannelMode)
                    json.put("singMode", singMode)
                    json.put("remoteUrl", remoteUrl())
                    return json.toString()
                } catch (e: Exception) {
                    return errorJson(e)
                }
            }

            override fun catalogJson(): String {
                try {
                    val array = JSONArray()
                    for (song in library.allSongs()) {
                        if (isVisibleSong(song)) array.put(songJson(song))
                    }
                    val json = JSONObject()
                    json.put("ok", true)
                    json.put("songs", array)
                    return json.toString()
                } catch (e: Exception) {
                    return errorJson(e)
                }
            }

            override fun queueJson(): String {
                try {
                    val queue = JSONArray()
                    for (song in orderQueue!!) queue.put(songJson(song))
                    val history = JSONArray()
                    for (song in sangHistory) history.put(songJson(song))
                    val json = JSONObject()
                    json.put("ok", true)
                    json.put("queue", queue)
                    json.put("history", history)
                    return json.toString()
                } catch (e: Exception) {
                    return errorJson(e)
                }
            }

            override fun rankJson(): String {
                try {
                    val ranked: MutableList<Song?> = ArrayList<Song?>()
                    for (song in library.allSongs()) {
                        if (isVisibleSong(song)) ranked.add(song)
                    }
                    Collections.sort<Song?>(
                        ranked,
                        Comparator { a: Song?, b: Song? ->
                            Integer.compare(
                                b!!.playCount,
                                a!!.playCount
                            )
                        })
                    val array = JSONArray()
                    var i = 0
                    while (i < ranked.size && i < 80) {
                        array.put(songJson(ranked.get(i)!!))
                        i++
                    }
                    val json = JSONObject()
                    json.put("ok", true)
                    json.put("songs", array)
                    return json.toString()
                } catch (e: Exception) {
                    return errorJson(e)
                }
            }

            override fun filterJson(type: String?, value: String?): String {
                try {
                    val t = if (type == null) "" else type.trim { it <= ' ' }
                    val v = if (value == null) "" else value.trim { it <= ' ' }
                    val array = JSONArray()
                    for (song in library.allSongs()) {
                        if (!isVisibleSong(song)) continue
                        val compare = if ("language" == t) song.language else song.category
                        if (v.isEmpty() || v == compare) array.put(songJson(song))
                        if (array.length() >= 120) break
                    }
                    val json = JSONObject()
                    json.put("ok", true)
                    json.put("songs", array)
                    return json.toString()
                } catch (e: Exception) {
                    return errorJson(e)
                }
            }

            override fun favoritesJson(): String {
                try {
                    val array = JSONArray()
                    for (song in library.allSongs()) {
                        if (isVisibleSong(song) && store.isFavorite(song)) array.put(songJson(song))
                    }
                    val json = JSONObject()
                    json.put("ok", true)
                    json.put("songs", array)
                    return json.toString()
                } catch (e: Exception) {
                    return errorJson(e)
                }
            }

            override fun search(query: String?): String {
                try {
                    val array = JSONArray()
                    val q = if (query == null) "" else query.lowercase().trim { it <= ' ' }
                    var count = 0
                    for (song in library.allSongs()) {
                        if (!isVisibleSong(song)) continue
                        val text =
                            (song.title + " " + song.singer + " " + song.category + " " + song.language + " " + song.pinyin).lowercase()
                        if (q.isEmpty() || text.contains(q)) {
                            array.put(songJson(song))
                            if (++count >= 80) break
                        }
                    }
                    val json = JSONObject()
                    json.put("ok", true)
                    json.put("songs", array)
                    return json.toString()
                } catch (e: Exception) {
                    return errorJson(e)
                }
            }

            override fun order(query: String?): String {
                val q = if (query == null) "" else query.lowercase().trim { it <= ' ' }
                if (q.isEmpty()) return "{\"ok\":false,\"error\":\"missing q\"}"
                for (song in library.allSongs()) {
                    if (store.hiddenSongIds.contains(stableId(song))) continue
                    val text = (song.title + " " + song.singer + " " + song.pinyin).lowercase()
                    if (text.contains(q)) {
                        main.post(Runnable { handleSong(song) })
                        return "{\"ok\":true,\"message\":\"ordered\"}"
                    }
                }
                return "{\"ok\":false,\"error\":\"song not found\"}"
            }

            override fun command(action: String?, params: Map<String, String>): String {
                val a = if (action == null) "" else action
                if ("next" == a) main.post(Runnable { playNext() })
                else if ("pause" == a) main.post(Runnable { togglePlay() })
                else if ("replay" == a) main.post(Runnable { replay() })
                else if ("vocal" == a) {
                    val mode = params.get("mode")
                    main.post(Runnable {
                        originalVocal = "original" == mode || "原唱" == mode
                        applyPlaybackMode()
                        saveState()
                        status!!.setText(if (originalVocal) "远程切换原唱" else "远程切换伴唱")
                    })
                } else if ("singmode" == a) {
                    val mode = params.get("mode")
                    if (mode == null || mode.trim { it <= ' ' }
                            .isEmpty()) return "{\"ok\":false,\"error\":\"missing mode\"}"
                    main.post(Runnable { setSingMode(mode.trim { it <= ' ' }) })
                } else if ("channel" == a) {
                    val mode = params.get("mode")
                    if (mode == null || mode.trim { it <= ' ' }
                            .isEmpty()) return "{\"ok\":false,\"error\":\"missing mode\"}"
                    main.post(Runnable { setVocalChannelMode(mode.trim { it <= ' ' }) })
                } else if ("light" == a) {
                    val mode = params.get("mode")
                    if (mode == null || mode.trim { it <= ' ' }
                            .isEmpty()) return "{\"ok\":false,\"error\":\"missing mode\"}"
                    main.post(Runnable {
                        lightMode = mode
                        saveState()
                        status!!.setText("远程灯光：" + mode)
                    })
                } else if ("marquee" == a) {
                    val text = params.get("text")
                    main.post(Runnable {
                        if (text != null && !text.trim { it <= ' ' }.isEmpty()) marqueeText =
                            text.trim { it <= ' ' }
                        marqueeEnabled = true
                        saveState()
                        status!!.setText("远程跑马灯：" + marqueeText)
                    })
                } else if ("broadcast" == a) {
                    val text = params.get("text")
                    if (text == null || text.trim { it <= ' ' }
                            .isEmpty()) return "{\"ok\":false,\"error\":\"missing text\"}"
                    main.post(Runnable { sendTableBroadcast(text.trim { it <= ' ' }) })
                } else if ("status" == a) {
                    return statusJson()
                } else if ("cancel_downloads" == a) {
                    main.post(Runnable { cancelAllDownloads() })
                } else if ("clear_queue" == a) {
                    main.post(Runnable {
                        orderQueue!!.clear()
                        saveState()
                        renderQueue()
                        status!!.setText("远程清空已点")
                    })
                } else if ("remove_queue" == a) {
                    val index = params.get("index")
                    try {
                        val pos = index!!.toInt()
                        main.post(Runnable {
                            if (pos >= 0 && pos < orderQueue!!.size) {
                                val removed = orderQueue.removeAt(pos)
                                saveState()
                                renderQueue()
                                status!!.setText("远程删除已点：" + removed.title)
                            }
                        })
                    } catch (e: Exception) {
                        return "{\"ok\":false,\"error\":\"bad index\"}"
                    }
                } else if ("favorite" == a) {
                    val q = params.get("q")
                    if (q == null || q.trim { it <= ' ' }
                            .isEmpty()) return "{\"ok\":false,\"error\":\"missing q\"}"
                    for (song in library.allSongs()) {
                        if (!isVisibleSong(song)) continue
                        val text = (song.title + " " + song.singer + " " + song.pinyin).lowercase()
                        if (text.contains(q.lowercase())) {
                            main.post(Runnable {
                                store.toggleFavorite(song)
                                saveState()
                                status!!.setText("远程收藏：" + song.title)
                            })
                            return "{\"ok\":true,\"message\":\"favorite toggled\"}"
                        }
                    }
                    return "{\"ok\":false,\"error\":\"song not found\"}"
                } else return "{\"ok\":false,\"error\":\"unknown command\"}"
                return "{\"ok\":true}"
            }
        })
    }

    /** 复刻原版「时光KTV」的 whoami 心跳,维持设备在歌曲源后台的"合法/活跃"状态。 */
    private fun sendDeviceHeartbeat(boot: Boolean): Thread {
        return Thread({
            try {
                val now = System.currentTimeMillis()
                val sb = StringBuilder("http://hbeat.ktvsky.com/whoami?_src=600007&_src_at=600001")
                sb.append("&_m=").append(java.net.URLEncoder.encode(Build.MODEL, "UTF-8"))
                sb.append("&_mac=").append(deviceMac())
                sb.append("&_vc=4&_vn=4.1.3.03281430")
                sb.append("&_pkn=").append(LEGACY_PACKAGE)
                sb.append("&_player=0&_boot=").append(if (boot) 1 else 0)
                sb.append("&_ts=").append(now)
                sb.append("&_api=").append(Build.VERSION.SDK_INT)
                sb.append("&ktv_id=").append(LEGACY_KTV_ID)
                sb.append("&androidid=").append(deviceMac())
                sb.append("&_manuf=").append(java.net.URLEncoder.encode(Build.MANUFACTURER, "UTF-8"))
                sb.append("&_cid=A_").append(deviceMac())
                sb.append("&d_name=").append(java.net.URLEncoder.encode(Build.PRODUCT, "UTF-8"))
                sb.append("&d_device=").append(java.net.URLEncoder.encode(Build.DEVICE, "UTF-8"))
                sb.append("&d_board=").append(java.net.URLEncoder.encode(Build.BOARD, "UTF-8"))
                sb.append("&d_hardware=").append(java.net.URLEncoder.encode(Build.HARDWARE, "UTF-8"))
                sb.append("&d_fingerprint=").append(java.net.URLEncoder.encode(Build.FINGERPRINT, "UTF-8"))
                sb.append("&d_incremental=").append(java.net.URLEncoder.encode(Build.VERSION.INCREMENTAL, "UTF-8"))
                sb.append("&d_release=").append(java.net.URLEncoder.encode(Build.VERSION.RELEASE, "UTF-8"))
                sb.append("&d_utc=").append(now).append("&d_user=dpi")
                val conn = (URL(sb.toString()).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 8000
                    readTimeout = 8000
                    setRequestProperty("Content-Type", "text/plain; charset=utf-8")
                }
                try {
                    conn.outputStream.use { it.write(ByteArray(0)) }
                    Log.i(TAG, "whoami heartbeat HTTP ${conn.responseCode}")
                } finally {
                    conn.disconnect()
                }
            } catch (ignored: Exception) {
            }
        }, "ktv-heartbeat").apply { start() }
    }

    /** 当前设备 MAC(12 位小写十六进制): 本机当前在用网卡, 读不到时回退历史抓包值。 */
    private fun deviceMac(): String = DeviceMac.effective()

    /**
     * 设备网络状态变化处理。
     *
     * 断网: 播放页右上角显示「网络未连接」。
     * 恢复: 刷新对网络敏感的全部状态, 保证歌曲源能重新取址并正常下载/播放 ——
     *   1. 重新解析当前网卡 MAC 与日志上报 IP；
     *   2. **重置歌曲源会话**（清 JS 侧 token 与 API 实例）—— 源站按出口 IP 计试用窗口，
     *      断网/重连后旧 token 失效，若继续复用会出现「地址取到了但下载 403/失败」；
     *   3. 复位歌曲源窗口守卫，便于下一次到期能再次提示；
     *   4. 拉起本地点歌服务并刷新二维码；
     *   5. 自动重试断网期间失败的下载。
     */
    private fun onNetworkStateChanged(online: Boolean, initial: Boolean = false) {
        fullScreenNetworkBadge?.visibility = if (online) View.GONE else View.VISIBLE
        if (!online) {
            status?.text = "网络未连接"
            MiliLog.warn("NET-DOWN 设备网络已断开")
            return
        }
        // ⚠️ initial=true 表示「启动时的初始状态」，**不是**「断网后恢复」。
        // 启动流程（onCreate）已经做过 startRemoteServer()/updateMobileQrOverlay()/
        // DeviceMac 解析，这里再走一遍恢复逻辑只会:
        //   1) 白白清掉刚建立的歌曲源会话（resetSourceSession）；
        //   2) 语义错误地 noteUrlOk()，可能掩盖真正的歌曲源窗口到期提示；
        //   3) 把状态栏错写成"网络已恢复"（启动瞬间就显示，用户可见的错误文案）。
        // 因此初始状态只更新断网角标，不做任何恢复动作。
        if (initial) {
            Log.i(TAG, "initial network state: online=true (skip recovery actions)")
            return
        }
        if (background.active) {
            networkChangedInBackground = true // 回到前台再重启服务、重试下载
            return
        }
        MiliLog.notice("NET-UP 设备网络已恢复, 重建歌曲源会话")
        autoCheckUpdate()
        if (!remoteServer.isRunning()) startRemoteServer()
        refreshNetworkState("net-up", notify = true)
    }

    /**
     * 网络路径变化后的统一维护（断网恢复 / 换网换 IP 都走这里）。
     *
     * 关键在于**重建歌曲源会话**：源站按「出口 IP + device」识别，并把试用窗口记在出口 IP 上，
     * 断网重连或换网后旧 token 已失效 —— 不重置就会出现「日志提示取址成功、实际下载
     * 403/失败」。同时复位窗口守卫、刷新二维码与日志上下文，并自动重试断网期间失败的下载。
     *
     * @param notify 是否弹提示（断网恢复时提示，换 IP 时静默）
     */
    private fun refreshNetworkState(reason: String, notify: Boolean) {
        DeviceMac.refresh()
        SongApiClient.resetSourceSession()
        Eac19WindowGuard.noteUrlOk()
        updateMobileQrOverlay()
        val retried = SongOkDownloadManager.retryNetworkFailed()
        MiliLog.notice("NET-REFRESH reason=$reason retried=$retried")
        if (retried > 0) {
            status?.text = "网络已恢复，正在重试 $retried 首未完成的下载"
            if (notify) toast("网络已恢复，正在重试 $retried 首未完成的下载")
        } else if (notify) {
            status?.text = "网络已恢复"
        }
    }

    /** 启动时把设备信息记进本机日志。 */
    private fun logDeviceBootInfo() {
        Thread({
            try {
                val sb = StringBuilder()
                sb.append("BOOT")
                sb.append(" pkg=").append(packageName)
                sb.append(" ver=").append(BuildConfig.VERSION_NAME)
                sb.append(" install=").append(installTimeText())
                sb.append(" brand=").append(Build.BRAND)
                sb.append(" model=").append(Build.MODEL)
                sb.append(" device=").append(Build.DEVICE)
                sb.append(" android=").append(Build.VERSION.RELEASE)
                    .append("(api").append(Build.VERSION.SDK_INT).append(')')
                sb.append(" abi=").append(compatAbis())
                sb.append(" kernel=").append(System.getProperty("os.version").orEmpty())
                sb.append(" screen=").append(screenResolutionText())
                MiliLog.notice(sb.toString())
                // 存储根目录探测结果（排查不同盒子存储差异用；单行便于按 STORAGE 检索）。
                // 放在这里而不是启动主线程，避免主线程磁盘探测。
                runCatching { MiliLog.notice("STORAGE ${AppPaths.storageFacts(this@MainActivity)}") }
            } catch (ignored: Exception) {
            }
        }, "ktv-boot-log").start()
    }

    /** 应用安装时间(yyyy-MM-dd HH:mm:ss); 取不到返回 unknown。 */
    private fun installTimeText(): String = try {
        val info = packageManager.getPackageInfo(packageName, 0)
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date(info.firstInstallTime))
    } catch (e: Exception) {
        "unknown"
    }

    /** 屏幕物理分辨率(宽x高); 取不到返回 unknown。 */
    /**
     * 设备 ABI 列表。
     * `Build.SUPPORTED_ABIS` 是 API 21 引入的，Android 4.4 退回已废弃但仍可用的 CPU_ABI/CPU_ABI2。
     */
    @Suppress("DEPRECATION")
    private fun compatAbis(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            Build.SUPPORTED_ABIS?.joinToString(",").orEmpty()
        } else {
            listOfNotNull(Build.CPU_ABI, Build.CPU_ABI2)
                .filter { it.isNotEmpty() }
                .joinToString(",")
        }

    private fun screenResolutionText(): String = try {
        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        metrics.widthPixels.toString() + "x" + metrics.heightPixels
    } catch (e: Exception) {
        "unknown"
    }

    private fun remoteApi(
        method: String,
        path: String,
        query: Map<String, String>,
        body: String
    ): LocalRemoteServer.ApiResponse {
        return try {
            when {
                method == "GET" && path == "/api/v1/state" -> remoteOk(remoteStateJson())
                method == "GET" && path == "/api/v1/report" ->
                    remoteOk(JSONObject().put("report", ProblemReport.report(problemInfo(), problemLog())))
                method == "POST" && path == "/api/v1/report/link" -> {
                    val link = ProblemReport.issueLink(BuildConfig.GITHUB_REPO,
                        JSONObject(body).optString("description"), problemInfo(), problemLog())
                    remoteOk(JSONObject().put("url", link.url).put("truncated", link.truncated))
                }
                method == "GET" && path == "/api/v1/songs" -> remoteOk(remoteSearchJson(query))
                method == "GET" && path == "/api/v1/search" -> remoteOk(remoteMergedJson(query))
                method == "GET" && path == "/api/v1/hot" -> remoteOk(remoteHotJson(query))
                method == "GET" && path == "/api/v1/queue" -> remoteOk(remoteQueueJson())
                method == "POST" && path == "/api/v1/queue" -> remoteOrder(JSONObject(body))
                method == "POST" && path == "/api/v1/player/actions" -> remotePlayerAction(JSONObject(body))
                method == "PATCH" && path == "/api/v1/player/audio" -> remoteAudio(JSONObject(body))
                method == "PATCH" && path == "/api/v1/player/equalizer" -> remoteEqualizer(JSONObject(body))
                path.startsWith("/api/v1/queue/") && method in arrayOf("PATCH", "DELETE") -> {
                    remoteQueueMutation(method, URLDecoder.decode(path.substringAfterLast('/'), "UTF-8"))
                }
                else -> remoteError(404, "NOT_FOUND", "接口不存在")
            }
        } catch (e: Exception) {
            remoteError(400, "BAD_REQUEST", e.message ?: "请求参数错误")
        }
    }

    private fun remoteStateJson(): JSONObject {
        val now = currentSong ?: orderQueue?.firstOrNull()
        val next = orderQueue?.firstOrNull { now == null || stableId(it) != stableId(now) }
        return JSONObject().apply {
            put("current", now?.let { songJson(it) } ?: JSONObject.NULL)
            put("next", next?.let { songJson(it) } ?: JSONObject.NULL)
            put("queueSize", orderQueue?.size ?: 0)
            put("playing", player?.isPlaying == true)
            put("catalogRevision", catalogRevision)
            put("micPort", phoneMic?.androidPort)
            put("webMicPort", phoneMic?.webPort)
            put("sources", JSONArray(CatalogGroup.entries.map { JSONObject().put("key", it.key).put("label", it.label) }))
            put("vocalMode", if (originalVocal) "original" else "accompany")
            put("musicVolume", musicVolume)
            put("micVolume", micVolume)
            // 均衡器状态(远程点歌页面的均衡器入口据此渲染频段)
            put("equalizer", equalizerJson())
        }
    }

    /** 均衡器状态 + 本机支持的频段(供远程页面渲染)。 */
    private fun equalizerJson(): JSONObject {
        val caps = KtvEqualizer.capabilities(this)
        val labels = KtvEqualizer.bandLabels(caps)
        val levels = KtvEqualizer.levelsSnapshot()
        return JSONObject().apply {
            put("enabled", KtvEqualizer.enabled)
            put("preset", KtvEqualizer.preset)
            put("globalMix", KtvEqualizer.globalMix)
            put("globalMixSupported", KtvEqualizer.globalMixSupported())
            put("minDb", caps.minDb.toDouble())
            put("maxDb", caps.maxDb.toDouble())
            put("bands", JSONArray().apply {
                for (index in 0 until caps.bandCount) {
                    put(
                        JSONObject().apply {
                            put("label", labels.getOrElse(index) { (index + 1).toString() })
                            put("freq", caps.frequencies.getOrElse(index) { 0f }.toDouble())
                            put("level", levels.getOrElse(index) { 0f }.toDouble())
                        },
                    )
                }
            })
            put("presets", JSONArray(KtvEqualizer.presetNames()))
        }
    }

    /** 远程点歌页面：调节均衡器（与 App 内均衡器弹窗等价）。 */
    private fun remoteEqualizer(json: JSONObject): LocalRemoteServer.ApiResponse {
        if (json.has("globalMix")) {
            if (!KtvEqualizer.globalMixSupported()) {
                return remoteError(400, "GLOBAL_MIX_UNSUPPORTED", "本机不支持全局混音")
            }
            KtvEqualizer.setGlobalMix(json.optBoolean("globalMix"))
        }
        if (json.has("enabled")) {
            KtvEqualizer.setEnabled(json.optBoolean("enabled"))
        }
        if (json.has("preset")) {
            val name = json.optString("preset")
            if (name !in KtvEqualizer.presetNames()) {
                return remoteError(400, "BAD_PRESET", "预设不存在")
            }
            KtvEqualizer.applyPreset(name)
        }
        if (json.has("levels")) {
            val array = json.optJSONArray("levels")
                ?: return remoteError(400, "BAD_LEVELS", "频段格式错误")
            val caps = KtvEqualizer.capabilities(this)
            val levels = FloatArray(caps.bandCount) { index ->
                array.optDouble(index, 0.0).toFloat().coerceIn(caps.minDb, caps.maxDb)
            }
            KtvEqualizer.setLevels(levels)
            KtvEqualizer.markCustomPreset()
        }
        main.post {
            syncEqualizerSessions()
            saveState()
            remoteStateVersion++
        }
        return remoteOk(equalizerJson().put("message", "均衡器已更新"))
    }

    private fun remoteSearchJson(query: Map<String, String>): JSONObject {
        val keyword = query["q"].orEmpty().trim()
        val singer = query["type"] != "song"
        val size = (query["pageSize"]?.toIntOrNull() ?: 20).coerceIn(1, 50)
        val page = (query["page"]?.toIntOrNull() ?: 1).coerceIn(1, Int.MAX_VALUE / size)
        val offset = (page - 1) * size
        val scope = query["scope"].orEmpty().lowercase(Locale.ROOT)
        val source = CatalogGroup.entries.firstOrNull { it.key == scope }
        var localCount = 0
        val result = when {
            source != null -> runCatching { searchCatalog(source, keyword, offset, size, singer) }
                .getOrElse { SearchPage(message = "暂时无法连接，请重新搜索") }
            // 旧版扫码页仍可用 scope=all，本地优先，随后是官方。
            scope == "all" -> {
                val local = searchCatalog(CatalogGroup.LOCAL, keyword, offset, size, singer)
                localCount = local.total
                val remaining = size - local.songs.size
                if (keyword.isEmpty()) local
                else {
                    val official = searchCatalog(CatalogGroup.OFFICIAL, keyword,
                        (offset - local.total).coerceAtLeast(0), remaining.coerceAtLeast(1), singer)
                    local.copy(songs = local.songs + official.songs.take(remaining), total = local.total + official.total)
                }
            }
            keyword.isEmpty() -> SearchPage()
            library.muse.isAvailable() -> searchCatalog(CatalogGroup.OFFICIAL, keyword, offset, size, singer)
            else -> searchCatalog(CatalogGroup.LOCAL, keyword, offset, size, singer)
        }
        val array = remoteRows(result.songs)
        return JSONObject().put("songs", array).put("page", page).put("pageSize", size)
            .put("type", if (singer) "singer" else "song").put("hasMore", offset + size < result.total)
            .put("scope", scope).put("total", result.total)
            .put("localCount", if (source == CatalogGroup.LOCAL) result.total else localCount)
            .put("message", if (result.songs.isEmpty()) result.message else "")
    }

    /** 手机正在进行的合并搜索，键是手机给的搜索编号“手机.序号”。 */
    private val phoneSearches = LinkedHashMap<String, SearchSession>()

    private fun closePhoneSearches() = synchronized(phoneSearches) {
        phoneSearches.values.forEach(SearchSession::close)
        phoneSearches.clear()
    }

    /** 手机用的合并搜索。每次返回前 limit 行的最新样子；还有来源在找时，手机带着 rev 再来问。 */
    private fun remoteMergedJson(query: Map<String, String>): JSONObject {
        val keyword = query["q"].orEmpty().trim()
        val id = query["session"].orEmpty().take(64)
        require(keyword.isNotEmpty() && id.isNotEmpty()) { "请输入歌名或歌手" }
        val limit = (query["limit"]?.toIntOrNull() ?: 20).coerceIn(1, 500)
        val session = synchronized(phoneSearches) {
            phoneSearches[id] ?: run {
                // 同一部手机换了关键词，上一次就不用再找了。
                val phone = id.substringBeforeLast('.') + "."
                val stale = phoneSearches.keys.filter { it.startsWith(phone) } +
                    phoneSearches.keys.take((phoneSearches.size - 7).coerceAtLeast(0))
                stale.forEach { phoneSearches.remove(it)?.close() }
                newSearch(keyword, singerOnly = query["type"] == "singer").also { phoneSearches[id] = it }
            }
        }
        session.want(limit + 1)
        session.awaitChange(query["rev"]?.toIntOrNull() ?: 0, 1500L)
        val view = session.view(0, limit)
        val queue = orderQueue?.toList().orEmpty()
        rememberRemote(view.rows.flatMap { row -> row.versions.map { it.song } })
        val rows = view.rows.map { row ->
            songJson(row.default.song).put("key", row.key).put("source", row.default.source.label)
                .put("queued", row.versions.any { it.song in queue })
                .put("versions", JSONArray(row.versions.map {
                    JSONObject().put("id", it.id).put("source", it.source.label)
                        .put("detail", row.detail(it)).put("queued", queue.any { song -> stableId(song) == it.id })
                }))
        }
        return JSONObject().put("rows", JSONArray(rows)).put("hasMore", view.hasNext && limit < 500)
            .put("pending", view.searching).put("notice", view.notice).put("rev", view.rev)
    }

    private fun rememberRemote(songs: List<Song>) = synchronized(remoteSongCache) {
        songs.forEach { song ->
            // 重新放到末尾：手机上还看得到的歌不能被挤出去。
            remoteSongCache.remove(stableId(song))
            remoteSongCache[stableId(song)] = song
        }
        while (remoteSongCache.size > 1500) remoteSongCache.remove(remoteSongCache.keys.first())
    }

    private fun remoteRows(songs: List<Song>): JSONArray {
        rememberRemote(songs)
        return JSONArray(songs.map(::songJson))
    }

    private fun remoteHotJson(query: Map<String, String>): JSONObject {
        val page = (query["page"]?.toIntOrNull() ?: 1).coerceAtLeast(1)
        val pageSize = (query["pageSize"]?.toIntOrNull() ?: 10).coerceIn(1, 30)
        val offset = (page - 1) * pageSize
        val songs = if (library.muse.isAvailable()) {
            library.muse.hotSongs(offset, pageSize + 1)
        } else {
            library.allSongs().asSequence().filter(::isVisibleSong)
                .sortedByDescending { it.playCount }.drop(offset).take(pageSize + 1).toMutableList()
        }
        val hasMore = songs.size > pageSize
        val array = remoteRows(songs.take(pageSize))
        return JSONObject().put("songs", array).put("page", page).put("pageSize", pageSize)
            .put("hasPrevious", page > 1).put("hasMore", hasMore)
    }

    private fun remoteQueueJson(): JSONObject {
        val array = JSONArray()
        orderQueue?.toList()?.forEach { array.put(songJson(it)) }
        return JSONObject().put("queue", array)
    }

    private fun remoteOrder(json: JSONObject): LocalRemoteServer.ApiResponse {
        val id = json.optString("songId").trim()
        if (id.isEmpty()) return remoteError(400, "MISSING_SONG_ID", "缺少歌曲 ID")
        val song = remoteSongCache[id] ?: library.allSongs().firstOrNull { stableId(it) == id }
            ?: return remoteError(404, "SONG_NOT_FOUND", "歌曲不存在或搜索结果已过期")
        if (song.isStream && !catalogs.available(song)) {
            return remoteError(409, "SOURCE_CHANGED", "来源已变更，请重新搜索")
        }
        if (orderQueue?.toList()?.any { stableId(it) == id || it == song } == true) {
            return remoteError(409, "ALREADY_QUEUED", "歌曲已在已点列表中")
        }
        if (!song.isStream && !OfficialSong.canDownload(song) && !hasPlayableLocalFile(song)) {
            return remoteError(409, "FILE_MISSING", unplayableReason(song))
        }
        main.post {
            addToQueue(song)
            remoteStateVersion++
            saveState()
        }
        return remoteOk(JSONObject().put("message", "点歌成功"), 201)
    }

    private fun remoteQueueMutation(method: String, id: String): LocalRemoteServer.ApiResponse {
        val song = orderQueue?.firstOrNull { stableId(it) == id }
            ?: return remoteError(404, "QUEUE_ITEM_NOT_FOUND", "已点歌曲不存在")
        if (stableId(currentSong ?: song) == id && currentSong != null) {
            return remoteError(409, "CURRENT_SONG", "正在播放的歌曲不能修改")
        }
        main.post {
            if (method == "PATCH") moveQueuedSongToNext(song) else deleteQueuedSong(song)
            remoteStateVersion++
        }
        return remoteOk(JSONObject().put("message", if (method == "PATCH") "已置顶" else "已删除"))
    }

    private fun remotePlayerAction(json: JSONObject): LocalRemoteServer.ApiResponse {
        val action = json.optString("action")
        if (action !in arrayOf("pause", "resume", "next", "replay")) {
            return remoteError(400, "BAD_ACTION", "不支持的播放操作")
        }
        main.post {
            when (action) {
                "pause" -> if (player?.isPlaying == true) togglePlay()
                "resume" -> if (player?.isPlaying != true) togglePlay()
                "next" -> playNext()
                "replay" -> replay()
            }
            remoteStateVersion++
        }
        return remoteOk(JSONObject().put("message", "操作已执行"))
    }

    private fun remoteAudio(json: JSONObject): LocalRemoteServer.ApiResponse {
        if (!json.has("vocalMode") && !json.has("musicVolume") && !json.has("micVolume")) {
            return remoteError(400, "MISSING_AUDIO_VALUE", "缺少音频参数")
        }
        val vocal = json.optString("vocalMode", "")
        if (vocal.isNotEmpty() && vocal !in arrayOf("original", "accompany")) {
            return remoteError(400, "BAD_VOCAL_MODE", "原伴唱参数无效")
        }
        val music = if (json.has("musicVolume")) json.optInt("musicVolume", -1) else null
        val mic = if (json.has("micVolume")) json.optInt("micVolume", -1) else null
        if ((music != null && music !in 0..100) || (mic != null && mic !in 0..100)) {
            return remoteError(400, "BAD_VOLUME", "音量必须在 0 到 100 之间")
        }
        main.post {
            if (vocal.isNotEmpty()) originalVocal = vocal == "original"
            music?.let { musicVolume = it }
            mic?.let { micVolume = it; phoneMic?.volume(it) }
            applyPlaybackMode()
            playerController?.setVocalMode(originalVocal)
            saveState()
            remoteStateVersion++
        }
        return remoteOk(JSONObject().put("message", "音频设置已更新"))
    }

    private fun remoteOk(data: JSONObject, statusCode: Int = 200): LocalRemoteServer.ApiResponse {
        data.put("ok", true).put("stateVersion", remoteStateVersion)
        return LocalRemoteServer.ApiResponse(statusCode, data.toString())
    }

    private fun remoteError(statusCode: Int, code: String, message: String): LocalRemoteServer.ApiResponse =
        LocalRemoteServer.ApiResponse(statusCode, JSONObject().put("ok", false).put("code", code)
            .put("error", message).put("stateVersion", remoteStateVersion).toString())

    private fun errorJson(e: Exception): String {
        return "{\"ok\":false,\"error\":\"" + e.message.toString().replace("\"", "'") + "\"}"
    }

    @Throws(Exception::class)
    private fun songJson(song: Song): JSONObject {
        val item = JSONObject()
        item.put("id", stableId(song))
        item.put("title", song.title)
        item.put("singer", song.singer)
        item.put("category", song.category)
        item.put("language", song.language)
        item.put("remote", song.remote)
        item.put("favorite", store.isFavorite(song))
        item.put("playCount", song.playCount)
        item.put("hasOriginal", hasUrl(song.originalUrl) || hasUrl(song.originalPath))
        item.put("hasAccompany", hasUrl(song.accompanyUrl) || hasUrl(song.accompanyPath))
        item.put("hasLyric", hasUrl(song.lyricUrl) || hasUrl(song.lyricPath))
        return item
    }

    private fun qrBitmap(text: String, size: Int): Bitmap {
        try {
            val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
            for (y in 0 until size) {
                for (x in 0 until size) {
                    bitmap.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
                }
            }
            return bitmap
        } catch (e: Exception) {
            val fallback = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
            fallback.eraseColor(Color.WHITE)
            return fallback
        }
    }

    private fun remoteUrl(): String {
        if (!remoteServer.isRunning() || remoteServer.port() <= 0) return ""
        val overrideHost = Settings.Global.getString(contentResolver, "maidong_remote_host")
            ?.takeIf { LocalRemoteServer.isPrivateIpv4(it) }
        val host = overrideHost ?: remoteServer.address() ?: return ""
        return "http://$host:${remoteServer.port()}/mobile"
    }

    /**
     * 选择"扫码点歌"应公布的局域网 IP。手机(如 S10)常有蜂窝(rmnet/10.x)、
     * 抓包代理(VPN tun)等多接口,若随机选到这些会被手机扫描后无法访问,
     * 导致扫码点歌连不上。这里按可靠性排序:
     *  1) 首选 up、非虚拟接口上的站点本地 IPv4(优先 wlan/eth 网卡);
     *  2) 退而求其次选任意非虚拟接口的私有 IPv4;
     *  3) 再选任意私有 IPv4(兼容个别厂商网卡命名);
     *  4) 都找不到返回空串(不返回 127.0.0.1,避免生成只能本机访问的无效二维码)。
     */
    private fun localIp(): String {
        var firstPrivate = ""
        var firstNonVirtual = ""
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val network = interfaces.nextElement()
                val name = network.name.orEmpty().lowercase(Locale.ROOT)
                val virtual = network.isVirtual || name.startsWith("tun") || name.startsWith("ppp") ||
                    name.startsWith("wg") || name.startsWith("rmnet") || name.startsWith("radio") ||
                    name.startsWith("ccmni") || name.startsWith("pdp") || name.contains("vpn")
                val up = network.isUp && !network.isLoopback
                val addresses = network.getInetAddresses()
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (address.isLoopbackAddress || address.isLinkLocalAddress) continue
                    val host = address.hostAddress ?: continue
                    if (host.indexOf(':') >= 0 || !LocalRemoteServer.isPrivateIpv4(host)) continue
                    if (firstPrivate.isEmpty()) firstPrivate = host
                    if (up && !virtual && firstNonVirtual.isEmpty()) firstNonVirtual = host
                    if (up && !virtual && (name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("en"))) {
                        return host
                    }
                }
            }
        } catch (ignored: Exception) {
        }
        return firstNonVirtual.ifEmpty { firstPrivate }
    }

    private fun showScoreDialog() {
        val box = LinearLayout(this)
        box.setOrientation(LinearLayout.VERTICAL)
        box.addView(label("当前：" + (if (scoreEnabled) "已开启" else "已关闭"), 20, Color.WHITE))
        box.addView(label("最近：" + scoreSummary(), 20, Color.LTGRAY))
        box.addView(sectionTitle("评分记录"))
        val list = listView()
        val adapter = tvAdapter()
        if (store.scoreHistory.isEmpty()) adapter.add("暂无评分记录")
        else adapter.addAll(store.scoreHistory)
        list.setAdapter(adapter)
        box.addView(list, LinearLayout.LayoutParams(-1, dp(260)))
        tvDialog()
            .setTitle("演唱评分")
            .setView(box)
            .setPositiveButton(
                if (scoreEnabled) "关闭评分" else "开启评分",
                DialogInterface.OnClickListener { d: DialogInterface?, w: Int ->
                    scoreEnabled = !scoreEnabled
                    saveState()
                })
            .setNegativeButton("确定", null)
            .create().showForTv()
    }

    private fun showMarqueeSettings() {
        val box = LinearLayout(this)
        box.setOrientation(LinearLayout.VERTICAL)
        val input = EditText(this)
        input.setSingleLine(true)
        input.setText(marqueeText)
        input.setHint("跑马灯文字")
        box.addView(label("当前：" + (if (marqueeEnabled) "已开启" else "已关闭"), 20, Color.WHITE))
        box.addView(input, LinearLayout.LayoutParams(-1, dp(58)))
        tvDialog()
            .setTitle("跑马灯设置")
            .setView(box)
            .setPositiveButton(
                "保存",
                DialogInterface.OnClickListener { d: DialogInterface?, w: Int ->
                    marqueeText = input.getText().toString().trim { it <= ' ' }
                    if (marqueeText!!.isEmpty()) marqueeText = "欢迎使用 KalaKTV"
                    saveState()
                    toast("跑马灯已保存")
                })
            .setNegativeButton(
                if (marqueeEnabled) "关闭" else "开启",
                DialogInterface.OnClickListener { d: DialogInterface?, w: Int ->
                    marqueeEnabled = !marqueeEnabled
                    saveState()
                })
            .create().showForTv()
    }

    private fun showDisco() {
        setPage("迪斯科")
        content!!.removeAllViews()
        val panel = panel()
        content!!.addView(panel, LinearLayout.LayoutParams(-1, -1))
        panel.addView(sectionTitle("灯光 / 迪斯科"))
        val modes =
            arrayOf<String?>("自动", "开房灯", "关房灯", "暂停灯", "静音灯", "热舞", "柔和", "全关")
        val grid = GridLayout(this)
        grid.setColumnCount(4)
        panel.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
        for (mode in modes) {
            addTile(
                grid,
                mode,
                if (mode == lightMode) "当前模式" else "切换灯效",
                View.OnClickListener { v: View? ->
                    lightMode = (v as TextView).getText().toString().split("\n".toRegex())
                        .dropLastWhile { it.isEmpty() }.toTypedArray()[0]
                    if ("热舞" == lightMode) atmosphere = "派对"
                    if ("柔和" == lightMode) atmosphere = "柔和"
                    saveState()
                    showDisco()
                })
        }
        panel.addView(
            label(
                "本地版记录灯效状态；接入实际灯控盒时可把这些模式映射到串口、HTTP 或红外命令。",
                18,
                Color.LTGRAY
            )
        )
    }

    private fun showLocalMovies() {
        setPage("本地影片")
        content!!.removeAllViews()
        val left = panel()
        content!!.addView(left, LinearLayout.LayoutParams(dp(300), -1))
        left.addView(sectionTitle("影片操作"))
        left.addView(button("扫描影片目录", View.OnClickListener { v: View? -> showLocalMovies() }))
        left.addView(label("目录：${AppPaths.moviesDir.absolutePath} 或 U盘/movies", 18, Color.LTGRAY))

        val right = panel()
        content!!.addView(right, LinearLayout.LayoutParams(0, -1, 1f))
        right.addView(sectionTitle("用户 MV / 本地影片"))
        val list = listView()
        val adapter = tvAdapter()
        val movies = localMovies()
        for (file in movies) adapter.add(file.getName() + "    " + formatSize(file.length()))
        if (adapter.isEmpty()) adapter.add("暂无影片")
        list.setAdapter(adapter)
        list.setOnItemClickListener(OnItemClickListener { p: AdapterView<*>?, v: View?, pos: Int, id: kotlin.Long ->
            if (pos >= 0 && pos < movies.size) playMovie(movies.get(pos))
        })
        right.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun networkSummary(): String {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager?
        val info = if (cm == null) null else cm.getActiveNetworkInfo()
        val wifi = getApplicationContext().getSystemService(WIFI_SERVICE) as WifiManager?
        val wifiState =
            if (wifi == null) "未知" else (if (wifi.isWifiEnabled()) "已开启" else "已关闭")
        return ("连接：" + (if (info != null && info.isConnected()) "已连接" else "未连接")
                + "\n类型：" + (if (info == null) "未知" else info.getTypeName())
                + "\nWiFi：" + wifiState
                + "\nIP：" + localIp())
    }

    private fun testCatalogSource() {
        val url: String = prefs()!!.getString(KEY_CATALOG_URL, "")!!
        if (url.trim { it <= ' ' }.isEmpty()) {
            showCatalogDialog()
            return
        }
        busy(true, "正在测试曲库源...")
        io.execute(Runnable {
            try {
                val array = CatalogClient().fetch(url)
                main.post(Runnable { busy(false, "曲库源可用：" + array.length() + " 首") })
            } catch (e: Exception) {
                main.post(Runnable { busy(false, "曲库源不可用：" + e.message) })
            }
        })
    }

    private fun openTool(tool: String?) {
        if ("点歌台" == tool) showSongs("全部")
        else if ("语种点歌" == tool) showLanguages()
        else if ("字数点歌" == tool) showWordCounts()
        else if ("歌星分类" == tool) showSingers()
        else if ("下载管理" == tool) showDownloads()
        else if ("U盘加歌" == tool) showUdisk()
        else if ("用户影片" == tool) showLocalMovies()
        else if ("灯光迪斯科" == tool) showDisco()
        else if ("手机点歌" == tool) showMobileRemoteDialog()
        else if ("演唱评分" == tool) showScoreDialog()
    }

    private fun sendTableBroadcast(text: String?) {
        if (!tableBroadcastEnabled) {
            toast("包房广播已关闭")
            return
        }
        var value: String? = if (text == null) "" else text.trim { it <= ' ' }
        if (value!!.isEmpty()) value = tableBroadcastText
        if (value == null || value.trim { it <= ' ' }.isEmpty()) value = "欢迎光临"
        tableBroadcastText = value
        marqueeEnabled = true
        marqueeText = value
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date())
        store.broadcastHistory.add(0, stamp + "  " + value)
        while (store.broadcastHistory.size > 100) store.broadcastHistory.removeAt(store.broadcastHistory.size - 1)
        saveState()
        status!!.setText("包房广播：" + value + "（" + tableBroadcastSeconds + "秒）")
        toast("广播已发送")
    }

    private fun applyScreenBrightness() {
        val attrs = getWindow().getAttributes()
        attrs.screenBrightness = screenBrightness / 100f
        getWindow().setAttributes(attrs)
    }

    private fun removeMissingQueueItems() {
        val before = orderQueue!!.size
        for (i in orderQueue.indices.reversed()) {
            val song = orderQueue.get(i)
            val localPath = song.path
            if (!song.remote && (localPath.isNullOrEmpty() || !File(localPath).exists())) {
                orderQueue.removeAt(i)
            }
        }
        saveState()
        toast("已清理：" + (before - orderQueue.size) + " 首")
    }

    private fun recordScore(song: Song?) {
        if (!scoreEnabled || song == null) return
        val value = 60 + abs((stableId(song) + System.currentTimeMillis() / 60000L).hashCode() % 40)
        store.lastScore = value
        store.lastScoreSong = song.displayTitle()
        store.scoreHistory.add(0, value.toString() + " 分    " + song.displayTitle())
        while (store.scoreHistory.size > 100) store.scoreHistory.removeAt(store.scoreHistory.size - 1)
    }

    private fun scoreSummary(): String {
        if (store.lastScore <= 0 || store.lastScoreSong == null || store.lastScoreSong.isEmpty()) return "暂无评分"
        return store.lastScore.toString() + " 分  " + store.lastScoreSong
    }

    private fun localMovies(): MutableList<File> {
        val out: MutableList<File> = ArrayList<File>()
        scanMovieDir(
            AppPaths.moviesDir,
            out
        )
        val storage = File("/storage")
        val roots = storage.listFiles()
        if (roots != null) {
            for (root in roots) {
                val name = root.getName()
                if ("emulated" == name || "self" == name) continue
                scanMovieDir(File(root, "movies"), out)
                scanMovieDir(File(root, "Movies"), out)
            }
        }
        Collections.sort<File?>(
            out,
            Comparator { a: File?, b: File? ->
                a!!.getName().compareTo(b!!.getName(), ignoreCase = true)
            })
        return out
    }

    private fun localApks(): MutableList<File> {
        val out: MutableList<File> = ArrayList<File>()
        scanApkDir(AppPaths.appsDir, out)
        val storage = File("/storage")
        val roots = storage.listFiles()
        if (roots != null) {
            for (root in roots) {
                val name = root.getName()
                if ("emulated" == name || "self" == name) continue
                scanApkDir(File(root, "apps"), out)
                scanApkDir(File(root, "apk"), out)
            }
        }
        Collections.sort<File?>(
            out,
            Comparator { a: File?, b: File? ->
                b!!.getName().compareTo(a!!.getName(), ignoreCase = true)
            })
        return out
    }

    private fun scanApkDir(dir: File, out: MutableList<File>) {
        val files = dir.listFiles()
        if (files == null) return
        for (file in files) {
            if (file.isDirectory()) scanApkDir(file, out)
            else if (file.getName().lowercase().endsWith(".apk")) out.add(file)
        }
    }

    private fun installApk(apk: File) {
        try {
            val uri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", apk)
            val intent = Intent(Intent.ACTION_VIEW)
            intent.setDataAndType(uri, "application/vnd.android.package-archive")
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(intent)
        } catch (e: Exception) {
            toast("无法打开安装器：" + e.message)
        }
    }

    private fun scanMovieDir(dir: File, out: MutableList<File>) {
        val files = dir.listFiles()
        if (files == null) return
        for (file in files) {
            if (file.isDirectory()) scanMovieDir(file, out)
            else if (isMovie(file.getName())) out.add(file)
        }
    }

    private fun isMovie(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".avi")
                || lower.endsWith(".mov") || lower.endsWith(".ts") || lower.endsWith(".flv")
    }

    private fun playMovie(file: File) {
        if (background.active) return
        try {
            releaseVocalPlayer()
            currentSong = null
            clearLyrics()
            player!!.setOnPreparedListener(OnPreparedListener { mp: MediaPlayer? ->
                player!!.start()
                status!!.setText("正在播放影片：" + file.getName())
            })
            player!!.setOnCompletionListener(OnCompletionListener { mp: MediaPlayer? ->
                status!!.setText("影片播放完成：" + file.getName())
                if (autoNext && !orderQueue!!.isEmpty()) play(orderQueue.get(0))
            })
            player!!.setVideoURI(Uri.fromFile(file))
        } catch (e: Exception) {
            toast("影片播放失败：" + e.message)
        }
    }

    private fun safeFileName(value: String?): String {
        return if (value == null) "ktv" else value.replace("[\\\\/:*?\"<>|]".toRegex(), "_")
    }

    private fun backupDir(): File {
        return AppPaths.backupDir
    }

    private fun backupConfig() {
        try {
            val dir = backupDir()
            if (!dir.exists()) dir.mkdirs()
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
            copyFile(store.stateFile(), File(dir, "state-" + stamp + ".json"))
            if (library.catalogFile().exists()) copyFile(
                library.catalogFile(),
                File(dir, "catalog-" + stamp + ".json")
            )
            toast("配置已备份")
            showBackupTools()
        } catch (e: Exception) {
            toast("备份失败：" + e.message)
        }
    }

    private fun restoreConfig() {
        val dir = backupDir()
        val files = dir.listFiles()
        if (files == null) {
            toast("没有备份文件")
            return
        }
        var newestState: File? = null
        var newestCatalog: File? = null
        for (file in files) {
            if (file.getName().startsWith("state-") && file.getName().endsWith(".json")
                && (newestState == null || file.lastModified() > newestState.lastModified())
            ) newestState = file
            if (file.getName().startsWith("catalog-") && file.getName().endsWith(".json")
                && (newestCatalog == null || file.lastModified() > newestCatalog.lastModified())
            ) newestCatalog = file
        }
        val state = newestState
        val catalog = newestCatalog
        if (state == null && catalog == null) {
            toast("没有可恢复的备份")
            return
        }
        tvDialog()
            .setTitle("从备份恢复")
            .setMessage("将恢复最近的 state/catalog 备份，应用内状态会重新加载。")
            .setPositiveButton(
                "恢复",
                DialogInterface.OnClickListener { d: DialogInterface?, w: Int ->
                    try {
                        if (state != null) copyFile(state, store.stateFile())
                        if (catalog != null) copyFile(catalog, library.catalogFile())
                        store.load()
                        loadStateFromStore()
                        applyScreenBrightness()
                        refreshLibrary(Runnable {
                            toast("恢复完成")
                            showHomePage()
                        })
                    } catch (e: Exception) {
                        toast("恢复失败：" + e.message)
                    }
                })
            .setNegativeButton("取消", null)
            .create().showForTv()
    }

    @Throws(Exception::class)
    private fun copyFile(source: File?, target: File) {
        if (source == null || !source.exists()) return
        val parent = target.getParentFile()
        if (parent != null && !parent.exists()) parent.mkdirs()
        BufferedInputStream(FileInputStream(source)).use { `in` ->
            FileOutputStream(target, false).use { out ->
                val buffer = ByteArray(64 * 1024)
                var read: Int
                while ((`in`.read(buffer).also { read = it }) > 0) out.write(buffer, 0, read)
            }
        }
    }

    private fun clamp(value: Int, min: Int, max: Int): Int {
        return max(min, min(max, value))
    }

    private fun formatSize(bytes: kotlin.Long): String {
        if (bytes > 1024L * 1024L * 1024L) return String.format(
            Locale.ROOT,
            "%.1f GB",
            bytes / 1024f / 1024f / 1024f
        )
        if (bytes > 1024L * 1024L) return String.format(
            Locale.ROOT,
            "%.1f MB",
            bytes / 1024f / 1024f
        )
        return bytes.toString() + " B"
    }

    private fun populateSingerList(adapter: ArrayAdapter<String?>, group: String?) {
        adapter.clear()
        val names: MutableList<String?> = ArrayList<String?>()
        for (song in library.allSongs()) {
            if (!isVisibleSong(song) || !singerMatchesGroup(song, group)) continue
            val name = singerName(song)
            if (!names.contains(name)) names.add(name)
        }
        Collections.sort<String?>(
            names,
            Comparator { obj: String?, str: String? -> obj!!.compareTo(str!!, ignoreCase = true) })
        if ("热门歌手" == group) {
            Collections.sort<String?>(
                names,
                Comparator { a: String?, b: String? ->
                    Integer.compare(
                        singerPlayCount(b),
                        singerPlayCount(a)
                    )
                })
        }
        adapter.addAll(names)
        adapter.notifyDataSetChanged()
        visibleSongs.clear()
        renderSongs()
        header!!.setText("歌星  " + group + "  " + names.size)
    }

    private fun singerPlayCount(singer: String?): Int {
        var count = 0
        for (song in library.allSongs()) {
            if (isVisibleSong(song) && singerName(song) == singer) count += song.playCount
        }
        return count
    }

    private fun singerMatchesGroup(song: Song, group: String?): Boolean {
        if ("全部歌手" == group) return true
        val text = (((if (song.singer == null) "" else song.singer) + " "
                + (if (song.category == null) "" else song.category) + " "
                + (if (song.language == null) "" else song.language))).lowercase()
        if ("热门歌手" == group) return song.playCount > 0 || !song.remote
        if ("大陆/内地" == group) return text.contains("大陆") || text.contains("内地") || text.contains(
            "国语"
        )
        if ("港台" == group) return text.contains("香港") || text.contains("台湾") || text.contains(
            "港台"
        ) || text.contains("粤语") || text.contains("闽南")
        if ("日韩" == group) return text.contains("日本") || text.contains("韩国") || text.contains(
            "日韩"
        ) || text.contains("日语") || text.contains("韩语")
        if ("欧美" == group) return text.contains("欧美") || text.contains("英语") || text.contains(
            "英文"
        ) || text.contains("外语")
        if ("组合/乐队" == group) return text.contains("组合") || text.contains("乐队") || text.contains(
            "band"
        ) || text.contains("group")
        return !singerMatchesGroup(song, "大陆/内地") && !singerMatchesGroup(
            song,
            "港台"
        ) && !singerMatchesGroup(song, "日韩") && !singerMatchesGroup(
            song,
            "欧美"
        ) && !singerMatchesGroup(song, "组合/乐队")
    }

    private fun filterLanguage(language: String?) {
        visibleSongs.clear()
        for (song in library.allSongs()) {
            val value = song.language?.takeIf(String::isNotEmpty) ?: "其他"
            if (isVisibleSong(song) && ("全部" == language || value == language)) visibleSongs.add(
                song
            )
        }
        Collections.sort(visibleSongs, compareBy { it.title!!.lowercase() })
        renderSongs()
    }

    private fun filterWordCount(group: String?) {
        visibleSongs.clear()
        for (song in library.allSongs()) {
            val count = songWordCount(song.title)
            if (isVisibleSong(song) && ("全部" == group || wordGroupMatches(
                    group,
                    count
                ))
            ) visibleSongs.add(song)
        }
        Collections.sort(visibleSongs, compareBy { it.title!!.lowercase() })
        renderSongs()
    }

    private fun wordGroupMatches(group: String?, count: Int): Boolean {
        if ("一字" == group) return count == 1
        if ("二字" == group) return count == 2
        if ("三字" == group) return count == 3
        if ("四字" == group) return count == 4
        if ("五字" == group) return count == 5
        return "六字以上" == group && count >= 6
    }

    private fun songWordCount(title: String?): Int {
        var count = 0
        val value = if (title == null) "" else title
        for (i in 0 until value.length) {
            val ch = value.get(i)
            if (Character.isLetterOrDigit(ch) || (ch >= '\u4e00' && ch <= '\u9fa5')) count++
        }
        return count
    }

    private fun singerName(song: Song): String {
        return song.singer?.takeIf(String::isNotEmpty) ?: "未知歌手"
    }

    private fun isVisibleSong(song: Song): Boolean {
        return !store.hiddenSongIds.contains(stableId(song))
    }

    private fun filterSongs(category: String?, query: String?) {
        val q = if (query == null) "" else query.trim { it <= ' ' }
        // 优先使用数据库搜索(64 万+歌曲)
        if (library.muse.isAvailable() && !q.isEmpty()) {
            browseMode = "search"
            browseParam = q
            browsePage = 0
            loadBrowsePage()
            return
        }
        // 数据库不可用或空查询时,回退到本地文件扫描
        val ql = q.lowercase()
        visibleSongs.clear()
        for (song in library.allSongs()) {
            val categoryOk = "全部" == category
                    || (song.category != null && song.category == category)
                    || ("本地" == category && !song.remote)
                    || ("网络" == category && song.remote)
            val text =
                (song.title + " " + song.singer + " " + song.category + " " + song.language + " " + song.pinyin).lowercase()
            if (isVisibleSong(song) && categoryOk && (ql.isEmpty() || text.contains(ql))) visibleSongs.add(
                song
            )
        }
        Collections.sort(visibleSongs, compareBy { it.title!!.lowercase() })
        renderSongs()
        if (pageInfo != null) pageInfo!!.setText("本地 " + visibleSongs.size + " 首")
    }

    /**
     * 加载当前分页浏览模式的歌曲列表。
     * 根据 browseMode 和 browseParam 从数据库查询对应页的数据。
     */
    /**
     * 安全解析整数。
     * 
     * @param value        字符串
     * @param defaultValue 默认值
     * @return 解析结果
     */
    private fun parseIntSafe(value: String?, defaultValue: Int): Int {
        if (value == null || value.isEmpty()) return defaultValue
        try {
            return value.trim { it <= ' ' }.toInt()
        } catch (e: Exception) {
            return defaultValue
        }
    }

    /**
     * 公共点歌方法:将歌曲加入已点队列并开始播放。
     * 
     * 
     * 供 [SongSearchFragment] 等外部组件调用,实现点歌功能。
     * 
     * @param song 要点播的歌曲
     */
    fun orderSong(song: Song) {
        handleSong(song)
    }

    val muse: MuseDatabase
        /**
         * 获取 Muse 曲库数据库访问层(供 Fragment 查询歌曲/歌手/排行)。
         * 
         * @return 全局 MuseDatabase 实例
         */
        get() = library.muse

    val playbackPosition: Int
        get() {
            try {
                return player?.currentPosition ?: 0
            } catch (ignored: Exception) {
                return 0
            }
        }

    fun resumeMainPlaybackAt(positionMs: Int) {
        if (background.active) return
        try {
            if (player != null && currentSong != null) {
                player!!.seekTo(max(0, positionMs))
                player!!.start()
                startVocalIfReady()
                updateBottomBar(currentSong, true)
            }
        } catch (ignored: Exception) {
        }
    }

    /**
     * 播放指定歌曲(供已点列表点击播放)。
     * 
     * @param song 要播放的歌曲
     */
    fun playSong(song: Song?) {
        play(song)
    }

    /**
     * 切换到下一首歌曲(供已点列表切歌操作)。
     */
    fun playNextSong() {
        playNext()
    }

    private fun handleSong(song: Song) {
        addToQueue(song)
        if (currentPage == "已点" || currentPage == "首页") renderQueue()
    }

    private fun hasUrl(value: String?): Boolean {
        return value != null && !value.trim { it <= ' ' }.isEmpty()
    }

    /** 只在用户主动删除文件时调用。自动清理不碰附属文件，它们都是用户自己放的。 */
    private fun cleanupSidecars(media: File) {
        val dir = media.getParentFile()
        if (dir == null) return
        val path = media.getAbsolutePath()
        val dot = path.lastIndexOf('.')
        val base = if (dot > 0) path.substring(0, dot) else path
        val files = dir.listFiles()
        if (files == null) return
        for (file in files) {
            val value = file.getAbsolutePath()
            if (value.startsWith(base + ".original") || value.startsWith(base + ".accompany") || value.startsWith(
                    base + ".lrc"
                )
            ) {
                file.delete()
            }
        }
    }

    private fun cancelAllDownloads() {
        for (task in downloads) {
            if ("完成" != task.state) {
                task.cancelled = true
                task.state = "正在取消"
            }
        }
        showDownloads()
    }

    /**
     * 判断歌曲是否已有可播放的本地文件（**廉价**检查：只看存在与大小）。
     *
     * ⚠️ 播放路径上不要用 `Song.hasLocalFile()`：它内部是 `SongFileValidator.inspect`，
     * 会在文件**头尾各读约 4.3MB** 做 TS 包校验 —— 极米 H1S 这类慢存储上一次调用就是好几秒，
     * 足以让主线程 ANR（用户感知即"按了切歌卡死"）。深度校验统一交给后台
     * （`localSongInventory()` / `SongOkDownloadManager.isDownloaded()`）完成。
     */
    private fun hasPlayableLocalFile(song: Song?): Boolean {
        val path = song?.path?.takeIf { it.isNotEmpty() } ?: return false
        val file = File(path)
        return file.isFile && SongFileValidator.meetsSizeRule(file)
    }

    private val trackOverrides by lazy { getSharedPreferences("quark_tracks", MODE_PRIVATE) }
    private fun reversedTracks(song: Song) = trackOverrides.getBoolean(song.id, false)

    private fun swapQuarkTracks(song: Song) {
        if (playbackPreparing) { toast("正在读取音轨"); return }
        val reversed = !reversedTracks(song)
        // 副播放器还没就绪时也只对调含义，不动主播放器：它就绪时会选剩下的那条轨。
        // 这时去换主播放器的轨，两个播放器就会选到同一条。
        if (playbackEngine.usingProgramStream && embeddedDualTrackMode) {
            embeddedMainTrackOriginal = !embeddedMainTrackOriginal
        } else if (playbackEngine.usingProgramStream) {
            if (!playbackEngine.selectAudioTrack(originalVocal xor reversed)) {
                toast("没有可对调的双音轨")
                return
            }
        } else {
            val controller = playbackEngine.stream ?: return
            controller.swapDirectTracks()?.let { toast(it); return }
        }
        trackOverrides.edit().apply {
            if (reversed) putBoolean(song.id, true) else remove(song.id)
        }.apply()
        if (embeddedDualTrackMode) applyPlaybackMode()
        toast("已对调本首原唱和伴唱")
    }

    private fun playStream(song: Song, startPositionMs: Int = 0) {
        val gen = playbackGeneration
        playbackPreparing = true
        val sources = catalogs
        fun current() = !isDestroyed && gen == playbackGeneration && currentSong === song
        fun failed(message: String) {
            if (!current()) return
            playbackPreparing = false
            toast(message)
            playNext()
        }
        val item = runCatching { CatalogSongs.item(song, gen, sources.config.nasUrl) }.getOrElse {
            main.post { failed("来源已变更，请重新搜索") }
            return
        }
        fun start(direct: com.kalaktv.tv.play.DirectMedia?) {
            if (!current()) return
            val controller = PlaybackController(this, sources.api, object : PlaybackController.Listener {
                override fun onLoaded(item: Item, meta: SongMeta?, lrc: Lrc) {
                    if (!current()) return
                    lyricLines.clear()
                    lrc.lines.mapTo(lyricLines) { LyricLine(it.timeMs.toInt(), it.text) }
                    if (startPositionMs > 0) playbackEngine.seekTo(startPositionMs)
                }
                override fun onProgress(qid: Long, status: String, positionMs: Long, durationMs: Long) {
                    if (current() && playbackPreparing && (status == "playing" || status == "paused")) {
                        playbackPreparing = false
                        updateBottomBar(song, playWhenPrepared)
                    }
                }
                override fun onEnded(qid: Long) { main.post { if (current()) playNext(true) } }
                override fun onError(qid: Long, message: String) { main.post { failed(message) } }
            })
            playbackEngine.useStream(controller)
            applyPlaybackMode()
            if (direct == null) controller.load(item) else controller.loadDirect(item, direct)
        }
        if (item.media != null) start(null)
        else sources.workers.execute {
            val direct = runCatching { sources.resolve(song, reversedTracks(song)) }.getOrNull()
            val program = if (direct != null && CatalogSongs.useProgramStream(song))
                runCatching { sources.programSource(direct).prime() }.getOrNull() else null
            main.post {
                if (!current()) { program?.close(); return@post }
                if (direct == null) { failed("网盘播放失败，请检查登录和文件状态"); return@post }
                if (program == null) { start(direct); return@post }
                fun fallback() {
                    if (!current() || !playbackEngine.usingProgramStream) return
                    releaseVocalPlayer()
                    playbackEngine.stop()
                    playbackPreparing = true
                    if (program.dvdPair) failed("电视无法解码此双音轨，请更换版本")
                    else start(direct)
                }
                setupPlayerListeners(song, startPositionMs, gen)
                streamBuffering = false
                // 主画面停下来缓冲时副轨也停，否则它会一个人往前走。
                playbackEngine.bufferingListener = { buffering ->
                    if (gen == playbackGeneration) {
                        streamBuffering = buffering
                        if (buffering) pauseVocalIfReady() else if (playWhenPrepared) startVocalIfReady()
                    }
                }
                playbackEngine.setOnErrorListener { _, _, _ -> main.post { fallback() }; true }
                try {
                    Log.i(TAG, "Program source splitDvd=" + program.dvdPair)
                    playbackEngine.prepareProgramStream(program, dvdPair = program.dvdPair)
                } catch (_: Exception) {
                    fallback()
                }
            }
        }
    }

    private fun play(song: Song?, startPositionMs: Int = 0, playing: Boolean = true) {
        if (player == null) player = videoBackground
        if (song == null) return
        if (background.defer(BackgroundHold.Action.Play(song, startPositionMs, playing))) return
        try {
            // 远程日志: 点歌使用的源(本地文件 / 在线源)。
            if (!song.isStream) MiliLog.info(
                "PLAY id=${MiliLog.songNo(extractTid(song))} src=" +
                    (if (hasPlayableLocalFile(song)) "local" else if (OfficialSong.canDownload(song)) "online" else "missing"),
            )
            // 取消仍在后台扫描的“已点播完后随机本地歌曲”请求，避免抢占新点歌曲。
            randomLocalRequestSerial++
            playbackGeneration++
            songRetryCount = 0 // 重置重试计数
            playWhenPrepared = playing
            playbackStartMs = startPositionMs
            if (playing) hidePlaybackNoticeNow()
            releaseVocalPlayer()
            if (song.isStream || playbackEngine.stream != null || playbackEngine.usingProgramStream) playbackEngine.stop()
            currentSong = song
            if (song.isStream) clearLyrics() else loadLyrics(song)
            persistRuntimeState()

            if (playerController != null) {
                playerController!!.updateSongInfo(song)
                playerController!!.setVocalMode(originalVocal)
            }

            updateBottomBar(song, playing)
            scheduleAutoFullscreen()

            if (song.isStream) {
                playStream(song, startPositionMs)
            } else if (hasPlayableLocalFile(song)) {
                playLocalFile(song, startPositionMs)
            } else if (!OfficialSong.canDownload(song)) {
                skipUnplayable(song, startPositionMs)
            } else {
                playbackPreparing = true
                // 统一使用支持断点续传和下载地址重试的下载管理器。
                if (isDownloading(song)) {
                    showDownloadProgressFor(song)
                    return
                }
                toast("加载中: " + song.title + "...")
                showDownloadProgressFor(song)
                startDownloadAndPlay(song)
            }
        } catch (e: Exception) {
            toast("播放失败：" + e.message)
        }
    }

    private fun unplayableReason(song: Song): String = when {
        song.path?.let { File(it).exists() } == true -> "这个文件无法播放：${song.title}"
        !song.dbId.isNullOrEmpty() -> "曲库里这首歌的编号不对，无法下载：${song.title}"
        else -> "歌曲文件不在了，请检查 U 盘：${song.title}"
    }

    /** 刚打开应用时 U 盘可能还没挂上，这个时间之前先等一等，不急着把已点的歌跳过。 */
    private var waitForDiskUntil = 0L
    private var unplayableToastAt = 0L

    /** 本地文件不在了或放不了，又没有地方可以下载：接着放下一首。U 盘没挂上的留在已点里排到最后，其余的拿掉。 */
    private fun skipUnplayable(song: Song, startPositionMs: Int) {
        val gen = playbackGeneration
        fun current() = !isDestroyed && !background.active && gen == playbackGeneration
        val now = android.os.SystemClock.elapsedRealtime()
        val external = song.path?.let { it.startsWith("/storage/") && !it.startsWith(AppPaths.root.path + "/") && !File(it).exists() } == true
        if (external && now < waitForDiskUntil) {
            playbackPreparing = true
            status?.text = "正在等待 U 盘…"
            main.postDelayed({ if (current()) play(song, startPositionMs, playWhenPrepared) }, 1_500L)
            return
        }
        playbackPreparing = false
        // 整个 U 盘都拔掉时会连着跳过好几首，只提示一次。
        if (now - unplayableToastAt > 3_000L) toast(unplayableReason(song))
        unplayableToastAt = now
        randomCandidates.remove(stableId(song))
        main.post {
            if (!current()) return@post
            val queue = orderQueue!!
            val keep = SongFileValidator.onMissingVolume(song.path) && queue.any { stableId(it) == stableId(song) }
            removeFromQueueByStableId(song)
            if (keep) queue.add(song)
            currentSong = null
            saveState()
            renderQueue()
            val next = queue.firstOrNull { !SongFileValidator.onMissingVolume(it.path) }
            // 播放中的那首要在队首，切歌和“已点”页都按这个来。
            if (next != null && next !== queue.first()) {
                queue.remove(next)
                queue.add(0, next)
            }
            if (next != null) {
                play(next, playing = playWhenPrepared)
            } else if (autoNext && playWhenPrepared) {
                playRandomLocalSong()
            } else {
                player?.stopPlayback()
                playWhenPrepared = false
                clearLyrics()
                updateBottomBar(null, false)
                status?.text = if (queue.isEmpty()) "播放完成，请点歌" else "U 盘没有连接，插上后再点播放"
            }
        }
    }

    private fun playLocalFile(song: Song, startPositionMs: Int = 0) {
        // 离开时的那首已经记在账本里，回到前台会重新走 play。
        if (background.active) return
        try {
            playbackPreparing = true
            playbackStartMs = startPositionMs
            val localPath = song.path
            if (localPath.isNullOrEmpty()) {
                playbackPreparing = false
                startDownloadAndPlay(song)
                return
            }
            val f = File(localPath)
            val inspection = SongFileValidator.inspect(f, SongFileValidator.requiresTransportStream(f))
            if (!inspection.valid) {
                Log.w(TAG, "Invalid local file: ${song.path}, ${inspection.reason}")
                // 用户自己放的文件绝对不删，也没有地方可以重新下载。
                val mine = f.exists() && !SongFileValidator.isOfficialDownload(f)
                if (f.exists() && !mine) runCatching { f.delete() }
                if (mine || !OfficialSong.canDownload(song)) {
                    skipUnplayable(song, startPositionMs)
                    return
                }
                song.path = null
                toast("本地文件丢失，重新下载...")
                startDownloadAndPlay(song)
                return
            }
            Log.i(
                TAG,
                "playLocalFile song=${stableId(song)} generation=$playbackGeneration " +
                    "startPositionMs=$startPositionMs path=${f.absolutePath} size=${f.length()}",
            )
            // 自动清理以文件时间作为最近使用时间；每次实际播放都刷新，避免常唱歌曲被误删。
            runCatching { SongFileValidator.touch(f) }
            player!!.stopPlayback()
            setupPlayerListeners(song, startPositionMs, playbackGeneration)
            player!!.setVideoURI(Uri.fromFile(f))
            if (playWhenPrepared) player!!.start()
        } catch (e: Exception) {
            playbackPreparing = false
            Log.e(TAG, "playLocalFile error: " + e.message, e)
            toast("播放失败")
        }
    }

    /**
     * 下载歌曲并在完成后自动播放 (旧版，备用)。
     */
    private fun startDownloadAndPlay(song: Song) {
        downloadSong(song, object : DownloadCallback {
            override fun onDownloadStart(s: Song) {
                main.post(Runnable {
                    updateDownloadProgress(s, 0)
                })
            }

            override fun onDownloadProgress(s: Song, progress: Int) {
                main.post(Runnable { updateDownloadProgress(s, progress) })
            }

            override fun onDownloadReadyToPlay(s: Song) {}
            override fun onDownloadComplete(s: Song, localPath: String) {
                main.post { hideDownloadProgress() }
            }

            override fun onDownloadFailed(s: Song, error: String) {
                MiliLog.error("DL-FAIL id=${MiliLog.songNo(extractTid(s))} ${ProblemReport.sanitize(error)}")
                main.post(Runnable {
                    hideDownloadProgress()
                    toast("下载失败: " + error)
                })
            }
        })
    }

    private fun showDownloadProgressFor(song: Song) {
        if (downloadProgressContainer != null) downloadProgressContainer!!.setVisibility(View.VISIBLE)
        if (textDownloadStatus != null) textDownloadStatus!!.setText("下载中: " + song.title)
        if (textDownloadSpeed != null) textDownloadSpeed!!.setText("")
        if (downloadProgressBar != null) downloadProgressBar!!.setProgress(0)
    }

    private fun updateDownloadProgress(song: Song?, progress: Int) {
        if (downloadProgressContainer != null) downloadProgressContainer!!.setVisibility(View.VISIBLE)
        if (textDownloadStatus != null) textDownloadStatus!!.setText("下载: " + (if (song != null) song.title else "") + " " + progress + "%")
        if (textDownloadSpeed != null) textDownloadSpeed!!.setText(progress.toString() + "%")
        if (downloadProgressBar != null) downloadProgressBar!!.setProgress(progress)
    }

    private fun hideDownloadProgress() {
        if (downloadProgressContainer != null) downloadProgressContainer!!.setVisibility(View.GONE)
    }

    private fun setupPlayerListeners(song: Song?, startPositionMs: Int = 0, generation: Long = playbackGeneration) {
        player!!.setOnPreparedListener(OnPreparedListener { mp: MediaPlayer? ->
            if (generation != playbackGeneration || currentSong?.equals(song) != true) return@OnPreparedListener
            Log.i(TAG, "onPrepared song=${song?.let(::stableId)} generation=$generation play=$playWhenPrepared")
            playbackPreparing = false
            currentMediaPlayer = mp
            applyPlaybackMode()
            if (startPositionMs > 0) player!!.seekTo(startPositionMs)
            if (song?.isStream != true) prepareExternalVocal(song, startPositionMs)
            if (playWhenPrepared) {
                player!!.start()
                startVocalIfReady()
            }
            updateBottomBar(song, playWhenPrepared)
            if (startPositionMs <= 0) showSongIntro(song)
            persistRuntimeState()
        })
        player!!.setOnCompletionListener(OnCompletionListener { mp: MediaPlayer? ->
            if (generation != playbackGeneration || currentSong?.equals(song) != true) return@OnCompletionListener
            if (System.currentTimeMillis() < suppressCompletionUntil) return@OnCompletionListener
            // 模拟器/部分设备会连续触发多次 onCompletion, 加 800ms 去抖, 防止跳歌或同一首被重复处理。
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastAutoAdvanceAtMs < 800L) return@OnCompletionListener
            lastAutoAdvanceAtMs = nowMs
            main.post(Runnable { playNext(true) })
        })
        player!!.setOnErrorListener(MediaPlayer.OnErrorListener { mp: MediaPlayer?, what: Int, extra: Int ->
            if (generation != playbackGeneration || currentSong?.equals(song) != true) return@OnErrorListener true
            playbackPreparing = false
            Log.e(TAG, "MediaPlayer error what=" + what + " extra=" + extra)
            // 远程日志: 播放网络/解码错误实时上报。
            MiliLog.error(
                "PLAY-ERR id=${MiliLog.songNo(song?.let(::extractTid))} what=$what extra=$extra" +
                    (if (hasPlayableLocalFile(song)) " local" else " stream"),
            )
            if (songRetryCount < 2 && song != null && hasPlayableLocalFile(song)) {
                songRetryCount++
                val retry = songRetryCount
                main.postDelayed(Runnable {
                    // 等待期间已切歌，或从后台回来已重新起播，不再重试旧的。
                    if (generation != playbackGeneration) return@Runnable
                    toast("播放重试 " + retry + "/2")
                    playLocalFile(song)
                }, 700L * retry)
            } else {
                songRetryCount = 0
                main.post(Runnable { this.playNext() })
            }
            true
        })
    }

    private fun switchToLocalPlayback(song: Song?) {
        if (currentSong == null || !currentSong!!.equals(song)) return
        if (song == null || !hasPlayableLocalFile(song)) return
        var pos = 0
        try {
            pos = player!!.currentPosition
        } catch (ignored: Exception) {
        }
        player!!.stopPlayback()
        playLocalFile(song, pos)
    }

    /**
     * 更新底部控制栏显示
     */
    private fun updateBottomBar(song: Song?, playing: Boolean) {
        if (playing && playbackModeNotice?.text?.contains("暂停") == true) hidePlaybackNoticeNow()
        if (playerSongTitle != null) playerSongTitle!!.setText(if (song != null) song.title else "未播放")
        if (playerSongSinger != null) playerSongSinger!!.setText(if (song != null) (if (song.singer != null) song.singer else "") else "")
        if (textVocalMode != null) textVocalMode.setText(vocalActionText())
        if (textPlayPause != null) textPlayPause.setText(if (playing) "暂停" else "播放")
        if (btnTopPause != null) btnTopPause!!.setText(if (playing) "暂停" else "播放")
        if (btnTopVocal != null) btnTopVocal!!.setText(vocalActionText())
        setTopControlIcon(btnTopPause, if (playing) R.drawable.ott_ic_ctrl_pause else R.drawable.ott_ic_ctrl_play)
        setTopControlIcon(
            btnTopVocal,
            vocalActionIcon(),
        )
        fullScreenPauseText?.text = if (playing) "暂停" else "播放"
        fullScreenPauseIcon?.setImageResource(if (playing) R.drawable.ott_ic_ctrl_pause else R.drawable.ott_ic_ctrl_play)
        fullScreenVocalText?.text = vocalActionText()
        fullScreenVocalIcon?.setImageResource(vocalActionIcon())
        playerController?.updatePlayState(playing)
        playerController?.setVocalMode(originalVocal)
        syncPlayerInfo()
        updateOrderBadge()
    }

    /** 下载回调在主线程，写库统一交给 stateIo，按提交顺序落盘。 */
    private fun recordDownload(write: () -> Unit) {
        if (::stateDatabase.isInitialized) runCatching { stateIo.execute { runCatching(write) } }
    }

    /**
     * 使用 SongOkDownloadManager 下载歌曲到本地。
     */
    private fun downloadSong(song: Song, extraCallback: DownloadCallback? = null, storageChecked: Boolean = false) {
        if (song.isStream) { toast("网盘和 NAS 歌曲直接播放"); return }
        // 本地歌曲没有地方可以下载，绝不能拿文件路径去问官方源。
        if (!OfficialSong.canDownload(song)) { toast(unplayableReason(song)); return }
        if (SongOkDownloadManager.isDownloading(song)) {
            if (extraCallback != null) extraCallback.onDownloadStart(song)
            return
        }
        if (!storageChecked && autoDeleteSongs && isBelowReservedStorage()) {
            io.execute {
                purgeColdDownloadedFiles()
                main.post { downloadSong(song, extraCallback, storageChecked = true) }
            }
            return
        }
        recordDownload { stateDatabase.updateDownload(song, "queued", 0) }
        download(song, object : DownloadCallback {
            private var lastProgress = -1

            override fun onDownloadStart(song: Song) {
                if (extraCallback != null) extraCallback.onDownloadStart(song)
                recordDownload { stateDatabase.updateDownload(song, "downloading", 0) }
                main.post(Runnable {
                    val task = downloads.firstOrNull { stableId(it.song) == stableId(song) }
                        ?: DownloadTask(song).also { downloads.add(it) }
                    task.state = "下载中"
                    task.progress = 0
                    refreshSongAdapter()
                    if (currentTabIndex == 6) loadDownloadedList()
                    if (currentSong?.equals(song) == true && playbackPreparing) updateDownloadProgress(song, 0)
                })
            }

            override fun onDownloadProgress(song: Song, progress: Int) {
                // 回调每 250ms 一次，百分比没变就不写库、不刷界面。
                if (progress == lastProgress) return
                lastProgress = progress
                if (extraCallback != null) extraCallback.onDownloadProgress(song, progress)
                recordDownload { stateDatabase.updateDownload(song, "downloading", progress) }
                main.post(Runnable {
                    for (task in downloads) {
                        if (task.song === song || task.song.id != null && task.song.id == song.id) {
                            task.progress = progress
                            break
                        }
                    }
                    if (currentTabIndex == 6) loadDownloadedList()
                    if (currentSong?.equals(song) == true && playbackPreparing) updateDownloadProgress(song, progress)
                })
            }

            override fun onDownloadReadyToPlay(song: Song) {
                if (extraCallback != null) extraCallback.onDownloadReadyToPlay(song)
                // 后台预下载不能抢占当前播放；当前点播在完整文件落盘后切换。
            }

            override fun onDownloadComplete(song: Song, localPath: String) {
                if (extraCallback != null) extraCallback.onDownloadComplete(song, localPath)
                recordDownload { stateDatabase.removeDownload(song) }
                main.post(Runnable {
                    downloads.removeAll { stableId(it.song) == stableId(song) }
                    song.path = localPath
                    // 立刻进公放候选缓存：不必等下次预热扫描，新下载的歌马上能被随机到。
                    randomCandidates[stableId(song)] = song
                    refreshSongAdapter()
                    val shouldAddToQueue = pendingQueueSongIds.remove(stableId(song))
                    Log.i(
                        TAG,
                        "downloadComplete song=${stableId(song)} pendingQueue=$shouldAddToQueue " +
                            "current=${currentSong?.let(::stableId)} preparing=$playbackPreparing path=$localPath",
                    )
                    if (shouldAddToQueue) addReadySongToQueue(song)
                    if (currentTabIndex == 6) loadDownloadedList()
                    if (currentSong?.equals(song) == true && playbackPreparing) hideDownloadProgress()
                    if (!shouldAddToQueue && currentSong?.equals(song) == true && playbackPreparing) {
                        switchToLocalPlayback(song)
                    }
                })
                enforceStorageReserve()
            }

            override fun onDownloadFailed(song: Song, error: String) {
                if (extraCallback != null) extraCallback.onDownloadFailed(song, error)
                recordDownload { stateDatabase.updateDownload(song, "failed", 0, error = error) }
                main.post(Runnable {
                    val wasPendingQueue = pendingQueueSongIds.remove(stableId(song))
                    if (currentSong != null && currentSong!!.equals(song)) playbackPreparing = false
                    for (task in downloads) {
                        if (task.song === song || task.song.id != null && task.song.id == song.id) {
                            task.state = "失败:" + error
                            break
                        }
                    }
                    refreshSongAdapter()
                    if (currentTabIndex == 6) loadDownloadedList()
                    if (currentSong?.equals(song) == true) hideDownloadProgress()
                    if (wasPendingQueue) toast("下载失败，未加入已点：${song.title}")
                })
            }
        })
    }

    /**
     * 检查指定歌曲是否正在下载中。
     * 
     * 
     * 使用 SongOkDownloadManager 检查真实的下载状态。
     * 
     * @param song 要检查的歌曲
     * @return true 表示正在下载
     */
    /** 从 Song 中提取云端歌曲 TID (filename 格式: "7678785.ts" / "7586669.ls" → "7678785" / "7586669")  */
    private fun extractTid(song: Song): String? {
        if (song.filename != null) {
            // 去掉 .ts 或 .ls 扩展名
            if (song.filename!!.endsWith(".ts")) return song.filename!!.substring(
                0,
                song.filename!!.length - 3
            )
            if (song.filename!!.endsWith(".ls")) return song.filename!!.substring(
                0,
                song.filename!!.length - 3
            )
            return song.filename
        }
        return song.id
    }

    private fun isDownloading(song: Song): Boolean {
        if (SongOkDownloadManager.isDownloading(song)) {
            return true
        }
        for (task in downloads) {
            val sameSong = task.song === song || stableId(task.song) == stableId(song)
            val active = task.state == "等待" || task.state == "等待下载" ||
                task.state == "下载中" || task.state == "正在取消"
            if (sameSong && active) return true
        }
        return false
    }

    private fun playNext(fromCompletion: Boolean = false) {
        if (background.defer(BackgroundHold.Action.Next(fromCompletion))) return
        if (advancingPlayback) return
        advancingPlayback = true
        try {
            advancePlayback(fromCompletion)
        } finally {
            advancingPlayback = false
        }
    }

    private fun advancePlayback(fromCompletion: Boolean) {
        // 单曲循环只影响自然播完；用户主动切歌始终进入下一首。
        if (fromCompletion && loopOne && player != null && currentSong != null) {
            playWhenPrepared = true
            player!!.seekTo(0)
            prepareExternalVocal(currentSong, 0)
            player!!.start()
            startVocalIfReady()
            return
        }
        // 队列为空(最后一首已播完/随机续播中未点歌)
        if (orderQueue!!.isEmpty()) {
            if (fromCompletion && autoNext) {
                // 公放清单里的这首播完了：计数 +1，然后取清单里的下一首（同一轮不重复）。
                currentSong?.takeIf { RandomPlayQueue.isCurrentTrack(it) }?.let { finished ->
                    val count = RandomPlayQueue.markFinished(finished)
                    MiliLog.info(
                        "RANDOM-DONE id=${MiliLog.songNo(extractTid(finished))} count=$count " +
                            "cycle=${RandomPlayQueue.cycle} remaining=${RandomPlayQueue.remaining}",
                    )
                }
                playRandomLocalSong()
                return
            }
            // 公放(随机)歌曲播放中按「切歌」：不该停下来，接着播公放清单里的下一首。
            // 注意这里不调用 markFinished —— 用户是跳过而不是播完，不该 +1；
            // 但它已在 markStarted 时计入本轮已播，所以本轮不会再重复。
            if (!fromCompletion && currentSong?.let { RandomPlayQueue.isCurrentTrack(it) } == true) {
                playRandomLocalSong(skipped = true)
                return
            }
            // 其它情况(没有公放曲目在播 / 用户主动停止):取消挂起的随机续播,进入空闲态。
            // 一并停掉播放器并清空播放器状态：只要出现"音频在跑但 currentSong 已空"，
            // 那首歌播完时 onCompletion 就会因 currentSong 不匹配而直接 return，
            // 之后按切歌/播放都没有反应（僵尸态）。
            if (player != null) runCatching { player!!.stopPlayback() }
            currentMediaPlayer = null
            randomLocalRequestSerial++
            playbackPreparing = false
            playWhenPrepared = false
            releaseVocalPlayer()
            currentSong = null
            clearLyrics()
            updateBottomBar(null, false)
            if (status != null) status!!.setText("播放完成，请点歌")
            return
        }
        // 移除当前歌曲进已唱列表。按稳定 ID 匹配,避免对象实例不同导致移不掉而重复播放同一首。
        val current = currentSong
        if (current != null) {
            sangHistory.add(0, current)
            recordScore(current)
            removeFromQueueByStableId(current)
        }
        saveState()
        renderQueue()
        if ((!fromCompletion || autoNext) && !orderQueue.isEmpty()) {
            play(orderQueue!![0])
        } else if (fromCompletion && autoNext && orderQueue.isEmpty()) {
            // 点歌清单播放完毕 → 自动续播本地已下载歌曲
            playRandomLocalSong()
        } else if (!fromCompletion) {
            // 点歌清单**最后一首**还在播时按「切歌」→ 直接进入公放（随机本地歌曲）。
            // ⚠️ 旧逻辑在这里只把 currentSong 置空、**没有停播放器**：那首歌会继续播完，
            // 而 onCompletion 的第一行是 `currentSong?.equals(song) != true → return`，
            // 于是再也不会推进 —— 形成"音频已结束 / currentSong 为空 / playWhenPrepared=false"
            // 的僵尸态，之后按「切歌」「播放」都毫无反应（用户报的卡死）。
            // 公放清单与点歌清单互不影响：随机歌曲不入 orderQueue，点歌时又会立即取消随机请求。
            MiliLog.info("点歌清单已空，切歌转入公放（随机本地歌曲）")
            playRandomLocalSong(skipped = true)
        } else {
            // 手动切歌模式（autoNext=false）下自然播完：保持原逻辑，停在空闲态等待点歌。
            // 这里把播放器一并停掉并清空状态，避免出现上面那种"音频在跑、状态已清"的僵尸态。
            if (player != null) runCatching { player!!.stopPlayback() }
            randomLocalRequestSerial++
            playbackPreparing = false
            playWhenPrepared = false
            currentMediaPlayer = null
            releaseVocalPlayer()
            currentSong = null
            clearLyrics()
            updateBottomBar(null, false)
            if (status != null) status!!.setText("播放完成" + (if (orderQueue.isEmpty()) "" else "，点击播放继续"))
        }
    }

    /** 按稳定 ID 从已点队列移除歌曲(等价于移除“当前播放”，但不依赖对象实例相等)。 */
    private fun removeFromQueueByStableId(song: Song) {
        val id = stableId(song)
        val index = orderQueue!!.indexOfFirst { stableId(it) == id }
        if (index >= 0) orderQueue!!.removeAt(index)
    }

    /**
     * 从本机所有有效歌曲中随机续播(启动自动播放 / 点歌列表播放完毕 / 公放中切歌均走此逻辑)。
     * 随机歌曲不写入已点列表；用户此时点歌会立即取消本次随机请求并优先播放已点歌曲。
     *
     * @param startup 是否开机自动随机播放
     * @param skipped 是否是用户在公放歌曲上按了「切歌」(仅影响提示文案)
     */
    private fun playRandomLocalSong(startup: Boolean = false, skipped: Boolean = false) {
        if (background.defer(BackgroundHold.Action.Random)) return
        val previousSongId = currentSong?.let(::stableId) ?: lastRandomLocalSongId
        val requestSerial = ++randomLocalRequestSerial
        playbackPreparing = true
        playWhenPrepared = true
        // 这里**不立刻停播放器**：本地曲库扫描（含文件校验）要花一点时间，
        // 让当前这首歌继续放到下一首真正开始时再停，避免"切歌后一段静音"。
        // 僵尸态的防范放在"确实没歌可播"的分支里（见下面 selected == null 的处理）。
        releaseVocalPlayer()
        currentSong = null
        clearLyrics()
        updateBottomBar(null, false)
        status?.text = when {
            startup -> "正在随机播放本地歌曲..."
            skipped -> "切歌：正在播放下一首公放歌曲..."
            else -> "已点播放完成，正在随机本地歌曲..."
        }
        persistRuntimeState()

        // ⚠️ 两条硬约束：
        // 1) 必须用 randomPlayExecutor（专用线程），否则会被几十秒的下载任务挤在后面排队；
        // 2) 必须优先读预热缓存，不能在切歌时现扫目录（老盒子上"逐文件校验 + 遍历 /storage/ 各挂载点"
        //    会让切歌看起来卡死）。
        randomPlayExecutor.execute {
            val localSongs = LinkedHashMap<String, Song>()
            randomCandidates.forEach { (id, song) -> localSongs[id] = song }
            if (localSongs.isEmpty()) {
                // 缓存还没预热好（例如刚开机就切歌）：做一次**安全的**库存查询兜底。
                // 刻意不调用 library.scanLocal() —— 它会遍历 /storage/ 各挂载点，老 ROM 的失效挂载点
                // 可能让 File.listFiles() 永久阻塞；外部目录交给带超时的预热流程去补。
                runCatching {
                    localSongInventory().forEach { (id, song) -> localSongs[id] = song }
                }.onFailure { Log.w(TAG, "random candidates fallback failed", it) }
                primeRandomCandidates()
            }
            val allLocalSongs = localSongs.values.toList()
            main.post {
                if (requestSerial != randomLocalRequestSerial || orderQueue!!.isNotEmpty() || currentSong != null) {
                    return@post
                }
                // 伪随机公放清单：按打乱后的顺序取下一首（一轮内不重复，自动吸纳新增歌曲）。
                val selected = RandomPlayQueue.next(allLocalSongs, avoidId = previousSongId)
                if (selected != null) {
                    lastRandomLocalSongId = stableId(selected)
                    RandomPlayQueue.markStarted(selected)
                    status?.text = "随机播放：${selected.title}"
                    MiliLog.info(
                        "RANDOM-PLAY id=${MiliLog.songNo(extractTid(selected))} cycle=${RandomPlayQueue.cycle} " +
                            "remaining=${RandomPlayQueue.remaining} played=${RandomPlayQueue.playedInCycle}",
                    )
                    play(selected)
                } else {
                    // ⚠️ 本地确实没有可播歌曲：必须**停掉播放器**再进入空闲态。
                    // 否则会出现"歌曲还在放、currentSong 却已置空"的僵尸态 —— 那首歌播完时
                    // onCompletion 因 `currentSong?.equals(song) != true` 直接 return，
                    // 之后按切歌/播放都没反应（本轮用户报的卡死正是这一类状态）。
                    if (player != null) runCatching { player!!.stopPlayback() }
                    currentMediaPlayer = null
                    playbackPreparing = false
                    playWhenPrepared = false
                    updateBottomBar(null, false)
                    status?.text = "播放完成，本地暂无可播放歌曲"
                    persistRuntimeState()
                }
            }
        }
    }

    private fun togglePlay() {
        if (player == null || background.active) return
        // U 盘没插时停下来的列表，插上后按播放接着放。
        if (currentSong == null && !playbackPreparing && !playWhenPrepared) orderQueue?.firstOrNull()?.let { return play(it) }
        val targetPlaying = !playWhenPrepared
        playWhenPrepared = targetPlaying
        if (playbackPreparing) {
            if (currentSong?.isStream == true) applyPlaybackMode()
            updateBottomBar(currentSong, targetPlaying)
            if (targetPlaying) hidePlaybackNoticeNow() else showPlaybackModeNotice("暂停", true)
            scheduleAutoFullscreen()
            persistRuntimeState()
            return
        }
        if (!targetPlaying) {
            player!!.pause()
            pauseVocalIfReady()
            if (textPlayPause != null) textPlayPause.setText("播放")
            showPlaybackModeNotice("暂停", true)
        } else {
            player!!.start()
            startVocalIfReady()
            if (textPlayPause != null) textPlayPause.setText("暂停")
            hidePlaybackNoticeNow()
        }
        updateBottomBar(currentSong, targetPlaying)
        scheduleAutoFullscreen()
        persistRuntimeState()
    }

    private fun replay() {
        if (player == null || background.active) return
        playWhenPrepared = true
        suppressCompletionUntil = System.currentTimeMillis() + 1500L
        player!!.seekTo(0)
        updateLyricView()
        prepareExternalVocal(currentSong, 0)
        player!!.start()
        startVocalIfReady()
        hidePlaybackNoticeNow()
        updateBottomBar(currentSong, true)
        showSongIntro(currentSong)
        persistRuntimeState()
    }

    /**
     * 应用原伴唱/声道与输出音量。
     *
     * 音量语义：`musicVolume`(0-100) 是 **App 内部输出音量**，按线性系数施加到播放器
     * (`KtvVideoView.setPlaybackVolume` / `selectAudioChannel`) 与副音轨播放器上，
     * **绝不修改系统音量**（不调用 `AudioManager.setStreamVolume`）。
     * 播放界面-调音、声音设置-歌曲最大音量、远程控制-音乐音量三处都收敛到这里，
     * 保证三条入口行为一致且都不影响系统音量。
     */
    private fun applyPlaybackMode() {
        // 这里会新建原伴唱副播放器。后台只记下开关，回来准备好后再套用。
        if (background.active) return
        val videoPlayer = player ?: return
        if (currentSong?.isStream == true) {
            if (playbackEngine.usingProgramStream) {
                val volume = if (singMode == "静音练唱") 0f else musicVolume / 100f
                if (playbackPreparing) return
                if (!embeddedDualTrackMode) {
                    playbackEngine.selectAudioTrack(originalVocal xor reversedTracks(currentSong!!))
                    if (!playbackEngine.splitDvd) prepareEmbeddedDualTrackVocal(currentSong, videoPlayer.currentPosition)
                }
                val wanted = vocalPlayerPrepared && embeddedDualTrackMode && originalVocal != embeddedMainTrackOriginal
                if (!wanted) {
                    streamAlternateAudible = false
                    streamSwitchSerial++
                    if (originalVocal == embeddedMainTrackOriginal) streamSilent = false
                } else if (!streamAlternateAudible) {
                    if (streamAligned()) { streamAlternateAudible = true; streamSilent = false } else switchWhenAligned()
                }
                val useAlternate = wanted && streamAlternateAudible
                val mainVolume = if (useAlternate || streamSilent) 0f else volume
                playbackEngine.setVolume(mainVolume, mainVolume)
                if (vocalPlayerPrepared) {
                    applyVocalVolume()
                    Log.i(TAG, "Program mix alternate=$useAlternate drift=${(embeddedVocalEngine?.currentPosition ?: 0) - videoPlayer.currentPosition}")
                }
                return
            }
            playbackEngine.stream?.applySettings(com.kalaktv.tv.net.Settings(
                vocal = if (originalVocal) "original" else "accomp",
                paused = !playWhenPrepared, musicVolume = if (singMode == "静音练唱") 0 else musicVolume))
            return
        }
        videoPlayer.setTone(tone)
        val external = prepareExternalVocal(
            currentSong,
            player?.currentPosition ?: 0
        )
        val embedded = !external && "自动" == vocalChannelMode &&
            prepareEmbeddedDualTrackVocal(currentSong, player?.currentPosition ?: 0)
        var trackSelected = false
        var channelApplied = false
        if (!external && !embedded && "自动" == vocalChannelMode) {
            trackSelected = applySelectedAudioTrack()
            if (!trackSelected && currentSong != null && currentSong!!.accomp > 0) {
                channelApplied = applyChannelByAccomp()
            }
        }
        val alternateTrackActive = embedded && originalVocal != embeddedMainTrackOriginal
        val volume = if (external || alternateTrackActive || "静音练唱" == singMode) {
            0f
        } else {
            max(0f, min(1f, musicVolume / 100f))
        }
        try {
            when {
                external || "静音练唱" == singMode -> videoPlayer.setPlaybackVolume(0f, 0f)
                embedded -> videoPlayer.setPlaybackVolume(volume, volume)
                trackSelected -> videoPlayer.selectAudioChannel(IjkMediaPlayer.AUDIO_CHANNEL_STEREO, volume)
                "自动" != vocalChannelMode -> {
                    videoPlayer.selectAudioChannel(selectedChannelForMode(), volume)
                    status?.text = "声道模式：$vocalChannelMode / ${if (originalVocal) "原唱" else "伴唱"}"
                }
                channelApplied -> Unit
                else -> videoPlayer.selectAudioChannel(IjkMediaPlayer.AUDIO_CHANNEL_STEREO, volume)
            }
        } catch (ignored: Exception) {
        }
        applyVocalVolume()
        if (embedded && vocalPlayerPrepared) {
            val mainPosition = videoPlayer.currentPosition
            val alternatePosition = embeddedVocalEngine?.currentPosition ?: mainPosition
            Log.i(
                TAG,
                "Embedded seamless switch original=$originalVocal main=$mainPosition " +
                    "alternate=$alternatePosition drift=${alternatePosition - mainPosition}",
            )
        }
    }

    /**
     * 基于 songs.accomp 字段自动切换原唱/伴奏声道。
     * 
     * 
     * accomp=1:左声道=伴奏,右声道=原唱
     * accomp=2:左声道=原唱,右声道=伴奏
     * 
     * 
     * 当 originalVocal=true 时,播放原唱声道,静音伴奏声道;
     * 当 originalVocal=false 时,播放伴奏声道,静音原唱声道。
     * 
     * @return true 表示成功应用声道切换
     */
    private fun applyChannelByAccomp(): Boolean {
        val videoPlayer = player ?: return false
        if (currentSong == null || currentSong!!.accomp <= 0) return false
        try {
            val volume = max(0f, min(1f, musicVolume / 100f))
            val channel = if (currentSong!!.accomp == 1) {
                if (originalVocal) IjkMediaPlayer.AUDIO_CHANNEL_RIGHT else IjkMediaPlayer.AUDIO_CHANNEL_LEFT
            } else {
                if (originalVocal) IjkMediaPlayer.AUDIO_CHANNEL_LEFT else IjkMediaPlayer.AUDIO_CHANNEL_RIGHT
            }
            videoPlayer.selectAudioChannel(channel, volume)
            status!!.setText((if (originalVocal) "原唱" else "伴唱") + "(声道" + currentSong!!.accomp + ")")
            return true
        } catch (e: Exception) {
            return false
        }
    }

    private fun applySelectedAudioTrack(): Boolean {
        val selected = player?.selectAudioTrack(originalVocal) == true
        if (selected) status?.text = if (originalVocal) "已选择原唱音轨" else "已选择伴唱音轨"
        return selected
    }

    private fun selectedChannelForMode(): Int = when (vocalChannelMode) {
        "左伴右原" -> if (originalVocal) IjkMediaPlayer.AUDIO_CHANNEL_RIGHT else IjkMediaPlayer.AUDIO_CHANNEL_LEFT
        "右伴左原" -> if (originalVocal) IjkMediaPlayer.AUDIO_CHANNEL_LEFT else IjkMediaPlayer.AUDIO_CHANNEL_RIGHT
        else -> IjkMediaPlayer.AUDIO_CHANNEL_STEREO
    }

    private fun channelVolumes(volume: Float): FloatArray {
        if ("左伴右原" == vocalChannelMode) {
            return if (originalVocal) floatArrayOf(0f, volume) else floatArrayOf(volume, 0f)
        }
        if ("右伴左原" == vocalChannelMode) {
            return if (originalVocal) floatArrayOf(volume, 0f) else floatArrayOf(0f, volume)
        }
        return floatArrayOf(volume, volume)
    }

    private fun prepareExternalVocal(song: Song?, positionMs: Int): Boolean {
        if (background.active) return false
        val path = selectedVocalPath(song)
        if (!hasUrl(path)) {
            if (embeddedDualTrackMode && embeddedVocalEngine != null) {
                pendingVocalPosition = adjustedAudioPosition(positionMs)
                if (playbackEngine.usingProgramStream) reopenStreamAlternate()
                else if (vocalPlayerPrepared) runCatching {
                    val drift = kotlin.math.abs(embeddedVocalEngine!!.currentPosition - pendingVocalPosition)
                    if (drift > 300 && originalVocal == embeddedMainTrackOriginal) {
                        embeddedVocalEngine!!.seekTo(pendingVocalPosition)
                    }
                }
                return false
            }
            releaseVocalPlayer()
            return false
        }
        if (path == currentVocalPath && vocalPlayer != null) {
            pendingVocalPosition = adjustedAudioPosition(positionMs)
            if (vocalPlayerPrepared) {
                runCatching {
                    vocalPlayer!!.seekTo(pendingVocalPosition)
                    applyVocalVolume()
                    if (playWhenPrepared) startVocalIfReady() else pauseVocalIfReady()
                }
            }
            return true
        }
        releaseVocalPlayer()
        try {
            embeddedDualTrackMode = false
            val candidate = MediaPlayer()
            vocalPlayer = candidate
            vocalPlayerPrepared = false
            pendingVocalPosition = adjustedAudioPosition(positionMs)
            currentVocalPath = path
            candidate.setDataSource(path)
            candidate.setAudioStreamType(AudioManager.STREAM_MUSIC)
            candidate.setOnCompletionListener(OnCompletionListener { _: MediaPlayer? -> })
            candidate.setOnPreparedListener { preparedPlayer ->
                if (vocalPlayer !== preparedPlayer || currentVocalPath != path) {
                    runCatching { preparedPlayer.release() }
                    return@setOnPreparedListener
                }
                vocalPlayerPrepared = true
                if (pendingVocalPosition > 0) runCatching { preparedPlayer.seekTo(pendingVocalPosition) }
                applyVocalVolume()
                if (playWhenPrepared) startVocalIfReady() else pauseVocalIfReady()
            }
            candidate.setOnErrorListener { failedPlayer, _, _ ->
                if (vocalPlayer === failedPlayer) releaseVocalPlayer()
                true
            }
            candidate.prepareAsync()
            return true
        } catch (e: Exception) {
            releaseVocalPlayer()
            toast("外置原伴唱加载失败：" + e.message)
            return false
        }
    }

    /**
     * 双音轨 TS 使用一个常驻的静音副播放器预解码另一条音轨。切换时只交叉调整两个
     * 播放器的音量，不再对主 IJKPlayer 调用 selectTrack，避免 AudioTrack 被销毁重建。
     */
    private fun prepareEmbeddedDualTrackVocal(
        song: Song?, positionMs: Int, mainOriginal: Boolean = originalVocal, reopen: Boolean = false,
    ): Boolean {
        val videoPlayer = player ?: return false
        val alternate = if (song?.isStream == true) playbackEngine.alternateSource() else null
        alternate?.close()
        val path = if (alternate != null) "quark" else song?.path?.takeIf { it.isNotBlank() } ?: return false
        if (videoPlayer.audioTrackCount() < 2 || (alternate == null && !File(path).isFile)) {
            if (embeddedDualTrackMode) releaseVocalPlayer()
            return false
        }
        if (!reopen && embeddedDualTrackMode && currentVocalPath == path && embeddedVocalEngine != null) {
            if (!vocalPlayerPrepared && embeddedMainTrackOriginal != originalVocal) {
                releaseVocalPlayer()
            } else {
                applyVocalVolume()
                return vocalPlayerPrepared
            }
        }

        releaseVocalPlayer()
        return try {
            embeddedDualTrackMode = true
            embeddedMainTrackOriginal = mainOriginal
            pendingVocalPosition = adjustedAudioPosition(positionMs)
            currentVocalPath = path
            val candidate = KtvPlaybackEngine(this)
            embeddedVocalEngine = candidate
            vocalPlayerPrepared = false
            candidate.setVolume(0f, 0f)
            fun fallbackToMain() {
                if (embeddedVocalEngine !== candidate) return
                if (alternate != null && currentSong === song) fallbackToMainTrack() else releaseVocalPlayer()
            }
            candidate.setOnCompletionListener(null)
            candidate.setOnPreparedListener {
                if (embeddedVocalEngine !== candidate || currentVocalPath != path || !embeddedDualTrackMode) {
                    candidate.release()
                    return@setOnPreparedListener
                }
                if (candidate.audioTrackCount() < 2 ||
                    !candidate.selectAudioTrack(!embeddedMainTrackOriginal xor (alternate != null && reversedTracks(song!!)))
                ) {
                    Log.w(
                        TAG,
                        "Embedded seamless vocal unavailable: tracks=${candidate.audioTrackCount()} path=$path",
                    )
                    fallbackToMain()
                    return@setOnPreparedListener
                }
                fun ready() {
                    vocalPlayerPrepared = true
                    // The secondary decoder starts roughly one audio buffer behind the visible player.
                    // Give it a small head start once, while it is still muted, so later volume-only
                    // switches land on the same presentation timestamp.
                    val synchronizedPosition = adjustedAudioPosition(
                        (player?.currentPosition ?: pendingVocalPosition) + 120,
                    )
                    if (alternate != null) {
                        streamSync.reset()
                        val at = adjustedAudioPosition(player?.currentPosition ?: pendingVocalPosition)
                        if (at > 400) candidate.seekTo(streamSync.open(android.os.SystemClock.elapsedRealtime(), at))
                    } else if (synchronizedPosition > 0) {
                        candidate.seekTo(synchronizedPosition)
                    }
                    lastProgramSync = android.os.SystemClock.elapsedRealtime()
                    if (alternate != null) {
                        applyPlaybackMode()
                    } else applyVocalVolume()
                    if (playWhenPrepared) startVocalIfReady() else pauseVocalIfReady()
                    Log.i(
                        TAG,
                        "Embedded seamless vocal ready tracks=${candidate.audioTrackCount()} " +
                            "mainOriginal=$embeddedMainTrackOriginal path=$path",
                    )
                }
                if (alternate == null) whenMainLanded(candidate, action = ::ready) else ready()
            }
            candidate.setOnErrorListener { _, what, extra ->
                Log.w(TAG, "Embedded seamless vocal failed what=$what extra=$extra path=$path")
                fallbackToMain()
                true
            }
            if (alternate == null) candidate.setVideoUri(Uri.fromFile(File(path)), audioOnly = true)
            // 等主播放器落定、又往前读了一段再开：副轨只从主轨的缓存里读，不和它抢连接。
            else whenMainLanded(candidate, cap = Int.MAX_VALUE) { openWhenBuffered(candidate) }
            false
        } catch (e: Exception) {
            Log.w(TAG, "Embedded seamless vocal prepare failed path=$path", e)
            releaseVocalPlayer()
            false
        }
    }

    /**
     * 等主播放器真正放到落点再执行 [action]。
     *
     * 带画面的定位只能落在关键帧上，可能比要求的早好几秒；落定之前播放器报的一直是要求的位置，
     * 副播放器照着它定位就会错开。位置开始连续往前走，才说明已经落定。暂停时一直等到继续播放。
     * 有的播放器报位置不连续，播放中等满约 4 秒就不再等，剩下的偏差由 [syncProgramAudio] 纠正。
     * 网盘（[cap] 不限）一直等：没落定就重开，只会从旧位置的缓存读起。
     */
    private fun whenMainLanded(owner: KtvPlaybackEngine, last: Int = -1, waited: Int = 0, cap: Int = 50, action: () -> Unit) {
        if (embeddedVocalEngine !== owner) return
        val playing = player?.isPlaying == true
        val position = player?.currentPosition ?: 0
        if (playing && (waited >= cap || last >= 0 && position - last in 1..500)) return action()
        main.postDelayed({ whenMainLanded(owner, position, if (playing) waited + 1 else waited, cap, action) }, if (playing) 80L else 300L)
    }

    private fun selectedVocalPath(song: Song?): String {
        if (song == null) return ""
        val direct = if (originalVocal) song.originalPath else song.accompanyPath
        val databasePath = if (originalVocal) song.pOrigin else song.pAccomp
        return direct?.takeIf { it.isNotBlank() && it !in setOf("0", "1", "2") }
            ?: databasePath?.takeIf { it.isNotBlank() && it !in setOf("0", "1", "2") }
            ?: ""
    }

    private var lastProgramSync = 0L
    private var lastProgramPosition = -1

    /** 本地副播放器定位的固定误差（毫秒），下次定位时补上。 */
    private var localSeekLead = 0
    private var localSyncTries = 0

    private fun openWhenBuffered(owner: KtvPlaybackEngine, waited: Int = 0) {
        if (embeddedVocalEngine !== owner) return
        if (waited < 50 && (streamBuffering || !playbackEngine.alternateReady)) {
            main.postDelayed({ openWhenBuffered(owner, waited + 1) }, 100)
            return
        }
        val source = playbackEngine.alternateSource() ?: return fallbackToMainTrack()
        runCatching { owner.prepareProgramStream(source, audioOnly = true) }.onFailure { fallbackToMainTrack() }
    }

    // 网盘双音轨：声音从哪个播放器出，由 streamAlternateAudible 说了算。要切过去但没对齐时，主播放器先接着出声。
    private val streamSync = com.local.ktv.player.AlternateSync()
    private var streamAlternateAudible = false
    private var streamBuffering = false
    /** 副播放器正在重开，它出声的那一段先静着，不放主播放器的另一条轨。 */
    private var streamSilent = false
    private var streamReopenSerial = 0
    private var streamSwitchSerial = 0

    /** 副播放器此刻应该停着等主播放器。 */
    private val streamHeld get() = playbackEngine.usingProgramStream && streamBuffering

    private fun streamAligned() = !streamHeld && embeddedVocalEngine?.let {
        streamSync.aligned(android.os.SystemClock.elapsedRealtime(), adjustedAudioPosition(playbackEngine.currentPosition), it.currentPosition)
    } == true

    private fun syncStreamAlternate() {
        val alternate = embeddedVocalEngine ?: return
        if (streamHeld) return
        val target = adjustedAudioPosition(playbackEngine.currentPosition)
        val position = alternate.currentPosition
        when (streamSync.step(android.os.SystemClock.elapsedRealtime(), target, position, streamAlternateAudible)) {
            com.local.ktv.player.AlternateSync.Step.NONE -> Unit
            com.local.ktv.player.AlternateSync.Step.SEEK -> {
                Log.i(TAG, "Program resync drift=${position - target} audible=$streamAlternateAudible")
                alternate.seekTo(streamSync.target)
            }
            com.local.ktv.player.AlternateSync.Step.RESTART -> {
                Log.i(TAG, "Program reopen drift=${position - target} audible=$streamAlternateAudible")
                reopenStreamAlternate()
            }
            com.local.ktv.player.AlternateSync.Step.GIVE_UP -> fallbackToMainTrack()
        }
    }

    /** 副轨还没对齐时切换：每 100ms 看一次，对齐了再换过去。约 6 秒还不行，差得不多就直接换，否则改由主播放器换轨。 */
    private fun switchWhenAligned() {
        val serial = ++streamSwitchSerial
        val owner = embeddedVocalEngine
        streamSync.retry()
        fun check(waited: Int) {
            if (serial != streamSwitchSerial || embeddedVocalEngine !== owner || owner == null) return
            val playing = playWhenPrepared && !streamHeld
            val drift = owner.currentPosition - adjustedAudioPosition(playbackEngine.currentPosition)
            if (playing && (streamAligned() || waited >= 60 && kotlin.math.abs(drift) <= com.local.ktv.player.AlternateSync.AUDIBLE_MS)) {
                streamAlternateAudible = true
                streamSilent = false
                return applyPlaybackMode()
            }
            if (playing && waited >= 60) return fallbackToMainTrack()
            if (playing) syncStreamAlternate()
            main.postDelayed({ check(if (playing) waited + 1 else waited) }, 100)
        }
        main.postDelayed({ check(0) }, 100)
    }

    /** 主播放器被拖动、重唱，或副轨落得太远：等主播放器落定后，从它现在的缓存重开一个副播放器。 */
    private fun reopenStreamAlternate() {
        val song = currentSong ?: return
        val mainOriginal = embeddedMainTrackOriginal
        val silent = streamAlternateAudible || streamSilent
        prepareEmbeddedDualTrackVocal(song, playbackEngine.currentPosition, mainOriginal, reopen = true)
        if (!silent) return
        if (!embeddedDualTrackMode) return fallbackToMainTrack()
        streamSilent = true
        val serial = streamReopenSerial
        // 只算主播放器真正在走的时间，走了约 8 秒副轨还没接上就不等了。
        fun check(waited: Int, last: Int) {
            if (serial != streamReopenSerial || !streamSilent) return
            if (waited >= 80) return fallbackToMainTrack()
            val position = playbackEngine.currentPosition
            main.postDelayed({ check(if (last >= 0 && position != last) waited + 1 else waited, position) }, 100)
        }
        check(0, -1)
    }

    /** 副轨用不了：由主播放器自己换到要的那条音轨，画面会停一下。 */
    private fun fallbackToMainTrack() {
        val song = currentSong ?: return
        releaseVocalPlayer()
        if (!playbackEngine.usingProgramStream) return
        Log.w(TAG, "Program alternate unusable, select on main")
        playbackEngine.selectAudioTrack(originalVocal xor reversedTracks(song))
        val volume = if (singMode == "静音练唱") 0f else musicVolume / 100f
        playbackEngine.setVolume(volume, volume)
    }

    private fun syncProgramAudio() {
        if (playbackEngine.usingProgramStream) return syncStreamAlternate()
        val alternate = embeddedVocalEngine ?: return
        val target = adjustedAudioPosition(playbackEngine.currentPosition)
        val drift = alternate.currentPosition - target
        val now = android.os.SystemClock.elapsedRealtime()
        // 本地文件的主播放器拖动后落在关键帧上，副播放器不解画面、落点准，两者会差出几秒。
        // 趁它静音时对齐到 100ms 内，三次对不准就放宽，不反复定位。
        val tolerance = when {
            originalVocal != embeddedMainTrackOriginal || localSyncTries >= 3 -> 1000
            else -> 100
        }
        // 缓冲中反复 seek 会中断正在输出的音频。只纠正连续偏移，避免在切换瞬间重定位。
        if (kotlin.math.abs(drift) <= tolerance) {
            lastProgramSync = now
            if (kotlin.math.abs(drift) <= 100) localSyncTries = 0
            return
        }
        if (now - lastProgramSync < 1000 || target == lastProgramPosition) {
            lastProgramPosition = target
            return
        }
        lastProgramPosition = target
        lastProgramSync = now
        Log.i(TAG, "Program resync drift=$drift")
        localSyncTries++
        if (kotlin.math.abs(drift) <= 500) localSeekLead = (localSeekLead - drift).coerceIn(-500, 500)
        alternate.seekTo(max(0, target + localSeekLead))
    }

    private fun applyVocalVolume() {
        if (vocalPlayer == null && embeddedVocalEngine == null) return
        val alternateTrackActive = embeddedDualTrackMode && originalVocal != embeddedMainTrackOriginal &&
            (!playbackEngine.usingProgramStream || streamAlternateAudible)
        val volume = if ("静音练唱" == singMode || embeddedDualTrackMode && !alternateTrackActive) {
            0f
        } else {
            max(0f, min(1f, musicVolume / 100f))
        }
        try {
            if (embeddedDualTrackMode) {
                embeddedVocalEngine?.setVolume(volume, volume)
            } else {
                vocalPlayer?.setVolume(volume, volume)
            }
        } catch (ignored: Exception) {
        }
    }

    private fun startVocalIfReady() {
        if (!vocalPlayerPrepared) return
        try {
            if (embeddedDualTrackMode) {
                if (streamHeld) return
                if (embeddedVocalEngine?.isPlaying != true) embeddedVocalEngine?.start()
            } else if (vocalPlayer?.isPlaying != true) {
                vocalPlayer?.start()
            }
        } catch (ignored: Exception) {
        }
    }

    private fun pauseVocalIfReady() {
        if (!vocalPlayerPrepared) return
        try {
            if (embeddedDualTrackMode) {
                if (embeddedVocalEngine?.isPlaying == true) embeddedVocalEngine?.pause()
            } else if (vocalPlayer?.isPlaying == true) {
                vocalPlayer?.pause()
            }
        } catch (ignored: Exception) {
        }
    }

    private fun releaseVocalPlayer() {
        embeddedVocalEngine?.release()
        embeddedVocalEngine = null
        if (vocalPlayer != null) {
            try {
                vocalPlayer!!.release()
            } catch (ignored: Exception) {
            }
        }
        vocalPlayer = null
        vocalPlayerPrepared = false
        embeddedDualTrackMode = false
        embeddedMainTrackOriginal = true
        pendingVocalPosition = 0
        localSyncTries = 0
        streamAlternateAudible = false
        streamSilent = false
        streamReopenSerial++
        streamSwitchSerial++
        currentVocalPath = ""
    }

    private fun adjustedAudioPosition(videoPositionMs: Int): Int {
        return max(0, videoPositionMs - audioDelayMs)
    }

    private fun loadLyrics(song: Song?) {
        lyricLines.clear()
        if (song == null || !hasUrl(song.lyricPath)) {
            showLyricText("暂无歌词", "")
            return
        }
        val lyricPath = song.lyricPath.orEmpty()
        val file = File(lyricPath)
        if (!file.exists() || !file.getName().lowercase().endsWith(".lrc")) {
            showLyricText("歌词文件：" + file.getName(), "暂仅同步 LRC 歌词")
            return
        }
        try {
            BufferedReader(InputStreamReader(FileInputStream(file), "UTF-8")).use { reader ->
                var line: String?
                while ((reader.readLine().also { line = it }) != null) parseLyricLine(line)
                Collections.sort(lyricLines, compareBy { it!!.timeMs })
                updateLyricView()
            }
        } catch (e: Exception) {
            showLyricText("歌词读取失败", e.message)
        }
    }

    private fun parseLyricLine(line: String?) {
        val value = if (line == null) "" else line.trim { it <= ' ' }
        if (value.isEmpty()) return
        val lastBracket = value.lastIndexOf(']')
        if (!value.startsWith("[") || lastBracket < 0 || lastBracket >= value.length - 1) return
        val text = value.substring(lastBracket + 1).trim { it <= ' ' }
        if (text.isEmpty()) return
        var index = 0
        while (index < lastBracket) {
            val open = value.indexOf('[', index)
            val close = value.indexOf(']', open + 1)
            if (open < 0 || close < 0 || close > lastBracket) break
            val time = parseLyricTime(value.substring(open + 1, close))
            if (time >= 0) lyricLines.add(LyricLine(time, text))
            index = close + 1
        }
    }

    private fun parseLyricTime(value: String): Int {
        try {
            val parts = value.split(":".toRegex()).dropLastWhile { it.isEmpty() }.toTypedArray()
            if (parts.size != 2) return -1
            val minutes = parts[0].toInt()
            val sec = parts[1].split("\\.".toRegex()).dropLastWhile { it.isEmpty() }.toTypedArray()
            val seconds = sec[0].toInt()
            var millis = 0
            if (sec.size > 1) {
                val fraction = (sec[1] + "00").substring(0, 2)
                millis = fraction.toInt() * 10
            }
            return minutes * 60000 + seconds * 1000 + millis
        } catch (e: Exception) {
            return -1
        }
    }

    private fun updateLyricView() {
        if (lyricCurrent == null || lyricNext == null || lyricLines.isEmpty() || player == null) return
        val pos = player!!.currentPosition
        var current = 0
        for (i in lyricLines.indices) {
            if (lyricLines.get(i)!!.timeMs <= pos) current = i
            else break
        }
        val next = if (current + 1 < lyricLines.size) lyricLines.get(current + 1)!!.text else ""
        showLyricText(lyricLines.get(current)!!.text, next)
    }

    private fun clearLyrics() {
        lyricLines.clear()
        showLyricText("暂无歌词", "")
    }

    private fun showLyricText(current: String?, next: String?) {
        if (lyricCurrent != null) lyricCurrent!!.setText(if (current == null) "" else current)
        if (lyricNext != null) lyricNext!!.setText(if (next == null) "" else next)
    }

    private fun moveSelectedQueueToTop() {
        if (queueList == null || orderQueue!!.isEmpty()) return
        var pos = queueList!!.getCheckedItemPosition()
        if (pos < 0) pos = queueList!!.getSelectedItemPosition()
        if (pos > 0 && pos < orderQueue.size) {
            val song = orderQueue.removeAt(pos)
            orderQueue.add(0, song)
            saveState()
            renderQueue()
        }
    }

    private fun removeSelectedQueue() {
        if (queueList == null || orderQueue!!.isEmpty()) return
        var pos = queueList!!.getCheckedItemPosition()
        if (pos < 0) pos = queueList!!.getSelectedItemPosition()
        if (pos >= 0 && pos < orderQueue.size) {
            orderQueue.removeAt(pos)
            saveState()
            renderQueue()
        }
    }

    private fun showSongActions(song: Song) {
        val hasLocalFile = hasValidLocalSongFile(song)
        val isFavorite = store.isFavorite(song)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(8), dp(28), dp(22))
        }
        val title = TextView(this).apply {
            text = song.title.orEmpty()
            textSize = 24f
            gravity = Gravity.CENTER
            setTextColor(glass.skin.text)
            setPadding(0, dp(8), 0, dp(20))
        }
        panel.addView(title, LinearLayout.LayoutParams(-1, -2))
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        lateinit var dialog: AlertDialog
        fun action(iconRes: Int, labelText: String, iconTint: Int? = null, block: () -> Unit): View = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isFocusable = true
            isClickable = true
            addView(ImageView(this@MainActivity).apply {
                setImageResource(iconRes)
                    setPadding(dp(18), dp(18), dp(18), dp(18))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.TRANSPARENT)
                }
            }, LinearLayout.LayoutParams(dp(76), dp(76)))
            addView(TextView(this@MainActivity).apply {
                text = labelText; textSize = 17f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
                setPadding(0, dp(8), 0, 0)
            }, LinearLayout.LayoutParams(-1, -2))
            setOnClickListener { dialog.dismiss(); block() }
            glass.card(this)
            if (iconTint != null) (getChildAt(0) as ImageView).imageTintList = ColorStateList.valueOf(iconTint)
        }
        actions.addView(action(R.drawable.ott_ic_top, "置顶") {
            if (!orderQueue!!.contains(song)) addToQueue(song)
            moveQueuedSongToNext(song)
            toast("已置顶：${song.title}")
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (!song.isStream) actions.addView(action(
            if (isFavorite) R.drawable.ott_ic_favorite_cancel else R.drawable.ott_ic_favorite,
            if (isFavorite) "取消收藏" else "收藏",
            if (isFavorite) Color.rgb(233, 30, 99) else null,
        ) {
            val added = store.toggleFavorite(song)
            saveState()
            toast(if (added) "已收藏" else "已取消收藏")
            if (browseMode == "favorites") {
                visibleSongs.removeAll { stableId(it) == stableId(song) }
                renderSongList()
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (hasLocalFile) {
            actions.addView(action(R.drawable.ott_ic_delete, "删除文件") {
                confirmDeleteLocalFile(song)
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        panel.addView(actions, LinearLayout.LayoutParams(-1, -2))
        panel.addView(TextView(this).apply {
            text = song.singer.orEmpty()
            textSize = 20f
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(Color.WHITE)
            setPadding(dp(24), 0, dp(24), 0)
            background = glass.ui.restTile(dp(12).toFloat())
            setTextColor(glass.skin.muted)
            isFocusable = false
            isClickable = false
        }, LinearLayout.LayoutParams(-1, dp(70)).apply { topMargin = dp(22) })
        dialog = tvDialog().setView(panel).create()
        dialog.showForTv(afterShow = { actions.getChildAt(0)?.requestFocus() })
    }

    private fun hasValidLocalSongFile(song: Song): Boolean {
        val direct = song.path?.let(::File)
        if (direct != null && SongFileValidator.inspect(
                direct,
                SongFileValidator.requiresTransportStream(direct),
            ).valid
        ) return true
        return isDownloaded(song)
    }

    private fun confirmDeleteLocalFile(song: Song) {
        tvDialog()
            .setTitle("删除本地文件")
            .setMessage("确定删除 ${song.title} 的本地文件吗？歌曲仍保留在曲库中。")
            .setNegativeButton("取消", null)
            .setPositiveButton("确定") { _, _ -> deleteDownloadedSong(song) }
            .create().showForTv()
    }

    private fun showSongInfo(song: Song) {
        val message = ("歌名：" + song.title
                + "\n歌手：" + song.singer
                + "\n分类：" + song.category
                + "\n语种：" + song.language
                + "\n拼音：" + song.pinyin
                + "\n原唱资源：" + resourceState(song.originalUrl, song.originalPath)
                + "\n伴唱资源：" + resourceState(song.accompanyUrl, song.accompanyPath)
                + "\n歌词资源：" + resourceState(song.lyricUrl, song.lyricPath)
                + "\n来源：" + (if (song.remote) "网络曲库" else song.path))
        tvDialog().setTitle("歌曲信息").setMessage(message)
            .setPositiveButton("确定", null).create().showForTv(DialogInterface.BUTTON_POSITIVE)
    }

    private fun resourceState(remoteUrl: String?, localPath: String?): String {
        if (hasUrl(localPath)) return "本地已下载"
        if (hasUrl(remoteUrl)) return "网络可下载"
        return "无"
    }

    private fun showCreatePlaylistDialog() {
        val input = EditText(this)
        input.setSingleLine(true)
        input.setHint("歌单名称")
        tvDialog()
            .setTitle("新建歌单")
            .setView(input)
            .setPositiveButton(
                "创建",
                DialogInterface.OnClickListener { d: DialogInterface?, w: Int ->
                    val name = input.getText().toString().trim { it <= ' ' }
                    if (!name.isEmpty() && !store.playlists.contains(name)) {
                        store.playlists.add(name)
                        saveState()
                    }
                    showPlaylists()
                })
            .setNegativeButton("取消", null)
            .create().showForTv()
    }

    private fun fetchCatalog() {
        val url: String = prefs()!!.getString(KEY_CATALOG_URL, "")!!
        if (url.trim { it <= ' ' }.isEmpty()) {
            showCatalogDialog()
            return
        }
        busy(true, "正在同步网络曲库...")
        io.execute(Runnable {
            try {
                val array = CatalogClient().fetch(url)
                library.saveRemote(array)
                library.scanLocal()
                main.post(Runnable {
                    busy(false, "网络曲库已同步：" + array.length() + " 首")
                    if (currentTabIndex == 6) loadDownloadedList()
                    else showSongs("网络")
                })
            } catch (e: Exception) {
                main.post(Runnable { busy(false, "网络曲库同步失败：" + e.message) })
            }
        })
    }

    private fun refreshLibrary(after: Runnable?) {
        busy(true, "正在扫描曲库...")
        io.execute(Runnable {
            val locals = library.scanLocal().size
            library.loadCachedRemote()
            main.post(Runnable {
                busy(
                    false,
                    "曲库已更新：本地 " + locals + " 首，总计 " + library.allSongs().size + " 首"
                )
                if (after != null) after.run()
            })
        })
    }

    private fun showCatalogDialog() {
        val input = EditText(this)
        input.setSingleLine(true)
        input.setText(prefs()!!.getString(KEY_CATALOG_URL, ""))
        input.setHint("http://你的服务器/catalog.json")
        tvDialog()
            .setTitle("网络曲库源")
            .setMessage("JSON: [{\"title\":\"歌名\",\"singer\":\"歌手\",\"category\":\"分类\",\"url\":\"http://.../song.mp4\"}]")
            .setView(input)
            .setPositiveButton(
                "保存并同步",
                DialogInterface.OnClickListener { d: DialogInterface?, w: Int ->
                    prefs()!!.edit()
                        .putString(KEY_CATALOG_URL, input.getText().toString().trim { it <= ' ' })
                        .apply()
                    fetchCatalog()
                })
            .setNegativeButton("取消", null)
            .create().showForTv()
    }

    private fun showKeyboardDialog() {
        if (search == null) return
        val box = LinearLayout(this)
        box.setOrientation(LinearLayout.VERTICAL)
        box.setPadding(dp(12), dp(12), dp(12), dp(12))
        val preview = label(search!!.getText().toString(), 22, Color.WHITE)
        preview.setMinHeight(dp(54))
        preview.setBackgroundColor(PANEL_2)
        box.addView(preview, LinearLayout.LayoutParams(-1, dp(58)))

        val grid = GridLayout(this)
        grid.setColumnCount(8)
        val keys = arrayOf<String?>(
            "A", "B", "C", "D", "E", "F", "G", "H",
            "I", "J", "K", "L", "M", "N", "O", "P",
            "Q", "R", "S", "T", "U", "V", "W", "X",
            "Y", "Z", "0", "1", "2", "3", "4", "5",
            "6", "7", "8", "9", "删", "清", "空格", "搜索"
        )
        val dialog = tvDialog().setTitle("拼音搜索").setView(box).create()
        for (key in keys) {
            val keyView = button(key, View.OnClickListener { v: View? ->
                val value = (v as TextView).getText().toString()
                var text = preview.getText().toString()
                if ("删" == value) {
                    text = if (text.length > 0) text.substring(0, text.length - 1) else ""
                } else if ("清" == value) {
                    text = ""
                } else if ("空格" == value) {
                    text += " "
                } else if ("搜索" == value) {
                    search!!.setText(text)
                    filterSongs("全部", text)
                    dialog.dismiss()
                    return@OnClickListener
                } else {
                    text += value
                }
                preview.setText(text)
                search!!.setText(text)
            })
            keyView.setGravity(Gravity.CENTER)
            val lp = GridLayout.LayoutParams()
            lp.width = dp(if ("空格" == key || "搜索" == key) 126 else 72)
            lp.height = dp(58)
            lp.setMargins(dp(5), dp(5), dp(5), dp(5))
            grid.addView(keyView, lp)
        }
        box.addView(grid)
        dialog.setOnShowListener(OnShowListener { d: DialogInterface? ->
            if (grid.getChildCount() > 0) grid.getChildAt(0).requestFocus()
        })
        dialog.restoreSourceFocusOnDismiss()
        dialog.show()
    }

    private fun renderSongs() {
        if (songAdapter == null) return
        songAdapter!!.clear()
        for (i in visibleSongs.indices) {
            val song = visibleSongs.get(i)
            songAdapter!!.add(
                String.format(
                    Locale.ROOT,
                    "%02d  %s%s  -  %s    [%s/%s]%s",
                    i + 1,
                    if (store.isFavorite(song)) "★ " else "",
                    song.title,
                    song.singer,
                    song.category,
                    song.language,
                    if (song.remote) "  下载" else "  点歌"
                )
            )
        }
        songAdapter!!.notifyDataSetChanged()
        header!!.setText(currentPage + "  " + visibleSongs.size)
    }

    private fun renderQueue() {
        if (queueAdapter == null) return
        queueAdapter!!.clear()
        for (i in orderQueue!!.indices) queueAdapter!!.add(
            (i + 1).toString() + ". " + orderQueue.get(
                i
            ).displayTitle()
        )
        queueAdapter!!.notifyDataSetChanged()
    }

    private fun addTile(
        grid: GridLayout,
        title: String?,
        sub: String?,
        listener: View.OnClickListener?
    ) {
        // 卡片式磁贴:圆角背景 + 描边 + 焦点高亮
        val tile = label(title + "\n" + sub, 20, TEXT_WHITE)
        tile.setFocusable(true)
        tile.setClickable(true)
        tile.setGravity(Gravity.CENTER)
        tile.setMinHeight(dp(110))
        // 默认背景:深色圆角 + 浅描边
        tile.setBackground(roundedBg(PANEL, 8, DIVIDER, 1))
        tile.setOnClickListener(listener)
        tile.setOnFocusChangeListener(OnFocusChangeListener { v: View?, hasFocus: Boolean ->
            if (hasFocus) {
                // 焦点态:青绿色圆角 + 白色描边
                v!!.setBackground(roundedBg(FOCUS, 8, Color.argb(180, 255, 255, 255), 2))
                tile.setTextColor(Color.rgb(8, 12, 18))
            } else {
                v!!.setBackground(roundedBg(PANEL, 8, DIVIDER, 1))
                tile.setTextColor(TEXT_WHITE)
            }
        })
        val lp = GridLayout.LayoutParams()
        lp.width = dp(210)
        lp.height = dp(126)
        lp.setMargins(dp(8), dp(8), dp(8), dp(8))
        grid.addView(tile, lp)
    }

    private fun setPage(page: String) {
        currentPage = page
        if (header != null) header!!.setText(page)
        if (listTitle != null) listTitle!!.setText(page)
    }

    private fun panel(): LinearLayout {
        val layout = LinearLayout(this)
        layout.setOrientation(LinearLayout.VERTICAL)
        layout.setPadding(dp(12), dp(12), dp(12), dp(12))
        // 圆角面板背景
        layout.setBackground(roundedBg(PANEL, 6, 0, 0))
        return layout
    }

    private fun sectionTitle(text: String?): TextView {
        val view = label(text, 22, GOLD)
        view.setMinHeight(dp(46))
        // 标题底部加一条浅色分割线
        view.setPadding(dp(8), dp(6), dp(8), dp(10))
        return view
    }

    // ===== TV 布局视图字段 =====
    /** 视频背景  */
    private var videoBackground: KtvVideoView? = null
    private var playerLayerRoot: FrameLayout? = null
    private var playerFocusBorder: View? = null
    private var playerTouchOverlay: View? = null
    private var homePlayerHost: View? = null
    private var subPagePlayerHost: View? = null
    private var activePlayerHost: View? = null
    private var lastHomeFocusSource: View? = null
    private var lastHomeFocusTarget: View? = null
    private var lastHomeFocusReverseKey: Int = KeyEvent.KEYCODE_UNKNOWN

    /** 顶部状态栏区域  */
    private val topStatusBar: LinearLayout? = null
    /** 当前播放提示  */
    /** 下载速度提示  */
    private var textDownloadSpeed: TextView? = null

    /** 下载进度容器  */
    private var downloadProgressContainer: LinearLayout? = null

    /** 下载状态文字  */
    private var textDownloadStatus: TextView? = null

    /** 下载进度条  */
    private var downloadProgressBar: ProgressBar? = null

    /** Tab 容器  */
    private var tabContainer: LinearLayout? = null

    /** 已点列表按钮  */

    /** 已点数量徽标  */
    private var textOrderBadge: TextView? = null
    /** 搜索按钮  */
    /** 搜索输入框  */
    private var searchInput: EditText? = null

    /** 搜索执行按钮  */
    private var btnDoSearch: TextView? = null

    /** 分类列表容器  */
    private var categoryList: LinearLayout? = null

    /** 列表标题  */
    private var listTitle: TextView? = null

    /** 分页信息  */
    private var textPageInfo: TextView? = null

    /** 上一页按钮  */
    private var btnPrevPage: TextView? = null

    /** 下一页按钮  */
    private var btnNextPage: TextView? = null

    /** 当前播放歌曲标题  */
    private var playerSongTitle: TextView? = null

    /** 当前播放歌手  */
    private var playerSongSinger: TextView? = null
    /** 原唱/伴唱切换按钮  */
    /** 原唱/伴唱文本  */
    private val textVocalMode: TextView? = null
    private var breadcrumbCurrent: TextView? = null

    /** 播放/暂停文本  */
    private val textPlayPause: TextView? = null

    /** 切歌按钮  */
    private val btnNextSong: TextView? = null

    /** 重唱按钮  */
    private val btnReplay: TextView? = null

    /** 音量按钮  */
    private val btnVolume: TextView? = null
    /** ===== 新版UI字段(顶栏/底栏/首页3列) =====  */
    /** 顶部状态栏  */
    private var topBar: View? = null

    /** 底部控制栏  */
    private var bottomBar: View? = null

    /** 顶栏 logo  */
    private var textLogo: ImageView? = null
    private var topBrandName: TextView? = null
    private var contentFrame: FrameLayout? = null
    private var browsePagination: View? = null

    /** 顶栏搜索按钮  */
    private var btnTopSearch: TextView? = null

    /** 顶栏已点按钮(整条)  */
    private var btnTopOrder: LinearLayout? = null
    private var textTopOrderLabel: TextView? = null

    /** 已点数量徽章  */
    private var textTopOrderBadge: TextView? = null

    /** 顶栏伴唱按钮  */
    private var btnTopVocal: TextView? = null

    /** 顶栏切歌按钮  */
    private var btnTopNext: TextView? = null

    /** 顶栏暂停按钮  */
    private var btnTopPause: TextView? = null

    /** 顶栏重唱按钮  */
    private var btnTopReplay: TextView? = null

    /** 顶栏调音按钮  */
    private var btnTopTone: TextView? = null

    /** 底栏猜你想唱  */
    private var btnBottomGuess: TextView? = null

    /** 底栏设置  */
    private var btnBottomSettings: TextView? = null

    /** 底栏扫码点歌 */
    private var btnBottomSources: TextView? = null

    /** 底栏退出  */
    private var btnBottomExit: TextView? = null

    /** 首页 3 列布局根  */
    private var homeLayout: LinearLayout? = null

    /** 首页视频窗口  */
    private var homeVideo: KtvVideoView? = null

    /** 首页视频标题  */
    private var homePlayerTitle: TextView? = null

    /** 首页视频歌手  */
    private var homePlayerSinger: TextView? = null

    /** 首页4个分类卡片  */
    private var homeCardRank: TextView? = null
    private var homeCardSong: TextView? = null
    private var homeCardSinger: TextView? = null
    private var homeCardLocal: TextView? = null
    private var homeCardRegular: TextView? = null
    private var homeCardFavorite: TextView? = null
    private var homeCardCategory: TextView? = null

    /** 新歌榜海报分页  */
    private var homeQrPanel: View? = null

    /** 当前歌曲顶部提示(用于子页面左列)  */
    private var textCurrentSongTip: TextView? = null

    /** 子页面返回按钮(右栏顶部)  */
    private var btnBack: TextView? = null

    /** 品牌标识  */
    private var textBrandRight: TextView? = null

    /** 左侧栏布局引用  */
    private var leftColumn: LinearLayout? = null
    private var rightColumn: LinearLayout? = null

    /** 子页面二级分类滚动容器(语种筛选)  */
    private var subCategoryScroll: HorizontalScrollView? = null
    private var keyboardArea: View? = null
    private var rankCategoryGrid: GridLayout? = null
    private var paginationBar: View? = null
    private var fullScreenContainer: FrameLayout? = null
    private var isFullScreen = false
    private var playerReturnSurface: KtvVideoView? = null
    private var playerReturnHost: View? = null
    private var fullScreenPauseText: TextView? = null
    private var fullScreenVocalText: TextView? = null
    private var fullScreenPauseIcon: ImageView? = null
    private var fullScreenVocalIcon: ImageView? = null
    private var fullScreenSongInfo: TextView? = null
    private var fullScreenSeekBar: SeekBar? = null
    private var fullScreenTime: TextView? = null
    private var fullScreenSeeking = false
    private var fullScreenControls: LinearLayout? = null
    private var fullScreenProgressRow: View? = null
    private var randomLocalRequestSerial = 0L
    private var lastRandomLocalSongId: String? = null
    /** 启动时无恢复播放/空队列: 曲库就绪后自动随机播放本地已下载歌曲(仅触发一次)。 */
    private var startupRandomPending = false
    private var advancingPlayback = false
    private var lastAutoAdvanceAtMs = 0L
    private var fullScreenChromeVisible = false
    private val hideFullScreenChromeRunnable = Runnable {
        if (isFullScreen) {
            setFullScreenChromeVisible(false)
        }
    }
    private var playbackModeNotice: TextView? = null
    private var songIntroNotice: TextView? = null
    private var songIntroIcon: TextView? = null
    private val hidePlaybackModeNotice = Runnable {
        playbackModeNotice?.animate()?.alpha(0f)?.setDuration(180L)?.withEndAction {
            playbackModeNotice?.visibility = View.GONE
        }?.start()
    }
    private val hideSongIntroNotice = Runnable {
        songIntroNotice?.animate()?.alpha(0f)?.setDuration(250L)?.withEndAction {
            songIntroNotice?.visibility = View.GONE
            songIntroIcon?.visibility = View.GONE
        }?.start()
    }

    /** 当前选中的 Tab 索引  */
    private var currentTabIndex = -1 // -1 = 首页

    /** 当前分类列表  */
    private val currentCategories: MutableList<String> = ArrayList<String>()

    /** 排行榜显示名对应的数据库 playlist id，索引与 currentCategories 一致。 */
    private val rankPlaylistIds: MutableList<String> = ArrayList<String>()

    /** 当前分类索引  */
    private var currentCategoryIndex = 0

    private var categoryParentPage = 0
    private var categoryParentQuery = ""

    private fun label(text: String?, sp: Int, color: Int): TextView {
        val view = TextView(this)
        view.setText(text)
        view.setTextSize(sp.toFloat())
        view.setTextColor(color)
        view.setGravity(Gravity.CENTER_VERTICAL)
        view.setPadding(dp(8), dp(6), dp(8), dp(6))
        return view
    }

    private fun setTopControlIcon(view: TextView?, drawableRes: Int) {
        if (view == null) return
        val icon = androidx.appcompat.content.res.AppCompatResources.getDrawable(this, drawableRes)?.mutate()
        icon?.setBounds(0, 0, dp(18), dp(18))
        view.setCompoundDrawablesRelative(icon, null, null, null)
        view.compoundDrawablePadding = dp(5)
    }

    private fun button(text: String?, listener: View.OnClickListener?): TextView {
        val view = label(text, 18, TEXT_WHITE)
        view.setFocusable(true)
        view.setClickable(true)
        view.setMinHeight(dp(50))
        view.setOnClickListener(listener)
        // 焦点态:圆角青绿色背景;失去焦点:透明
        view.setOnFocusChangeListener(OnFocusChangeListener { v: View?, hasFocus: Boolean ->
            if (hasFocus) {
                val gd = GradientDrawable()
                gd.setColor(FOCUS)
                gd.setCornerRadius(dp(6).toFloat())
                gd.setStroke(dp(1), Color.argb(100, 255, 255, 255))
                v!!.setBackground(gd)
                view.setTextColor(Color.rgb(8, 12, 18))
            } else {
                v!!.setBackgroundColor(Color.TRANSPARENT)
                view.setTextColor(TEXT_WHITE)
            }
        })
        return view
    }

    /**
     * 创建圆角面板背景 drawable
     * @param bgColor 背景色
     * @param cornerRadiusDp 圆角半径(dp)
     * @param strokeColor 描边色(0 表示无描边)
     * @param strokeWidthDp 描边宽度(dp)
     * @return GradientDrawable 圆角背景
     */
    private fun roundedBg(
        bgColor: Int,
        cornerRadiusDp: Int,
        strokeColor: Int,
        strokeWidthDp: Int
    ): GradientDrawable {
        val gd = GradientDrawable()
        gd.setColor(bgColor)
        gd.setCornerRadius(dp(cornerRadiusDp).toFloat())
        if (strokeColor != 0 && strokeWidthDp > 0) {
            gd.setStroke(dp(strokeWidthDp), strokeColor)
        }
        return gd
    }

    private fun listView(): ListView {
        val view = ListView(this)
        view.setBackgroundColor(PANEL_2)
        view.setCacheColorHint(Color.TRANSPARENT)
        // 分割线:半透明白色,1px 高
        view.setDivider(ColorDrawable(DIVIDER))
        view.setDividerHeight(dp(1))
        view.setFocusable(true)
        return view
    }

    private fun tvAdapter(): ArrayAdapter<String?> {
        return object :
            ArrayAdapter<String?>(this, android.R.layout.simple_list_item_1, ArrayList<String?>()) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getView(position, convertView, parent) as TextView
                view.setTextColor(glass.skin.text)
                view.setTextSize(21f)
                view.setMinHeight(dp(58))
                view.setGravity(Gravity.CENTER_VERTICAL)
                view.setPadding(dp(14), dp(4), dp(14), dp(4))
                return view
            }
        }
    }

    /**
     * 初始化 TV 布局的视图组件和事件监听
     */
    internal val glass by lazy { Glass(this) }
    private var idleCover: View? = null

    private fun initTvLayout() {
        // 绑定主布局视图组件
        val subPageVideoPlaceholder = findViewById<KtvVideoView?>(R.id.video_background)
        playerLayerRoot = findViewById(R.id.layout_root)
        homePlayerHost = findViewById(R.id.home_player_container)
        subPagePlayerHost = findViewById(R.id.player_container)
        installHomePlayerAspectGuard()
        textDownloadSpeed = findViewById<TextView?>(R.id.text_download_speed)
        downloadProgressContainer = findViewById<LinearLayout?>(R.id.download_progress_container)
        textDownloadStatus = findViewById<TextView?>(R.id.text_download_status)
        downloadProgressBar = findViewById<ProgressBar?>(R.id.download_progress_bar)
        tabContainer = findViewById<LinearLayout?>(R.id.tab_container)
        // 子页面沿用顶部已点数字徽章。
        textOrderBadge = null
        searchInput = findViewById<EditText?>(R.id.search_input)
        btnDoSearch = findViewById<TextView?>(R.id.btn_do_search)
        categoryList = findViewById<LinearLayout>(R.id.category_list)
        textPageInfo = findViewById<TextView>(R.id.text_page_info)
        btnPrevPage = findViewById<TextView?>(R.id.btn_prev_page)
        btnNextPage = findViewById<TextView?>(R.id.btn_next_page)
        songList = findViewById<ListView?>(R.id.song_list)
        playerSongTitle = findViewById<TextView?>(R.id.player_song_title)
        playerSongSinger = findViewById<TextView?>(R.id.player_song_singer)
        breadcrumbCurrent = findViewById<TextView?>(R.id.breadcrumb_current)
        // 新布局不显示独立列表标题，不能让业务标题覆盖面包屑。
        listTitle = TextView(this)
        val breadcrumbHome = findViewById<TextView?>(R.id.breadcrumb_home)
        if (breadcrumbHome != null) breadcrumbHome.setOnClickListener { navigateBackToHome() }

        // ===== 顶栏/底栏控件 =====
        topBar = findViewById<View?>(R.id.top_bar)
        bottomBar = findViewById<View?>(R.id.bottom_bar)
        textLogo = findViewById<ImageView?>(R.id.text_logo)
        topBrandName = findViewById<TextView?>(R.id.top_brand_name)
        contentFrame = findViewById<FrameLayout?>(R.id.content_frame)
        browsePagination = findViewById<View?>(R.id.browse_pagination)
        btnTopSearch = findViewById<TextView?>(R.id.btn_top_search)
        btnTopOrder = findViewById<LinearLayout?>(R.id.btn_top_order)
        textTopOrderLabel = findViewById<TextView?>(R.id.text_top_order_label)
        textTopOrderBadge = findViewById<TextView?>(R.id.text_top_order_badge)
        btnTopVocal = findViewById<TextView?>(R.id.btn_top_vocal)
        btnTopNext = findViewById<TextView?>(R.id.btn_top_next)
        btnTopPause = findViewById<TextView?>(R.id.btn_top_pause)
        btnTopReplay = findViewById<TextView?>(R.id.btn_top_replay)
        btnTopTone = findViewById<TextView?>(R.id.btn_top_tone)
        btnTopVocal?.text = vocalActionText()
        btnTopPause?.text = if (playWhenPrepared) "暂停" else "播放"
        setTopControlIcon(textTopOrderLabel, R.drawable.ott_ic_ctrl_orderlist)
        setTopControlIcon(btnTopVocal, vocalActionIcon())
        setTopControlIcon(btnTopNext, R.drawable.ott_ic_ctrl_switch_song)
        setTopControlIcon(
            btnTopPause,
            if (playWhenPrepared) R.drawable.ott_ic_ctrl_pause else R.drawable.ott_ic_ctrl_play,
        )
        setTopControlIcon(btnTopReplay, R.drawable.ott_ic_ctrl_replay)
        setTopControlIcon(btnTopTone, R.drawable.ott_ic_ctrl_volume)
        btnBottomGuess = findViewById<TextView?>(R.id.btn_bottom_guess)
        btnBottomSources = findViewById<TextView?>(R.id.btn_bottom_sources)
        btnBottomSettings = findViewById<TextView?>(R.id.btn_bottom_settings)
        btnBottomExit = findViewById<TextView?>(R.id.btn_bottom_exit)

        // ===== 首页 3 列布局 =====
        homeLayout = findViewById<LinearLayout?>(R.id.home_layout)
        val homeVideoPlaceholder = findViewById<KtvVideoView?>(R.id.home_video_background)
        homePlayerTitle = findViewById<TextView?>(R.id.home_player_song_title)
        homePlayerSinger = findViewById<TextView?>(R.id.home_player_song_singer)
        homeCardRank = findViewById<TextView?>(R.id.home_card_rank)
        homeCardSong = findViewById<TextView?>(R.id.home_card_song)
        homeCardSinger = findViewById<TextView?>(R.id.home_card_singer)
        homeCardLocal = findViewById<TextView?>(R.id.home_card_local)
        homeCardRegular = findViewById<TextView?>(R.id.home_card_regular)
        homeCardFavorite = findViewById<TextView?>(R.id.home_card_favorite)
        homeCardCategory = findViewById<TextView?>(R.id.home_card_category)

        // ===== 子页面外壳 =====
        textCurrentSongTip = findViewById<TextView?>(R.id.text_current_song_tip)
        btnBack = findViewById<TextView?>(R.id.btn_back)
        textBrandRight = findViewById<TextView?>(R.id.text_brand_right)
        leftColumn = findViewById<LinearLayout?>(R.id.left_column)
        rightColumn = findViewById<LinearLayout?>(R.id.right_column)
        subCategoryScroll = findViewById<HorizontalScrollView?>(R.id.sub_category_scroll)
        keyboardArea = findViewById<View?>(R.id.keyboard_area)
        rankCategoryGrid = findViewById(R.id.rank_category_grid)
        paginationBar = findViewById<View?>(R.id.pagination_bar)
        fullScreenContainer = findViewById<FrameLayout?>(R.id.container)
        // 全屏播放容器: 点击用于显隐控制层, 本身是铺满屏幕的表面, 不能有焦点/按下填充。
        fullScreenContainer?.let { TvFocusStyler.suppressFill(it) }

        // 设置顶栏按钮事件
        if (btnTopSearch != null) btnTopSearch!!.setOnClickListener(View.OnClickListener { v: View? -> showQuickSearchPage() })
        if (btnTopOrder != null) btnTopOrder!!.setOnClickListener(View.OnClickListener { v: View? -> showOrderListPage() })
        btnTopVocal?.setOnClickListener { toggleOriginalVocal() }
        btnTopVocal?.setOnLongClickListener {
            val song = currentSong?.takeIf(CatalogSongs::isQuarkVideo) ?: return@setOnLongClickListener false
            swapQuarkTracks(song)
            true
        }
        if (btnTopNext != null) btnTopNext!!.setOnClickListener(View.OnClickListener { v: View? -> playNext() })
        if (btnTopPause != null) btnTopPause!!.setOnClickListener(View.OnClickListener { v: View? -> togglePlay() })
        if (btnTopReplay != null) btnTopReplay!!.setOnClickListener(View.OnClickListener { v: View? -> replay() })
        if (btnTopTone != null) btnTopTone!!.setOnClickListener(View.OnClickListener { v: View? -> showTuningDialog() })

        // 设置底栏按钮事件
        if (btnBottomGuess != null) btnBottomGuess!!.setOnClickListener(View.OnClickListener { v: View? -> showGuessPage() })
        btnBottomSources?.setOnClickListener { showSourceSettings() }
        if (btnBottomSettings != null) btnBottomSettings!!.setOnClickListener(View.OnClickListener { v: View? -> showSettingsPage() })
        if (btnBottomExit != null) btnBottomExit!!.setOnClickListener(View.OnClickListener { v: View? -> showExitDialog() })

        // 设置首页4个分类卡片点击事件
        if (homeCardRank != null) homeCardRank!!.setOnClickListener(View.OnClickListener { v: View? -> loadHotSongs() })
        if (homeCardSong != null) homeCardSong!!.setOnClickListener { showQuickSearchPage("歌名") }
        if (homeCardSinger != null) homeCardSinger!!.setOnClickListener(View.OnClickListener { v: View? -> loadSingers() })
        if (homeCardLocal != null) homeCardLocal!!.setOnClickListener(View.OnClickListener { v: View? -> showLocalPage() })
        if (homeCardRegular != null) homeCardRegular!!.setOnClickListener(View.OnClickListener { v: View? -> loadSangHistory() })
        if (homeCardFavorite != null) homeCardFavorite!!.setOnClickListener(View.OnClickListener { v: View? -> loadFavorites() })
        if (homeCardCategory != null) homeCardCategory!!.setOnClickListener(View.OnClickListener { v: View? -> loadCategoryPlaylists() })
        homeQrPanel = findViewById<View>(R.id.home_qr_panel).apply {
            setOnClickListener { showMobileRemoteDialog() }
            TvFocusStyler.suppressFill(this)
        }
        findViewById<ImageView>(R.id.sub_qr).apply {
            setOnClickListener { showMobileRemoteDialog() }
            foreground = getDrawable(R.drawable.bg_player_focus)
            TvFocusStyler.suppressFill(this)
        }
        findViewById<View>(R.id.shortcut_new).setOnClickListener { loadHotSongs("新歌榜") }
        findViewById<View>(R.id.shortcut_opera).setOnClickListener { loadTagGroupPage("戏曲") }
        findViewById<View>(R.id.shortcut_dance).setOnClickListener { showKeywordPlaylistPage("广场舞") }
        // 原版始终保留同一个视频窗口，仅在首页、子页和全屏间调整边界。
        // 两个 XML View 只用于提供精确的布局锚点，避免页面操作重建解码 Surface。
        homeVideoPlaceholder?.visibility = View.GONE
        subPageVideoPlaceholder?.visibility = View.GONE
        val persistentVideo = KtvVideoView(this).apply {
            setOnClickListener {
                if (isFullScreen) exitFullScreenPlayer() else showFullScreenPlayer()
            }
        }
        // 视频层本身也是表面型 View, 只做点击进入/退出全屏, 不要焦点填充。
        TvFocusStyler.suppressFill(persistentVideo)
        val root = playerLayerRoot
        if (root != null) {
            val maskIndex = root.indexOfChild(findViewById<View>(R.id.mask))
            val insertionIndex = if (maskIndex >= 0) maskIndex else root.childCount
            root.addView(persistentVideo, insertionIndex, FrameLayout.LayoutParams(1, 1))
            playerFocusBorder = View(this).apply {
                setBackgroundResource(R.drawable.bg_player_focus)
                isClickable = false
                isFocusable = false
                visibility = View.GONE
                UiCompat.setElevation(this, dp(6).toFloat())
            }.also { root.addView(it, insertionIndex + 1, FrameLayout.LayoutParams(1, 1)) }
            playbackModeNotice = TextView(this).apply {
                gravity = Gravity.CENTER
                textSize = 18f
                setTextColor(Color.WHITE)
                visibility = View.GONE
                alpha = 0f
                UiCompat.setElevation(this, dp(8).toFloat())
            }.also { root.addView(it, insertionIndex + 1, FrameLayout.LayoutParams(dp(104), dp(104))) }
            songIntroNotice = TextView(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(94), 0, dp(20), 0)
                textSize = 18f
                setTextColor(Color.WHITE)
                maxLines = 2
                visibility = View.GONE
                alpha = 0f
                UiCompat.setElevation(this, dp(7).toFloat())
            }.also { root.addView(it, insertionIndex + 1, FrameLayout.LayoutParams(dp(330), dp(92))) }
            songIntroIcon = TextView(this).apply {
                text = "♫"
                textSize = 34f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(Color.rgb(65, 166, 241), Color.rgb(10, 91, 211))
                ).apply { shape = GradientDrawable.OVAL; setStroke(dp(3), Color.argb(210, 255, 255, 255)) }
                visibility = View.GONE
                alpha = 0f
                UiCompat.setElevation(this, dp(9).toFloat())
            }.also { root.addView(it, insertionIndex + 2, FrameLayout.LayoutParams(dp(78), dp(78))) }
            playerTouchOverlay = View(this).apply {
                setBackgroundColor(Color.TRANSPARENT)
                isClickable = true
                isFocusable = false
                setOnClickListener { showFullScreenPlayer() }
                UiCompat.setElevation(this, dp(10).toFloat())
                // 这层铺满播放画面且浮在最上层: 一旦被套上焦点/按下填充,
                // 触摸就会把整块播放画面刷成纯色(遮罩层), 必须显式排除。
                // 它只负责抓触摸, 保持 isFocusable=false, 不参与遥控器焦点。
                TvFocusStyler.suppressFill(this, focusable = false)
            }.also { root.addView(it, insertionIndex + 1, FrameLayout.LayoutParams(1, 1)) }
        }
        homeVideo = persistentVideo
        idleCover = View(this).apply {
            id = R.id.glass_idle
            persistentVideo.outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, v.width, v.height, if (isFullScreen) 0f else dp(16).toFloat())
                }
            }
            persistentVideo.clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            persistentVideo.addView(this, FrameLayout.LayoutParams(-1, -1))
        }
        videoBackground = persistentVideo
        player = persistentVideo
        persistentVideo.bind(playbackEngine)
        playbackEngine.attach(persistentVideo)
        movePlayerToHost(homePlayerHost)
        listOfNotNull(homePlayerHost, subPagePlayerHost).forEach(::bindPlayerHostFocus)
        // The persistent video surface sits above its placeholder; forward touch entry to full screen too.
        persistentVideo.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_UP) showFullScreenPlayer()
            true
        }

        // 设置子页面返回按钮
        if (btnBack != null) btnBack!!.setOnClickListener { navigateBack() }

        // 设置 Tab 导航
        setupTabs()
        // 构建虚拟键盘
        buildKeyboard()

        // 设置搜索/翻页事件
        if (btnDoSearch != null) btnDoSearch!!.setOnClickListener(View.OnClickListener { v: View? -> performSearch() })
        if (searchInput != null) {
            searchInput!!.setOnEditorActionListener(OnEditorActionListener { v: TextView?, actionId: Int, event: KeyEvent? ->
                performSearch()
                true
            })
            searchInput!!.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(text: Editable?) {
                    if (!suppressSearchWatcher) scheduleKeyboardSearch()
                }
            })
        }
        if (btnPrevPage != null) btnPrevPage!!.setOnClickListener(View.OnClickListener { v: View? -> prevPage() })
        if (btnNextPage != null) btnNextPage!!.setOnClickListener(View.OnClickListener { v: View? -> nextPage() })
        listOfNotNull(
            btnTopSearch, btnTopOrder, btnTopVocal, btnTopNext, btnTopPause, btnTopReplay, btnTopTone,
            btnBottomGuess, btnBottomSources, btnBottomSettings, btnBottomExit, btnBack, btnPrevPage, btnNextPage,
            homeCardRank, homeCardSong, homeCardSinger, homeCardLocal, homeCardRegular,
            homeCardFavorite, homeCardCategory,
        ).forEach(::installPressFeedback)
        // 播放画面宿主/海报是「表面型」View: 不能套焦点/按下填充,
        // 否则触摸一次就会用纯色层盖住整个播放画面或海报(见 TvFocusStyler.suppressFill)。
        listOfNotNull(homePlayerHost, subPagePlayerHost).forEach(TvFocusStyler::suppressFill)
        configureTvFocusNavigation()
        prepareTvFocusableTree(window.decorView)
        songList?.viewTreeObserver?.addOnGlobalFocusChangeListener { _, focused ->
            if (browseMode != "quick") return@addOnGlobalFocusChangeListener
            if (focused != null && isDescendantOf(focused, songList)) quickSession?.hold()
            else if (focused != null && visibleSingers.isEmpty() && quickSingers.isNotEmpty()) main.post { renderQuickResults() }
        }

        glass.apply()

        // 设置歌曲列表点击事件
        songList!!.setOnItemClickListener(OnItemClickListener { parent: AdapterView<*>?, view: View?, position: Int, id: kotlin.Long ->
            if (browseMode == "settings" || browseMode == "settings_section") {
                activeSettingsEntries.getOrNull(position)?.takeIf { it.checked == null }?.action?.invoke()
                return@OnItemClickListener
            }
            if (browseMode == "quick" || browseMode == "category_list") return@OnItemClickListener
            if ("singer_list" == browseMode) {
                if (position < visibleSingers.size) {
                    val singer = visibleSingers.get(position)!!
                    loadSingerSongs(singer[0], singer[1])
                }
                return@OnItemClickListener
            }
            if (position < visibleSongs.size) {
                val song = visibleSongs.get(position)
                if (currentTabIndex == -1) {
                    // 首页: 点击卡片导航
                    showHomePage()
                } else if (currentTabIndex == 4) {
                    // 已点列表点击只调整为下一首，切歌只能由明确的“切歌”操作触发。
                    if (currentSong != null && currentSong!!.equals(song)) {
                        toast("正在播放: " + song.title)
                    } else {
                        moveQueuedSongToNext(song)
                    }
                } else if (currentTabIndex == 5) {
                    // 已唱历史: 重新点歌
                    addToQueue(song)
                    renderSongList()
                } else if (currentTabIndex == 6) {
                    // 下载列表中的歌曲同样按点播入队，不能抢占当前播放。
                    addToQueue(song)
                } else if (currentTabIndex == 7) {
                    // 收藏: 点歌
                    addToQueue(song)
                    renderSongList()
                } else {
                    addToQueue(song)
                    renderSongList()
                }
            }
        })
        songList!!.setOnItemLongClickListener(OnItemLongClickListener { parent: AdapterView<*>?, view: View?, position: Int, id: kotlin.Long ->
            if (browseMode in listOf("settings", "singer_list", "quick")) return@OnItemLongClickListener false
            if (position < 0 || position >= visibleSongs.size) return@OnItemLongClickListener false
            val song = visibleSongs.get(position)
            if (currentTabIndex == 4) {
                if (currentSong != null && currentSong!!.equals(song)) {
                    toast("正在播放的歌曲不能删除")
                    return@OnItemLongClickListener true
                }
                orderQueue!!.remove(song)
                saveState()
                loadOrderedList()
                toast("已删除: " + song.title)
            } else {
                showSongActions(song)
            }
            true
        })
    }

    /**
     * 首页 - 仿原版3列布局(视频+4卡片+新歌榜海报)
     */
    private fun showHomePage() {
        if (!restoringFocusRoute) focusReturnStack.clear()
        resetQuickSearch()
        main.removeCallbacks(keyboardSearchRunnable)
        currentPage = "首页"
        browseMode = "home"
        pendingCatalogAction = null
        currentTabIndex = -1
        currentCategories.clear()
        currentCategoryIndex = -1
        clearHomeFocusTransition()
        updateCategories()
        // 隐藏子页面外壳,显示首页 3 列
        val shell = findViewById<View?>(R.id.main_layout)
        if (shell != null) shell.setVisibility(View.GONE)
        topBar?.apply {
            visibility = View.VISIBLE
            translationY = 0f
            background = null
        }
        textLogo?.visibility = View.VISIBLE
        topBrandName?.visibility = View.VISIBLE
        btnTopSearch?.visibility = View.VISIBLE
        // 恢复首页顶栏: 弹性占位放回，控制按钮仍靠右。
        findViewById<View?>(R.id.top_bar_spacer)?.visibility = View.VISIBLE
        findViewById<View?>(R.id.sub_controls_spacer)?.visibility = View.VISIBLE
        findViewById<View>(R.id.sub_qr).visibility = View.GONE
        bottomBar?.visibility = View.VISIBLE
        updateContentFrameMargins(chromeBarHeight(), chromeBarHeight())
        if (homeLayout != null) homeLayout!!.setVisibility(View.VISIBLE)
        configureTvFocusNavigation()
        movePlayerToHost(homePlayerHost)
        // 同步当前播放信息到首页
        syncPlayerInfo()
        // 隐藏已点的子页面辅助控件
        if (subCategoryScroll != null) subCategoryScroll!!.setVisibility(View.GONE)
        window.decorView.post {
            prepareTvFocusableTree(window.decorView)
        }
    }

    /**
     * 切换到子页面外壳(左视频+键盘 / 右内容)
     * @param breadcrumb 面包屑显示文字(主页 / xxx)
     */
    private fun showSubPageShell(breadcrumb: String) {
        rememberReturnPointIfNeeded(breadcrumb)
        resetQuickSearch()
        quickHeader.visibility = View.GONE
        glass.songPanel(false)
        visibleSongs.clear()
        visibleSingers.clear()
        songList?.adapter = tvAdapter()
        currentPage = breadcrumb
        pendingCatalogAction = null
        if (homeLayout != null) homeLayout!!.setVisibility(View.GONE)
        clearHomeTopFocusNavigation()
        topBar?.apply {
            visibility = View.VISIBLE
            // 内容区已经让出整条顶栏的高度，顶栏不需要再下移；
            // 之前靠 translationY 躲内容，反而让按钮与面包屑挤在一起。
            translationY = 0f
            setBackgroundColor(Color.TRANSPARENT)
        }
        // logo/品牌名在子页面同样保留，作为顶栏最左侧的落点。
        textLogo?.visibility = View.VISIBLE
        topBrandName?.visibility = View.VISIBLE
        btnTopSearch?.visibility = View.GONE
        // 控制按钮与首页一致靠右贴住 WiFi，弹性占位保留(左侧留给 logo/品牌名)。
        findViewById<View?>(R.id.top_bar_spacer)?.visibility = View.VISIBLE
        // 内容区已经让出顶栏高度，右列顶部那条 48dp 占位就多余了，
        // 否则顶栏与面包屑之间会空出一整条(红框位置)。
        findViewById<View?>(R.id.sub_controls_spacer)?.visibility = View.GONE
        findViewById<View>(R.id.sub_qr).visibility = if (qrUrl.isEmpty()) View.GONE else View.VISIBLE
        bottomBar?.visibility = View.GONE
        // 共享播放窗是挂在 layout_root 上的浮层，位置完全跟随宿主 View 的
        // 窗口坐标；内容区若顶到 y=0，视频窗就会压到顶栏左侧(logo/控制按钮)。
        // 因此子页面同样要留出顶栏高度，只放开底部(子页面没有底栏)。
        updateContentFrameMargins(chromeBarHeight(), 0)
        val shell = findViewById<View?>(R.id.main_layout)
        if (shell != null) shell.setVisibility(View.VISIBLE)
        if (breadcrumbCurrent != null) {
            breadcrumbCurrent!!.text = breadcrumb.removePrefix("主页").ifEmpty { " / 首页" }
        }
        if (keyboardArea != null) keyboardArea!!.setVisibility(View.VISIBLE)
        rankCategoryGrid?.visibility = View.GONE
        if (tabContainer != null) tabContainer!!.setVisibility(View.VISIBLE)
        if (paginationBar != null) paginationBar!!.setVisibility(View.GONE)
        browsePagination?.visibility = View.VISIBLE
        if (songList != null) {
            songList!!.background = null
            songList!!.setDivider(ColorDrawable(Color.argb(34, 255, 255, 255)))
            songList!!.setDividerHeight(dp(1))
            songList!!.selector = ColorDrawable(Color.TRANSPARENT)
            songList!!.itemsCanFocus = true
            songList!!.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        movePlayerToHost(subPagePlayerHost)
        window.decorView.post {
            prepareTvFocusableTree(window.decorView)
        }
    }

    private fun updateContentFrameMargins(top: Int, bottom: Int) {
        val frame = contentFrame ?: return
        val params = frame.layoutParams as? FrameLayout.LayoutParams ?: return
        if (params.topMargin == top && params.bottomMargin == bottom) return
        params.topMargin = top
        params.bottomMargin = bottom
        frame.layoutParams = params
    }

    private fun movePlayerToHost(host: View?) {
        if (host == null || isFullScreen) return
        activePlayerHost = host
        host.post { if (host === activePlayerHost && !isFullScreen) applyPlayerBounds(host) }
    }

    private fun bindPlayerHostFocus(host: View) {
        // 权限窗口关闭或首页比例校正会再次改变宿主尺寸，视频浮层必须跟随。
        host.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (host === activePlayerHost && !isFullScreen) applyPlayerBounds(host)
        }
        host.isClickable = true
        host.isFocusable = true
        host.isFocusableInTouchMode = false
        host.setOnClickListener { showFullScreenPlayer() }
        host.setOnFocusChangeListener { _, hasFocus ->
            playerFocusBorder?.apply {
                isActivated = hasFocus
                visibility = if (hasFocus && !isFullScreen) View.VISIBLE else View.GONE
            }
            if (hasFocus && !isFullScreen) {
                activePlayerHost = host
                applyPlayerBounds(host)
            }
        }
    }

    private fun applyPlayerBounds(host: View) {
        val root = playerLayerRoot ?: return
        val video = player ?: return
        if (host.width <= 0 || host.height <= 0 || host.visibility != View.VISIBLE) return
        val rootLocation = IntArray(2)
        val hostLocation = IntArray(2)
        root.getLocationInWindow(rootLocation)
        host.getLocationInWindow(hostLocation)
        val params = (video.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(host.width, host.height)
        params.width = host.width
        params.height = host.height
        params.leftMargin = hostLocation[0] - rootLocation[0]
        params.topMargin = hostLocation[1] - rootLocation[1]
        video.layoutParams = params
        video.visibility = View.VISIBLE
        playerFocusBorder?.let { border ->
            val borderParams = (border.layoutParams as? FrameLayout.LayoutParams)
                ?: FrameLayout.LayoutParams(host.width, host.height)
            borderParams.width = host.width
            borderParams.height = host.height
            borderParams.leftMargin = params.leftMargin
            borderParams.topMargin = params.topMargin
            border.layoutParams = borderParams
            border.isActivated = host.hasFocus()
            border.visibility = if (host.hasFocus() && !isFullScreen) View.VISIBLE else View.GONE
        }
        playerTouchOverlay?.let { overlay ->
            val overlayParams = (overlay.layoutParams as? FrameLayout.LayoutParams)
                ?: FrameLayout.LayoutParams(host.width, host.height)
            overlayParams.width = host.width
            overlayParams.height = host.height
            overlayParams.leftMargin = params.leftMargin
            overlayParams.topMargin = params.topMargin
            overlay.layoutParams = overlayParams
            overlay.visibility = if (isFullScreen) View.GONE else View.VISIBLE
        }
        updatePlaybackNoticeBounds()
    }

    private fun expandPlayerToFullScreen() {
        val root = playerLayerRoot ?: return
        val video = player ?: return
        val params = (video.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        params.width = ViewGroup.LayoutParams.MATCH_PARENT
        params.height = ViewGroup.LayoutParams.MATCH_PARENT
        params.leftMargin = 0
        params.topMargin = 0
        video.layoutParams = params
        playerFocusBorder?.visibility = View.GONE
        video.bringToFront()
        songIntroNotice?.bringToFront()
        songIntroIcon?.bringToFront()
        playbackModeNotice?.bringToFront()
        updatePlaybackNoticeBounds()
        fullScreenContainer?.bringToFront()
    }

    private fun updatePlaybackNoticeBounds() {
        val root = playerLayerRoot ?: return
        val video = player ?: return
        val videoParams = video.layoutParams as? FrameLayout.LayoutParams ?: return
        val width = if (videoParams.width > 0) videoParams.width else root.width
        val height = if (videoParams.height > 0) videoParams.height else root.height
        playbackModeNotice?.let { notice ->
            val size = dp(104)
            (notice.layoutParams as? FrameLayout.LayoutParams)?.let { params ->
                params.width = size; params.height = size
                params.leftMargin = videoParams.leftMargin + (width - size) / 2
                params.topMargin = videoParams.topMargin + (height - size) / 2
                notice.layoutParams = params
            }
        }
        songIntroNotice?.let { notice ->
            val noticeWidth = min(dp(330), (width * 0.72f).toInt())
            val noticeHeight = dp(92)
            (notice.layoutParams as? FrameLayout.LayoutParams)?.let { params ->
                params.width = noticeWidth; params.height = noticeHeight
                params.leftMargin = videoParams.leftMargin + (width - noticeWidth) / 2
                params.topMargin = videoParams.topMargin + (height - noticeHeight) / 2
                notice.layoutParams = params
                songIntroIcon?.let { icon ->
                    (icon.layoutParams as? FrameLayout.LayoutParams)?.let { iconParams ->
                        iconParams.width = dp(78); iconParams.height = dp(78)
                        iconParams.leftMargin = params.leftMargin + dp(8)
                        iconParams.topMargin = params.topMargin + dp(7)
                        icon.layoutParams = iconParams
                    }
                }
            }
        }
    }

    private fun showPlaybackModeNotice(mode: String, persistent: Boolean = false) {
        val notice = playbackModeNotice ?: return
        main.removeCallbacks(hidePlaybackModeNotice)
        notice.text = when (mode) {
            "暂停" -> "Ⅱ\n暂停"
            "原唱" -> "♟\n原唱"
            else -> "♛\n伴唱"
        }
        notice.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.argb(235, 47, 93, 146), Color.argb(235, 11, 18, 32))
        ).apply { shape = GradientDrawable.OVAL }
        updatePlaybackNoticeBounds()
        notice.visibility = View.VISIBLE
        notice.alpha = 0f
        notice.animate().alpha(1f).setDuration(140L).start()
        if (!persistent) main.postDelayed(hidePlaybackModeNotice, 1400L)
    }

    private fun hidePlaybackNoticeNow() {
        main.removeCallbacks(hidePlaybackModeNotice)
        playbackModeNotice?.visibility = View.GONE
        playbackModeNotice?.alpha = 0f
    }

    private fun showSongIntro(song: Song?) {
        if (!songTitleSubtitleEnabled || song == null) return
        val notice = songIntroNotice ?: return
        main.removeCallbacks(hideSongIntroNotice)
        notice.text = "${song.title}\n${song.singer.orEmpty()}"
        notice.background = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Color.argb(235, 47, 93, 146), Color.argb(222, 11, 18, 32))
        ).apply { cornerRadius = dp(16).toFloat() }
        updatePlaybackNoticeBounds()
        notice.visibility = View.VISIBLE
        songIntroIcon?.visibility = View.VISIBLE
        notice.alpha = 0f
        songIntroIcon?.alpha = 0f
        notice.animate().alpha(1f).setDuration(180L).start()
        songIntroIcon?.animate()?.alpha(1f)?.setDuration(180L)?.start()
        main.postDelayed(hideSongIntroNotice, 3800L)
    }

    /**
     * 同步当前播放信息到首页和子页面的播放器覆盖层
     */
    private fun syncPlayerInfo() {
        refreshNowPlayingLabels()
        updateOrderBadge()
        if (browseMode == "ordered" || browseMode == "sang" || browseMode == "downloads") {
            renderSongList()
        }
    }

    /**
     * 实时刷新「当前播放 / 下一首」文本。
     *
     * 覆盖播放界面左上角、首页播放条、旧版播放区与顶部状态栏四处; 每次只在文本
     * 真正变化时才写 View, 因此可以安全地由 `lyricTicker` 每 500ms 调用一次。
     */
    private fun refreshNowPlayingLabels() {
        idleCover?.visibility = if (currentSong == null && !isFullScreen) View.VISIBLE else View.GONE
        val nowNext = nowNextText()
        val combined = nowNext.combined()
        if (fullScreenSongInfo?.text?.toString() != combined) fullScreenSongInfo?.text = combined
        if (homePlayerTitle?.text?.toString() != combined) homePlayerTitle?.text = combined
        val singer = currentSong?.singer.orEmpty()
        if (homePlayerSinger?.text?.toString() != singer) homePlayerSinger?.setText(singer)
        val title = currentSong?.title ?: "未播放"
        if (playerSongTitle?.text?.toString() != title) playerSongTitle?.setText(title)
        if (playerSongSinger?.text?.toString() != singer) playerSongSinger?.setText(singer)
        val tip = "当前: " + nowNext.current + "  下首: " + nowNext.next
        if (textCurrentSongTip?.text?.toString() != tip) textCurrentSongTip?.setText(tip)
    }

    /** 「当前播放 / 下一首」文本对(下一首按当前曲目在队列中的位置取其后一首)。 */
    private data class NowNextText(val current: String, val next: String) {
        fun combined(): String = "当前：$current    下一首：$next"
    }

    private fun nowNextText(): NowNextText {
        val current = currentSong?.let { song ->
            song.title.orEmpty() + song.singer?.takeIf { it.isNotBlank() }?.let { " - $it" }.orEmpty()
        } ?: "未播放"
        val currentIndex = currentSong?.let { orderQueue?.indexOf(it) } ?: -1
        val next = when {
            currentIndex >= 0 -> orderQueue?.getOrNull(currentIndex + 1)
            currentSong == null -> orderQueue?.firstOrNull()
            else -> orderQueue?.firstOrNull { currentSong?.equals(it) != true }
        }?.let { song -> song.title.orEmpty() + song.singer?.takeIf { it.isNotBlank() }?.let { " - $it" }.orEmpty() }
            ?: "无"
        return NowNextText(current, next)
    }

    private fun currentAndNextText(): String = nowNextText().combined()

    /** 顶栏搜索按钮 - 跳到搜索页  */
    private fun showSearchPage() {
        searchScope = "song"
        activeSearchQuery = ""
        setSearchText("")
        showSubPageShell("主页 / 歌名")
        currentTabIndex = 0
        setupTabs()
        currentCategories.clear()
        currentCategories.add("全部")
        currentCategoryIndex = 0
        searchLanguage = "全部"
        updateCategories()
        performSearch()
        io.execute {
            val languages = if (library.muse.isAvailable()) library.muse.languages() else emptyList()
            main.post {
                if (currentTabIndex != 0 || searchScope != "song") return@post
                currentCategories.clear()
                currentCategories.add("全部")
                currentCategories.addAll(languages)
                currentCategoryIndex = currentCategories.indexOf(searchLanguage).coerceAtLeast(0)
                updateCategories()
            }
        }
    }

    private data class SingerSelection(val id: String, val name: String)
    private var quickSinger: SingerSelection? = null

    private fun showQuickSearchPage(title: String = "快搜", singer: SingerSelection? = null, query: String = "") {
        // 先切页：它要记下上一页的关键词和歌手，返回时用。
        showSubPageShell("主页 / $title")
        quickSinger = singer
        searchScope = "quick"
        activeSearchQuery = query
        setSearchText(query)
        currentTabIndex = 8
        setupTabs()
        currentCategories.clear()
        currentCategoryIndex = -1
        updateCategories()
        quickHeader.visibility = View.VISIBLE
        glass.songPanel(true)
        browsePage = 0
        // 歌星页进来就是为了选歌，结果一到焦点落在第一行；找歌页先打字。
        quickFocusSerial = if (singer != null) focusRestoreSerial else -1
        loadQuickSearchPage(query)
        (findViewById<ViewGroup>(R.id.keyboard_grid).getChildAt(0) as? ViewGroup)?.getChildAt(0)?.requestFocusFromTouch()
    }

    /** 顶栏已点按钮  */
    private fun showOrderListPage() {
        showSubPageShell("主页 / 已点")
        currentTabIndex = 4
        setupTabs()
        loadOrderedList()
    }

    /** 首页"本地"卡片 - 显示已下载歌曲  */
    private fun showLocalPage() {
        searchScope = "local"
        activeSearchQuery = ""
        setSearchText("")
        currentTabIndex = 10
        showSubPageShell("主页 / 本地")
        setupTabs()
        keyboardArea?.visibility = View.VISIBLE
        browseMode = "local"
        browseParam = "全部"
        browsePage = 0
        currentCategories.clear()
        currentCategories.add("全部")
        currentCategoryIndex = 0
        searchLanguage = "全部"
        updateCategories()
        loadLocalCatalogPage()
        io.execute {
            val languages = if (library.muse.isAvailable()) library.muse.languages() else emptyList()
            main.post {
                if (currentTabIndex != 10 || searchScope != "local") return@post
                currentCategories.clear()
                currentCategories.add("全部")
                currentCategories.addAll(languages)
                currentCategoryIndex = currentCategories.indexOf(searchLanguage).coerceAtLeast(0)
                updateCategories()
            }
        }
    }

    private fun showAllSongsPage() {
        showSearchPage()
    }

    /** 底栏"猜你想唱" - 加载推荐歌曲  */
    private fun showGuessPage() {
        val root = layoutInflater.inflate(R.layout.dialog_song_recommend, null)
        val grid = root.findViewById<GridLayout>(R.id.recommend_song_grid)
        val confirm = root.findViewById<TextView>(R.id.button_recommend_confirm)
        val dialog = tvDialog().setView(root).create()
        root.findViewById<View>(R.id.image_recommend_close).setOnClickListener { dialog.dismiss() }
        confirm.isEnabled = false
        confirm.alpha = 0.55f
        val selected = ArrayList<Song>()
        confirm.setOnClickListener {
            selected.forEach(::addToQueue)
            dialog.dismiss()
        }
        dialog.setOnShowListener {
            dialog.window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                setLayout(
                    (resources.displayMetrics.widthPixels * 0.87f).toInt(),
                    (resources.displayMetrics.heightPixels * 0.90f).toInt(),
                )
                addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                attributes = attributes.apply { dimAmount = 0.56f }
            }
            TvFocusStyler.disablePlatformHighlightTree(root)
            root.alpha = 0f
            root.scaleX = 0.96f
            root.scaleY = 0.96f
            root.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160L).start()
            root.findViewById<View>(R.id.image_recommend_close).apply {
                isFocusable = true
                requestFocus()
            }
        }
        dialog.restoreSourceFocusOnDismiss()
        dialog.show()

        val historySnapshot = sangHistory.toList()
        val queueSnapshot = orderQueue.orEmpty().toList()
        val immediateRecommendations = (historySnapshot.asSequence() + queueSnapshot.asSequence() +
            library.allSongs().asSequence())
            .distinctBy(::stableId)
            .take(10)
            .toList()
        selected.addAll(immediateRecommendations)
        populateRecommendationGrid(grid, immediateRecommendations, historySnapshot)
        confirm.text = "一键点歌(${immediateRecommendations.size}首)"
        confirm.isEnabled = immediateRecommendations.isNotEmpty()
        confirm.alpha = if (immediateRecommendations.isEmpty()) 0.55f else 1f
        io.execute {
            val quickSongs = library.muse.quickSongs(30)
            val quickRecommendations = (historySnapshot.asSequence() + queueSnapshot.asSequence() +
                quickSongs.asSequence() + immediateRecommendations.asSequence())
                .distinctBy(::stableId)
                .take(10)
                .toList()
            main.post {
                if (!dialog.isShowing) return@post
                selected.clear()
                selected.addAll(quickRecommendations)
                populateRecommendationGrid(grid, quickRecommendations, historySnapshot)
                confirm.text = "一键点歌(${quickRecommendations.size}首)"
                confirm.isEnabled = quickRecommendations.isNotEmpty()
                confirm.alpha = if (quickRecommendations.isEmpty()) 0.55f else 1f
            }
            val hotSongs = library.muse.hotSongs(0, 30)
            val recommendations = (historySnapshot.asSequence() + queueSnapshot.asSequence() +
                hotSongs.asSequence() + immediateRecommendations.asSequence())
                .distinctBy(::stableId)
                .take(10)
                .toList()
            main.post {
                if (!dialog.isShowing) return@post
                selected.clear()
                selected.addAll(recommendations)
                populateRecommendationGrid(grid, recommendations, historySnapshot)
                confirm.text = "一键点歌(${recommendations.size}首)"
                confirm.isEnabled = recommendations.isNotEmpty()
                confirm.alpha = if (recommendations.isEmpty()) 0.55f else 1f
            }
        }
    }

    private fun populateRecommendationGrid(
        grid: GridLayout,
        songs: List<Song>,
        history: List<Song>,
    ) {
        grid.removeAllViews()
        songs.take(10).forEachIndexed { index, song ->
            val item = FrameLayout(this).apply {
                setBackgroundResource(R.drawable.ott_bg_item_not_selected)
                isClickable = true
                isFocusable = true
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), dp(5), dp(104), dp(5))
                    addView(label(song.title, 16, Color.WHITE).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(0, 0, 0, 0)
                    }, LinearLayout.LayoutParams(-1, dp(25)))
                    addView(label(song.singer, 13, Color.rgb(193, 193, 193)).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(0, 0, 0, 0)
                    }, LinearLayout.LayoutParams(-1, dp(22)))
                }, FrameLayout.LayoutParams(-1, -1))
                val historyCount = history.count { stableId(it) == stableId(song) }
                val recommendationLabel = when {
                    historyCount > 0 -> "您共唱过${historyCount}次"
                    index == 3 -> "飙升榜TOP1"
                    index == 5 -> "新歌榜TOP5"
                    index == 7 -> "抖音榜TOP1"
                    index >= 8 -> "人气热歌"
                    else -> "热门TOP${index + 1}"
                }
                addView(label(
                    recommendationLabel,
                    12,
                    if (historyCount > 0) Color.rgb(193, 193, 193) else Color.rgb(253, 51, 89),
                ).apply {
                    gravity = Gravity.CENTER
                    maxLines = 1
                    setPadding(0, 0, dp(8), 0)
                }, FrameLayout.LayoutParams(dp(104), -1, Gravity.END))
                setOnClickListener {
                    addToQueue(song)
                    toast("已点歌：${song.title}")
                }
            }
            installPressFeedback(item)
            grid.addView(item, GridLayout.LayoutParams().apply {
                rowSpec = GridLayout.spec(index / 2)
                columnSpec = GridLayout.spec(index % 2)
                width = (((resources.displayMetrics.widthPixels * 0.87f).toInt() - dp(28)) / 2)
                height = max(dp(48), (((resources.displayMetrics.heightPixels * 0.90f).toInt() - dp(163)) / 5) - dp(6))
                setMargins(dp(2), dp(3), dp(2), dp(3))
            })
        }
    }

    /**
     * 设置顶部 Tab 导航栏
     */
    private fun setupTabs() {
        if (tabContainer == null) return
        val tabs: Array<out String?>
        val targets: IntArray
        if (currentTabIndex >= 4 && currentTabIndex <= 6) {
            tabs = arrayOf<String>("已点", "已唱", "下载")
            targets = intArrayOf(4, 5, 6)
        } else if (currentTabIndex == 1 || currentTabIndex == 2 || currentTabIndex == 3 ||
            currentTabIndex == 7 || currentTabIndex == 9 || (currentTabIndex == 8 && searchScope != "quick")
        ) {
            tabContainer!!.setVisibility(View.GONE)
            return
        } else if (currentTabIndex == 8) {
            // 找歌页不分来源，这里只放两个入口。
            tabs = if (quickSinger == null) arrayOf("语种", "曲库设置") else arrayOf("曲库设置")
            targets = if (quickSinger == null) intArrayOf(TAB_LANGUAGES, TAB_SOURCES) else intArrayOf(TAB_SOURCES)
        } else {
            tabs = arrayOf<String>("全网", "本地")
            targets = intArrayOf(0, 10)
        }
        tabContainer!!.setVisibility(View.VISIBLE)

        fun bindTab(tab: TextView, label: String, index: Int) {
            tab.text = label
            tab.textSize = 19f
            tab.minWidth = 0
            tab.setPadding(0, 0, 0, 0)
            tab.gravity = Gravity.CENTER
            tab.setAccessibleFocus("focus:tab:$label", if (index < 0) label else "分类，$label")
            tab.isFocusable = true
            tab.isClickable = true
            updateTabStyle(tab, index == currentTabIndex)
            tab.setOnClickListener {
                if (index == TAB_SOURCES) { showSourceSettings(); return@setOnClickListener }
                if (index == TAB_LANGUAGES) { showSearchPage(); return@setOnClickListener }
                currentTabIndex = index
                when (index) {
                    0 -> showAllSongsPage()
                    1 -> loadSingers()
                    2 -> loadLanguages()
                    3 -> loadWordCounts()
                    4 -> loadOrderedList()
                    5 -> loadSangHistory()
                    6 -> loadDownloadedList()
                    7 -> loadFavorites()
                    8 -> showSettingsPage()
                    10 -> showLocalPage()
                }
            }
        }

        val canReuse = tabContainer!!.childCount == tabs.size && tabs.indices.all { position ->
            (tabContainer!!.getChildAt(position) as? TextView)?.text?.toString() == tabs[position]
        }
        if (canReuse) {
            tabs.indices.forEach { position ->
                bindTab(
                    tabContainer!!.getChildAt(position) as TextView,
                    tabs[position].orEmpty(),
                    targets[position],
                )
            }
            return
        }

        val focusedTab = window.decorView.findFocus()?.takeIf { isDescendantOf(it, tabContainer) }
            ?.let(::captureFocusBookmark)
        tabContainer!!.removeAllViews()
        for (i in tabs.indices) {
            val index = targets[i]
            val tab = TextView(this)
            bindTab(tab, tabs[i].orEmpty(), index)
            installPressFeedback(tab)
            tabContainer!!.addView(tab, LinearLayout.LayoutParams(dp(if (tab.text.length > 2) 100 else 76), -1))
        }
        restoreFocusBookmark(focusedTab)
    }

    private fun installPressFeedback(view: View) {
        TvFocusStyler.install(view)
        if (view.isClickable) {
            view.isFocusable = true
            view.isFocusableInTouchMode = false
        }
        view.setOnTouchListener { target, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN ->
                    target.animate().scaleX(0.94f).scaleY(0.94f).alpha(0.84f).setDuration(80L).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    target.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(120L).start()
            }
            false
        }
    }

    private fun configureTvFocusNavigation() {
        findViewById<View>(R.id.theme_toggle).nextFocusDownId = R.id.home_player_container
        btnTopSearch?.nextFocusDownId = R.id.home_player_container
        btnTopOrder?.nextFocusDownId = R.id.home_card_rank
        btnTopVocal?.nextFocusDownId = R.id.home_card_rank
        btnTopNext?.nextFocusDownId = R.id.home_card_rank
        btnTopPause?.nextFocusDownId = R.id.home_card_rank
        btnTopReplay?.nextFocusDownId = R.id.home_qr_panel
        btnTopTone?.nextFocusDownId = R.id.home_qr_panel

        homePlayerHost?.nextFocusUpId = R.id.btn_top_search
        homePlayerHost?.nextFocusDownId = R.id.home_card_regular
        homePlayerHost?.nextFocusRightId = R.id.home_card_rank

        homeCardRank?.nextFocusUpId = R.id.btn_top_pause
        homeCardRank?.nextFocusLeftId = R.id.home_player_container
        homeCardRank?.nextFocusDownId = R.id.home_card_song
        homeCardRank?.nextFocusRightId = R.id.home_qr_panel
        homeCardSong?.nextFocusUpId = R.id.home_card_rank
        homeCardSong?.nextFocusDownId = R.id.home_card_singer
        homeCardSong?.nextFocusRightId = R.id.home_qr_panel
        homeCardSinger?.nextFocusUpId = R.id.home_card_song
        homeCardSinger?.nextFocusDownId = R.id.home_card_local
        homeCardSinger?.nextFocusRightId = R.id.home_qr_panel
        homeCardLocal?.nextFocusUpId = R.id.home_card_singer
        homeCardLocal?.nextFocusLeftId = R.id.home_card_category
        homeCardLocal?.nextFocusDownId = R.id.btn_bottom_settings
        homeCardLocal?.nextFocusRightId = R.id.home_qr_panel
        homeCardRegular?.nextFocusUpId = R.id.home_player_container
        homeCardRegular?.nextFocusRightId = R.id.home_card_favorite
        homeCardRegular?.nextFocusDownId = R.id.btn_bottom_guess
        homeCardFavorite?.nextFocusUpId = R.id.btn_top_search
        homeCardFavorite?.nextFocusLeftId = R.id.home_card_regular
        homeCardFavorite?.nextFocusRightId = R.id.home_card_category
        homeCardFavorite?.nextFocusDownId = R.id.btn_bottom_guess
        homeCardCategory?.nextFocusUpId = R.id.home_card_rank
        homeCardCategory?.nextFocusLeftId = R.id.home_card_favorite
        homeCardCategory?.nextFocusRightId = R.id.home_card_local
        homeCardCategory?.nextFocusDownId = R.id.btn_bottom_settings
        homeQrPanel?.nextFocusUpId = R.id.btn_top_tone
        homeQrPanel?.nextFocusLeftId = R.id.home_card_song
        homeQrPanel?.nextFocusDownId = R.id.btn_bottom_exit

        btnBottomGuess?.nextFocusUpId = R.id.home_card_regular
        btnBottomGuess?.nextFocusRightId = R.id.shortcut_new
        btnBottomSources?.nextFocusUpId = R.id.home_card_local
        btnBottomSources?.nextFocusLeftId = R.id.shortcut_dance
        btnBottomSources?.nextFocusRightId = R.id.btn_bottom_settings
        btnBottomSettings?.nextFocusUpId = R.id.home_card_local
        btnBottomSettings?.nextFocusLeftId = R.id.btn_bottom_sources
        btnBottomSettings?.nextFocusRightId = R.id.btn_bottom_exit
        btnBottomExit?.nextFocusUpId = R.id.home_qr_panel
        btnBottomExit?.nextFocusLeftId = R.id.btn_bottom_settings
    }

    private fun clearHomeFocusTransition() {
        lastHomeFocusSource = null
        lastHomeFocusTarget = null
        lastHomeFocusReverseKey = KeyEvent.KEYCODE_UNKNOWN
    }

    private fun oppositeDpadKey(code: Int): Int = when (code) {
        KeyEvent.KEYCODE_DPAD_LEFT -> KeyEvent.KEYCODE_DPAD_RIGHT
        KeyEvent.KEYCODE_DPAD_RIGHT -> KeyEvent.KEYCODE_DPAD_LEFT
        KeyEvent.KEYCODE_DPAD_UP -> KeyEvent.KEYCODE_DPAD_DOWN
        KeyEvent.KEYCODE_DPAD_DOWN -> KeyEvent.KEYCODE_DPAD_UP
        else -> KeyEvent.KEYCODE_UNKNOWN
    }

    private fun clearHomeTopFocusNavigation() {
        listOfNotNull(
            findViewById<View>(R.id.theme_toggle), btnTopSearch, btnTopOrder, btnTopVocal, btnTopNext, btnTopPause, btnTopReplay, btnTopTone,
        ).forEach { it.nextFocusDownId = View.NO_ID }
    }

    /**
     * 更新 Tab 样式(选中/未选中)
     */
    private fun updateTabStyle(tab: TextView, selected: Boolean) {
        tab.isActivated = selected
        glass.action(tab, selected, flat = true)
    }

    /**
     * 构建虚拟键盘 (拼音首字母 + 数字 + 功能键)
     * 字母和数字共用同一块键盘区域。
     */
    private fun buildKeyboard() {
        val grid = findViewById<LinearLayout?>(R.id.keyboard_grid)
        if (grid == null) return
        renderKeyboard("abc")
        // 绑定输入模式切换
        val keyAbc = findViewById<TextView?>(R.id.key_abc)
        val key123 = findViewById<TextView?>(R.id.key_123)
        val keySpace = findViewById<TextView?>(R.id.key_space)
        val keyBackspace = findViewById<TextView?>(R.id.key_backspace)
        val keyClear = findViewById<TextView?>(R.id.key_clear)
        if (keyAbc != null) keyAbc.setOnClickListener(View.OnClickListener { v: View? ->
            hideSystemKeyboard()
            renderKeyboard("abc")
        })
        if (key123 != null) key123.setOnClickListener(View.OnClickListener { v: View? ->
            hideSystemKeyboard()
            renderKeyboard("123")
        })
        if (keySpace != null) keySpace.setOnClickListener(View.OnClickListener { v: View? ->
            showSystemKeyboard()
        })
        if (keyBackspace != null) keyBackspace.setOnClickListener(View.OnClickListener { v: View? ->
            if (searchInput == null) return@OnClickListener
            val s = searchInput!!.getText().toString()
            if (!s.isEmpty()) {
                searchInput!!.setText(s.substring(0, s.length - 1))
                searchInput!!.setSelection(searchInput!!.getText().length)
                scheduleKeyboardSearch()
            }
        })
        if (keyClear != null) keyClear.setOnClickListener(View.OnClickListener { v: View? ->
            if (searchInput != null) {
                searchInput!!.setText("")
                scheduleKeyboardSearch()
            }
        })
    }

    /**
     * 切换键盘模式(ABC/123)并重建键盘
     * @param mode "abc" 或 "123"
     */
    private fun renderKeyboard(mode: String) {
        val grid = findViewById<LinearLayout>(R.id.keyboard_grid)
        grid.removeAllViews()
        val numbers = mode == "123"
        listOf(R.id.key_abc, R.id.key_123).forEach { id ->
            val button = findViewById<TextView>(id)
            button.isActivated = (id == R.id.key_123) == numbers
            glass.action(button, button.isActivated, flat = true)
        }
        val rows = if (numbers) listOf("12345", "67890") else listOf("ABCDEFG", "HIJKLMN", "OPQRSTU", "VWXYZ")
        for (row in rows) {
            val rowLayout = LinearLayout(this)
            rowLayout.setOrientation(LinearLayout.HORIZONTAL)
            rowLayout.setGravity(Gravity.CENTER)
            rowLayout.setWeightSum(row.length.toFloat())
            val rowLp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
            rowLp.bottomMargin = dp(2)
            grid.addView(rowLayout, rowLp)
            for (key in row) {
                val btn = TextView(this)
                btn.text = key.toString()
                btn.textSize = 22f
                btn.setTextColor(Color.rgb(241, 241, 241))
                btn.setGravity(Gravity.CENTER)
                btn.setBackgroundColor(Color.TRANSPARENT)
                val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                lp.setMargins(dp(2), dp(2), dp(2), dp(2))
                btn.setLayoutParams(lp)
                btn.setOnClickListener { appendToSearch(key.toString()) }
                btn.isFocusable = true
                glass.action(btn, corner = 9)
                rowLayout.addView(btn)
            }
        }
    }

    /**
     * 向搜索框追加文本
     */
    private fun appendToSearch(key: String?) {
        if (searchInput == null) return
        val s = searchInput!!.getText().toString()
        searchInput!!.setText(s + key)
        searchInput!!.setSelection(searchInput!!.getText().length)
        scheduleKeyboardSearch()
    }

    private fun scheduleKeyboardSearch() {
        main.removeCallbacks(keyboardSearchRunnable)
        main.postDelayed(keyboardSearchRunnable, 350L)
    }

    private fun setSearchText(value: String) {
        val input = searchInput ?: return
        main.removeCallbacks(keyboardSearchRunnable)
        suppressSearchWatcher = true
        input.setText(value)
        input.setSelection(input.text.length)
        suppressSearchWatcher = false
    }

    private fun clearSearchForFilterChange() {
        activeSearchQuery = ""
        setSearchText("")
    }

    private fun showSystemKeyboard() {
        val input = searchInput ?: return
        input.inputType = InputType.TYPE_CLASS_TEXT
        input.requestFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideSystemKeyboard() {
        val input = searchInput ?: return
        (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(input.windowToken, 0)
    }

    /**
     * 加载热门歌曲列表
     */
    private fun loadHotSongs(preferredRankName: String? = null) {
        searchScope = "none"
        activeSearchQuery = ""
        setSearchText("")
        currentTabIndex = 9
        showSubPageShell("主页 / 排行榜")
        setupTabs()
        if (keyboardArea != null) keyboardArea!!.setVisibility(View.GONE)
        rankCategoryGrid?.visibility = View.VISIBLE
        listTitle!!.setText("排行榜")
        browseMode = "rank"
        browseParam = ""
        browsePage = 0
        currentCategories.clear()
        rankPlaylistIds.clear()
        currentCategoryIndex = 0
        updateCategories()
        if (waitingForCatalog { loadHotSongs(preferredRankName) }) return
        io.execute {
            val playlists = library.muse.rankPlaylists()
            main.post {
                if (currentTabIndex != 9 || browseMode != "rank") return@post
                currentCategories.clear()
                rankPlaylistIds.clear()
                playlists.forEach { playlist ->
                    rankPlaylistIds.add(playlist[0].orEmpty())
                    currentCategories.add(playlist[1].orEmpty())
                }
                // 幻灯片入口可指定首选榜单名(如"新歌榜"); 未命中时沿用默认热歌榜逻辑。
                val preferred = preferredRankName?.trim().orEmpty()
                currentCategoryIndex = if (preferred.isNotEmpty()) {
                    playlists.indexOfFirst { (it[1] ?: "").contains(preferred) }
                        .takeIf { it >= 0 }
                        ?: playlists.indexOfFirst { it[2] == "2" || it[1] == "热歌榜" }
                } else {
                    playlists.indexOfFirst { it[2] == "2" || it[1] == "热歌榜" }
                }.takeIf { it >= 0 } ?: 0
                browseParam = rankPlaylistIds.getOrNull(currentCategoryIndex).orEmpty()
                listTitle!!.text = currentCategories.getOrNull(currentCategoryIndex) ?: "排行榜"
                updateRankCategoryGrid()
                subCategoryScroll?.visibility = View.GONE
                loadBrowsePage()
            }
        }
    }

    /** 按榜单名挑专属主题图, 未命中回退默认奖杯。 */
    private fun rankIconRes(title: String): Int = when {
        title.contains("劲歌") || title.contains("热舞") || title.contains("舞") -> R.drawable.img_rank_dance
        title.contains("新歌") -> R.drawable.img_rank_new
        title.contains("热歌") -> R.drawable.img_rank_hot
        title.contains("飙升") -> R.drawable.img_rank_rise
        title.contains("抖音") -> R.drawable.img_rank_douyin
        title.contains("内地") || title.contains("大陆") -> R.drawable.img_rank_mainland
        title.contains("香港") || title.contains("粤语") -> R.drawable.img_rank_hk
        title.contains("台湾") || title.contains("闽南") -> R.drawable.img_rank_tw
        title.contains("流行") || title.contains("指数") -> R.drawable.img_rank_trend
        else -> R.drawable.ic_default_rank_avatar
    }

    private fun updateRankCategoryGrid() {
        val grid = rankCategoryGrid ?: return
        // 内容区让出顶栏高度后，榜单格子的行高会变紧；必须按真实行高缩放
        // 图标/字号，否则"图标在上文字在下"的单元格会把文字整行裁掉。
        if (grid.width <= 0 || grid.height <= 0) {
            grid.post { if (rankCategoryGrid === grid) updateRankCategoryGrid() }
            return
        }
        grid.removeAllViews()
        val rowH = (grid.height - dp(18)) / 3
        val iconSize = when {
            rowH >= dp(64) -> dp(42)
            rowH >= dp(52) -> dp(30)
            rowH > 0 -> dp(24)
            else -> dp(if (compactUi) 30 else 42)
        }
        val labelSp = if (iconSize >= dp(42)) 14f else 12f
        currentCategories.take(9).forEachIndexed { index, title ->
            val tile = TextView(this).apply {
                text = title
                textSize = labelSp
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setBackgroundResource(
                    if (index == currentCategoryIndex) R.drawable.ott_bg_rank_item_selected
                    else R.drawable.ott_bg_rank_item_not_selected
                )
                val icon = AppCompatResources.getDrawable(context, rankIconRes(title))?.mutate()
                icon?.setBounds(0, 0, iconSize, iconSize)
                setCompoundDrawables(null, icon, null, null)
                compoundDrawablePadding = dp(1)
                setOnClickListener {
                    if (index == currentCategoryIndex) return@setOnClickListener
                    currentCategoryIndex = index
                    browseMode = "rank"
                    browseParam = rankPlaylistIds.getOrNull(index).orEmpty()
                    browsePage = 0
                    listTitle?.text = title
                    updateRankCategoryGrid()
                    loadBrowsePage()
                }
            }
            installPressFeedback(tile)
            val gridParams = GridLayout.LayoutParams().apply {
                setMargins(dp(3), dp(3), dp(3), dp(3))
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                gridParams.rowSpec = GridLayout.spec(index / 3, 1f)
                gridParams.columnSpec = GridLayout.spec(index % 3, 1f)
                gridParams.width = 0
                gridParams.height = 0
            } else {
                // Android 4.4 的 GridLayout 没有带 weight 的 spec(API 21 引入),
                // 改为按容器尺寸三等分算出每格固定宽高(减掉 3 列各自的左右 margin)。
                gridParams.rowSpec = GridLayout.spec(index / 3)
                gridParams.columnSpec = GridLayout.spec(index % 3)
                gridParams.width = if (grid.width > 0) (grid.width - dp(18)) / 3 else dp(96)
                gridParams.height = if (grid.height > 0) (grid.height - dp(18)) / 3 else dp(96)
            }
            grid.addView(tile, gridParams)
        }
    }

    private fun loadCategoryPlaylists() {
        searchScope = "playlist"
        activeSearchQuery = ""
        setSearchText("")
        currentTabIndex = 2
        showSubPageShell("主页 / 分类")
        setupTabs()
        currentCategories.clear()
        currentCategoryIndex = -1
        updateCategories()
        browseMode = "category_list"
        browseParam = ""
        browsePage = 0
        loadCategoryPlaylistPage("")
    }

    private fun returnToCategoryPlaylists() {
        searchScope = "playlist"
        activeSearchQuery = categoryParentQuery
        setSearchText(categoryParentQuery)
        currentTabIndex = 2
        showSubPageShell("主页 / 分类")
        setupTabs()
        currentCategories.clear()
        currentCategoryIndex = -1
        updateCategories()
        browseMode = "category_list"
        browseParam = categoryParentQuery
        browsePage = categoryParentPage
        loadCategoryPlaylistPage(categoryParentQuery)
    }

    /**
     * 关键词虚拟歌单页(金调"广场舞"同款): 网格展示 1 个聚合歌单卡片,
     * 点击卡片进入该关键词的歌曲聚合列表。
     */
    private fun showKeywordPlaylistPage(keyword: String) {
        if (waitingForCatalog { showKeywordPlaylistPage(keyword) }) return
        searchScope = "none"
        activeSearchQuery = ""
        setSearchText("")
        currentTabIndex = 2
        showSubPageShell("主页 / $keyword")
        setupTabs()
        currentCategories.clear()
        currentCategoryIndex = -1
        updateCategories()
        keyboardArea?.visibility = View.GONE
        rankCategoryGrid?.visibility = View.GONE
        subCategoryScroll?.visibility = View.GONE
        browseMode = "keyword_playlist"
        browseParam = keyword
        browsePage = 0
        browseTotalPages = 1
        browseTotalCount = 1
        val virtualCard = arrayOf<String?>("keyword:$keyword", keyword, null, null)
        visiblePlaylists.clear()
        visiblePlaylists.add(virtualCard)
        songList?.apply {
            dividerHeight = 0
            adapter = PlaylistGridAdapter(this@MainActivity, listOf(virtualCard)) { _ ->
                loadKeywordSongs(keyword)
            }
        }
        updatePageInfo()
    }

    /**
     * 标签组歌单网格页(金调同款): 如"戏曲"组 → 黄梅戏/京剧/粤剧…剧种歌单。
     * 组不存在或为空时回退到按关键词搜索分类歌单, 保证永远有可用落点。
     */
    private fun loadTagGroupPage(groupName: String) {
        if (waitingForCatalog { loadTagGroupPage(groupName) }) return
        if (library.muse.tagGroupPlaylistCount(groupName) <= 0) {
            openCategoryPlaylistByKeyword(groupName)
            return
        }
        searchScope = "none"
        activeSearchQuery = ""
        setSearchText("")
        currentTabIndex = 2
        showSubPageShell("主页 / $groupName")
        setupTabs()
        currentCategories.clear()
        currentCategoryIndex = -1
        updateCategories()
        keyboardArea?.visibility = View.GONE
        rankCategoryGrid?.visibility = View.GONE
        subCategoryScroll?.visibility = View.GONE
        browseMode = "tag_group"
        browseParam = groupName
        val requestVersion = ++browseRequestVersion
        val requestedPage = browsePage
        val pageSize = 12
        io.execute {
            val playlists = library.muse.tagGroupPlaylists(groupName, requestedPage * pageSize, pageSize)
            val total = library.muse.tagGroupPlaylistCount(groupName)
            main.post {
                if (requestVersion != browseRequestVersion || browseMode != "tag_group" || browsePage != requestedPage
                ) return@post
                browseTotalCount = total
                browseTotalPages = (total + pageSize - 1) / pageSize
                visiblePlaylists.clear()
                visiblePlaylists.addAll(playlists)
                songList?.apply {
                    dividerHeight = 0
                    adapter = PlaylistGridAdapter(this@MainActivity, playlists) { playlist ->
                        openCategoryPlaylist(playlist)
                    }
                }
                updatePageInfo()
            }
        }
    }

    /** 按歌名关键词搜索歌曲(金调"广场舞"同款行为): 聚合曲库内全部同名主题歌曲。 */
    private fun loadKeywordSongs(keyword: String) {
        searchScope = "none"
        activeSearchQuery = ""
        setSearchText("")
        currentTabIndex = 9
        showSubPageShell("主页 / $keyword")
        setupTabs()
        currentCategories.clear()
        currentCategoryIndex = -1
        updateCategories()
        keyboardArea?.visibility = View.GONE
        rankCategoryGrid?.visibility = View.GONE
        subCategoryScroll?.visibility = View.GONE
        browseMode = "search"
        browseParam = keyword
        browsePage = 0
        searchLanguage = "全部"
        listTitle?.text = keyword
        loadBrowsePage()
    }

    /**
     * 按关键词打开分类歌单: 命中即直接进入首个歌单的歌曲列表;
     * 未命中(曲库未同步等)则回退到分类列表页, 保证永远有可用落点。
     */
    private fun openCategoryPlaylistByKeyword(keyword: String) {
        if (waitingForCatalog { openCategoryPlaylistByKeyword(keyword) }) return
        io.execute {
            val playlists = library.muse.categoryPlaylists(keyword, 0, 1)
            main.post {
                val first = playlists.firstOrNull()
                if (first == null) loadCategoryPlaylists() else openCategoryPlaylist(first)
            }
        }
    }

    private fun loadCategoryPlaylistPage(query: String = activeSearchQuery) {
        browseMode = "category_list"
        browseParam = query
        val requestVersion = ++browseRequestVersion
        val requestedPage = browsePage
        val requestedQuery = query.trim()
        val pageSize = 12
        io.execute {
            val playlists = library.muse.categoryPlaylists(requestedQuery, requestedPage * pageSize, pageSize)
            val total = library.muse.categoryPlaylistCount(requestedQuery)
            main.post {
                if (requestVersion != browseRequestVersion || browseMode != "category_list" ||
                    browsePage != requestedPage || activeSearchQuery != requestedQuery
                ) return@post
                browseTotalCount = total
                browseTotalPages = (total + pageSize - 1) / pageSize
                visiblePlaylists.clear()
                visiblePlaylists.addAll(playlists)
                songList?.apply {
                    dividerHeight = 0
                    adapter = PlaylistGridAdapter(this@MainActivity, playlists) { playlist ->
                        openCategoryPlaylist(playlist)
                    }
                }
                updatePageInfo()
            }
        }
    }

    private fun openCategoryPlaylist(playlist: Array<String?>) {
        categoryParentPage = browsePage
        categoryParentQuery = activeSearchQuery
        clearSearchForFilterChange()
        showSubPageShell("主页 / 分类 / ${playlist.getOrNull(1).orEmpty()}")
        currentTabIndex = 2
        setupTabs()
        searchScope = "playlist_songs"
        searchContextId = playlist.getOrNull(0).orEmpty()
        currentCategories.clear()
        currentCategoryIndex = -1
        updateCategories()
        browseMode = "playlist_id"
        browseParam = playlist.getOrNull(0).orEmpty()
        browsePage = 0
        loadBrowsePage()
    }

    private fun reloadSources() {
        catalogRevision++
        closePhoneSearches()
        if (isDestroyed || browseMode != "quick" || currentTabIndex != 8) return
        resetQuickSearch()
        browsePage = 0
        loadQuickSearchPage()
    }

    /** 本地扫描完成或官方曲库打开：只把这一个来源重新问一遍，用户正看着的列表不清空。 */
    private fun sourceReady(source: CatalogGroup) {
        catalogRevision++
        closePhoneSearches()
        val session = quickSession ?: return
        session.restart(source)
        if (source == CatalogGroup.OFFICIAL) loadQuickSingers(session)
    }

    private fun showSourceSettings() {
        val drives = catalogs.drives
        catalogs.workers.execute {
            val rows = drives.map { drive ->
                val logged = runCatching { drive.isLoggedIn() }.getOrDefault(false)
                val count = catalogs.index.dirs().count { it.driveId == drive.id }
                val state = when {
                    !logged -> "扫码登录"
                    count > 0 -> "已选 $count 个目录"
                    catalogs.index.dirs().isEmpty() -> "已登录 · 全盘搜索"
                    else -> "已登录 · 未选目录"
                }
                "${drive.name}    $state"
            } + if (catalogs.config.nasUrl.isNullOrEmpty()) "NAS    设置服务地址" else "NAS    修改服务地址"
            main.post {
                if (isDestroyed || isFinishing) return@post
                showSourceList(drives, rows)
            }
        }
    }

    private fun AlertDialog.Builder.sourceChoices(rows: List<String>, select: (Int) -> Unit): AlertDialog.Builder {
        val adapter = tvAdapter().apply { rows.forEach { add(it) } }
        return setAdapter(adapter) { _, position -> select(position) }
    }

    private fun showSourceList(drives: List<PanDrive>, rows: List<String>) {
        tvDialog().setTitle("网盘与 NAS")
            .sourceChoices(rows) { index ->
                if (index == drives.size) {
                    val input = android.widget.EditText(this).apply {
                        setTextColor(glass.skin.text)
                        setHintTextColor(glass.skin.muted)
                        backgroundTintList = ColorStateList.valueOf(glass.skin.accent)
                        hint = "http://192.168.1.20:8000"
                        setSingleLine()
                        setText(catalogs.config.nasUrl.orEmpty())
                    }
                    tvDialog().setTitle("NAS 服务地址").setView(input)
                        .setNegativeButton("取消", null)
                        .setNeutralButton("断开") { _, _ -> catalogs.config.nasUrl = null; reloadSources() }
                        .setPositiveButton("保存") { _, _ ->
                            when (val v = ServerConfig.checkNasUrl(input.text.toString().trim())) {
                                is ServerConfig.Validation.Bad -> toast(v.reason)
                                is ServerConfig.Validation.Ok -> { catalogs.config.nasUrl = v.url; reloadSources() }
                            }
                        }.showForTv { input.requestFocus() }
                } else {
                    val drive = drives[index]
                    catalogs.workers.execute {
                        val logged = runCatching { drive.isLoggedIn() }.getOrDefault(false)
                        main.post {
                            if (isDestroyed || isFinishing) return@post
                            if (!logged) showDriveLogin(drive)
                            else tvDialog().setTitle(drive.name)
                                .sourceChoices(listOf("歌曲目录", "重新登录")) { i ->
                                    if (i == 0) showSongDirs(drive) else showDriveLogin(drive)
                                }
                                .setNeutralButton("退出登录") { _, _ ->
                                    catalogs.workers.execute {
                                        runCatching { drive.logout() }
                                        main.post { reloadSources() }
                                    }
                                }.setNegativeButton("取消", null).showForTv()
                        }
                    }
                }
            }.setNegativeButton("关闭", null).showForTv(preferredButton = 0)
    }

    private fun showSongDirs(drive: PanDrive) {
        val index = catalogs.index
        val dirs = index.dirs().filter { it.driveId == drive.id }
        val actions = if (dirs.isEmpty()) listOf("＋ 添加歌曲目录")
            else listOf("查看已收录歌曲  ·  ${dirs.sumOf { index.count(it) }} 首", "＋ 添加歌曲目录")
        val rows = actions + dirs.map { "移除  ·  ${it.path}  (${index.count(it)} 首)" }
        val status = when {
            index.dirs().isEmpty() -> "当前为全盘搜索"
            index.scanning -> "扫描中，已发现 ${index.progress().scanned} 首"
            index.lastScanFailed -> "扫描失败，请重试"
            index.stats().truncated -> "部分文件未收录，请缩小目录范围"
            else -> "扫码点歌和电视共用"
        }
        tvDialog().setTitle("${drive.name} · $status")
            .sourceChoices(rows) { i ->
                val dir = dirs.getOrNull(i - actions.size)
                if (i == 0 && dirs.isNotEmpty()) showQuickSearchPage()
                else if (dir == null) pickSongDir(drive, emptyList())
                else tvDialog().setTitle("移出歌曲目录？")
                    .setMessage(if (index.dirs().size == 1) "${dir.path}\n移除最后一个目录后，电视和手机将恢复搜索全部已登录网盘。"
                        else "${dir.path}\n只移除搜索结果，网盘文件会保留。")
                    .setPositiveButton("移除") { _, _ ->
                        index.removeDir(dir)
                        reloadSources()
                        showSongDirs(drive)
                    }.setNegativeButton("取消", null).showForTv()
            }
            .setNeutralButton("重新扫描") { _, _ -> scanSongDirs() }
            .setNegativeButton("关闭", null).showForTv()
    }

    private fun scanSongDirs() {
        val index = catalogs.index
        if (index.dirs().isEmpty()) { toast("请先添加歌曲目录"); return }
        index.scan()
        reloadSources()
        toast("正在扫描已选目录")
        fun refreshAfterScan() {
            if (isDestroyed || isFinishing) return
            if (index.scanning) main.postDelayed({ refreshAfterScan() }, 800)
            else {
                reloadSources()
                toast(if (index.lastScanFailed) "扫描失败，请检查网盘登录和网络" else "已收录 ${index.stats().total} 首网盘歌曲")
            }
        }
        refreshAfterScan()
    }

    private fun pickSongDir(drive: PanDrive, parents: List<PanSongDir>) {
        val dir = parents.lastOrNull() ?: PanSongDir(drive.id, if (drive.id == PanShare.BAIDU) "/" else "0", "/")
        val loading = tvDialog().setTitle("正在读取 ${dir.path}")
            .setNegativeButton("取消", null).showForTv()
        catalogs.workers.execute {
            val result = runCatching { drive.listDir(dir.dirId) }
            main.post {
                if (!loading.isShowing || isDestroyed || isFinishing) return@post
                loading.dismiss()
                val listing = result.getOrElse { toast("目录读取失败，请检查登录和网络"); return@post }
                val children = listing.filter { it.isDir }
                val rows = listOf("选择当前目录（含子目录）") + children.map { "进入  ${it.name}" }
                tvDialog().setTitle("${drive.name}  ${dir.path}")
                    .sourceChoices(rows) { i ->
                        if (i == 0) {
                            tvDialog().setTitle("加入歌曲目录？")
                                .setMessage("${dir.path}\n电视和扫码点歌将只搜索已选目录及子目录。未选目录的网盘也将停止全盘搜索。")
                                .setPositiveButton("加入") { _, _ ->
                                    when (catalogs.index.addDir(dir).result) {
                                        PanSongIndex.AddResult.ADDED -> scanSongDirs()
                                        PanSongIndex.AddResult.DUPLICATE -> toast("已选择该目录")
                                        PanSongIndex.AddResult.CONTAINED -> toast("已选择上级目录")
                                    }
                                }.setNegativeButton("取消", null).showForTv(DialogInterface.BUTTON_POSITIVE)
                        } else {
                            val child = children[i - 1]
                            val path = PanSongIndex.join(dir.path, child.name)
                            val id = if (drive.id == PanShare.BAIDU) child.path.ifEmpty { path } else child.id
                            pickSongDir(drive, parents + PanSongDir(drive.id, id, path))
                        }
                    }
                    .setNegativeButton(if (parents.isEmpty()) "返回" else "上一级") { _, _ ->
                        if (parents.isEmpty()) showSongDirs(drive) else pickSongDir(drive, parents.dropLast(1))
                    }.showForTv()
            }
        }
    }

    private fun showDriveLogin(drive: PanDrive) {
        val image = ImageView(this).apply {
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setBackgroundResource(R.drawable.bg_qr_card)
            visibility = View.INVISIBLE
        }
        val side = min(dp(260), resources.displayMetrics.heightPixels / 2)
        val panel = FrameLayout(this).apply {
            addView(image, FrameLayout.LayoutParams(side, side, Gravity.CENTER))
        }
        val dialog = tvDialog().setTitle("正在获取${drive.name}二维码…").setView(panel)
            .setNeutralButton("刷新二维码") { _, _ -> showDriveLogin(drive) }
            .setNegativeButton("取消", null).showForTv()
        fun alive() = dialog.isShowing && !isDestroyed && !isFinishing
        catalogs.workers.execute {
            val result = runCatching { drive.startQr() }
            main.post {
                if (!alive()) return@post
                val session = result.getOrNull()
                val bitmap = session?.qrPng?.let { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size) }
                    ?: session?.qrText?.let { qrBitmap(it, dp(220)) }
                if (session == null || bitmap == null) {
                    dialog.setTitle("获取失败，请检查网络并刷新二维码")
                    return@post
                }
                image.setImageBitmap(bitmap)
                image.visibility = View.VISIBLE
                dialog.setTitle("请用${drive.name}扫码")
                PanQrPoller(drive, session, { ms, block -> main.postDelayed(block, ms) },
                    { catalogs.workers.execute(it) }, { main.post(it) }, ::alive) { event ->
                    when (event) {
                        is PanQrPoller.Event.Status -> when (event.status) {
                            QrStatus.CONFIRMED -> { dialog.dismiss(); reloadSources(); showSongDirs(drive) }
                            QrStatus.EXPIRED -> {
                                image.visibility = View.INVISIBLE
                                dialog.setTitle("二维码已过期，请刷新")
                            }
                            QrStatus.SCANNED -> dialog.setTitle("请在手机上确认登录")
                            QrStatus.WAITING -> Unit
                        }
                        is PanQrPoller.Event.Failed -> dialog.setTitle("登录失败，请重试")
                        is PanQrPoller.Event.Retrying -> dialog.setTitle("网络不稳定，正在重试")
                    }
                }.start()
            }
        }
    }

    private val catalogDelegate = lazy { CatalogSources(applicationContext) }
    private val catalogs by catalogDelegate
    private data class SearchPage(
        val songs: List<Song> = emptyList(),
        val total: Int = songs.size,
        val message: String = "没有匹配歌曲",
        /** 合并列表里要告诉用户的状况。没登录、没配置不算，不用的来源不该一直占着字。 */
        val note: String = "",
    )
    private var quickSession: SearchSession? = null
    private var quickView: SearchSession.View? = null
    /** 与 visibleSongs 一一对应的合并行。 */
    private val quickRows = ArrayList<MergedSong>()
    private var quickSingers: List<Array<String?>> = emptyList()
    private var quickSignature = ""
    private var quickStates: List<SongRowState> = emptyList()
    private var quickStartedAt = 0L
    private var quickFocusSerial = -1
    private val quickHeader by lazy { findViewById<View>(R.id.quick_header) }

    private fun resetQuickSearch() {
        browseRequestVersion++
        quickSession?.close()
        quickSession = null
        quickView = null
        quickSingers = emptyList()
        quickSignature = ""
    }

    /** 新开一次合并搜索，电视和手机都走这里。 */
    private fun newSearch(
        keyword: String, singerOnly: Boolean = false, singer: SingerSelection? = null,
        onChange: (SearchSession) -> Unit = {},
    ) = SearchSession(
        keyword, CatalogGroup.entries, { ZhConvert.toSimplified(this, it) },
        submit = { source, task ->
            (if (source == CatalogGroup.OFFICIAL || source == CatalogGroup.LOCAL) io else catalogs.workers).execute(task)
        },
        fetch = { source, offset, size -> fetchSource(source, keyword, offset, size, singerOnly, singer) },
        onChange = onChange,
    )

    private fun fetchSource(
        source: CatalogGroup, keyword: String, offset: Int, size: Int, singerOnly: Boolean, singer: SingerSelection?,
    ): SourceBatch {
        val page = try {
            searchCatalog(source, keyword, offset, size, singerOnly, singer = singer, counted = false)
        } catch (e: PanException) {
            if (!e.isAuth) throw e
            return SourceBatch(emptyList(), 0, false, "${source.label}要重新登录")
        }
        val versions = page.songs.map { song ->
            // 下载过的官方歌就是本地能播的歌，不等本地来源回来。
            val local = source == CatalogGroup.OFFICIAL && hasPlayableLocalFile(song)
            SongVersion(song, if (local) CatalogGroup.LOCAL else source)
        }
        // 官方不数总数：取满一批就当后面还有。
        val hasMore = if (page.total < 0) page.songs.size >= size else offset + size < page.total
        return SourceBatch(versions, size, hasMore, page.note)
    }

    // 旧版扫码页按单个来源查询，合并搜索也从这里取每个来源的一批。
    private fun searchCatalog(
        source: CatalogGroup, keyword: String, offset: Int, size: Int,
        singerOnly: Boolean = false, singer: SingerSelection? = null, counted: Boolean = true,
    ): SearchPage {
        val q = ZhConvert.toSimplified(this, keyword)
        fun matches(text: String) = ZhConvert.containsLoose(this, text, keyword, q)
        val words = SearchWords(keyword) { ZhConvert.toSimplified(this, it) }
        val artist = singer?.name.orEmpty()
        val simplifiedArtist = ZhConvert.toSimplified(this, artist)
        fun byArtist(name: String) = singer == null || ZhConvert.containsLoose(this, name, artist, simplifiedArtist)
        return when (source) {
            CatalogGroup.OFFICIAL -> {
                val db = library.muse
                if (!db.isAvailable()) return SearchPage(message = "官方曲库未就绪", note = "官方曲库未就绪")
                fun total(count: () -> Int) = if (counted) count() else -1
                when {
                    singer != null -> SearchPage(db.searchSongsBySinger(singer.id, q, offset, size),
                        total { db.countSearchSongsBySinger(singer.id, q) })
                    q.isEmpty() -> SearchPage(db.hotSongs(offset, size), total(db::songCount))
                    singerOnly -> SearchPage(db.searchSongsBySingerKeyword(q, offset, size),
                        total { db.searchSongsBySingerKeywordCount(q) })
                    else -> {
                        val wordsLimit = 60
                        val songs = db.searchSongs(q, offset, size)
                        if (counted || !words.active) SearchPage(songs, total { db.searchSongCount(q) })
                        // 官方不数总数，取满一批就当后面还有。歌名加歌手的结果随第一批一起给，后面翻页的只剩歌名匹配。
                        else SearchPage(if (offset > 0) songs else (songs + db.searchSongsByWords(q, wordsLimit)).distinctBy { it.dbId },
                            if (songs.size >= size) offset + size + 1 else offset + songs.size)
                    }
                }
            }
            CatalogGroup.LOCAL -> {
                val songs = localMatches(keyword, "全部", library.allSongs(), cleanInvalid = false, singerOnly = singerOnly)
                    .filter { isVisibleSong(it) && byArtist(it.singer.orEmpty()) }
                SearchPage(songs.drop(offset).take(size), songs.size)
            }
            CatalogGroup.BAIDU, CatalogGroup.QUARK -> {
                val drive = catalogs.drives.first { it.id == source.key }
                val index = catalogs.index
                when {
                    !drive.isLoggedIn() -> SearchPage(message = "请在电视首页「网盘与 NAS」登录${drive.name}")
                    q.isEmpty() && singer == null && index.dirs().isEmpty() -> SearchPage(message = "输入歌名或歌手，搜索${drive.name}")
                    index.dirs().isEmpty() -> {
                        val found = drive.searchMine(singer?.name ?: keyword).mapNotNull { CatalogSongs.disk(drive.id, it) }.toMutableList()
                        // 网盘自己不一定支持几个词一起搜：再拿最长的一两个词去搜，回来自己核对。
                        if (words.active && singer == null && !singerOnly) words.raw.sortedByDescending { it.length }.take(2).firstOrNull { word ->
                            val more = drive.searchMine(word).mapNotNull { CatalogSongs.disk(drive.id, it) }.filter(words::match)
                            found.addAll(more)
                            more.isNotEmpty()
                        }
                        val songs = found
                            .distinctBy { it.id }.filter { song ->
                                byArtist(song.singer.orEmpty()) && (!singerOnly || matches(song.singer.orEmpty())) &&
                                    (singer == null || q.isEmpty() || matches(song.title.orEmpty()) ||
                                        com.kalaktv.tv.pan.PinyinInitials.of(song.title.orEmpty()).contains(q, true))
                            }
                        if (index.dirs().isNotEmpty() || !drive.isLoggedIn()) SearchPage(message = "搜索范围已更改，请重新搜索")
                        else SearchPage(songs.drop(offset).take(size), songs.size)
                    }
                    index.dirs().none { it.driveId == drive.id } -> SearchPage(message = "此网盘没有已选歌曲目录")
                    !index.loaded -> SearchPage(message = "正在加载歌曲目录，请稍后重试", note = "${source.label}目录加载中")
                    else -> {
                        val (hits, total) = index.search(q, offset + size, drive.id, singerOnly,
                            browse = true, artistFilter = if (singer == null) null else ::byArtist, matchesText = ::matches,
                            matchesSong = if (words.active && !singerOnly) words::matchIndexed else null)
                        val songs = hits.drop(offset).mapNotNull { CatalogSongs.disk(it.driveId, it.toEntry()) }
                        SearchPage(songs, total, message = when {
                            index.scanning -> "正在扫描歌曲目录，请稍后重试"
                            index.lastScanFailed -> "扫描失败，请在电视上重新扫描"
                            else -> "没有匹配歌曲"
                        }, note = when {
                            index.scanning -> "${source.label}目录扫描中"
                            index.lastScanFailed -> "${source.label}目录扫描失败"
                            else -> ""
                        })
                    }
                }
            }
            CatalogGroup.NAS -> {
                val base = catalogs.config.nasUrl ?: return SearchPage(message = "请在电视首页「网盘与 NAS」填写地址")
                val response = catalogs.api.callBlocking("GET", "/api/library/search",
                    mutableMapOf<String, Any>("q" to q, "status" to "ready", "limit" to size, "offset" to offset)
                        .apply { if (singer != null) put("artist", artist) }, null, base)
                val body = response.json
                if (!response.ok || body == null) error("NAS unavailable")
                val items = body.getJSONArray("items")
                val songs = (0 until items.length()).mapNotNull { CatalogSongs.nas(items.getJSONObject(it), base) }
                // 服务端会自己把几个词分开搜；没找到（比如旧版服务端）就拿最长的一个词去要一百首，回来再核对。
                if (songs.isEmpty() && offset == 0 && words.active && singer == null && !counted) {
                    val word = words.raw.maxBy { it.length }
                    val again = catalogs.api.callBlocking("GET", "/api/library/search",
                        mapOf<String, Any>("q" to word, "status" to "ready", "limit" to 100, "offset" to 0), null, base)
                    val more = again.json?.takeIf { again.ok }?.getJSONArray("items") ?: return SearchPage()
                    return SearchPage((0 until more.length()).mapNotNull { CatalogSongs.nas(more.getJSONObject(it), base) }.filter(words::match))
                }
                SearchPage(songs, body.optInt("total", songs.size))
            }
        }
    }

    private fun loadQuickSearchPage(query: String = activeSearchQuery) {
        browseMode = "quick"
        browseParam = query
        val session = quickSession ?: newSearch(query.trim(), singer = quickSinger) { changed ->
            main.post { if (changed === quickSession) renderQuickResults() }
        }.also {
            quickSession = it
            quickStartedAt = android.os.SystemClock.uptimeMillis()
            loadQuickSingers(it)
            main.postDelayed({ if (it === quickSession) updateQuickHeader() }, QUICK_NOTICE_DELAY_MS)
        }
        // 多要一页，翻页时不用等。
        session.want((browsePage + 2) * MuseDatabase.PAGE_SIZE)
        renderQuickResults()
    }

    /** 官方曲库里对得上的歌手，显示在第一页顶上。单独查，不等歌曲。 */
    private fun loadQuickSingers(session: SearchSession) {
        if (quickSinger != null) return
        io.execute {
            if (!library.muse.isAvailable()) return@execute
            val q = ZhConvert.toSimplified(this, session.query)
            val singers = library.muse.searchSingers(q, "", "", 0, 4)
            main.post {
                if (session !== quickSession) return@post
                quickSingers = singers
                renderQuickResults()
            }
        }
    }

    private fun renderQuickResults() {
        val session = quickSession ?: return
        val from = browsePage * MuseDatabase.PAGE_SIZE
        val view = session.view(from, from + MuseDatabase.PAGE_SIZE)
        quickView = view
        // 歌手行会把下面的歌整体推下去：焦点已经在歌曲上时先不加，等焦点离开列表再补。
        val singers = if (browsePage > 0 || visibleSingers.isEmpty() && songList?.hasFocus() == true && quickRows.isNotEmpty())
            emptyList() else quickSingers
        val signature = "$from\n${singers.joinToString(",") { it[0].orEmpty() }}\n" + view.rows.joinToString("\n") { it.signature }
        if (view.rows.isEmpty() && singers.isEmpty()) {
            quickSignature = signature
            quickRows.clear()
            visibleSongs.clear()
            visibleSingers.clear()
            modernSongAdapter = null
            val text = when {
                !view.complete -> "正在找…"
                session.query.isEmpty() -> "输入歌名、歌手或拼音首字母"
                else -> "没有找到“${session.query}”"
            }
            val shown = songList?.adapter as? ArrayAdapter<*>
            if (shown?.count != 1 || shown.getItem(0) != text) songList?.adapter = tvAdapter().apply { add(text) }
        } else if (signature != quickSignature) {
            // 慢来源没有改动这一页时不重画，焦点自然不受影响。
            quickSignature = signature
            if (singers.size != visibleSingers.size || singers.indices.any { singers[it][0] != visibleSingers[it]?.get(0) }) {
                modernSongAdapter = null
            }
            quickRows.clear()
            quickRows.addAll(view.rows)
            visibleSongs.clear()
            visibleSongs.addAll(view.rows.map { it.default.song })
            visibleSingers.clear()
            visibleSingers.addAll(singers)
            quickStates = quickRows.map(::mergedRowState)
            renderSongList()
        }
        if (quickFocusSerial >= 0 && view.rows.isNotEmpty()) {
            val serial = quickFocusSerial
            quickFocusSerial = -1
            songList?.post {
                if (serial != focusRestoreSerial || session !== quickSession) return@post
                quickRows.firstOrNull()?.let { findViewByFocusMarker(songList!!, SongListAdapter.FOCUS_PREFIX + it.key) }
                    ?.requestFocusFromTouch()
            }
        }
        updateQuickHeader()
        updatePageInfo()
    }

    private fun updateQuickHeader() {
        val view = quickView ?: return
        val early = view.searching && android.os.SystemClock.uptimeMillis() - quickStartedAt < QUICK_NOTICE_DELAY_MS
        findViewById<TextView>(R.id.quick_notice).text =
            if (early || view.notice.isEmpty()) "同歌合并 · 本地优先" else view.notice
        findViewById<View>(R.id.quick_hint).visibility =
            if (view.rows.any { it.versions.size > 1 }) View.VISIBLE else View.INVISIBLE
    }

    /** 这一行任一版本的状态都算这一行的。 */
    private fun mergedRowState(row: MergedSong) = SongRowState(
        current = row.versions.any { it.song == currentSong },
        queued = row.versions.any { it.song in orderQueue.orEmpty() },
        downloading = row.versions.any { !it.song.isStream && isDownloading(it.song) },
    )

    /** 切歌、手机点歌、删歌、下载结束都会改变“播放中 / 已点 / 下载中”，变了才重画。 */
    private fun refreshQuickStates() {
        if (browseMode != "quick" || quickRows.isEmpty()) return
        val states = quickRows.map(::mergedRowState)
        if (states == quickStates) return
        quickStates = states
        renderSongList()
    }

    private fun orderMerged(row: MergedSong) {
        if (row.versions.any { it.song in orderQueue.orEmpty() }) toast("已在列表中: ${row.default.song.title}")
        else handleSongPrimary(row.default.song)
    }

    private fun orderVersion(version: SongVersion) {
        val twin = orderQueue.orEmpty().firstOrNull { it == version.song && stableId(it) != version.id }
        // 队列按歌名和歌手认本机与官方的同一首，两个不能同时排。
        if (twin != null) toast("这首的另一个版本已在已点里，删掉后再点")
        else handleSongPrimary(version.song)
    }

    private fun showVersions(row: MergedSong) {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(24), dp(28), dp(24))
        }
        val song = row.default.song
        panel.addView(label("${song.title.orEmpty()}　${song.singer.orEmpty()}", 24, glass.skin.text).apply {
            setPadding(0, 0, 0, dp(6))
            setTypeface(Typeface.DEFAULT_BOLD)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        })
        panel.addView(label("选择本次播放的版本", 17, glass.skin.muted).apply { setPadding(0, 0, 0, dp(8)) })
        lateinit var dialog: AlertDialog
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        row.versions.forEach { version ->
            val item = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), 0, dp(14), 0)
                isFocusable = true
                isClickable = true
                addView(label(version.source.label, 21, Color.WHITE).apply {
                    setPadding(0, 0, 0, 0)
                    setTypeface(Typeface.DEFAULT_BOLD)
                }, LinearLayout.LayoutParams(-2, -1))
                addView(label(row.detail(version), 21, Color.WHITE).apply {
                    setPadding(dp(18), 0, dp(12), 0)
                    setTypeface(Typeface.DEFAULT_BOLD)
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                }, LinearLayout.LayoutParams(0, -1, 1f))
                // 队列把本机与官方的同一首当成相等，这里要按编号认准到底点的是哪个版本。
                val state = SongRowState(
                    current = currentSong?.let(::stableId) == version.id,
                    queued = orderQueue.orEmpty().any { stableId(it) == version.id },
                    downloading = !version.song.isStream && isDownloading(version.song),
                )
                addView(label(state.actionText(), 18, Color.WHITE).apply { setPadding(0, 0, 0, 0) },
                    LinearLayout.LayoutParams(-2, -1))
                setOnClickListener { dialog.dismiss(); orderVersion(version) }
                glass.card(this)
            }
            list.addView(item, LinearLayout.LayoutParams(-1, dp(52)).apply { bottomMargin = dp(6) })
        }
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(list)
        }
        // 最多露出五行，更多的在里面滚动。
        val height = dp(58) * row.versions.size.coerceAtMost(5)
        panel.addView(scroll, LinearLayout.LayoutParams(-1, height))
        panel.addView(label("返回", 18, glass.skin.text).apply {
            gravity = Gravity.CENTER
            isFocusable = true
            isClickable = true
            setOnClickListener { dialog.dismiss() }
            glass.action(this, corner = 18)
        }, LinearLayout.LayoutParams(dp(64), dp(36)))
        dialog = tvDialog().setView(panel).create()
        dialog.showForTv(afterShow = {
            dialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.47f).toInt(), -2)
            list.getChildAt(0)?.requestFocusFromTouch()
        })
    }

    /**
     * 加载语种列表
     */
    private fun loadLanguages() {
        currentTabIndex = 2
        showSubPageShell("主页 / 语种")
        setupTabs()
        listTitle!!.setText("语种点歌")
        if (library.muse.isAvailable()) {
            currentCategories.clear()
            currentCategories.addAll(library.muse.languages())
            currentCategoryIndex = 0
            updateCategories()
            if (!currentCategories.isEmpty()) {
                browseMode = "language"
                browseParam = currentCategories.get(0)
                browsePage = 0
                loadBrowsePage()
            }
        }
    }

    /**
     * 加载字数分类
     */
    private fun loadWordCounts() {
        currentTabIndex = 3
        showSubPageShell("主页 / 字数")
        setupTabs()
        listTitle!!.setText("字数点歌")
        currentCategories.clear()
        currentCategories.add("2字")
        currentCategories.add("3字")
        currentCategories.add("4字")
        currentCategories.add("5字")
        currentCategories.add("6字")
        currentCategories.add("7字以上")
        currentCategoryIndex = 0
        updateCategories()
        browseMode = "wordcount"
        browseParam = "4" // 默认显示4字歌曲
        browsePage = 0
        loadBrowsePage()
    }

    /**
     * 加载歌手列表
     */
    private fun loadSingers() {
        searchScope = "singer"
        activeSearchQuery = ""
        setSearchText("")
        currentTabIndex = 1
        showSubPageShell("主页 / 歌星")
        setupTabs()
        listTitle!!.setText("歌星点歌")
        currentCategories.clear()
        currentCategories.add("全部")
        currentCategories.add("大陆男")
        currentCategories.add("大陆女")
        currentCategories.add("港台男")
        currentCategories.add("港台女")
        currentCategories.add("中国组合")
        currentCategories.add("外国组合")
        currentCategoryIndex = 0
        updateCategories()
        browsePage = 0
        loadSingerList("全部")
    }

    private fun loadSingerList(type: String?, query: String = activeSearchQuery) {
        browseMode = "singer_list"
        browseParam = type
        if (waitingForCatalog { loadSingerList(type, query) }) return
        val requestVersion = ++browseRequestVersion
        val requestedPage = browsePage
        val requestedType = type.orEmpty()
        val requestedQuery = query.trim()
        val pageSize = 8
        val offset = requestedPage * pageSize
        val (areaFilter, typeFilter) = singerFilter(type)
        io.execute(Runnable {
            val singers: MutableList<Array<String?>> = if (requestedQuery.isEmpty()) {
                library.muse.singers(areaFilter, typeFilter, offset, pageSize)
            } else {
                library.muse.searchSingers(requestedQuery, areaFilter, typeFilter, offset, pageSize)
            }
            val total = if (requestedQuery.isEmpty()) {
                library.muse.singerCount(areaFilter, typeFilter)
            } else {
                library.muse.searchSingerCount(requestedQuery, areaFilter, typeFilter)
            }
            main.post(Runnable {
                if (requestVersion != browseRequestVersion || browseMode != "singer_list" ||
                    browseParam.orEmpty() != requestedType || browsePage != requestedPage ||
                    activeSearchQuery != requestedQuery
                ) return@Runnable
                browseTotalCount = total
                browseTotalPages = (total + pageSize - 1) / pageSize
                visibleSingers.clear()
                visibleSingers.addAll(singers)
                songList!!.dividerHeight = 0
                songList!!.adapter = SingerGridAdapter(this, singers) { singer ->
                    loadSingerSongs(singer.getOrNull(0), singer.getOrNull(1))
                }
                updatePageInfo()
            })
        })
    }

    private fun singerFilter(category: String?): Pair<String, String> = when (category) {
        "大陆男" -> "大陆" to "男"
        "大陆女" -> "大陆" to "女"
        "港台男" -> "港台" to "男"
        "港台女" -> "港台" to "女"
        "中国组合" -> "中国" to "组合"
        "外国组合" -> "外国" to "组合"
        else -> "" to ""
    }

    private fun loadSingerSongs(singerId: String?, singerName: String?) {
        if (singerId.isNullOrBlank() || singerName.isNullOrBlank()) return
        showQuickSearchPage("歌星 / $singerName", singer = SingerSelection(singerId, singerName))
    }

    /**
     * 加载收藏歌曲
     */
    /**
     * 加载歌单
     */
    private fun loadPlaylists() {
        showSubPageShell("主页 / 歌单")
        listTitle!!.setText("我的歌单")
        currentCategories.clear()
        // 获取歌单列表(从数据库 playlists 表)
        val playlistData: MutableList<Array<String?>> = library.muse.playlists(0, 100)
        if (playlistData.isEmpty()) {
            currentCategories.add("暂无歌单")
        } else {
            for (p in playlistData) {
                currentCategories.add(p[1].orEmpty()) // p[1] 是歌单名称
            }
        }
        currentCategoryIndex = 0
        updateCategories()
        if (!currentCategories.isEmpty() && currentCategories.get(0) != "暂无歌单") {
            browseMode = "playlist"
            browseParam = currentCategories.get(0)
            browsePage = 0
            loadBrowsePage()
        }
    }

    /**
     * 加载已点歌曲列表 (Tab 4)
     */
    private fun loadOrderedList() {
        currentTabIndex = 4
        showSubPageShell("主页 / 已点")
        setupTabs()
        if (keyboardArea != null) keyboardArea!!.setVisibility(View.GONE)
        listTitle!!.setText("已点歌曲 (" + orderQueue!!.size + ")")
        currentCategories.clear()
        currentCategoryIndex = 0
        browseMode = "ordered"
        browseParam = ""
        browsePage = 0
        // 直接更新歌曲列表
        visibleSongs.clear()
        visibleSongs.addAll(orderQueue)
        updateCategories()
        renderSongList()
        updateOrderBadge()
    }

    /**
     * 加载下载列表 (Tab 5)
     */
    private fun loadDownloadedList() {
        currentTabIndex = 6
        showSubPageShell("主页 / 下载")
        setupTabs()
        listTitle!!.setText("下载管理")
        currentCategories.clear()
        currentCategoryIndex = 0
        browseMode = "downloads"
        browseParam = ""
        browsePage = 0
        // The original download page is a task queue. Completed files move to the local-song page.
        visibleSongs.clear()
        for (task in downloads) {
            visibleSongs.add(task.song)
        }
        if (visibleSongs.isEmpty()) {
            toast("暂无下载任务")
        }
        updateCategories()
        renderSongList()
    }

    private fun loadLocalCatalogPage() {
        browseMode = "local"
        val language = searchLanguage.ifEmpty { browseParam.orEmpty() }
        val query = activeSearchQuery.trim().uppercase(Locale.ROOT)
        val requestedPage = browsePage
        val requestVersion = ++browseRequestVersion
        val pageSize = MuseDatabase.PAGE_SIZE
        io.execute {
            val filtered = localMatches(query, language, downloads.map { it.song } + library.allSongs())
            val from = (requestedPage * pageSize).coerceAtMost(filtered.size)
            val page = filtered.drop(from).take(pageSize)
            main.post {
                if (requestVersion != browseRequestVersion || browseMode != "local" ||
                    browsePage != requestedPage || activeSearchQuery.uppercase(Locale.ROOT) != query ||
                    searchLanguage != language
                ) return@post
                browseTotalCount = filtered.size
                browseTotalPages = (filtered.size + pageSize - 1) / pageSize
                visibleSongs.clear()
                visibleSongs.addAll(page)
                renderSongList()
                updatePageInfo()
            }
        }
    }

    /**
     * 加载已唱历史 (Tab 5)
     */
    private fun loadSangHistory() {
        currentTabIndex = 5
        showSubPageShell("主页 / 已唱")
        setupTabs()
        if (keyboardArea != null) keyboardArea!!.setVisibility(View.GONE)
        listTitle!!.setText("已唱历史 (" + sangHistory.size + ")")
        currentCategories.clear()
        currentCategoryIndex = 0
        browseMode = "sang"
        browseParam = ""
        browsePage = 0
        visibleSongs.clear()
        visibleSongs.addAll(sangHistory)
        updateCategories()
        renderSongList()
    }

    /**
     * 加载收藏列表 (Tab 7) - 从 KtvStore 收藏和数据库查询
     */
    private fun loadFavorites() {
        currentTabIndex = 7
        showSubPageShell("主页 / 收藏")
        setupTabs()
        listTitle!!.setText("我的收藏")
        currentCategories.clear()
        currentCategoryIndex = 0
        browseMode = "favorites"
        browseParam = ""
        browsePage = 0
        visibleSongs.clear()
        if (waitingForCatalog { loadFavorites() }) return
        // 从数据库查询收藏歌曲
        io.execute(Runnable {
            val result: MutableList<Song> = ArrayList<Song>()
            for (songId in store.favoriteIds) {
                val song = library.muse.songById(songId)
                    ?: library.allSongs().firstOrNull { stableId(it) == songId }
                if (song != null) result.add(song)
            }
            main.post(Runnable {
                visibleSongs.clear()
                visibleSongs.addAll(result)
                updateCategories()
                renderSongList()
                if (visibleSongs.isEmpty()) toast("暂无收藏，长按歌曲可收藏")
            })
        })
    }

    /**
     * 显示设置对话框 (旧版 Tab 8, 现已改为弹窗)
     */
    private fun showSettingsPage(requestInitialFocus: Boolean = true) {
        currentTabIndex = 8
        showSubPageShell("主页 / 设置")
        browseMode = "settings"
        visibleSongs.clear()
        currentCategories.clear()
        updateCategories()
        if (keyboardArea != null) keyboardArea!!.setVisibility(View.GONE)
        if (tabContainer != null) tabContainer!!.setVisibility(View.GONE)
        if (subCategoryScroll != null) subCategoryScroll!!.setVisibility(View.GONE)
        if (paginationBar != null) paginationBar!!.setVisibility(View.GONE)
        browsePagination?.visibility = View.GONE

        val entries = listOf(
            SettingsEntry(R.drawable.ott_ic_wifi_setting, "网盘与 NAS", "百度网盘、夸克网盘、歌曲目录和 NAS 服务地址", "管理") { showSourceSettings() },
            SettingsEntry(R.drawable.ott_ic_data_setting, "数据设置", "数据库、歌曲下载、歌曲文件相关设置") { showSettingsSection(1) },
            SettingsEntry(R.drawable.ott_ic_play, "播放设置", "播放器、视频窗口相关设置") { showSettingsSection(2) },
            SettingsEntry(
                R.drawable.ott_ic_data_upgrade,
                "应用更新",
                "当前版本 ${BuildConfig.VERSION_NAME}，更新来源：GitHub Release",
                "检查更新",
            ) { checkAppUpdate(true) },
            SettingsEntry(R.drawable.ott_ic_about_us, "报告问题", "用手机扫码，看过内容再提交到 GitHub", "打开") { showProblemReportDialog() },
            SettingsEntry(R.drawable.ott_ic_about_us, "关于", actionText = "查看") { showAboutDialog() },
        )
        activeSettingsEntries = entries
        songList!!.setDivider(ColorDrawable(Color.TRANSPARENT))
        songList!!.setDividerHeight(dp(12))
        songList!!.setBackgroundColor(Color.TRANSPARENT)
        val settingsAdapter = SettingsListAdapter(this, entries, R.id.btn_back)
        songList!!.adapter = settingsAdapter
        btnBack?.nextFocusDownId = settingsAdapter.firstActionId
        if (requestInitialFocus) settingsAdapter.requestInitialFocus(songList!!)
    }

    private fun openSettingsItem(position: Int) {
        activeSettingsEntries.getOrNull(position)?.action?.invoke()
    }

    private fun showSettingsSection(section: Int, requestInitialFocus: Boolean = true) {
        val names = arrayOf("网络设置", "数据设置", "播放设置", "声音设置", "界面设置")
        currentTabIndex = 8
        showSubPageShell("主页 / 设置 / ${names[section]}")
        browseMode = "settings_section"
        currentCategories.clear()
        updateCategories()
        keyboardArea?.visibility = View.GONE
        tabContainer?.visibility = View.GONE
        browsePagination?.visibility = View.GONE
        val entries = when (section) {
            0 -> listOf(
                SettingsEntry(R.drawable.ott_ic_wifi_setting, "无线网络") {
                    runCatching { startActivity(Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)) }
                },
            )
            1 -> listOf(
                SettingsEntry(
                    R.drawable.ott_ic_data_upgrade,
                    "曲库",
                    "统计中…",
                    "更新",
                ) {
                    // 手动强制检查更新(绕过 30 天时效; 仅当服务器版本更新时才下载)
                    initializeDatabase(manual = true)
                },
                SettingsEntry(R.drawable.ott_ic_data_setting, "U盘加歌", "扫描本机和 U 盘 KTV、songs 文件夹", "立即加歌") { rescanSongs() },
                SettingsEntry(R.drawable.ott_ic_setting_storage_space, "预留存储空间", "当前 ${String.format(Locale.ROOT, "%.1f", reserveStorageGb)} GB") { showReserveStorageDialog() },
                SettingsEntry(R.drawable.ott_ic_data_reset, "自动删歌", "当剩余存储空间低于预留空间时，自动删除最久未使用的歌曲", action = {
                    autoDeleteSongs = !autoDeleteSongs
                    saveState()
                    if (autoDeleteSongs) enforceStorageReserve(showResult = true)
                }, checked = autoDeleteSongs),
                SettingsEntry(R.drawable.ott_ic_data_upgrade, "重置数据库", "删除本地数据库并重新下载", "重置") { confirmResetDatabase() },
                SettingsEntry(R.drawable.ott_ic_setting_storage_space, "硬盘读写权限") { toast(storageStatusText()) },
            )
            2 -> listOf(
                SettingsEntry(R.drawable.ott_ic_download_setting, "启动时清空已下载歌曲", "每次打开应用都删除官方下载的歌，自己放的不动", action = { clearDownloadsOnBoot = !clearDownloadsOnBoot; saveState() }, checked = clearDownloadsOnBoot),
                SettingsEntry(R.drawable.ott_ic_tv_display_mode, "自动全屏", "设置多久未操作后自动进入全屏", "设置间隔") { showAutoFullscreenDialog() },
                SettingsEntry(R.drawable.ott_ic_play, "音画同步") { showAudioSyncDialog() },
                SettingsEntry(R.drawable.ott_ic_marquee_setting, "歌曲片头字幕", action = { songTitleSubtitleEnabled = !songTitleSubtitleEnabled; saveState() }, checked = songTitleSubtitleEnabled),
            )
            else -> emptyList()
        }
        activeSettingsEntries = entries
        songList!!.divider = ColorDrawable(Color.TRANSPARENT)
        songList!!.dividerHeight = dp(12)
        songList!!.setBackgroundColor(Color.TRANSPARENT)
        val settingsAdapter = SettingsListAdapter(this, entries, R.id.btn_back)
        activeSettingsAdapter = settingsAdapter
        songList!!.adapter = settingsAdapter
        btnBack?.nextFocusDownId = settingsAdapter.firstActionId
        if (requestInitialFocus) settingsAdapter.requestInitialFocus(songList!!)
        // 数据设置: 曲库/下载数统计较耗时(逐文件校验), 移到 IO 线程, 避免进入界面卡顿。
        if (section == 1) refreshLibraryStatsAsync(settingsAdapter)
    }

    private var rescanRunning = false

    /** 重新扫描 U 盘和本机歌曲目录。新歌进内存曲库，不用重开应用就能搜到。 */
    private fun rescanSongs() {
        if (rescanRunning) return toast("正在扫描歌曲…")
        rescanRunning = true
        toast("正在扫描歌曲…")
        val before = library.allSongs().mapNotNullTo(HashSet()) { it.path }
        Thread({
            // 独立线程带超时：老盒子上失效的挂载点会让 listFiles() 一直不返回。
            val usb = scanWithTimeout(10_000L) { SongLibrary.usbRoots().isNotEmpty() } == true
            val found = scanWithTimeout(120_000L) { library.scanLocal() }
            found?.forEach { randomCandidates.putIfAbsent(stableId(it), it) }
            main.post {
                rescanRunning = false
                if (isFinishing || isDestroyed) return@post
                if (found == null) return@post toast("扫描超时，请检查 U 盘后重试")
                catalogRevision = System.currentTimeMillis()
                synchronized(browsePageCache) { browsePageCache.clear() }
                val added = found.count { it.path !in before }
                val source = if (usb) "" else "未检测到 U 盘，只扫描了本机目录。"
                toast("${source}找到 ${found.size} 首，新增 $added 首")
            }
        }, "ktv-rescan").apply { isDaemon = true }.start()
    }

    /** IO 线程统计曲库歌曲数与本地已下载数, 完成后原位回填"曲库"条副标题。 */
    private fun refreshLibraryStatsAsync(adapter: SettingsListAdapter) {
        io.execute {
            val count = runCatching { library.muse.songCount() }.getOrDefault(0)
            val downloaded = runCatching { countDownloadedFiles() }.getOrDefault(0)
            // 同步时效(30 天): 未到期不联网, 到期后才触发服务器同步。
            val syncText = if (databaseBootstrapRunning) "同步中…" else DatabaseBootstrapper.syncStatusText()
            main.post {
                if (activeSettingsAdapter === adapter) {
                    adapter.updateSubtitle(
                        "曲库",
                        "数据库 $count 首  本地已下载 $downloaded 首  ·  ${DatabaseBootstrapper.SYNC_TTL_DAYS} 天同步: $syncText",
                    )
                }
            }
        }
    }

    private fun isNetworkConnected(): Boolean {
        val manager = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager
        return manager?.activeNetworkInfo?.isConnected == true
    }

    private fun networkStatusText(): String = if (isNetworkConnected()) "已连接" else "未连接"

    private fun storageStatusText(): String {
        val root = Environment.getExternalStorageDirectory()
        return "可用 ${formatSize(root.usableSpace)} / 总计 ${formatSize(root.totalSpace)}"
    }

    private fun downloadedSongDirectory(): File =
        File(MuseDatabase.VIDEO_ROOT, MuseDatabase.CLOUD_SONG_DIR)

    private fun countDownloadedFiles(): Int = localSongInventory().size

    /**
     * 预热公放候选缓存（启动时调用一次；下载完成后由回调增量补充）。
     *
     * 用**独立守护线程**而不是 [io] 池：里面的 `library.scanLocal()` 在老盒子上可能永久阻塞，
     * 绝不能占住 io 线程；[scanWithTimeout] 保证即使它卡住，也只损失"导入目录/外置存储"那部分候选，
     * 已下载曲库照样可用。
     */
    private fun primeRandomCandidates() {
        if (randomCandidatesPriming || randomCandidatesPrimed) return
        randomCandidatesPriming = true
        Thread({
            val startedAt = System.currentTimeMillis()
            runCatching {
                // 1) 已下载曲库：只读我们自己的目录 + 曲库 DB，安全。
                localSongInventory().forEach { (id, song) -> randomCandidates.putIfAbsent(id, song) }
                // 2) 导入目录 / 外置存储：遍历 /storage/ 各挂载点 有阻塞风险，必须带超时。
                val scanned = scanWithTimeout(RANDOM_SCAN_TIMEOUT_MS) { library.scanLocal() }
                if (scanned == null) {
                    MiliLog.warn("RANDOM-CACHE 目录扫描超时(${RANDOM_SCAN_TIMEOUT_MS}ms)，仅使用已下载曲库")
                } else {
                    scanned.forEach { song ->
                        val file = song.path?.let(::File) ?: return@forEach
                        if (SongFileValidator.inspect(
                                file,
                                SongFileValidator.requiresTransportStream(file),
                            ).valid
                        ) {
                            randomCandidates.putIfAbsent(stableId(song), song)
                        }
                    }
                }
            }.onFailure { Log.w(TAG, "prime random candidates failed", it) }
            randomCandidatesPrimed = true
            randomCandidatesPriming = false
            MiliLog.info(
                "RANDOM-CACHE 预热完成 size=${randomCandidates.size} " +
                    "用时=${System.currentTimeMillis() - startedAt}ms",
            )
        }, "ktv-random-prime").apply { isDaemon = true }.start()
    }

    /**
     * 在独立守护线程里执行"可能永久阻塞"的文件系统扫描，超时返回 null。
     *
     * 不能放进任何线程池：老盒子（极米 H1S，非标准 ROM）上 `/storage/ 各挂载点` 里的失效挂载点
     * 会让 `File.listFiles()` 无限期阻塞，占住池线程会连带拖死后续所有任务。
     */
    private fun <T> scanWithTimeout(timeoutMs: Long, block: () -> T): T? {
        val holder = java.util.concurrent.atomic.AtomicReference<T>()
        val done = java.util.concurrent.CountDownLatch(1)
        Thread({
            runCatching { holder.set(block()) }
            done.countDown()
        }, "ktv-scan").apply { isDaemon = true }.start()
        val finished = runCatching {
            done.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
        return if (finished) holder.get() else null
    }

    private fun localMatches(query: String, language: String, extra: List<Song>, cleanInvalid: Boolean = true, singerOnly: Boolean = false): List<Song> {
        val songs = localSongInventory(cleanInvalid)
        extra.forEach { song ->
            if (!song.isStream && (song.hasLocalFile() || (cleanInvalid && isDownloaded(song)))) songs.getOrPut(stableId(song)) { song }
        }
        val simplified = ZhConvert.toSimplified(this, query)
        val words = SearchWords(query) { ZhConvert.toSimplified(this, it) }
        return songs.values.filter { song ->
            if (language.isNotEmpty() && language != "全部" && song.language != language) return@filter false
            if (query.isEmpty()) return@filter true
            val text = if (singerOnly) "${song.singer.orEmpty()} ${Song.initials(song.singer.orEmpty())}" else listOfNotNull(song.title, song.singer, song.pinyin, song.pinyinFull).joinToString(" ")
            ZhConvert.containsLoose(this, text, query, simplified) || !singerOnly && words.match(song)
        }
    }

    private fun localSongInventory(cleanInvalid: Boolean = true): LinkedHashMap<String, Song> {
        val result = LinkedHashMap<String, Song>()
        library.muse.localPathSongs().forEach { song ->
            val resolved = File(MuseDatabase.resolveSongFilePath(song))
            if (SongFileValidator.inspect(
                    resolved,
                    SongFileValidator.requiresTransportStream(resolved),
                ).valid
            ) {
                song.path = resolved.absolutePath
                result.getOrPut(stableId(song)) { song }
            }
        }

        val downloadedFiles = MuseDatabase.songDirectories()
            .flatMap { it.listFiles().orEmpty().asIterable() }
            .distinctBy { it.name }
        val inspections = downloadedFiles.asSequence()
            .filter { it.isFile && !it.name.endsWith(".download") }
            .associateWith { file ->
                SongFileValidator.inspect(file, SongFileValidator.requiresTransportStream(file))
            }
        // 只清自己下载坏了的；用户放进来的任何文件都不删。
        if (cleanInvalid) inspections.filter { (file, inspection) ->
            !inspection.valid && SongFileValidator.isOfficialDownload(file)
        }.keys.forEach { invalid ->
            Log.w(TAG, "Deleting invalid downloaded song: ${invalid.absolutePath}, ${inspections[invalid]?.reason}")
            SongFileValidator.forget(invalid)
            invalid.delete()
        }
        val validFiles = inspections.filter { (file, inspection) -> file.exists() && inspection.valid }.keys
        val filesByName = validFiles.associateBy { it.name }
        val databaseSongs = library.muse.songsByFilenames(filesByName.keys)
        databaseSongs.forEach { song ->
            filesByName[song.filename]?.let { song.path = it.absolutePath }
            result.getOrPut(stableId(song)) { song }
        }
        val matchedNames = databaseSongs.mapNotNullTo(HashSet()) { it.filename }
        validFiles.filter { it.name !in matchedNames }.forEach { file ->
            val song = Song.local(file.absolutePath, file.name)
            song.filename = file.name
            result.getOrPut(stableId(song)) { song }
        }
        return result
    }

    private fun clearDownloadedFilesOnBoot() {
        downloadedSongDirectory().listFiles().orEmpty().forEach { file ->
            if (file.isFile && (SongFileValidator.isOfficialDownload(file) || SongFileValidator.isOfficialPartial(file))) {
                runCatching { file.delete() }
            }
        }
        downloads.clear()
        runCatching { stateDatabase.clearDownloads() }
    }

    private fun isBelowReservedStorage(): Boolean {
        val required = (reserveStorageGb * 1024.0 * 1024.0 * 1024.0).toLong()
        return downloadedSongDirectory().usableSpace < required
    }

    private fun enforceStorageReserve(showResult: Boolean = false) {
        if (!autoDeleteSongs || !isBelowReservedStorage()) return
        io.execute {
            val deleted = purgeColdDownloadedFiles()
            val enough = !isBelowReservedStorage()
            if (showResult) main.post {
                toast(
                    if (enough) "已清理 $deleted 首歌曲，预留空间已恢复"
                    else "已清理 $deleted 首歌曲，受保护歌曲不会被删除，空间仍不足",
                )
                if (browseMode == "settings_section") showSettingsSection(1, false)
            }
        }
    }

    private fun purgeColdDownloadedFiles(): Int {
        val required = (reserveStorageGb * 1024.0 * 1024.0 * 1024.0).toLong()
        val protectedNames = buildSet {
            currentSong?.filename?.let(::add)
            orderQueue.orEmpty().mapNotNullTo(this) { it.filename }
        }
        var deletedCount = 0
        downloadedSongDirectory().listFiles().orEmpty()
            .filter { it.isFile && it.name !in protectedNames && SongFileValidator.isOfficialDownload(it) }
            .sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
            .forEach { file ->
                if (downloadedSongDirectory().usableSpace >= required) return deletedCount
                if (file.delete()) {
                    deletedCount++
                    library.allSongs().filter { it.filename == file.name }.forEach { song ->
                        song.path = null
                        runCatching { stateDatabase.removeDownload(song) }
                    }
                }
            }
        return deletedCount
    }

    private fun confirmResetDatabase() {
        tvDialog()
            .setTitle("重置数据库")
            .setMessage("将删除本地曲库数据库，然后重新从官方曲库同步下载。不会保留备份，是否继续？")
            .setNegativeButton("取消", null)
            .setPositiveButton("确认") { _, _ -> initializeDatabase(manual = true, reset = true) }
            .create().showForTv()
    }

    // ===== 设置子功能 (新Tab版) =====
    private fun dialogSingleChoiceGroup(
        labels: Array<String>,
        selected: Int,
        onSelected: (Int) -> Unit,
    ): android.widget.RadioGroup = android.widget.RadioGroup(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(6), dp(20), dp(6))
        labels.forEachIndexed { index, label ->
            addView(android.widget.RadioButton(this@MainActivity).apply {
                id = View.generateViewId()
                tag = index
                text = label
                textSize = 17f
                setTextColor(glass.skin.text)
                isChecked = index == selected
                minimumHeight = 0
                minHeight = 0
                setPadding(dp(8), 0, dp(14), 0)
                layoutParams = android.widget.RadioGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(48),
                )
                glass.action(this, flat = true, corner = 12)
                buttonTintList = textColors
            })
        }
        setOnCheckedChangeListener { group, checkedId ->
            val index = group.findViewById<View>(checkedId)?.tag as? Int
                ?: return@setOnCheckedChangeListener
            onSelected(index)
        }
    }

    private fun dialogMultiChoiceGroup(
        labels: Array<String>,
        checked: BooleanArray,
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(6), dp(20), dp(6))
        labels.forEachIndexed { index, label ->
            addView(android.widget.CheckBox(this@MainActivity).apply {
                text = label
                textSize = 17f
                setTextColor(glass.skin.text)
                isChecked = checked.getOrElse(index) { false }
                minimumHeight = 0
                minHeight = 0
                setPadding(dp(8), 0, dp(14), 0)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(48),
                )
                setOnCheckedChangeListener { _, value -> checked[index] = value }
                glass.action(this, flat = true, corner = 12)
                buttonTintList = textColors
            })
        }
    }

    private fun showScreenDialog() {
        val items = arrayOf<String>("16 : 9", "4 : 3", "全屏")
        val selected = when (screenMode) {
            "16 : 9" -> 0
            "4 : 3" -> 1
            else -> 2
        }
        var pending = selected
        val choices = dialogSingleChoiceGroup(items, selected) { pending = it }
        tvDialog()
            .setTitle("视频比例")
            .setView(choices)
            .setNegativeButton("关闭", null)
            .setPositiveButton("确认") { _, _ ->
                screenMode = items[pending]
                saveState()
                applyScreenMode()
            }.create().showForTv()
    }

    private fun showAutoFullscreenDialog() {
        val items = arrayOf("30秒", "45秒", "1分钟", "2分钟", "关闭（不推荐）")
        val seconds = intArrayOf(30, 45, 60, 120, 0)
        val selected = seconds.indexOf(autoFullscreenSeconds).let { if (it >= 0) it else 4 }
        var pending = selected
        val choices = dialogSingleChoiceGroup(items, selected) { pending = it }
        tvDialog().setTitle("设置间隔")
            .setView(choices)
            .setNegativeButton("关闭", null)
            .setPositiveButton("确认") { _, _ ->
                autoFullscreenSeconds = seconds[pending]
                saveState()
                scheduleAutoFullscreen()
                showSettingsSection(2, false)
            }.create().showForTv()
    }

    private fun showReserveStorageDialog() {
        val totalGb = downloadedSongDirectory().totalSpace.toDouble() / 1024.0 / 1024.0 / 1024.0
        val values = listOf(0.5, 1.0, 2.0, 4.0, 8.0, 16.0, 32.0, 64.0)
            .filter { it <= max(0.5, totalGb * 0.95) }
            .ifEmpty { listOf(0.5) }
        val labels = values.map { value ->
            "${String.format(Locale.ROOT, if (value < 1) "%.1f" else "%.0f", value)} GB"
        }.toTypedArray()
        var selected = values.indices.minByOrNull { kotlin.math.abs(values[it] - reserveStorageGb) } ?: 0
        tvDialog().setTitle("预留存储空间")
            .setSingleChoiceItems(labels, selected) { _, which -> selected = which }
            .setNegativeButton("取消", null).setPositiveButton("保存") { _, _ ->
                reserveStorageGb = values[selected]
                saveState()
                if (autoDeleteSongs) enforceStorageReserve(showResult = true)
                showSettingsSection(1, false)
            }.create().showForTv()
    }

    private fun showAudioSyncDialog() {
        var pendingDelay = audioDelayMs
        val seek = SeekBar(this).apply { max = 40; progress = (pendingDelay / 50 + 20).coerceIn(0, 40) }
        seek.progressTintList = ColorStateList.valueOf(glass.skin.accent)
        seek.thumbTintList = seek.progressTintList
        seek.progressBackgroundTintList = ColorStateList.valueOf(glass.skin.line)
        val value = label("", 18, glass.skin.text).apply { gravity = Gravity.CENTER }
        fun update() { value.text = "声音${if (pendingDelay >= 0) "提前" else "延后"} ${kotlin.math.abs(pendingDelay) / 1000f} 秒" }
        update()
        seek.setOnSeekBarChangeListener(object : OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) { pendingDelay = (progress - 20) * 50; update() }
            override fun onStartTrackingTouch(bar: SeekBar?) = Unit
            override fun onStopTrackingTouch(bar: SeekBar?) = Unit
        })
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(32), dp(8), dp(32), dp(16)); addView(value); addView(seek) }
        tvDialog().setTitle("音画同步").setView(box).setMessage("重唱或切歌后生效")
            .setNegativeButton("关闭", null)
            .setPositiveButton("确认") { _, _ -> audioDelayMs = pendingDelay; saveState() }
            .create().showForTv()
    }

    private fun showSingModeDialog() {
        val items = arrayOf<String>("普通演唱", "评分演唱", "静音练唱")
        tvDialog()
            .setTitle("演唱模式 (当前: " + singMode + ")")
            .setItems(items, DialogInterface.OnClickListener { d: DialogInterface?, w: Int ->
                singMode = items[w]
                if ("评分演唱" == singMode) scoreEnabled = true
                else if ("静音练唱" == singMode) {
                    scoreEnabled = false
                    musicVolume = 0
                }
                saveState()
                applyPlaybackMode()
                toast("演唱模式: " + singMode)
            }).create().showForTv()
    }

    private fun showVocalChannelDialog() {
        val items = arrayOf("自动", "左伴右原", "右伴左原", "全声道")
        tvDialog()
            .setTitle("声道模式 (当前: $vocalChannelMode)")
            .setItems(items) { _, which ->
                setVocalChannelMode(items[which])
                showSettingsSection(3)
            }
            .create().showForTv()
    }

    private fun showMarqueeDialog() {
        val status = if (marqueeEnabled) "已开启: " + marqueeText else "已关闭"
        tvDialog()
            .setTitle("跑马灯设置 - " + status)
            .setItems(
                arrayOf<String>("开启", "关闭", "编辑文字"),
                DialogInterface.OnClickListener { d: DialogInterface?, w: Int ->
                    if (w == 0) {
                        marqueeEnabled = true
                        saveState()
                    } else if (w == 1) {
                        marqueeEnabled = false
                        saveState()
                    } else {
                        val input = EditText(this)
                        input.setText(marqueeText)
                        input.setHint("输入跑马灯文字")
                        tvDialog()
                            .setTitle("编辑跑马灯文字")
                            .setView(input)
                            .setPositiveButton(
                                "确定",
                                DialogInterface.OnClickListener { dd: DialogInterface?, ww: Int ->
                                    marqueeText = input.getText().toString()
                                    marqueeEnabled = true
                                    saveState()
                                }).setNegativeButton("取消", null).create().showForTv()
                    }
                    toast("跑马灯: " + (if (marqueeEnabled) marqueeText else "已关闭"))
                }).create().showForTv()
    }

    private fun showNetworkDlg() {
        var ip = "未知"
        try {
            val en = NetworkInterface.getNetworkInterfaces()
            while (en.hasMoreElements()) {
                val ni = en.nextElement()
                val addr = ni.getInetAddresses()
                while (addr.hasMoreElements()) {
                    val ia = addr.nextElement()
                    if (!ia.isLoopbackAddress() && ia is Inet4Address) {
                        ip = ia.getHostAddress().orEmpty()
                    }
                }
            }
        } catch (ignored: Exception) {
        }
        tvDialog()
            .setTitle("网络设置")
            .setMessage("IP: " + ip + "\n手机遥控端口: 8765\n扫码连接手机点歌")
            .setPositiveButton("确定", null).create().showForTv(DialogInterface.BUTTON_POSITIVE)
    }

    private fun showProblemReportDialog() {
        val url = remoteUrl()
        if (url.isEmpty()) return toast("请先连接 Wi-Fi 或有线局域网，手机才能扫码")
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(12), dp(24), dp(4))
        }
        box.addView(ImageView(this).apply { setImageBitmap(qrBitmap("$url/report", dp(200))) },
            LinearLayout.LayoutParams(dp(200), dp(200)))
        box.addView(label("用手机扫码，看过内容再提交到 GitHub", 18, glass.skin.text).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(-1, dp(48)))
        tvDialog().setTitle("报告问题").setView(box)
            .setPositiveButton("关闭", null).create().showForTv(DialogInterface.BUTTON_POSITIVE)
    }

    private fun problemInfo(): String {
        val memory = android.app.ActivityManager.MemoryInfo()
        (getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(memory)
        val storage = AppPaths.root
        return "应用版本：${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）\n" +
            "机型：${Build.MANUFACTURER} ${Build.MODEL}\n" +
            "安卓版本：${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）\n" +
            "内存：可用 ${formatSize(memory.availMem)} / 总计 ${formatSize(memory.totalMem)}\n" +
            "存储：可用 ${formatSize(storage.usableSpace)} / 总计 ${formatSize(storage.totalSpace)}"
    }

    /** 脱敏后的本机日志。在服务线程上调用。 */
    private fun problemLog(): String {
        val addresses = listOfNotNull(
            com.kalaktv.tv.net.ServerConfig(getSharedPreferences("catalog", MODE_PRIVATE)).nasUrl,
            prefs()?.getString(KEY_CATALOG_URL, null),
        ).mapNotNull { runCatching { java.net.URI(it.trim()).host }.getOrNull() }
        val secrets = addresses + listOfNotNull(
            deviceMac(),
            Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID),
        )
        return ProblemReport.sanitize(MiliLog.readAll(), secrets)
    }

    private fun showAboutDialog() {
        tvDialog()
            .setTitle("关于 KalaKTV")
            .setMessage(
                "框架来源：杨家三郎/麦动KTV\n" +
                    "由 DSH 重构数据库源\n" +
                    "此软件免费开源，请勿付费获取\n" +
                    "版本：" + BuildConfig.VERSION_NAME
            )
            .setPositiveButton("确定", null).create().showForTv(DialogInterface.BUTTON_POSITIVE)
    }

    private fun applyScreenMode() {
        if (player != null) {
            try {
                applyPlaybackMode()
            } catch (ignored: Exception) {
            }
        }
    }

    /**
     * 更新分类列表 UI
     */
    private fun updateCategories() {
        val focusedCategory = window.decorView.findFocus()?.takeIf { isDescendantOf(it, categoryList) }
            ?.let(::captureFocusBookmark)
        categoryList!!.removeAllViews()
        subCategoryScroll?.visibility = if (currentCategories.isEmpty()) View.GONE else View.VISIBLE
        for (i in currentCategories.indices) {
            val index = i
            val cat = TextView(this)
            cat.setText(currentCategories.get(i))
            cat.setTextSize(19f)
            cat.isSingleLine = true
            cat.setPadding(dp(12), 0, dp(12), 0)
            cat.gravity = Gravity.CENTER
            cat.setAccessibleFocus("focus:category:${currentCategories[i]}", "分类，${currentCategories[i]}")
            cat.setFocusable(true)
            cat.setClickable(true)
            updateTabStyle(cat, i == currentCategoryIndex)
            cat.setOnClickListener(View.OnClickListener { v: View? ->
                currentCategoryIndex = index
                updateCategories()
                // 根据分类加载歌曲
                val category = currentCategories.get(index)
                clearSearchForFilterChange()
                when (currentTabIndex) {
                    0 -> if ("全部" == category) {
                        browseMode = "hot"
                        browseParam = ""
                        searchLanguage = "全部"
                    } else {
                        browseMode = "language"
                        browseParam = category
                        searchLanguage = category
                    }

                    1 -> {
                        browsePage = 0
                        loadSingerList(category)
                        return@OnClickListener
                    }

                    2 -> {
                        browseMode = "language"
                        browseParam = category
                    }

                    3 -> {
                        browseMode = "wordcount"
                        browseParam = getWordCountParam(category)
                    }

                    5 -> {
                        browseMode = "playlist"
                        browseParam = category
                    }

                    9 -> {
                        browseMode = "rank"
                        browseParam = rankPlaylistIds.getOrNull(index).orEmpty()
                        listTitle!!.text = category
                    }

                    10 -> {
                        browseMode = "local"
                        browseParam = category
                        searchLanguage = category
                        browsePage = 0
                        loadLocalCatalogPage()
                        return@OnClickListener
                    }
                }
                browsePage = 0
                loadBrowsePage()
            })
            installPressFeedback(cat)
            categoryList!!.addView(cat, LinearLayout.LayoutParams(-2, dp(40)).apply { marginEnd = dp(4) })
        }
        restoreFocusBookmark(focusedCategory)
    }

    /**
     * 将字数分类转换为查询参数
     */
    private fun getWordCountParam(category: String): String {
        when (category) {
            "2字" -> return "2"
            "3字" -> return "3"
            "4字" -> return "4"
            "5字" -> return "5"
            "6字" -> return "6"
            else -> return "7" // 7字以上
        }
    }

    /**
     * 执行搜索
     */
    private fun performSearch() {
        main.removeCallbacks(keyboardSearchRunnable)
        val query = searchInput?.text?.toString()?.trim().orEmpty()
        activeSearchQuery = query
        browsePage = 0
        when (searchScope) {
            "quick" -> { resetQuickSearch(); loadQuickSearchPage(query) }
            "singer" -> {
                val category = currentCategories.getOrNull(currentCategoryIndex) ?: "全部"
                loadSingerList(category, query)
            }
            "playlist" -> loadCategoryPlaylistPage(query)
            "local" -> loadLocalCatalogPage()
            "playlist_songs" -> {
                browseMode = if (query.isEmpty()) "playlist_id" else "playlist_id_search"
                browseParam = searchContextId
                loadBrowsePage()
            }
            else -> {
                searchLanguage = currentCategories.getOrNull(currentCategoryIndex) ?: "全部"
                if (query.isEmpty()) {
                    browseMode = if (searchLanguage == "全部") "hot" else "language"
                    browseParam = if (searchLanguage == "全部") "" else searchLanguage
                    listTitle?.text = if (searchLanguage == "全部") "热门歌曲" else searchLanguage
                } else {
                    browseMode = "search"
                    browseParam = query
                    listTitle?.text = "搜索结果: $query"
                }
                loadBrowsePage()
            }
        }
    }

    /**
     * 加载浏览分页数据
     */
    private fun loadBrowsePage() {
        if (waitingForCatalog { loadBrowsePage() }) return
        busy(false, "")
        val requestVersion = ++browseRequestVersion
        val requestedMode = browseMode
        val requestedParam = browseParam.orEmpty()
        val requestedPage = browsePage
        val requestedLanguage = searchLanguage
        val requestedSearchQuery = activeSearchQuery
        val pageSize = when (requestedMode) {
            "rank" -> 6
            "singer_list" -> 8
            else -> MuseDatabase.PAGE_SIZE
        }
        val key = BrowseCacheKey(
            requestedMode,
            requestedParam,
            requestedLanguage,
            requestedSearchQuery,
            requestedPage,
            pageSize,
        )
        val cached = synchronized(browsePageCache) { browsePageCache[key] }
        if (cached != null) {
            applyBrowsePage(key, cached, requestVersion)
            prefetchBrowseNeighbors(key, cached.total)
            return
        }
        requestBrowsePage(key, requestVersion, true)
    }

    private fun browseCountKey(key: BrowseCacheKey): String =
        listOf(key.mode, key.param, key.language, key.searchQuery).joinToString("\u0001")

    private fun requestBrowsePage(key: BrowseCacheKey, requestVersion: Int, display: Boolean) {
        if (display) synchronized(browseDisplayRequests) { browseDisplayRequests[key] = requestVersion }
        synchronized(browseRequestsInFlight) {
            if (!browseRequestsInFlight.add(key)) return
        }
        io.execute(Runnable {
            try {
                val result = queryBrowsePage(key)
                synchronized(browsePageCache) { browsePageCache[key] = result }
                val displayVersion = synchronized(browseDisplayRequests) { browseDisplayRequests.remove(key) }
                if (displayVersion != null) main.post { applyBrowsePage(key, result, displayVersion) }
                prefetchBrowseNeighbors(key, result.total)
            } finally {
                synchronized(browseRequestsInFlight) { browseRequestsInFlight.remove(key) }
            }
        })
    }

    private fun queryBrowsePage(key: BrowseCacheKey): BrowsePageResult {
            var songs: MutableList<Song>? = null
            val countKey = browseCountKey(key)
            var total = synchronized(browseCountCache) { browseCountCache[countKey] } ?: -1
            val offset = key.page * key.pageSize
            if (library.muse.isAvailable()) {
                when (key.mode) {
                    "hot" -> {
                        songs = library.muse.hotSongs(offset, key.pageSize)
                        if (total < 0) total = library.muse.songCount()
                    }

                    "guess" -> {
                        songs = library.muse.hotSongs(offset, key.pageSize)
                        if (total < 0) total = library.muse.songCount()
                    }

                    "rank" -> {
                        songs = library.muse.rankSongs(key.param, offset, key.pageSize)
                        if (total < 0) total = library.muse.rankSongCount(key.param)
                    }

                    "language" -> {
                        songs = library.muse.songsByLanguage(key.param, offset, key.pageSize)
                        if (total < 0) total = library.muse.countByLanguage(key.param)
                    }

                    "wordcount" -> {
                        val wc = parseIntSafe(key.param, 0)
                        songs = library.muse.songsByWordCount(wc, offset, key.pageSize)
                        if (total < 0) total = library.muse.countByWordCount(wc)
                    }

                    "singer" -> {
                        songs = library.muse.songsBySingerName(key.param, offset, key.pageSize)
                        if (total < 0) total = library.muse.countSongsBySingerName(key.param)
                    }

                    "search" -> {
                        songs = library.muse.searchSongs(key.param, offset, key.pageSize, key.language)
                        if (total < 0) total = library.muse.searchSongCount(key.param, key.language)
                    }

                    "favorite" -> {
                        // 收藏功能暂未实现,返回空列表
                        songs = ArrayList<Song>()
                        total = 0
                    }

                    "playlist" -> {
                        // 歌单查询(通过歌单名称查找 ID)
                        val plist: MutableList<Array<String?>> = library.muse.playlists(0, 100)
                        var playlistId = ""
                        for (p in plist) {
                            if (key.param == p[1]) {
                                playlistId = p[0].orEmpty()
                                break
                            }
                        }
                        if (!playlistId.isEmpty()) {
                            songs = library.muse.songsInPlaylist(playlistId, offset, key.pageSize)
                            if (total < 0) total = library.muse.playlistSongCount(playlistId)
                        } else {
                            songs = ArrayList<Song>()
                            total = 0
                        }
                    }

                    "playlist_id" -> {
                        songs = library.muse.songsInPlaylist(key.param, offset, key.pageSize)
                        if (total < 0) total = library.muse.playlistSongCount(key.param)
                    }

                    "playlist_id_search" -> {
                        songs = library.muse.searchSongsInPlaylist(key.param, key.searchQuery, offset, key.pageSize)
                        if (total < 0) total = library.muse.countSearchSongsInPlaylist(key.param, key.searchQuery)
                    }
                }
            }
            if (total < 0) total = 0
            synchronized(browseCountCache) { browseCountCache[countKey] = total }
            return BrowsePageResult(songs.orEmpty(), total)
    }

    private fun applyBrowsePage(key: BrowseCacheKey, result: BrowsePageResult, requestVersion: Int) {
        if (requestVersion != browseRequestVersion || key.mode != browseMode ||
            key.param != browseParam.orEmpty() || key.page != browsePage ||
            key.language != searchLanguage || key.searchQuery != activeSearchQuery
        ) return
        browseTotalCount = result.total
        browseTotalPages = (result.total + key.pageSize - 1) / key.pageSize
        visibleSongs.clear()
        visibleSongs.addAll(result.songs)
        renderSongList()
        updatePageInfo()
    }

    private fun prefetchBrowseNeighbors(key: BrowseCacheKey, total: Int) {
        val totalPages = (total + key.pageSize - 1) / key.pageSize
        listOf(key.page - 1, key.page + 1)
            .filter { it in 0 until totalPages }
            .forEach { page ->
                val neighbor = key.copy(page = page)
                val cached = synchronized(browsePageCache) { browsePageCache.containsKey(neighbor) }
                if (!cached) requestBrowsePage(neighbor, browseRequestVersion, false)
            }
    }

    // 仅重放当前页面最后一次等待的操作，保留榜单名、分类和查询条件。离开页面即取消。
    private fun waitingForCatalog(retry: () -> Unit): Boolean {
        pendingCatalogAction = null
        if (library.muse.isAvailable()) return false
        if (databaseBootstrapRunning) {
            pendingCatalogAction = retry
            toast("官方曲库加载中，本地和其他来源可用")
        } else toast("官方曲库未就绪，请在设置 → 数据设置中更新")
        return true
    }

    /**
     * 轻量刷新当前歌曲列表 Adapter (不重建), 用于下载状态变更后即时更新 UI。
     */
    private fun refreshSongAdapter() {
        modernSongAdapter?.let { adapter ->
            if (songList?.adapter === adapter) adapter.notifyDataSetChanged()
        }
    }

    /**
     * 渲染歌曲列表
     */
    private fun renderSongList() {
        val list = songList ?: return
        val focusedView = window.decorView.findFocus()?.takeIf { isDescendantOf(it, list) }
        val focusedMarker = focusedView?.focusMarker()
            ?.takeIf { it.startsWith(SongListAdapter.FOCUS_PREFIX) }
        val oldSelectedPosition = list.selectedItemPosition
        val oldFocusedTop = focusedView?.top
        if (browseMode == "ordered") {
            visibleSongs.clear()
            visibleSongs.addAll(orderQueue.orEmpty())
        } else if (browseMode == "sang") {
            visibleSongs.clear()
            visibleSongs.addAll(sangHistory)
        }
        val withSingers = browseMode == "quick" && visibleSingers.isNotEmpty()
        if (visibleSongs.isEmpty() && !withSingers) {
            modernSongAdapter = null
            list.adapter = tvAdapter().apply { add("暂无歌曲") }
            return
        }
        list.dividerHeight = 0
        val mode = when (browseMode) {
            "rank", "ordered", "downloads", "sang" -> browseMode
            else -> "catalog"
        }
        val pageOffset = if (mode == "rank" || mode == "catalog") browsePage * browsePageSize() else 0
        val existing = modernSongAdapter?.takeIf { it.matches(mode, pageOffset) && list.adapter === it }
        // 可滚动的队列/下载/已唱列表保持自然行高(rowsPerPage=0)。
        val rowsPerPage = when (mode) {
            "catalog" -> MuseDatabase.PAGE_SIZE
            "rank" -> 6
            else -> 0
        }
        val listAdapter = existing ?: SongListAdapter(
            this,
            visibleSongs,
            mode,
            pageOffset,
            btnPrevPage?.id ?: View.NO_ID,
            btnNextPage?.id ?: View.NO_ID,
            { song -> songRowState(song) },
            SongListCallbacks(
                onPrimary = { song -> handleSongPrimary(song) },
                onDownload = { song -> downloadSong(song) },
                onMore = { song -> showSongActions(song) },
                onTop = { song -> moveQueuedSongToNext(song) },
                onDelete = { song ->
                    if (browseMode == "downloads") deleteDownloadedSong(song) else deleteQueuedSong(song)
                },
                onPauseResume = { song -> toggleDownloadPause(song) },
            ),
            initialRowHeightPx = 0,
            rowsPerPage = rowsPerPage,
            merged = if (browseMode != "quick") null else MergedRows(quickRows, ::mergedRowState, ::orderMerged, ::showVersions),
            singerHeader = if (!withSingers) null else SingerGridAdapter(this, visibleSingers.filterNotNull(), compact = true) { singer ->
                loadSingerSongs(singer.getOrNull(0), singer.getOrNull(1))
            },
        ).also {
            modernSongAdapter = it
            list.adapter = it
        }
        if (existing != null) listAdapter.notifyDataSetChanged()
        // 布局完成后按实际可视高度拉满各行, 消除投影/高分屏底部空白。
        if (rowsPerPage > 0) {
            list.post { if (list.adapter === listAdapter) listAdapter.fitRowHeight(list.height - list.paddingTop - list.paddingBottom) }
        }

        val targetPosition = focusedMarker?.let(listAdapter::adapterPositionFor)
            ?: oldSelectedPosition.takeIf { it >= 0 }
        if (targetPosition != null && focusedMarker != null) {
            list.setSelectionFromTop(targetPosition, oldFocusedTop ?: 0)
            list.post {
                if (list.adapter !== listAdapter) return@post
                list.setSelection(targetPosition)
                val row = list.getChildAt(targetPosition - list.firstVisiblePosition)
                val target = row?.let { findViewByFocusMarker(it, focusedMarker) }
                if (target != null) {
                    target.requestFocus()
                    target.refreshDrawableState()
                    target.jumpDrawablesToCurrentState()
                    target.invalidate()
                }
            }
        }
    }

    private fun findViewByFocusMarker(root: View, marker: String): View? {
        if (root.focusMarker() == marker) return root
        if (root is ViewGroup) repeat(root.childCount) { index ->
            findViewByFocusMarker(root.getChildAt(index), marker)?.let { return it }
        }
        return null
    }

    private fun songRowState(song: Song): SongRowState {
        if (song.isStream) return SongRowState(current = currentSong == song, queued = orderQueue.orEmpty().contains(song))
        val task = downloads.lastOrNull { stableId(it.song) == stableId(song) }
        val taskState = task?.state.orEmpty()
        return SongRowState(
            current = currentSong?.equals(song) == true,
            queued = orderQueue!!.contains(song),
            local = hasPlayableLocalFile(song),
            downloading = isDownloading(song),
            failed = taskState.startsWith("失败"),
            paused = taskState.contains("暂停") || taskState.contains("中断"),
            progress = task?.progress ?: SongOkDownloadManager.getDownloadProgress(song),
        )
    }

    private fun handleSongPrimary(song: Song) {
        var rendered = false
        when (browseMode) {
            "ordered" -> {
                if (currentSong?.equals(song) == true) toast("正在播放: ${song.title}")
                else moveQueuedSongToNext(song)
                rendered = true
            }
            "downloads" -> addToQueue(song)
            "sang" -> addToQueue(song)
            else -> addToQueue(song)
        }
        persistRuntimeState()
        if (!rendered) renderSongList()
    }

    private fun moveQueuedSongToNext(song: Song) {
        if (currentSong?.equals(song) == true) return
        orderQueue!!.remove(song)
        val target = if (currentSong != null && orderQueue!!.isNotEmpty()) 1 else 0
        orderQueue.add(target.coerceAtMost(orderQueue.size), song)
        persistRuntimeState()
        syncPlayerInfo()
        renderSongList()
    }

    private fun deleteQueuedSong(song: Song) {
        if (currentSong?.equals(song) == true) {
            toast("正在播放的歌曲不能删除")
            return
        }
        orderQueue!!.remove(song)
        persistRuntimeState()
        syncPlayerInfo()
        renderSongList()
    }

    private fun toggleDownloadPause(song: Song) {
        val task = downloads.lastOrNull { stableId(it.song) == stableId(song) }
        if (isDownloading(song)) {
            SongOkDownloadManager.cancelDownload(song)
            task?.state = "已暂停"
            stateIo.execute { stateDatabase.updateDownload(song, "paused", task?.progress ?: 0) }
            renderSongList()
        } else {
            downloadSong(song)
        }
    }

    private fun deleteDownloadedSong(song: Song) {
        if (currentSong?.equals(song) == true) {
            toast("正在播放的歌曲不能删除")
            return
        }
        SongOkDownloadManager.cancelDownload(song)
        val files = listOfNotNull(song.path?.let(::File), SongOkDownloadManager.getLocalFile(song))
            .distinctBy { it.absolutePath }
        io.execute {
            val failed = files.filter { file ->
                if (!file.exists()) return@filter false
                cleanupSidecars(file)
                !runCatching { file.delete() }.getOrDefault(false)
            }
            if (failed.isEmpty()) {
                song.path = null
                runCatching { stateDatabase.removeDownload(song) }
                main.post {
                    downloads.removeAll { stableId(it.song) == stableId(song) }
                    if (browseMode == "downloads") loadDownloadedList() else reloadCurrentBrowsePage()
                    toast("已删除本地文件")
                }
            } else {
                main.post { toast("文件删除失败，请检查存储权限") }
            }
        }
    }

    /**
     * 更新分页信息
     */
    private fun updatePageInfo() {
        val hint = if (browseMode == "quick" && visibleSongs.isNotEmpty()) "  ·  确认点歌，长按更多" else ""
        val quick = quickView
        val page = when {
            browseMode != "quick" -> String.format("第 %d / %d 页", browsePage + 1, max(1, browseTotalPages))
            // 还没取完就不知道去重后有多少，只说第几页。
            quick?.complete != true -> "第 ${browsePage + 1} 页"
            else -> "第 ${browsePage + 1} / ${max(1, (quick.size + MuseDatabase.PAGE_SIZE - 1) / MuseDatabase.PAGE_SIZE)} 页"
        }
        textPageInfo!!.text = page + hint
    }

    /**
     * 上一页
     */
    private fun prevPage() {
        if (browsePage > 0) {
            browsePage--
            reloadCurrentBrowsePage()
        }
    }

    /**
     * 下一页
     */
    private fun nextPage() {
        if (browseMode == "quick") {
            val view = quickView ?: return
            if (view.hasNext) { browsePage++; reloadCurrentBrowsePage() }
            else toast(if (view.complete) "已经到底了" else "正在找更多，请稍候")
            return
        }
        if (browsePage < browseTotalPages - 1) {
            browsePage++
            reloadCurrentBrowsePage()
        }
    }

    private fun reloadCurrentBrowsePage() {
        when (browseMode) {
            "singer_list" -> loadSingerList(browseParam, activeSearchQuery)
            "local" -> loadLocalCatalogPage()
            "category_list" -> loadCategoryPlaylistPage(activeSearchQuery)
            "tag_group" -> loadTagGroupPage(browseParam.orEmpty())
            "keyword_playlist" -> showKeywordPlaylistPage(browseParam.orEmpty())
            "quick" -> loadQuickSearchPage(activeSearchQuery)
            else -> loadBrowsePage()
        }
    }

    /**
     * 显示已点列表对话框
     */
    private fun showQueueDialog() {
        val builder = tvDialog()
        builder.setTitle("已点列表 (" + orderQueue!!.size + ")")
        if (orderQueue.isEmpty()) {
            builder.setMessage("暂无已点歌曲")
            builder.setPositiveButton("确定", null)
        } else {
            val items: Array<String> = Array(orderQueue.size) { "" }
            for (i in orderQueue.indices) {
                val s = orderQueue.get(i)
                val marker = if (currentSong != null && currentSong!!.equals(s)) " ▶" else ""
                items[i] = (i + 1).toString() + ". " + s.title + " - " + s.singer + marker
            }
            builder.setItems(
                items,
                DialogInterface.OnClickListener { dialog: DialogInterface?, which: Int ->
                    val selected = orderQueue.get(which)
                    if (currentSong != null && currentSong!!.equals(selected)) {
                        toast("正在播放: " + selected.title)
                    } else {
                        // 只设为下一首，不打断当前歌曲。
                        moveQueuedSongToNext(selected)
                    }
                })
            builder.setNegativeButton(
                "删除选中",
                DialogInterface.OnClickListener { dialog: DialogInterface?, which: Int ->
                    // 显示删除对话框
                    val delItems: Array<String> = Array(orderQueue.size) { "" }
                    for (i in orderQueue.indices) {
                        delItems[i] = orderQueue.get(i).title + " - " + orderQueue.get(i).singer
                    }
                    tvDialog()
                        .setTitle("选择要删除的歌曲")
                        .setItems(
                            delItems,
                            DialogInterface.OnClickListener { d: DialogInterface?, w: Int ->
                                val removed = orderQueue.removeAt(w)
                                if (currentSong != null && currentSong!!.equals(removed)) {
                                    playNext()
                                }
                                updateOrderBadge()
                                saveState()
                                if (currentTabIndex == 4) loadOrderedList()
                                toast("已删除: " + removed.title)
                            })
                        .create().showForTv()
                })
            builder.setNeutralButton(
                "清空全部",
                DialogInterface.OnClickListener { dialog: DialogInterface?, which: Int ->
                    tvDialog()
                        .setTitle("确认清空")
                        .setMessage("确定要清空全部" + orderQueue.size + "首已点歌曲吗?")
                        .setPositiveButton(
                            "确定",
                            DialogInterface.OnClickListener { d: DialogInterface?, w: Int ->
                                orderQueue.clear()
                                if (player != null) player!!.stopPlayback()
                                playbackPreparing = false
                                playWhenPrepared = false
                                currentMediaPlayer = null
                                releaseVocalPlayer()
                                currentSong = null
                                clearLyrics()
                                updateBottomBar(null, false)
                                updateOrderBadge()
                                saveState()
                                if (currentTabIndex == 4) loadOrderedList()
                                toast("已清空列表")
                            })
                        .setNegativeButton("取消", null)
                        .create().showForTv()
                })
        }
        builder.create().showForTv()
    }

    /**
     * 更新已点数量徽标(顶栏 + 子页面旧按钮)
     */
    private fun updateOrderBadge() {
        val n = if (orderQueue == null) 0 else orderQueue.size
        if (textTopOrderBadge != null) textTopOrderBadge!!.setText(n.toString())
        if (textOrderBadge != null) textOrderBadge!!.setText(n.toString())
    }

    /**
     * 添加歌曲到已点列表
     */
    private fun addToQueue(song: Song) {
        if (song.isStream && !catalogs.available(song)) {
            toast("来源已变更，请重新搜索")
            return
        }
        if (orderQueue!!.contains(song)) {
            toast("已在列表中: " + song.title)
            return
        }
        if (!isSongReadyForQueue(song)) {
            if (!OfficialSong.canDownload(song)) {
                toast(unplayableReason(song))
                return
            }
            val id = stableId(song)
            val newlyPending = pendingQueueSongIds.add(id)
            toast(
                if (newlyPending) "正在下载，完成后自动加入已点：${song.title}"
                else "歌曲正在下载，尚未进入已点：${song.title}",
            )
            if (!isDownloading(song)) downloadSong(song)
            return
        }
        addReadySongToQueue(song)
    }

    private fun isSongReadyForQueue(song: Song): Boolean =
        song.isStream || hasPlayableLocalFile(song) || SongOkDownloadManager.isDownloaded(song)

    private fun addReadySongToQueue(song: Song) {
        if (orderQueue!!.contains(song)) return
        // 列表里只剩没插上的 U 盘歌时和空列表一样，新点的马上放。
        val nothingToPlay = orderQueue!!.all { SongFileValidator.onMissingVolume(it.path) }
        if (nothingToPlay) orderQueue.add(0, song) else orderQueue.add(song)
        song.playCount++
        if (::stateDatabase.isInitialized) runCatching {
            stateIo.execute { stateDatabase.markSongClicked(song) }
        }
        saveState()
        updateOrderBadge()
        if (currentPage == "已点" || currentPage == "首页") renderQueue()
        toast("已点: " + song.title + (if (song.singer != null) " - " + song.singer else ""))
        if (nothingToPlay) play(song)
    }

    private fun scheduleAutoFullscreen() {
        main.removeCallbacks(autoFullscreenRunnable)
        if (!background.active && autoFullscreenSeconds > 0 && currentSong != null && playWhenPrepared && !isFullScreen) {
            main.postDelayed(autoFullscreenRunnable, autoFullscreenSeconds * 1000L)
        }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        if (!isFullScreen) scheduleAutoFullscreen()
    }

    private fun busy(show: Boolean, message: String?) {
        if (progress != null) {
            progress!!.setVisibility(if (show) View.VISIBLE else View.GONE)
        }
        if (status != null) {
            status!!.setText(message)
        }
    }

    private fun toast(text: String?) {
        if (background.active) return // 不在别的应用上弹提示
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private fun prefs(): SharedPreferences? {
        return getSharedPreferences(PREFS, MODE_PRIVATE)
    }

    /**
     * 将当前运行时状态同步到 KtvStore 并持久化到磁盘。
     * 
     * 
     * 供 Fragment 在修改已点队列、收藏等数据后调用,确保状态不丢失。
     */
    fun saveState() {
        store.loopOne = loopOne
        store.autoNext = autoNext
        store.originalVocal = originalVocal
        store.vocalChannelMode = vocalChannelMode
        store.musicVolume = musicVolume
        store.micVolume = micVolume
        // 均衡器状态同样随设置一起持久化(下次启动自动恢复)。
        store.eqEnabled = KtvEqualizer.enabled
        store.eqPreset = KtvEqualizer.preset
        store.eqLevels = KtvEqualizer.levelsSnapshot().joinToString(",")
        store.eqGlobalMix = KtvEqualizer.globalMix
        store.tone = tone
        store.atmosphere = atmosphere
        store.singMode = singMode
        store.scoreEnabled = scoreEnabled
        store.marqueeEnabled = marqueeEnabled
        store.marqueeText = marqueeText!!
        store.playWhileDownloading = playWhileDownloading
        store.clearDownloadsOnBoot = clearDownloadsOnBoot
        store.autoFullscreenSeconds = autoFullscreenSeconds
        store.showUsbSongs = showUsbSongs
        store.autoDeleteSongs = autoDeleteSongs
        store.reserveStorageGb = reserveStorageGb
        store.floatingButtonEnabled = floatingButtonEnabled
        store.songTitleSubtitleEnabled = songTitleSubtitleEnabled
        store.voiceEngineEnabled = voiceEngineEnabled
        store.voiceEngineVolume = voiceEngineVolume
        store.lightMode = lightMode!!
        store.audioDelayMs = audioDelayMs
        store.screenBrightness = screenBrightness
        store.screenMode = screenMode
        store.doubleScreenEnabled = doubleScreenEnabled
        store.tableBroadcastEnabled = tableBroadcastEnabled
        store.tableBroadcastSeconds = tableBroadcastSeconds
        store.tableBroadcastText = tableBroadcastText!!
        val storeSnapshot = store.snapshotJson()
        runCatching { stateIo.execute { store.writeSnapshot(storeSnapshot) } }
        persistRuntimeState()
    }

    private fun persistRuntimeState() {
        if (!::stateDatabase.isInitialized) return
        val playbackState = when {
            currentSong == null -> "idle"
            playbackPreparing && playWhenPrepared -> "preparing"
            !playWhenPrepared -> "paused"
            player?.isPlaying == true -> "playing"
            else -> "queued"
        }
        val queueSnapshot = orderQueue.orEmpty().take(200).map { Song.fromJson(it.toJson()) }
        val historySnapshot = sangHistory.take(200).map { Song.fromJson(it.toJson()) }
        val currentId = currentSong?.let(::stableId)
        val currentSnapshot = currentId?.let { id ->
            queueSnapshot.firstOrNull { stableId(it) == id }
        }
        runCatching {
            stateIo.execute {
                stateDatabase.syncQueue(queueSnapshot, historySnapshot, currentSnapshot, playbackState)
            }
        }
    }

    private fun loadStateFromStore() {
        loopOne = store.loopOne
        autoNext = store.autoNext
        originalVocal = store.originalVocal
        vocalChannelMode = store.vocalChannelMode
        musicVolume = store.musicVolume
        // 均衡器：先恢复保存值，再按本机真实频段数对齐(不同设备频段数/增益范围不同)。
        KtvEqualizer.restore(
            enabled = store.eqEnabled,
            presetName = store.eqPreset,
            savedLevels = parseEqLevels(store.eqLevels),
            useGlobalMix = store.eqGlobalMix && KtvEqualizer.globalMixSupported(),
        )
        KtvEqualizer.alignToDevice(KtvEqualizer.capabilities(this))
        micVolume = store.micVolume
        tone = store.tone.coerceIn(-5, 5)
        atmosphere = store.atmosphere
        singMode = store.singMode
        scoreEnabled = store.scoreEnabled
        marqueeEnabled = store.marqueeEnabled
        marqueeText = store.marqueeText
        playWhileDownloading = store.playWhileDownloading
        clearDownloadsOnBoot = store.clearDownloadsOnBoot
        autoFullscreenSeconds = store.autoFullscreenSeconds
        showUsbSongs = store.showUsbSongs
        autoDeleteSongs = store.autoDeleteSongs
        reserveStorageGb = store.reserveStorageGb
        floatingButtonEnabled = store.floatingButtonEnabled
        songTitleSubtitleEnabled = store.songTitleSubtitleEnabled
        voiceEngineEnabled = store.voiceEngineEnabled
        voiceEngineVolume = store.voiceEngineVolume
        lightMode = store.lightMode
        audioDelayMs = store.audioDelayMs
        screenBrightness = store.screenBrightness
        screenMode = store.screenMode
        doubleScreenEnabled = store.doubleScreenEnabled
        tableBroadcastEnabled = store.tableBroadcastEnabled
        tableBroadcastSeconds = store.tableBroadcastSeconds
        tableBroadcastText = store.tableBroadcastText
    }

    private fun dp(value: Int): Int {
        return (value * getResources().getDisplayMetrics().density + 0.5f).toInt()
    }

    private fun hasStoragePermission(): Boolean =
        Build.VERSION.SDK_INT < 23 ||
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun requestStorage() {
        if (Build.VERSION.SDK_INT >= 23
            && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf<String>(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                ), 10
            )
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String?>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 10 && grantResults.isNotEmpty() &&
            grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        ) {
            recreate()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!::playbackEngine.isInitialized || event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        focusRestoreSerial++
        val code = event.getKeyCode()
        if (isFullScreen) {
            val center = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER ||
                code == KeyEvent.KEYCODE_NUMPAD_ENTER
            val direction = code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT ||
                code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN
            if (center && !fullScreenChromeVisible) {
                setFullScreenChromeVisible(true)
                return true
            }
            if (center && fullScreenControls?.hasFocus() != true) {
                setFullScreenChromeVisible(true)
                fullScreenControls?.getChildAt(0)?.requestFocus()
                return true
            }
            if (direction && !fullScreenChromeVisible) {
                setFullScreenChromeVisible(true)
                return true
            }
            if ((center || direction) && fullScreenChromeVisible) {
                main.removeCallbacks(hideFullScreenChromeRunnable)
                main.postDelayed(hideFullScreenChromeRunnable, 5000L)
            }
        }
        if (code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || code == KeyEvent.KEYCODE_SPACE) {
            togglePlay()
            return true
        }
        if (code == KeyEvent.KEYCODE_MEDIA_NEXT) {
            playNext()
            return true
        }
        if (code == KeyEvent.KEYCODE_BACK) {
            if (isFullScreen) {
                exitFullScreenPlayer()
                return true
            }
            if (currentTabIndex != -1 || "首页" != currentPage) {
                navigateBack()
                return true
            }
        }
        val homeDirection = homeLayout?.visibility == View.VISIBLE && currentPage == "首页" &&
            (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT ||
                code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN)
        if (homeDirection) {
            val focused = window.decorView.findFocus()
            val reverseTarget = lastHomeFocusSource
            if (focused === lastHomeFocusTarget && code == lastHomeFocusReverseKey &&
                reverseTarget?.isAttachedToWindow == true && reverseTarget.isShown && reverseTarget.isEnabled
            ) {
                if (reverseTarget.requestFocus()) {
                    lastHomeFocusSource = focused
                    lastHomeFocusTarget = reverseTarget
                    lastHomeFocusReverseKey = oppositeDpadKey(code)
                    return true
                }
                clearHomeFocusTransition()
            }

            val handled = super.dispatchKeyEvent(event)
            main.post {
                val destination = window.decorView.findFocus()
                if (focused != null && destination != null && destination !== focused &&
                    homeLayout?.visibility == View.VISIBLE && currentPage == "首页"
                ) {
                    lastHomeFocusSource = focused
                    lastHomeFocusTarget = destination
                    lastHomeFocusReverseKey = oppositeDpadKey(code)
                }
            }
            return handled
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) main.removeCallbacks(autoFullscreenRunnable)
        else if (::playbackEngine.isInitialized) {
            window.decorView.post { prepareTvFocusableTree(window.decorView) }
            scheduleAutoFullscreen()
        }
    }

    private fun navigateBack() {
        val returnPoint = focusReturnStack.pollLast()
        if (returnPoint != null) {
            restoringFocusRoute = true
            try {
                returnPoint.restorePage()
            } finally {
                restoringFocusRoute = false
            }
            restoreFocusBookmark(returnPoint.focus, returnPoint.directFocus)
            return
        }
        when (browseMode) {
            "playlist_id", "playlist_id_search" -> returnToCategoryPlaylists()
            "settings_section" -> showSettingsPage()
            else -> showHomePage()
        }
    }

    private fun navigateBackToHome() {
        while (focusReturnStack.size > 1) focusReturnStack.pollLast()
        if (focusReturnStack.isNotEmpty()) navigateBack() else showHomePage()
    }

    private fun rememberReturnPointIfNeeded(targetPage: String) {
        if (restoringFocusRoute || targetPage == currentPage) return
        val focus = captureFocusBookmark(window.decorView.findFocus())
        val fromHome = homeLayout?.visibility == View.VISIBLE || currentPage == "首页"
        if (fromHome) {
            focusReturnStack.clear()
            focusReturnStack.addLast(FocusReturnPoint({ showHomePage() }, focus, window.decorView.findFocus()))
            return
        }
        val currentDepth = currentPage.count { it == '/' }
        val targetDepth = targetPage.count { it == '/' }
        if (targetDepth <= currentDepth) return

        val savedMode = browseMode
        val savedParam = browseParam
        val savedPage = browsePage
        val savedQuery = activeSearchQuery
        val savedCategory = currentCategories.getOrNull(currentCategoryIndex)
        val restorePage: () -> Unit = when (savedMode) {
            "singer_list" -> ({
                loadSingers()
                browsePage = savedPage
                savedCategory?.let { browseParam = it }
                activeSearchQuery = savedQuery
                loadSingerList(savedCategory ?: "全部", savedQuery)
            })
            "category_list" -> ({
                searchScope = "playlist"
                activeSearchQuery = savedQuery
                setSearchText(savedQuery)
                currentTabIndex = 2
                showSubPageShell("主页 / 分类")
                setupTabs()
                currentCategories.clear()
                currentCategoryIndex = -1
                updateCategories()
                browseMode = "category_list"
                browseParam = savedParam
                browsePage = savedPage
                loadCategoryPlaylistPage(savedQuery)
            })
            "settings" -> ({ showSettingsPage(false) })
            "quick" -> {
                val title = currentPage.removePrefix("主页 / ")
                val singer = quickSinger
                ({ showQuickSearchPage(title, singer, savedQuery) })
            }
            else -> ({ showHomePage() })
        }
        focusReturnStack.addLast(FocusReturnPoint(restorePage, focus, window.decorView.findFocus()))
    }

    private fun captureFocusBookmark(view: View?): FocusBookmark? {
        if (view == null) return null
        val resourceName = if (view.id != View.NO_ID && (view.id ushr 24) != 0) {
            runCatching { resources.getResourceName(view.id) }.getOrNull()
        } else null
        val marker = view.focusMarker()
        val text = (view as? TextView)?.text?.toString()?.takeIf { it.isNotBlank() }
        val groupText = if (view is ViewGroup) collectFocusText(view).takeIf { it.isNotBlank() } else null
        return FocusBookmark(resourceName, marker, text, groupText)
    }

    private fun collectFocusText(view: View): String {
        val values = ArrayList<String>(3)
        fun collect(node: View) {
            if (values.size >= 3) return
            if (node is TextView) {
                node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let(values::add)
            } else if (node is ViewGroup) {
                for (index in 0 until node.childCount) collect(node.getChildAt(index))
            }
        }
        collect(view)
        return values.joinToString("|")
    }

    private fun restoreFocusBookmark(bookmark: FocusBookmark?, preferredView: View? = null) {
        if (bookmark == null && preferredView == null) return
        val serial = ++focusRestoreSerial
        val settingsList = songList
        val settingsAdapter = settingsList?.adapter as? SettingsListAdapter
        val settingsPosition = bookmark?.marker?.let { marker ->
            settingsAdapter?.positionForMarker(marker)
        }
        if (settingsList != null && settingsAdapter != null && settingsPosition != null) {
            settingsAdapter.requestFocusAt(settingsList, settingsPosition)
            return
        }
        var restored = false
        listOf(0L, 60L, 180L, 450L, 900L).forEach { delay ->
            main.postDelayed({
                if (restored || serial != focusRestoreSerial) return@postDelayed
                val target = preferredView?.takeIf { it.isAttachedToWindow && it.isShown && it.isEnabled && it.isFocusable }
                    ?: bookmark?.let { findFocusTarget(window.decorView, it) }
                if (target != null) {
                    restored = target.requestFocus() || target.requestFocusFromTouch()
                    if (restored) {
                        target.refreshDrawableState()
                        target.jumpDrawablesToCurrentState()
                        target.invalidate()
                    }
                }
            }, delay)
        }
    }

    private fun findFocusTarget(root: View, bookmark: FocusBookmark): View? {
        var textMatch: View? = null
        var groupMatch: View? = null
        fun visit(view: View): View? {
            if (view.visibility != View.VISIBLE || !view.isShown || !view.isEnabled) return null
            if (view.isFocusable) {
                val resourceName = if (view.id != View.NO_ID) {
                    runCatching { resources.getResourceName(view.id) }.getOrNull()
                } else null
                if (bookmark.resourceName != null && resourceName == bookmark.resourceName) return view
                if (bookmark.marker != null && view.focusMarker() == bookmark.marker) return view
                if (textMatch == null && bookmark.text != null &&
                    (view as? TextView)?.text?.toString() == bookmark.text
                ) textMatch = view
                if (groupMatch == null && bookmark.groupText != null && view is ViewGroup &&
                    collectFocusText(view) == bookmark.groupText
                ) groupMatch = view
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) visit(view.getChildAt(index))?.let { return it }
            }
            return null
        }
        return visit(root) ?: textMatch ?: groupMatch
    }

    private fun isDescendantOf(view: View, ancestor: View?): Boolean {
        if (ancestor == null) return false
        var current: View? = view
        while (current != null) {
            if (current === ancestor) return true
            current = current.parent as? View
        }
        return false
    }

    private fun prepareTvFocusableTree(view: View) {
        if (view.isClickable && view.visibility == View.VISIBLE && view.isEnabled) {
            TvFocusStyler.install(view)
            if (view.contentDescription.isNullOrBlank()) {
                val spoken = when (view) {
                    is TextView -> view.text?.toString()?.trim().orEmpty()
                    is ViewGroup -> view.visibleTextLabel()
                    else -> ""
                }
                if (spoken.isNotEmpty()) view.contentDescription = spoken
            }
        }
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) prepareTvFocusableTree(view.getChildAt(index))
        }
    }

    private fun showFavorites() {
        setPage("收藏")
        content!!.removeAllViews()
        val panel = panel()
        content!!.addView(panel, LinearLayout.LayoutParams(-1, -1))
        panel.addView(sectionTitle("我的收藏"))
        songList = listView()
        songAdapter = tvAdapter()
        songList!!.setAdapter(songAdapter)
        songList!!.setOnItemClickListener(OnItemClickListener { p: AdapterView<*>?, v: View?, pos: Int, id: kotlin.Long ->
            handleSong(
                visibleSongs.get(pos)
            )
        })
        songList!!.setOnItemLongClickListener(OnItemLongClickListener { p: AdapterView<*>?, v: View?, pos: Int, id: kotlin.Long ->
            showSongActions(visibleSongs.get(pos))
            true
        })
        panel.addView(songList, LinearLayout.LayoutParams(-1, 0, 1f))
        visibleSongs.clear()
        for (song in library.allSongs()) {
            if (store.isFavorite(song)) visibleSongs.add(song)
        }
        renderSongs()
    }

    private fun showPlaylists() {
        setPage("歌单")
        content!!.removeAllViews()
        val left = panel()
        content!!.addView(left, LinearLayout.LayoutParams(dp(300), -1))
        left.addView(sectionTitle("我的歌单"))
        for (playlist in store.playlists) {
            left.addView(
                button(
                    playlist + "  " + store.songsInPlaylist(playlist).size,
                    View.OnClickListener { v: View? -> showPlaylistSongs(playlist) })
            )
        }
        left.addView(
            button(
                "新建歌单",
                View.OnClickListener { v: View? -> showCreatePlaylistDialog() })
        )
        val right = panel()
        content!!.addView(right, LinearLayout.LayoutParams(0, -1, 1f))
        right.addView(sectionTitle("歌单歌曲"))
        right.addView(
            label(
                "选择左侧歌单查看歌曲；在点歌、排行、歌星等页面长按歌曲可加入或移出歌单。",
                20,
                Color.LTGRAY
            )
        )
    }

    private fun showPlaylistSongs(playlist: String) {
        setPage("歌单")
        content!!.removeAllViews()
        val left = panel()
        content!!.addView(left, LinearLayout.LayoutParams(dp(300), -1))
        left.addView(sectionTitle("我的歌单"))
        for (item in store.playlists) {
            left.addView(
                button(
                    (if (item == playlist) "> " else "") + item + "  " + store.songsInPlaylist(item).size,
                    View.OnClickListener { v: View? -> showPlaylistSongs(item) })
            )
        }
        left.addView(
            button(
                "新建歌单",
                View.OnClickListener { v: View? -> showCreatePlaylistDialog() })
        )

        val right = panel()
        content!!.addView(right, LinearLayout.LayoutParams(0, -1, 1f))
        right.addView(sectionTitle(playlist))
        songList = listView()
        songAdapter = tvAdapter()
        songList!!.setAdapter(songAdapter)
        songList!!.setOnItemClickListener(OnItemClickListener { p: AdapterView<*>?, v: View?, pos: Int, id: kotlin.Long ->
            handleSong(
                visibleSongs.get(pos)
            )
        })
        songList!!.setOnItemLongClickListener(OnItemLongClickListener { p: AdapterView<*>?, v: View?, pos: Int, id: kotlin.Long ->
            showSongActions(visibleSongs.get(pos))
            true
        })
        right.addView(songList, LinearLayout.LayoutParams(-1, 0, 1f))
        visibleSongs.clear()
        for (song in library.allSongs()) {
            if (store.isInPlaylist(playlist, song)) visibleSongs.add(song)
        }
        renderSongs()
    }

    private fun showPlaylistPicker(song: Song) {
        val items: Array<String> = Array(store.playlists.size) { "" }
        for (i in store.playlists.indices) {
            val playlist = store.playlists.get(i)
            items[i] = (if (store.isInPlaylist(playlist, song)) "移出 " else "加入 ") + playlist
        }
        tvDialog()
            .setTitle("选择歌单")
            .setItems(
                items,
                DialogInterface.OnClickListener { dialog: DialogInterface?, which: Int ->
                    val playlist = store.playlists.get(which)
                    val added = store.togglePlaylistSong(playlist, song)
                    saveState()
                    toast((if (added) "已加入：" else "已移出：") + playlist)
                    if ("歌单" == currentPage) showPlaylistSongs(playlist)
                })
            .create().showForTv()
    }

    companion object {
        // ===== 歌曲源设备身份(用于 w.w345.my 等歌曲源的保活/认证伪装) =====
        // 歌曲源通过共享后台按 device 判定合法性, App 会向 hbeat.ktvsky.com
        // 周期心跳(whoami)维持设备活跃;本 App 若不做心跳,设备可能被判为不合法而限流。
        // 设备 MAC 取本机「当前在用网卡」的硬件地址(见 DeviceMac, 读不到时回退历史抓包值);
        // 抓包时原版 App 的 _mac / androidid / _cid 三者同值, 这里保持该一致性。
        // sn 见 KtvJsBridge.DEVICE_SN。
        private const val LEGACY_PACKAGE = "com.origjoy.local.ktv"
        private const val LEGACY_KTV_ID = "10006789"        // 门店/包厢 id
        private const val HEARTBEAT_INTERVAL_MS = 3600_000L
        /** 找歌页标题栏里两个入口的编号，与页签编号错开。 */
        private const val TAB_LANGUAGES = -2
        private const val TAB_SOURCES = -3
        /** 来源大多很快返回，过了这么久还在找才说，免得文字闪一下。 */
        private const val QUICK_NOTICE_DELAY_MS = 450L
        /** 公放候选预热时，外部目录扫描（可能遍历 /storage/ 各挂载点）的超时上限。 */
        private const val RANDOM_SCAN_TIMEOUT_MS = 4_000L

        // ===== 主题色(对标原版麦动 配色) =====
        /** 主背景:极深蓝黑(原版 #080C12 系)  */
        private val BG = Color.rgb(8, 12, 18)

        /** 面板背景:深蓝灰(原版卡片底色)  */
        private val PANEL = Color.rgb(22, 31, 42)

        /** 次级面板:更深(列表区背景)  */
        private val PANEL_2 = Color.rgb(15, 22, 31)

        /** 焦点色:青绿色(原版选中态)  */
        private val FOCUS = Color.rgb(39, 204, 164)

        /** 金色:标题与高亮(原版 color_yellow_3 #FFE363 系)  */
        private val GOLD = Color.rgb(245, 190, 89)

        /** 强调红:选中态/激活态(原版 color_red #FD3359)  */
        private val ACCENT_RED = Color.rgb(253, 51, 89)

        /** 文本白:主文本色(原版 color_white_3 #F1F1F1)  */
        private val TEXT_WHITE = Color.rgb(241, 241, 241)

        /** 次要文本:70% 透明白(原版 color_white_3_70)  */
        private val TEXT_DIM = Color.argb(180, 241, 241, 241)

        /** 导航选中背景:半透明红  */
        private val NAV_SELECTED = Color.argb(50, 253, 51, 89)

        /** 分割线颜色  */
        private val DIVIDER = Color.argb(80, 241, 241, 241)
        private const val PREFS = "ktv"
        private const val KEY_CATALOG_URL = "catalog_url"

        private const val TAG = "MainActivity"
    }
}
