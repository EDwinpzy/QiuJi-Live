package com.qiubo.optimaltv.playback

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

/**
 * 直播流解密桥（端口 127.0.0.1:8091，2026-08-29 需求 足球#1）：
 *
 * 后端 proxy.py 在安卓模式（ANDROID_MODE）下把播放器混淆页 POST 到
 * http://127.0.0.1:8091/decrypt，期望返回 {"url": "<m3u8 直链>"}。
 * 此前的 QuickJS 方案未落地，端口无人监听 → 直播全部「信号尚未开播/解析失败」。
 *
 * 实现：无头 WebView 是设备上唯一与源站浏览器同源的 JS 引擎——
 * 把播放器页以 wtmdjxkq.com 为 base 加载，先注入 document.write 缓冲钩子，
 * 轮询缓冲直到出现 m3u8.html?id=（或 .m3u8 直链），提取后按原 extract 语义返回。
 * 与 node 版 decrypt_stream.js 同语义：只读取脚本写出的内容，不跟随跳转。
 */
object StreamDecryptServer {
    private const val TAG = "OTV-Decrypt"
    private const val PORT = 8091
    private const val PLAYER_HOST = "http://wtmdjxkq.com/"

    /**
     * 解密池大小（2026-09-07 需求②）：旧版单 WebView 全局锁串行解密，每源 1.5~12s，
     * 大场次 10+ 源排队到分钟级才凑齐信号源选择条。无头 WebView 的耗时大头是等页面
     * JS 异步写出地址（postDelayed 轮询不占主线程），多实例并行是真并行；
     * 3 个兼顾吞吐与低端设备内存（~20-40MB/实例）。首实例照旧延迟 1.2s 预建，
     * 其余按需懒建（并发到来才补第二个/第三个）。
     */
    private const val POOL_SIZE = 3
    /** 解密页卸载后仍可能排队发出一次音频焦点请求，保留短暂判定窗口。 */
    private const val DECRYPT_AUDIO_GUARD_MS = 1_500L

    /** 注入在播放器脚本之前：接管 document.write/writeln，把写出的内容缓冲进 window.__otv */
    private const val HOOK_JS =
        "<script>window.__otv='';" +
            "(function(){var o=document.write.bind(document),ol=document.writeln.bind(document);" +
            "document.write=function(s){window.__otv+=String(s);};document.writeln=function(s){window.__otv+=String(s);};})();" +
            "</script>"

    /** Poll both legacy document.write output and encrypted players' resolved URL. */
    private const val READ_JS =
        "(function(){var w=window.__otv||'';" +
            "try{if(typeof originalUrl==='string')w+='\\n'+originalUrl;}catch(e){}" +
            "try{if(typeof m3u8Url==='string')w+='\\n'+m3u8Url;}catch(e){}" +
            "return w;})()"

    @Volatile private var started = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pool = arrayOfNulls<WebView>(POOL_SIZE)
    private var appContext: Context? = null
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var connPool: java.util.concurrent.ExecutorService? = null
    private val consecutiveTimeouts = java.util.concurrent.atomic.AtomicIntegerArray(POOL_SIZE)
    private val activeDecrypts = java.util.concurrent.atomic.AtomicInteger(0)
    private val pendingUnloads = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var lastDecryptFinishedAtMs = 0L

    /** 解密并发闸：池里每个 WebView 一张票；解密段持票执行（替代旧全局 synchronized） */
    private val poolSem = java.util.concurrent.Semaphore(POOL_SIZE, true)

