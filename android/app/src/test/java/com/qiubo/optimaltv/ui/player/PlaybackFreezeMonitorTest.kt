package com.qiubo.optimaltv.ui.player

import android.app.Application
import android.content.Context
import android.os.Looper
import android.view.View
import androidx.lifecycle.viewModelScope
import com.qiubo.optimaltv.Graph
import com.qiubo.optimaltv.data.analytics.PlaybackTelemetry
import com.qiubo.optimaltv.data.model.LiveSourceLine
import com.qiubo.optimaltv.data.prefs.SettingsStore
import com.qiubo.optimaltv.data.repo.LiveRepository
import com.qiubo.optimaltv.playback.DecoderStats
import com.qiubo.optimaltv.playback.EnginePlayState
import com.qiubo.optimaltv.playback.EngineUiState
import com.qiubo.optimaltv.playback.MediaEngine
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [30])
@LooperMode(LooperMode.Mode.PAUSED)
class PlaybackFreezeMonitorTest {
    private lateinit var context: Context
    private lateinit var settings: SettingsStore
    private lateinit var vm: PlayerViewModel
    private lateinit var engine: FakeMediaEngine
    private lateinit var originalTelemetrySink: (String) -> Unit
    private var originalGraphContext: Context? = null
    private var originalGraphLive: LiveRepository? = null
    private var graphContextCaptured = false
    private val mainLooper get() = shadowOf(Looper.getMainLooper())

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        ensureGraph(context)
        originalTelemetrySink = PlaybackTelemetry.sink
        PlaybackTelemetry.sink = {}

