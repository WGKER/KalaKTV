package com.local.ktv

import android.content.Context
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.widget.ProgressBar
import kotlin.math.log10
import kotlin.math.roundToInt
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.kalaktv.tv.mic.MicMixer
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.kalaktv.tv.local.LocalHttpServer
import com.kalaktv.tv.local.LocalSignalHub
import com.kalaktv.tv.mic.MicEngine
import com.kalaktv.tv.mic.SignalClient
import okhttp3.OkHttpClient
import java.security.KeyPairGenerator
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/** 只负责手机麦。点歌、播放、队列和外接麦沿用麦动。 */
class PhoneMic(private val ctx: Context) {
    private val signal = LocalSignalHub()
    private val http = OkHttpClient()
    private var mic = newEngine()
    private var released = false
    /** 手机麦面板开着时的收音电平刷新。退到后台暂停，回来继续。 */
    private var meter: Pair<View, Runnable>? = null

    private fun newEngine() = MicEngine(ctx, http, ctx.getSharedPreferences("mic", 0))
    private val ws: (LocalHttpServer.WsConn, LocalHttpServer.HttpRequest) -> LocalHttpServer.WsListener? =
        { _, req -> if (req.path == "/ws/signal") signal.attach(req) else null }
    private val server = LocalHttpServer({ LocalHttpServer.HttpResponse(status = 404) }, ws)
    private val web = LocalHttpServer(::serve, ws, LocalHttpServer.Options(
        serverSocketFactory = { localTls().serverSocketFactory.createServerSocket() }
    ))

    val androidPort get() = server.port.takeIf { server.isRunning && it > 0 }
    val webPort get() = web.port.takeIf { web.isRunning && it > 0 }

    private fun serve(req: LocalHttpServer.HttpRequest): LocalHttpServer.HttpResponse {
        val file = req.path.removePrefix("/phone/").ifEmpty { "index.html" }
        val mime = when (file) {
            "index.html" -> "text/html"
            "app.js", "pcm-worklet.js" -> "application/javascript"
            "style.css" -> "text/css"
            else -> return LocalHttpServer.HttpResponse(status = 404)
        }
        val data = ctx.assets.open("phone/$file").use { it.readBytes() }
        // 这里只提供麦克风信令。旧版 NAS 的房间和点歌接口不在这个端口。
        val body = if (file == "index.html") data.decodeToString()
            .replace("<head>", """<head><meta name="kala-mic-only" content="true">""").encodeToByteArray() else data
        return LocalHttpServer.HttpResponse.bytes(body, mime)
    }

    // 每台电视使用自己的 AndroidKeyStore 密钥，手机打开 HTTPS 页面时需信任本机证书。
    private fun localTls(): SSLContext {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!keys.containsAlias("phone_mic_tls")) {
            val spec = KeyGenParameterSpec.Builder("phone_mic_tls", KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                .build()
            KeyPairGenerator.getInstance("EC", "AndroidKeyStore").apply { initialize(spec) }.generateKeyPair()
        }
        val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        km.init(keys, null)
        return SSLContext.getInstance("TLS").apply { init(km.keyManagers, null, null) }
    }

    fun volume(value: Int) = mic.applySettings(value, "mid")
    /** 主线程调用。[release] 之后可以再次启动，端口不变，手机会自动重连。 */
    fun start(value: Int) {
        if (released) {
            val panelRefresh = mic.onChange
            mic = newEngine().also { it.onChange = panelRefresh }
            released = false
            meter?.let { (panel, tick) -> panel.post(tick) }
        }
        try {
            val port = server.start(18081)
            volume(value)
            mic.start(SignalClient.urlFor("http://127.0.0.1:$port", "maidong"))
        } catch (e: Exception) {
            server.stop()
            android.util.Log.e("PhoneMic", "手机麦启动失败，保留麦动播放", e)
            return
        }
        try {
            web.start(18443)
        } catch (e: Exception) {
            android.util.Log.e("PhoneMic", "网页麦 HTTPS 启动失败，保留 Android 麦", e)
        }
    }