    fun ensureStarted(context: Context) {
        appContext = context.applicationContext
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
            // v1.8（2026-08-30）加固：accept 循环外层自愈——实测桥线程会因 socket 异常
            // 静默退出且无任何重启方（直播全部假死 70s/请求）；现在捕获后 1s 重听。
            // 连接处理挪到 4 线程池：单个慢连接（如读了半截头就断）不再卡死整个桥。
            val executor = java.util.concurrent.Executors.newFixedThreadPool(4) { r ->
                Thread(r, "otv-decrypt-conn").apply { isDaemon = true }
            }
            connPool = executor
            Thread {
                while (started) {
                    try {
                        ServerSocket(PORT, 8, InetAddress.getByName("127.0.0.1")).use { server ->
                            serverSocket = server
                            Log.i(TAG, "decrypt bridge listening :$PORT")
                            while (started) {
                                val sock = server.accept()
                                executor.execute {
                                    runCatching { handle(sock) }
                                        .onFailure {
                                            Log.w(TAG, "decrypt request failed: ${it.message}")
                                            runCatching { sock.close() }
                                        }
                                }
                            }
                        }
                        return@Thread
                    } catch (e: Exception) {
                        if (!started) return@Thread
                        Log.e(TAG, "decrypt bridge crashed (${e.message}) → 1s 后重启监听")
                        try { Thread.sleep(1_000) } catch (_: InterruptedException) { return@Thread }
                    } finally {
                        serverSocket = null
                    }
                }
            }.apply { isDaemon = true; name = "otv-decrypt" }.start()
        }
    }

    /** 长时体检用（2026-09-16）：解密池已建实例数。0 = 换源/解析必失败（池被回收或
     *  渲染进程死亡），是「切信号源没反应」的现场指标。仅主线程读。 */
    fun readySlots(): Int = runCatching { pool.count { it != null } }.getOrDefault(-1)

    /**
     * True while a player page is executing or shortly after it was unloaded. Media3 uses this
     * narrow window to distinguish an internal decrypt-page focus interruption from a genuine
     * request made by another app.
     */
    fun mayHaveInterruptedAudioFocus(nowMs: Long = android.os.SystemClock.elapsedRealtime()): Boolean =
        activeDecrypts.get() > 0 ||
            pendingUnloads.get() > 0 ||
            (lastDecryptFinishedAtMs > 0L && nowMs - lastDecryptFinishedAtMs <= DECRYPT_AUDIO_GUARD_MS)

    /** Rebuild every WebView slot while keeping the local bridge available. */
    fun reset() {
        Log.w(TAG, "decrypt bridge reset")
        mainHandler.post {
            for (slot in pool.indices) {
                rebuildSlot(slot)
                consecutiveTimeouts.set(slot, 0)
            }
        }
    }

    /** Explicit app exit: close the listener, workers and WebView renderer pool. */
    fun shutdown() {
        if (!started) return
        started = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        connPool?.shutdownNow()
        connPool = null
        // This is a terminal process shutdown. reset() posts WebView rebuilds to the main thread,
        // which only adds work while the Activity is finishing and the process is about to exit.
        Log.i(TAG, "decrypt bridge shutdown")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebView(context: Context, slot: Int): WebView {
        pool[slot]?.let { return it }
        val latch = CountDownLatch(1)
        val ref = AtomicReference<WebView>()
        mainHandler.post {
            try {
                ref.set(createWebViewLocked(context, slot))
            } catch (e: Throwable) {
                Log.e(TAG, "webview create failed: ${e.message}")
            } finally {
                latch.countDown()
            }
        }
        latch.await(5, TimeUnit.SECONDS)
        return ref.get() ?: throw IllegalStateException("WebView 不可用")
    }

    /** 仅主线程调用：真正创建 WebView 并记入池（重复调用幂等；槽位越界时收拢到合法区间） */
    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebViewLocked(context: Context, slot: Int): WebView {
        val s = slot.coerceIn(0, POOL_SIZE - 1)
        pool[s]?.let { return it }
        return WebView(context).apply {
            // 解密只需要执行播放器页脚本并读取地址，绝不能让它播放声音。
            // 某些播放器页会自动创建媒体元素并请求音频焦点；ExoPlayer 收到永久焦点丢失后
            // 会把 playWhenReady 置为 false，导致直播在补搜期间无声停住。
            runCatching {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) {
                    WebViewCompat.setAudioMuted(this, true)
                }
            }.onFailure { Log.w(TAG, "webview mute unavailable: ${it.message}") }
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                blockNetworkImage = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            }
            layout(0, 0, 1280, 720)
            // ⑬（2026-09-08 需求⑬）解密池自愈：反复加载混淆播放器页（每场 10+ 源，
            // 每源一整页 JS）数小时后渲染进程必然内存崩溃；旧版无此回调，僵死 WebView
            // 永久留在池里——每次解密空等 12s 超时，三槽全僵 = 所有信号源解析失败
            // （「看半小时后所有信号源都失效」的设备端根因）。返回 true 自处理：
            // 主线程销毁并清槽，下个请求 ensureWebView 懒建新实例。
            webViewClient = object : android.webkit.WebViewClient() {
                override fun onRenderProcessGone(
                    view: WebView,
                    detail: android.webkit.RenderProcessGoneDetail,
                ): Boolean {
                    Log.e(TAG, "render gone slot=$s crashed=${detail.didCrash()} → 销毁重建")
                    // 回调在主线程：rebuildSlot 自带 destroy（view 即 pool[s]，幂等清理）
                    rebuildSlot(s)
                    return true
                }
            }
            pool[s] = this
        }
    }

    /** 仅主线程调用：销毁并清空槽位（渲染进程死亡/僵死自愈；进行中的解密会在
     * evaluateJavascript 抛 IllegalStateException → 已 runCatching 兜住按超时返回 null） */
    private fun rebuildSlot(slot: Int) {
        val wv = pool[slot] ?: return
        pool[slot] = null
        consecutiveTimeouts.set(slot, 0)
        runCatching { wv.destroy() }
    }

    /** 单连接处理：POST /decrypt body={"html","matchId"} → {"url":...}
     *  v1.8：头部行数设上限（畸形连接不会无限占线程）；解密段从池里取一个 WebView
     *  并发执行（旧版单实例串行是信号源补齐慢的根因之一） */
    private fun handle(sock: Socket) {
        sock.use { s ->
            s.soTimeout = 90_000
            val request = try {
                StreamDecryptHttpPolicy.read(s.getInputStream())
            } catch (failure: IllegalArgumentException) {
                Log.w(TAG, "decrypt request rejected: ${failure.message}")
                respond(s, """{"url":null,"error":"bad request"}""")
                return
            }
            if (!request.path.startsWith("/decrypt")) {
                respond(s, """{"url":null,"error":"unknown path"}""")
                return
            }
            val json = runCatching { JSONObject(request.body) }.getOrElse {
                respond(s, """{"url":null,"error":"bad json"}""")
                return
            }
            val html = json.optString("html")
            val matchId = json.optString("matchId", "0")
            val baseUrl = if (json.isNull("baseUrl")) "" else json.optString("baseUrl")
            if (html.isBlank()) {
                respond(s, """{"url":null,"error":"empty html"}""")
                return
            }
            val url = runCatching { decryptPooled(html, matchId, baseUrl) }
                .onFailure { Log.w(TAG, "decrypt pooled failed: ${it.message}") }
                .getOrNull()
            Log.i(TAG, "decrypt match=$matchId → ${if (url != null) "OK" else "no url"}")
            respond(s, JSONObject().apply { put("url", url ?: JSONObject.NULL) }.toString())
        }
    }

    private fun respond(sock: Socket, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        sock.getOutputStream().write(
            ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray() + bytes,
        )
        sock.getOutputStream().flush()
    }

    /** 池化解密：阻塞取票 → 就近取空闲槽（懒建 WebView）→ 解密 → 还票 */
    private fun decryptPooled(html: String, matchId: String, baseUrl: String): String? {
        val ctx = appContext ?: return null
        poolSem.acquire()
        try {
            val slot = freeSlot()
            if (slot < 0) return null
            activeDecrypts.incrementAndGet()
            try {
                val webView = ensureWebView(ctx, slot)
                return try {
                    decrypt(webView, html, matchId, baseUrl, slot)
                } finally {
                    // A resolved page may leave an autoplay media element alive. Unload it before
                    // the slot becomes reusable so it cannot request audio focus after decryption.
                    pendingUnloads.incrementAndGet()
                    mainHandler.post {
                        try {
                            if (pool[slot] === webView) {
                                runCatching {
                                    webView.stopLoading()
                                    webView.loadUrl("about:blank")
                                }.onFailure { Log.w(TAG, "webview unload failed slot=$slot: ${it.message}") }
                            }
                        } finally {
                            pendingUnloads.decrementAndGet()
                            lastDecryptFinishedAtMs = android.os.SystemClock.elapsedRealtime()
                        }
                    }
                }
            } finally {
                activeDecrypts.decrementAndGet()
                freeSlot(slot)
            }
        } finally {
            poolSem.release()
        }
    }

    private val slotLock = Object()
    private val slotBusy = BooleanArray(POOL_SIZE)

    private fun freeSlot(): Int {
        synchronized(slotLock) {
            for (i in 0 until POOL_SIZE) {
                if (!slotBusy[i]) {
                    slotBusy[i] = true
                    return i
                }
            }
        }
        return -1
    }

    private fun freeSlot(i: Int) {
        synchronized(slotLock) { slotBusy[i] = false }
    }

    /** 加载播放器页并轮询写缓冲，提取流地址；超时返回 null（后端报「未开播」语义）。
     *  ⑬（2026-09-08）：零回调检测——12s 内 evaluateJavascript 一次回调都没有
     *  （正常未开播页也会秒回空串）说明该 WebView 已僵死（渲染进程死亡但回调未触发的
     *  形态，如 GPU 进程崩溃），返回 null 的同时请求主线程重建该槽，不留给下次再超时。 */
    private fun decrypt(
        wv: WebView,
        html: String,
        matchId: String,
        requestedBaseUrl: String,
        slot: Int,
    ): String? {
        val latch = CountDownLatch(1)
        val result = AtomicReference<String?>(null)
        val callbacks = java.util.concurrent.atomic.AtomicInteger(0)
        var polls = 0
        fun poll() {
            polls++
            mainHandler.post {
                // 槽位 WebView 可能在本次解密进行中被 rebuildSlot 销毁（渲染进程
                // 崩溃自愈）——evaluateJavascript 会抛 IllegalStateException，按超时返回
                runCatching {
                    wv.evaluateJavascript(READ_JS) { quoted ->
                        callbacks.incrementAndGet()
                        // evaluateJavascript 返回值是 JSON 字符串字面量，反转义为原始文本
                        val raw = runCatching {
                            org.json.JSONTokener(quoted.trim()).nextValue().toString()
                        }.getOrDefault("")
                        extractUrl(raw)?.let {
                            result.set(it)
                            latch.countDown()
                            return@evaluateJavascript
                        }
                        if (polls < 30) mainHandler.postDelayed({ poll() }, 300)
                        else latch.countDown()
                    }
                }.onFailure {
                    Log.w(TAG, "poll failed slot=$slot: ${it.message}")
                    latch.countDown()
                }
            }
        }
        mainHandler.post {
            try {
                // base 带上播放器路径+id：与源站 iframe 环境一致（location.href 含 matchId）
                wv.loadDataWithBaseURL(
                    StreamDecryptPolicy.baseUrl(
                        requestedBaseUrl,
                        PLAYER_HOST + "ballbar.php?id=" + matchId,
                    ),
                    HOOK_JS + html,
                    "text/html",
                    "utf-8",
                    null,
                )
                mainHandler.postDelayed({ poll() }, 400)
            } catch (e: Throwable) {
                Log.w(TAG, "load failed: ${e.message}")
                latch.countDown()
            }
        }
        latch.await(12, TimeUnit.SECONDS)
        val found = result.get()
        if (found != null) {
            consecutiveTimeouts.set(slot, 0)
        } else if (callbacks.get() == 0 && polls > 0) {
            Log.e(TAG, "slot=$slot 疑似僵死（零回调）→ 请求重建")
            mainHandler.post { rebuildSlot(slot) }
        } else if (consecutiveTimeouts.incrementAndGet(slot) >= 2) {
            Log.e(TAG, "slot=$slot 连续两次未解出地址 → 请求重建")
            mainHandler.post { rebuildSlot(slot) }
        }
        return found
    }

    /** 与 node/QuickJS 版 extractStreamUrl 同语义：m3u8.html?id= 优先，.m3u8 直链兜底 */
    private fun extractUrl(written: String): String? {
        return StreamDecryptPolicy.extractUrl(written)
    }
}