        settings = SettingsStore(context)
        vm = PlayerViewModel("live:freeze-monitor-test", settings, autoBoot = false)
        engine = FakeMediaEngine(context, "media3")
        installEngine(vm, engine)
        mutableUi().value = mutableUi().value.copy(
            isLive = true,
            sourceResolving = false,
            fatalMsg = null,
            playState = EnginePlayState.READY,
            isPlaying = true,
            positionMs = 1_000L,
            lines = listOf(LiveSourceLine("line-0", "http://127.0.0.1:9/current.m3u8")),
            activeLine = 0,
        )
        setBooleanField("startedThisSession", true)
        setAnyField("liveMatchId", "freeze-monitor-test")
        setBooleanField("firstFrameRecorded", true)
        installFakeLiveRepository { source ->
            error("unexpected refresh source=$source")
        }
    }

    @After
    fun tearDown() {
        if (::vm.isInitialized) {
            vm.viewModelScope.cancel()
            listOf("stallJob", "healthJob", "engineStateJob", "watchdogJob", "firstFrameJob", "renewJob").forEach {
                cancelJob(it)
            }
            if (vm.hasEngine()) vm.engine.release()
        }
        PlaybackTelemetry.sink = originalTelemetrySink
        if (graphContextCaptured) {
            Graph::class.java.getDeclaredField("appContext").apply { isAccessible = true }
                .set(Graph, originalGraphContext)
            Graph::class.java.getDeclaredField("live").apply { isAccessible = true }
                .set(Graph, originalGraphLive)
        }
    }

    @Test
    fun `advancing clock with frozen rendered frames degrades to vlc in about ten seconds`() {
        invokePrivate("startStallMonitor")

        // First sample establishes the baseline; 10 further 1s intervals reach 10_000ms.
        advanceTicksWithPosition(10, positionStepMs = 1_000L)
        assertEquals("media3", vm.engine.engineId)
        assertFalse(hasDecodeFallback())

        advanceTicksWithPosition(1, positionStepMs = 1_000L)
        assertEquals("vlc", vm.engine.engineId)
        assertTrue("10s 冻结必须打 ENGINE_FALLBACK(DECODE) 遥测", hasDecodeFallback())
    }

    @Test
    fun `unsupported frame stats never trigger frame freeze fallback`() {
        engine.supportsDecoderStats = false
        invokePrivate("startStallMonitor")

        advanceTicksWithPosition(14, positionStepMs = 1_000L)

        assertEquals("media3", vm.engine.engineId)
        assertFalse(hasDecodeFallback())
    }

    @Test
    fun `freeze tracking stays inactive before first frame`() {
        setBooleanField("firstFrameRecorded", false)
        invokePrivate("startStallMonitor")

        advanceTicksWithPosition(14, positionStepMs = 1_000L)

        assertEquals("media3", vm.engine.engineId)
        assertFalse(hasDecodeFallback())
    }

    @Test
    fun `prep backup resolves one alternate url without interrupting or polluting session request gen`() {
        val sourceRequests = AtomicInteger()
        val slowCandidateStarted = CountDownLatch(1)
        installFakeLiveRepository { source ->
            if (source == "src-1") {
                sourceRequests.incrementAndGet()
                slowCandidateStarted.countDown()
                Thread.sleep(1_000)
                """{"source":"src-1","player":"m3u8","url":"https://cdn.example.com/prepared.m3u8"}"""
            } else {
                error("unexpected refresh source=$source")
            }
        }
        mutableUi().value = mutableUi().value.copy(
            lines = listOf(
                LiveSourceLine("line-0", "http://127.0.0.1:9/current.m3u8"),
                LiveSourceLine("line-1", "http://127.0.0.1:9/old-backup.m3u8"),
                LiveSourceLine("line-2", "http://127.0.0.1:9/second-backup.m3u8"),
            ),
        )
        setAnyField("liveMatchId", "freeze-monitor-test")
        getMutableStringList("liveSrcs").addAll(listOf("src-0", "src-1", "src-2"))
        val requestGenBefore = getIntField("sessionRequestGen")
        val sessionGenBefore = getIntField("sessionGen")

        invokePrivate("startBackupPreparation")
        invokePrivate("startBackupPreparation")
        mainLooper.idle()
        assertTrue(slowCandidateStarted.await(2, TimeUnit.SECONDS))

        awaitCondition("备用线路预备完成") { getAnyField("preparedBackup") != null }

        assertEquals("单飞：同时在途只发一次解析", 1, sourceRequests.get())
        assertEquals("预备不得污染 sessionRequestGen", requestGenBefore, getIntField("sessionRequestGen"))
        assertEquals("预备不得提交新播放会话", sessionGenBefore, getIntField("sessionGen"))
        assertEquals("media3", vm.engine.engineId)
        val prepared = getAnyField("preparedBackup")
        assertNotNull("备用地址解析成功后应写入 preparedBackup", prepared)
        assertEquals(1, callIntProperty(prepared!!, "getLineIdx"))
        assertTrue(callStringProperty(prepared, "getFreshUrl").contains("prepared.m3u8"))
        val readyTelemetry = (getAnyField("telemetry") as PlaybackTelemetry.Session).recorded()
            .any { it.detail.startsWith("backup_ready") }
        assertTrue("预备成功应写入 backup_ready 遥测", readyTelemetry)
    }

    @Test
    fun `switch source recovery reuses fresh prepared backup and skips duplicate refresh`() {
        val sourceRequests = java.util.Collections.synchronizedList(mutableListOf<String>())
        installFakeLiveRepository { source ->
            sourceRequests += source
            if (source != "src-1") error("unexpected refresh source=$source")
            """{"source":"src-1","player":"m3u8","url":"https://cdn.example.com/prepared-switch.m3u8"}"""
        }
        mutableUi().value = mutableUi().value.copy(
            lines = listOf(
                LiveSourceLine("line-0", "http://127.0.0.1:9/current.m3u8"),
                LiveSourceLine("line-1", "http://127.0.0.1:9/old-backup.m3u8"),
            ),
        )
        getMutableStringList("liveSrcs").addAll(listOf("src-0", "src-1"))
        // Mark line 1 as already tried so nextUntriedSource() is null and recovery still has a
        // prepared candidate to use.
        getMutableIntSet("triedLines").add(1)

        invokePrivate("startBackupPreparation")
        awaitCondition("备用线路预备完成") { getAnyField("preparedBackup") != null }
        assertEquals(listOf("src-1"), sourceRequests)

        // attempt=0 refreshes current; attempt=1 switches source when a candidate exists.
        setAnyField("liveMatchId", "freeze-monitor-test")
        setIntField("recoveryAttempt", 1)
        val sessionBefore = getIntField("sessionGen")
        invokeRecoverPlaybackStall("测试卡顿切换")
        awaitCondition("预备切换提交") { getIntField("sessionGen") == sessionBefore + 1 }

        assertEquals("新鲜预备结果直接复用，不再请求 src-1 刷新", listOf("src-1"), sourceRequests)
        assertEquals("原线路未恢复时应提交预备切换", sessionBefore + 1, getIntField("sessionGen"))
        assertEquals(1, vm.ui.value.activeLine)
        assertTrue(vm.ui.value.lines[1].url.contains("prepared-switch.m3u8"))
        assertTrue(getMutableIntSet("triedLines").contains(1))
    }

    @Test
    fun `cancel stall recovery clears prepared backup`() {
        installFakeLiveRepository { source ->
            """{"source":"$source","player":"m3u8","url":"https://cdn.example.com/clear-$source.m3u8"}"""
        }
        mutableUi().value = mutableUi().value.copy(
            lines = listOf(
                LiveSourceLine("line-0", "http://127.0.0.1:9/current.m3u8"),
                LiveSourceLine("line-1", "http://127.0.0.1:9/old-backup.m3u8"),
            ),
        )
        getMutableStringList("liveSrcs").addAll(listOf("src-0", "src-1"))

        setAnyField("liveMatchId", "freeze-monitor-test")
        invokePrivate("startBackupPreparation")
        awaitCondition("备用线路预备完成") { getAnyField("preparedBackup") != null }
        assertNotNull(getAnyField("preparedBackup"))

        invokePrivate("cancelStallRecovery")
        assertEquals(null, getAnyField("preparedBackup"))
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `window probe caches result for thirty seconds and resolve session times out at 800ms`() {
        val probeHits = AtomicInteger()
        val receivedHits = AtomicInteger()
        val serving = java.util.concurrent.atomic.AtomicBoolean(true)
        val server = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val accepted = java.util.Collections.synchronizedList(mutableListOf<java.net.Socket>())
        val serverThread = Thread {
            while (serving.get()) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                accepted += socket
                Thread {
                    runCatching {
                        val input = socket.getInputStream().bufferedReader()
                        val requestLine = input.readLine().orEmpty()
                        receivedHits.incrementAndGet()

                        while (true) {
                            val line = input.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        if (requestLine.contains("/slow")) {
                            Thread.sleep(5_000)
                        } else {
                            probeHits.incrementAndGet()
                            val body = "#EXTM3U\r\n#EXTINF:2.0,\r\nseg1.ts\r\n#EXTINF:2.0,\r\nseg2.ts\r\n"
                            val bytes = body.toByteArray(Charsets.UTF_8)
                            socket.getOutputStream().apply {
                                write(("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: " + bytes.size + "\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                                write(bytes)
                                flush()
                            }
                        }
                    }
                    runCatching { socket.close() }
                }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true; start() }
        val port = server.localPort
        try {

        var firstPair: Pair<Long, Long>? = null
        var resolution: Any? = null
        val elapsedHolder = longArrayOf(-1L)
        val job = vm.viewModelScope.launch {
            val probeMethod = PlayerViewModel::class.java.getDeclaredMethod(
                "probeLiveWindowMs",
                String::class.java,
                kotlin.coroutines.Continuation::class.java,
            ).apply { isAccessible = true }
            val first = probeMethod.invokeSuspend(vm, "http://127.0.0.1:$port/live.m3u8") as Pair<Long, Long>
            val second = probeMethod.invokeSuspend(vm, "http://127.0.0.1:$port/live.m3u8") as Pair<Long, Long>
            firstPair = first
            assertEquals(firstPair, second)

            mutableUi().value = mutableUi().value.copy(
                lines = listOf(LiveSourceLine("slow", "http://127.0.0.1:$port/slow.m3u8")),
                activeLine = 0,
            )
            val resolveMethod = PlayerViewModel::class.java.getDeclaredMethod(
                "resolveSession",
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                kotlin.coroutines.Continuation::class.java,
            ).apply { isAccessible = true }
            val startedAt = System.nanoTime()
            resolution = resolveMethod.invokeSuspend(vm, 0, true, false)
            elapsedHolder[0] = (System.nanoTime() - startedAt) / 1_000_000L
        }
        val deadline = System.currentTimeMillis() + 6_000
        while (job.isActive && System.currentTimeMillis() < deadline) {
            mainLooper.idleFor(Duration.ofMillis(100))
            Thread.sleep(50)
            mainLooper.idle()
        }
        assertTrue("resolveSession 超时用例应完成", elapsedHolder[0] >= 0L)

        assertEquals(4_000L, firstPair?.first)
        assertEquals(2_000L, firstPair?.second)
        assertEquals("慢接口是不同 URL，应重新发起一次 HTTP 探测", 2, receivedHits.get())
        assertEquals("只有快请求完成并写入缓存，慢请求不得写缓存", 1, probeHits.get())

        val elapsedMs = elapsedHolder[0]
        assertTrue("resolveSession 必须命中 800ms 超时预算，实测 ${elapsedMs}ms", elapsedMs in 1 until 2_500L)
        val pending = resolution!!.javaClass.getDeclaredMethod("getPending")
            .apply { isAccessible = true }
            .invoke(resolution)
        assertEquals(0L, pending!!.javaClass.getDeclaredMethod("getWindowMs").invoke(pending))
        assertEquals(0L, pending.javaClass.getDeclaredMethod("getSegmentMs").invoke(pending))
        } finally {
            serving.set(false)
            runCatching { server.close() }
            accepted.forEach { runCatching { it.close() } }
            serverThread.join(2_000)
        }
    }

    private suspend fun java.lang.reflect.Method.invokeSuspend(
        receiver: Any,
        vararg args: Any?,
    ): Any? = kotlin.coroutines.suspendCoroutine { outer ->
        val inner = object : kotlin.coroutines.Continuation<Any?> {
            override val context: kotlin.coroutines.CoroutineContext get() = outer.context
            override fun resumeWith(result: Result<Any?>) {
                outer.resumeWith(result)
            }
        }
        try {
            val result = invoke(receiver, *(args.toList() + inner).toTypedArray())
            if (result !== kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED) {
                outer.resumeWith(Result.success(result))
            }
        } catch (failure: Throwable) {
            outer.resumeWith(Result.failure(failure))
        }
    }

    private fun advanceTicksWithPosition(count: Int, positionStepMs: Long) {
        repeat(count) {
            val nextPos = mutableUi().value.positionMs + positionStepMs
            mutableUi().value = mutableUi().value.copy(
                positionMs = nextPos,
                playState = EnginePlayState.READY,
                isPlaying = true,
            )
            engine.setPosition(nextPos)
            mainLooper.idleFor(Duration.ofMillis(1_000))
            mainLooper.idle()
        }
    }

    private fun awaitCondition(message: String, timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!condition() && System.nanoTime() < deadline) {
            mainLooper.idleFor(Duration.ofMillis(50))
            Thread.sleep(10)
            mainLooper.idle()
        }
        if (!condition()) {
            val jobState = getAnyField("backupPrepJob")?.let { (it as Job).toString() }
            val logs = org.robolectric.shadows.ShadowLog.getLogs()
                .takeLast(20).joinToString("\n") { "${it.tag}: ${it.msg}" }
            assertTrue("$message job=$jobState\n$logs", false)
        }
    }

    private fun hasDecodeFallback(): Boolean {
        val session = getAnyField("telemetry") as PlaybackTelemetry.Session
        return session.recorded().any {
            it.stage == PlaybackTelemetry.Stage.ENGINE_FALLBACK &&
                it.errorClass == PlaybackTelemetry.ErrorClass.DECODE
        }
    }

    private fun installFakeLiveRepository(responseForSource: (String) -> String) {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = when (request.url.encodedPath) {
                "/api/health" -> """{"ok":true}"""
                "/api/matches" -> """{"matches":[]}"""
                else -> {
                    val src = request.url.queryParameter("src").orEmpty()
                    responseForSource(src)
                }
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        val repo = LiveRepository(settings, client, context)
        val baseField = LiveRepository::class.java.getDeclaredField("cachedBase").apply { isAccessible = true }
        baseField.set(repo, "http://fake-backend.local")
        Graph::class.java.getDeclaredField("live").apply { isAccessible = true }.set(Graph, repo)
    }

    private fun installEngine(target: PlayerViewModel, targetEngine: MediaEngine) {
        PlayerViewModel::class.java.getDeclaredMethod("installEngine", MediaEngine::class.java)
            .apply { isAccessible = true }
            .invoke(target, targetEngine)
    }

    private fun invokePrivate(name: String) {
        PlayerViewModel::class.java.getDeclaredMethod(name)
            .apply { isAccessible = true }
            .invoke(vm)
    }

    private fun invokeRecoverPlaybackStall(reason: String) {
        PlayerViewModel::class.java.getDeclaredMethod("recoverPlaybackStall", String::class.java)
            .apply { isAccessible = true }
            .invoke(vm, reason)
    }

    private fun getAnyField(name: String): Any? =
        PlayerViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm)

    private fun setBooleanField(name: String, value: Boolean) {
        PlayerViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.setBoolean(vm, value)
    }

    private fun setAnyField(name: String, value: Any?) {
        PlayerViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    private fun setIntField(name: String, value: Int) {
        PlayerViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.setInt(vm, value)
    }

    private fun getIntField(name: String): Int =
        PlayerViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.getInt(vm)

    @Suppress("UNCHECKED_CAST")
    private fun getMutableStringList(name: String): MutableList<String> = getAnyField(name) as MutableList<String>

    @Suppress("UNCHECKED_CAST")
    private fun getMutableIntSet(name: String): MutableSet<Int> = getAnyField(name) as MutableSet<Int>

    private fun callIntProperty(target: Any, getter: String): Int =
        target.javaClass.getDeclaredMethod(getter).invoke(target) as Int

    private fun callStringProperty(target: Any, getter: String): String =
        target.javaClass.getDeclaredMethod(getter).invoke(target) as String

    @Suppress("UNCHECKED_CAST")
    private fun mutableUi(): MutableStateFlow<PlayerUiState> =
        PlayerViewModel::class.java.getDeclaredField("_ui")
            .apply { isAccessible = true }
            .get(vm) as MutableStateFlow<PlayerUiState>

    private fun cancelJob(fieldName: String) {
        (getAnyField(fieldName) as? Job)?.cancel()
    }

    private fun ensureGraph(context: Context) {
        val field = Graph::class.java.getDeclaredField("appContext").apply { isAccessible = true }
        originalGraphContext = field.get(Graph) as? Context
        graphContextCaptured = true
        if (originalGraphContext == null) field.set(Graph, context.applicationContext)
        val liveField = Graph::class.java.getDeclaredField("live").apply { isAccessible = true }
        originalGraphLive = liveField.get(Graph) as? LiveRepository
    }

    private class FakeMediaEngine(
        context: Context,
        override val engineId: String,
    ) : MediaEngine {
        override val displayName: String = "Fake engine"
        override val renderView: View = View(context)

        private val state = MutableStateFlow(
            EngineUiState(
                state = EnginePlayState.READY,
                positionMs = 0L,
                durationMs = 600_000L,
                isPlaying = true,
                firstFrameRendered = true,
            ),
        )
        override val uiState: StateFlow<EngineUiState> = state.asStateFlow()
        var supportsDecoderStats: Boolean = true

        fun setPosition(positionMs: Long) {
            state.value = state.value.copy(positionMs = positionMs)
        }

        override fun prepare(request: com.qiubo.optimaltv.playback.PrepareRequest) {
            state.value = state.value.copy(
                state = EnginePlayState.BUFFERING,
                isPlaying = false,
                positionMs = 0L,
                firstFrameRendered = false,
            )
        }
        override fun swapSource(url: String, autoplay: Boolean) = Unit
        override fun seekToLiveEdge() = Unit
        override fun setSoftwareDecoderPreferred(on: Boolean) = Unit
        override fun setLiveWindowHintMs(windowMs: Long, segmentMs: Long) = Unit
        override fun audioCodecs(): String? = null
        override fun decoderStats(): DecoderStats? {
            if (!supportsDecoderStats) return null
            return DecoderStats(
                rendered = 100,
                skipped = 0,
                dropped = 0,
                droppedInput = 0,
                decoderInits = 1,
                consecutiveDropped = 0,
            )
        }

        override fun play() = Unit
        override fun pause() = Unit
        override fun setSpeed(v: Float) = Unit
        override fun release() = Unit
    }
}