    fun controls(activity: MainActivity, dialog: AlertDialog, address: String, fit: (View) -> Unit): View {
        val glass = activity.glass
        fun dp(x: Int) = (x * activity.resources.displayMetrics.density).toInt()
        fun label(str: String, size: Float = 15f) = TextView(activity).apply {
            text = str
            textSize = size
            setTextColor(glass.skin.text)
            gravity = Gravity.CENTER_VERTICAL
        }
        fun button(text: String, action: () -> Unit) = label(text, 14f).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            isFocusable = true
            setOnClickListener { action() }
            glass.action(this)
        }
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = glass.ui.panelBg()
            setPadding(dp(24), dp(16), dp(24), dp(16))
            TvFocusStyler.suppressFill(this)
        }
        val close = button("关闭") { dialog.dismiss() }
        panel.addView(LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(label("手机麦克风", 21f), LinearLayout.LayoutParams(0, -2, 1f))
            if (androidPort != null) addView(button("扫码配对") { activity.showMobileRemoteDialog() },
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(10) })
            addView(close)
        })
        val connection = when {
            !server.isRunning -> "手机麦服务未启动，请重启应用"
            !LocalRemoteServer.isPrivateIpv4(address) -> "请将电视和手机连接到同一局域网"
            else -> "安卓 App    http://$address:${server.port}\n" +
                if (web.isRunning) "网页麦    https://$address:${web.port}/phone/#/mic" else "网页麦暂不可用"
        }
        panel.addView(label(connection, 14f).apply { setPadding(0, dp(8), 0, dp(8)) })
        val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(rows)
        val hint = label("确认进入调节，左右调音量，再按确认退出。100% 为原音量。", 13f)
        hint.setTextColor(glass.skin.muted)
        panel.addView(hint)
        val meters = mutableMapOf<String, ProgressBar>()
        val updateVolumes = mutableListOf<() -> Unit>()
        val tick = object : Runnable {
            override fun run() {
                for ((id, meter) in meters) {
                    val peak = mic.readMeter(id)
                    // -60 至 0 dBFS，静音直接归零。只代表收到的输入，调节播放音量不影响读数。
                    val db = if (peak == 0) -60 else (20 * log10(peak / 32768.0)).roundToInt()
                    val color = when {
                        db >= -3 -> 0xffff6974.toInt()
                        db >= -12 -> 0xffffbf47.toInt()
                        else -> 0xff59dfb5.toInt()
                    }
                    if (meter.progressTintList?.defaultColor != color) meter.progressTintList = ColorStateList.valueOf(color)
                    meter.progress = (60 + db).coerceAtLeast(0)
                }
                panel.postDelayed(this, 100)
            }
        }
        var devices: List<Triple<String, String, String>>? = null
        fun refresh() {
            val inputs = mic.mics()
            val current = inputs.map { Triple(it.id, it.kind, it.name) }
            if (devices == current) {
                updateVolumes.forEach { it() }
                return
            }
            meters.clear()
            updateVolumes.clear()
            val previous = panel.findFocus()?.tag
            devices = current
            rows.removeAllViews()
            hint.visibility = if (inputs.isEmpty()) View.GONE else View.VISIBLE
            if (inputs.isEmpty()) rows.addView(label("还没有手机开麦。连接后可单独调节每支麦。").apply {
                setPadding(0, dp(22), 0, dp(10))
            })
            for (input in inputs) {
                val key = input.id
                var muted = mic.isMuted(key)
                val amount = label("", 16f).apply { gravity = Gravity.CENTER }
                val slider = EqSlider(activity).apply {
                    tag = "level:$key"
                    setRange(0f, MicMixer.MAX_LEVEL.toFloat(), MicMixer.MAX_LEVEL / 5)
                    setLevel(mic.levelOf(key).toFloat())
                }
                lateinit var toggle: TextView
                toggle = button("") {
                    if (mic.setLevel(key, slider.level().toInt(), !muted)) {
                        muted = !muted
                        slider.alpha = if (muted) 0.4f else 1f
                        toggle.text = if (muted) "取消静音" else "静音"
                    }
                }.apply {
                    tag = "mute:$key"
                    text = if (muted) "取消静音" else "静音"
                }
                val name = input.name.ifBlank { "手机" } + "  ·  " +
                    (when (input.kind) { "web" -> "网页"; "android" -> "Android"; else -> "手机" }) + "  " + key.takeLast(4)
                slider.contentDescription = name
                slider.alpha = if (muted) 0.4f else 1f
                amount.text = "${slider.level().toInt()}%"
                slider.onLevelChanged = { value, user ->
                    if (user && mic.setLevel(key, value.toInt(), muted)) amount.text = "${value.toInt()}%"
                }
                updateVolumes += {
                    val value = mic.levelOf(key)
                    slider.setLevel(value.toFloat())
                    amount.text = "$value%"
                }
                val meter = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                    isIndeterminate = false
                    max = 60
                    progressBackgroundTintList = ColorStateList.valueOf(glass.skin.muted and 0xffffff or 0x40000000)
                    contentDescription = "$name 收音电平"
                }
                meters[key] = meter
                rows.addView(LinearLayout(activity).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(10), 0, 0)
                    addView(label(name).apply {
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(label("收音", 13f).apply { setPadding(dp(8), 0, dp(8), 0) })
                    addView(meter, LinearLayout.LayoutParams(0, dp(14), 0.6f))
                })
                rows.addView(LinearLayout(activity).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(slider, LinearLayout.LayoutParams(0, dp(40), 1f))
                    addView(amount, dp(74), -2)
                    addView(toggle, dp(96), -2)
                })
            }
            if (dialog.isShowing) fit(panel)
            val target = when {
                previous != null -> rows.findViewWithTag<View>(previous) ?: close
                inputs.isEmpty() -> close
                else -> rows.findViewWithTag<View>("level:${inputs.first().id}")
            }
            target.requestFocus()
        }
        panel.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                mic.onChange = ::refresh
                refresh()
                meter = panel to tick
                panel.post(tick)
            }
            override fun onViewDetachedFromWindow(v: View) {
                panel.removeCallbacks(tick)
                meter = null
                mic.onChange = null
            }
        })
        refresh()
        return panel
    }

    fun release() {
        if (released) return
        released = true
        meter?.let { (panel, tick) -> panel.removeCallbacks(tick) }
        mic.release()
        server.stop()
        web.stop()
    }
}