internal data class StreamDecryptRequest(val path: String, val body: String)

/**
 * Reads one local HTTP request without mixing byte and character lengths.
 *
 * JSON is UTF-8, so Content-Length counts bytes rather than decoded characters. Reading the
 * body through a character reader can truncate or corrupt a player page containing multibyte
 * text. Headers stay byte-oriented and the body is decoded only after all declared bytes arrive.
 */
internal object StreamDecryptHttpPolicy {
    private const val MAX_HEADER_BYTES = 16 * 1024
    private const val MAX_BODY_BYTES = 8 * 1024 * 1024

    fun read(input: InputStream): StreamDecryptRequest {
        val buffered = input.buffered()
        val headerBytes = ByteArrayOutputStream()
        var delimiterState = 0
        while (delimiterState < 4) {
            val next = buffered.read()
            if (next < 0) throw IllegalArgumentException("incomplete headers")
            headerBytes.write(next)
            if (headerBytes.size() > MAX_HEADER_BYTES) {
                throw IllegalArgumentException("headers too large")
            }
            delimiterState = when {
                delimiterState == 0 && next == '\r'.code -> 1
                delimiterState == 1 && next == '\n'.code -> 2
                delimiterState == 2 && next == '\r'.code -> 3
                delimiterState == 3 && next == '\n'.code -> 4
                next == '\r'.code -> 1
                else -> 0
            }
        }

        val headerText = headerBytes.toByteArray().toString(Charsets.ISO_8859_1)
        val lines = headerText.split("\r\n")
        val requestParts = lines.firstOrNull().orEmpty().split(' ').filter { it.isNotBlank() }
        if (requestParts.size < 2 || !requestParts[0].equals("POST", ignoreCase = true)) {
            throw IllegalArgumentException("unsupported method")
        }

        var contentLength: Int? = null
        for (line in lines.drop(1)) {
            if (line.isBlank()) continue
            val name = line.substringBefore(':', "").trim()
            val value = line.substringAfter(':', "").trim()
            when {
                name.equals("Content-Length", ignoreCase = true) -> {
                    val parsed = value.toIntOrNull()
                        ?: throw IllegalArgumentException("invalid content length")
                    if (contentLength != null && contentLength != parsed) {
                        throw IllegalArgumentException("conflicting content length")
                    }
                    contentLength = parsed
                }
                name.equals("Transfer-Encoding", ignoreCase = true) ->
                    throw IllegalArgumentException("transfer encoding unsupported")
            }
        }
        val length = contentLength ?: throw IllegalArgumentException("missing content length")
        if (length < 0 || length > MAX_BODY_BYTES) {
            throw IllegalArgumentException("body too large")
        }

        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val count = buffered.read(body, read, length - read)
            if (count < 0) throw IllegalArgumentException("incomplete body")
            read += count
        }
        return StreamDecryptRequest(requestParts[1], body.toString(Charsets.UTF_8))
    }
}

/** Pure validation and extraction rules shared by the local decrypt bridge. */
internal object StreamDecryptPolicy {
    /** New encrypted players must use their real public HTTPS page as the script base. */
    fun baseUrl(candidate: String?, legacyFallback: String): String {
        val value = candidate?.trim().orEmpty()
        if (value.isEmpty()) return legacyFallback
        val uri = runCatching { URI(value) }.getOrNull() ?: return legacyFallback
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank() ||
            uri.userInfo != null
        ) return legacyFallback
        return value
    }

    fun extractUrl(written: String): String? {
        val fm = Regex("m3u8\\.html\\?id=([^\"'\\s<]*)").find(written)
        if (fm != null) {
            val url = runCatching { URLDecoder.decode(fm.groupValues[1], "UTF-8") }
                .getOrElse { fm.groupValues[1] }
            if (url.startsWith("http://") || url.startsWith("https://")) return url
        }
        return Regex("https?://[^\\s\"'<>\\\\]+\\.m3u8[^\\s\"'<>\\\\]*", RegexOption.IGNORE_CASE)
            .find(written)?.value
    }
}
