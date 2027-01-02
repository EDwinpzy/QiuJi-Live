package com.qiubo.optimaltv.ui.player

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.qiubo.optimaltv.Graph
import com.qiubo.optimaltv.OtvLog
import com.qiubo.optimaltv.data.model.LiveSourceLine
import com.qiubo.optimaltv.data.model.LiveStreamSource
import com.qiubo.optimaltv.data.prefs.SettingsStore
import com.qiubo.optimaltv.data.repo.LiveRepository
import com.qiubo.optimaltv.data.repo.LiveSourcePolicy
import com.qiubo.optimaltv.playback.EnginePlayState
import com.qiubo.optimaltv.playback.EngineRegistry
import com.qiubo.optimaltv.playback.MediaEngine
import com.qiubo.optimaltv.playback.PrepareRequest
import com.qiubo.optimaltv.playback.PlaybackHealthLog
import com.qiubo.optimaltv.playback.PlaybackHealthSnapshot
import com.qiubo.optimaltv.playback.PlaybackRecoveryPolicy
import com.qiubo.optimaltv.playback.RecoveryAction
import com.qiubo.optimaltv.data.analytics.PlaybackTelemetry
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private fun upstreamFingerprint(relayUrl: String): String {
    val upstream = runCatching { android.net.Uri.parse(relayUrl).getQueryParameter("u") }.getOrNull()
        ?.takeIf { it.startsWith("https://") || it.startsWith("http://") } ?: return "unknown"
    return java.security.MessageDigest.getInstance("SHA-256").digest(upstream.toByteArray(Charsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
}

private data class RecoveryOrigin(
    val sessionGeneration: Int,
    val line: Int,
    val engine: MediaEngine,
    val engineEpoch: Int,
    val positionMs: Long,
    val renderedFrames: Int,
)

private data class PreparedBackup(
    val lineIdx: Int,
    val freshUrl: String,
    val referer: String?,
    val source: String,
    val windowMs: Long,
    val segmentMs: Long,
    val sessionGen: Int,
    val resolvedAtMs: Long,
    val originPositionMs: Long,
    val activeLine: Int,
    val engineEpoch: Int,
)

private data class PendingSession(
    val lineIdx: Int,
    val line: LiveSourceLine,
    val source: String?,
    val playUrl: String,
    val windowMs: Long,
    val segmentMs: Long,
    val requestGeneration: Int,
    val referer: String? = null,
)

private sealed interface SessionResolution {
    data class Resolved(val pending: PendingSession) : SessionResolution
    object Missing : SessionResolution
    object SourceOffline : SessionResolution
    object SourceMismatch : SessionResolution
    object TemporaryFailure : SessionResolution
    object Stale : SessionResolution
}

internal object PlaybackRecoveryCoordinationPolicy {
    fun canStartRecovery(
        startedThisSession: Boolean,
        awaitingPrepare: Boolean,
        sourceResolving: Boolean,
        recoveryInFlight: Boolean,
    ): Boolean = startedThisSession && !awaitingPrepare && !sourceResolving && !recoveryInFlight

    fun nextReadyStallTicks(
        ticks: Int,
        previousPositionMs: Long,
        positionMs: Long,
        previousRenderedFrames: Int,
        renderedFrames: Int,
    ): Int {
        if (previousPositionMs == -1L) return 0
        val clockAdvanced = positionMs != previousPositionMs
        val framesAdvanced = renderedFramesAdvanced(previousRenderedFrames, renderedFrames)
        return if (clockAdvanced || framesAdvanced) 0 else ticks + 1
    }

    fun renderedFramesAdvanced(previous: Int, current: Int): Boolean =
        previous >= 0 && current >= 0 && current > previous

    /** 首帧看门狗的宽限期（READY 之后还要等多久才判「无首帧」）。 */
    const val FIRST_FRAME_GRACE_MS = 15_000L

    /**
     * READY 之后是否已经等够宽限期、可以判定「解码器挂死无首帧」。
     *
     * 关键：计时起点必须是**首次 READY**，不是 prepare。上游慢时（实测 16.5s 才 READY）
     * 若从 prepare 起算，READY 一到预算就耗尽，只剩一个轮询窗口——而 VLC 从
     * READY（buffering 100%）到 vout 要 0.6–1.8s，于是刚起好的会话被误杀重来。
     * 起播前的长时间等待归 20s 起播看门狗（[armWatchdog]）管，不归这里。
     *
     * @param readyAtMs 首次观察到 READY 的时刻（elapsedRealtime）；<0 表示还没 READY 过。
     */
    fun firstFrameWatchdogExpired(
        readyAtMs: Long,
        nowMs: Long,
        firstFrameRendered: Boolean,
    ): Boolean = readyAtMs >= 0 && !firstFrameRendered && nowMs - readyAtMs >= FIRST_FRAME_GRACE_MS

    fun hasPlaybackProgress(positionAdvanced: Boolean, renderedFramesAdvanced: Boolean): Boolean =
        positionAdvanced || renderedFramesAdvanced
}

/**
 * 「更多」面板刷新判据：只接受信息量不减的一版，且当前集号在新列表里仍然有效。
 * 集数变少（源站抖动 / 部分线路解析失败）一律拒绝，免得把用户正在看的选集列表打回原形。
 */
data class PlayerUiState(
    val title: String = "球迹直播",
    val lines: List<LiveSourceLine> = emptyList(),
    val activeLine: Int = 0,
    val sourceResolving: Boolean = false,
    val engineId: String = "media3",
    val engineName: String = "",
    val playState: EnginePlayState = EnginePlayState.IDLE,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val controlsVisible: Boolean = false,
    val isLive: Boolean = true,
    val srcPickerVisible: Boolean = false,
    val scanningSources: Boolean = false,
    val bufferedAheadMs: Long = 0,
    val engineEpoch: Int = 0,
    val fatalMsg: String? = null,
)

/** Fields that actually affect PlayerScreen composition; playback telemetry stays in [PlayerUiState]. */
data class PlayerScreenUiState(
    val lines: List<LiveSourceLine> = emptyList(),
    val activeLine: Int = 0,
    val sourceResolving: Boolean = false,
    val playState: EnginePlayState = EnginePlayState.IDLE,
    val srcPickerVisible: Boolean = false,
    val scanningSources: Boolean = false,
    val engineEpoch: Int = 0,
    val fatalMsg: String? = null,
)

internal fun PlayerUiState.screenProjection(): PlayerScreenUiState = PlayerScreenUiState(
    lines = lines,
    activeLine = activeLine,
    sourceResolving = sourceResolving,
    playState = playState,
    srcPickerVisible = srcPickerVisible,
    scanningSources = scanningSources,
    engineEpoch = engineEpoch,
    fatalMsg = fatalMsg,
)

object PlayerStartupStatePolicy {
    fun initial(@Suppress("UNUSED_PARAMETER") matchId: String): PlayerUiState = PlayerUiState(
        title = "球迹直播",
        isLive = true,
        sourceResolving = true,
    )
}
/** 播放会话协调器：起播看门狗、恢复、换线、线路记忆与断点续播。 */
class PlayerViewModel(
    private val matchId: String,
    private val settings: SettingsStore,
    private val autoBoot: Boolean = true,
) : ViewModel() {
    companion object {
        const val TAG = "OTV"
        const val START_WATCHDOG_MS = 20_000L      // 直播起播超时（保持原行为）
        const val STALL_TICKS_LIMIT = 8            // 8s 位置无推进判定卡顿中断
                /** 长时体检采样节拍（2026-09-16 用户需求①）：10s 一次，冻结按连续窗口累计。 */
        const val HEALTH_TICK_MS = 10_000L
        /** 体检行节拍：每 5 分钟一行（按墙上时间算——跨会话重启不断档）。 */
        const val HEALTH_LOG_INTERVAL_MS = 300_000L
        /** 旧 10s 体检冻结采样窗口常量；当前冻结判定由 startStallMonitor 按秒级累计。 */
        const val HEALTH_FREEZE_TICKS = 3
        /** 冻结判定所需的最小位置推进量：过滤「真的卡在缓冲」（那种形态交给既有看门狗）。 */
        const val HEALTH_FREEZE_MIN_ADVANCE_MS = 3_000L
        /** 连续 6 个采样（60s）稳定出画才算「这条线真的活了」——见 onSessionStarted 说明。 */
        const val HEALTH_HEALTHY_TICKS = 6
        private const val WINDOW_PROBE_TIMEOUT_MS = 800L
        private const val WINDOW_PROBE_CACHE_TTL_MS = 30_000L
        private const val WINDOW_PROBE_CACHE_MAX_ENTRIES = 16
    }

    private val _ui = MutableStateFlow(PlayerStartupStatePolicy.initial(matchId))
    val ui: StateFlow<PlayerUiState> = _ui.asStateFlow()
    val screenUi: StateFlow<PlayerScreenUiState> = ui
        .map { it.screenProjection() }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, ui.value.screenProjection())

    lateinit var engine: MediaEngine
        private set

    fun hasEngine(): Boolean = this::engine.isInitialized

    private var startedThisSession = false
    private var awaitingPrepare = false
    private var sessionGen = 0
    private var sessionRequestGen = 0
    private var handledEndedSessionGen = -1
    private var stallRecoveries = 0
    private var recoveryAttempt = 0
    private var stallRecoveryJob: Job? = null
    private var stallRecoveryGeneration = 0
    private var sourceReplacementJob: Job? = null
    private var sourceReplacementGeneration = 0
    private var triedLines = mutableSetOf<Int>()
    private val offlineLines = mutableSetOf<Int>()
    private var watchdogJob: Job? = null
    private var stallJob: Job? = null
    private var healthJob: Job? = null
    private var backendAlive = false
    private val windowProbeClient =
        okhttp3.OkHttpClient.Builder()
            // Optional HLS hint: fail-open to 0L to 0L, never hold first frame beyond 800ms.
            .connectTimeout(WINDOW_PROBE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            .callTimeout(WINDOW_PROBE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            .readTimeout(WINDOW_PROBE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            .proxy(java.net.Proxy.NO_PROXY)
            .build()
    /** playUrl -> (probedAtElapsedRealtimeMs, windowMs to segmentMs)，仅主线程/短锁访问。 */
    private val windowProbeCache = object : LinkedHashMap<String, Pair<Long, Pair<Long, Long>>>(
        WINDOW_PROBE_CACHE_MAX_ENTRIES, 0.75f, true,
    ) {}
    private var lastHealthLogAt = 0L
    private var telemetry: PlaybackTelemetry.Session = PlaybackTelemetry.newSession()
    private var lastFreezeAtMs = -1L
    private var backupPrepJob: Job? = null
    private var preparedBackup: PreparedBackup? = null
    private var renewJob: Job? = null
    private var liveEndedRecoveries = 0
    private var liveAutoRetryJob: Job? = null
    private var liveAutoRetries = 0
    private val automaticScanMatches = mutableSetOf<String>()
    private var automaticScanJob: Job? = null
    private val completeResolvedLines = mutableSetOf<Int>()
    private val liveSrcs = mutableListOf<String>()
    private val liveReferers = mutableMapOf<String, String>()
    private val liveWindowHints = mutableMapOf<String, Pair<Long, Long>>()
    private var recommendedSourceId: String? = null
    private var upgradeToLargeWindowDone = false
    private var lastManualSwitchAtMs = -1L
    private var activeWindowMs = 0L
    private var liveMatchId: String? = null
    private var livePlayingUrl: String? = null
    private var sessionUrl: String = ""
    private val renewKick = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private var sessionViaRelay = false
    private var engineEpochCounter = 0
    private var engineStateJob: Job? = null
    private var firstFrameJob: Job? = null
    private var firstFrameRecorded = false
    private var lastAutoSwitchAt = -1L
    private var sameLineRetries = 0
    private var softwareFallbackTried = false
    private var vlcFallbackTried = false
    private var audioCodecChecked = false
    private val relayBroken = mutableSetOf<String>()
    private var userPaused = false
    private var systemResumeNeeded = false
    private var hostPausedAtMs = 0L
    private fun scheduleLiveAutoRetry() {
        if (!_ui.value.isLive || liveAutoRetries >= 5) return
        liveAutoRetryJob?.cancel()
        liveAutoRetries++
        liveAutoRetryJob = viewModelScope.launch {
            delay(30_000)
            val state = _ui.value
            if (state.fatalMsg == null || !state.isLive) return@launch
            val next = nextUntriedSource()
            when (PlaybackSessionPolicy.liveAutoRetryAction(hasEngine(), state.lines.isNotEmpty(), next != null)) {
                PlaybackSessionPolicy.LiveAutoRetryAction.BOOT -> {
                    OtvLog.i("直播自动重试：重新初始化播放会话")
                    boot(fresh = true)
                    return@launch
                }
                PlaybackSessionPolicy.LiveAutoRetryAction.SWITCH_EXISTING -> {
                    checkNotNull(next)
                    OtvLog.i("直播自动重试：复用现有线路 line=$next")
                    _ui.value = state.copy(fatalMsg = null)
                    markAutoSwitch(next)
                    startSession(next, reuseResolvedUrl = true)
                    return@launch
                }
                PlaybackSessionPolicy.LiveAutoRetryAction.RESCAN -> Unit
            }
            OtvLog.i("直播自动重试：现有线路已全部尝试，重新扫描并保留可用线路")
            automaticScanMatches += matchId
            automaticScanJob?.cancel()
            lastScanAt = android.os.SystemClock.elapsedRealtime()
            _ui.value = state.copy(fatalMsg = null, sourceResolving = true, scanningSources = true)
            val discovery = try {
                Graph.live.liveStreamDiscovery(matchId, fresh = true, complete = true)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                OtvLog.w("直播自动重试完整扫描失败: ${failure.message}")
                LiveRepository.LiveStreamDiscovery(emptyList(), complete = false, retryable = true)
            }
            currentCoroutineContext().ensureActive()
            val added = appendLiveSources(discovery.sources, completeResolved = discovery.complete)
            OtvLog.i(
                "直播自动重试完整扫描 complete=${discovery.complete} retryable=${discovery.retryable}",
            )
            _ui.value = _ui.value.copy(sourceResolving = false, scanningSources = false)
            val refreshed = _ui.value
            val candidate = added.firstOrNull()?.let { liveSrcs.indexOf(it.source) }
                ?: run {
                    PlaybackSessionPolicy.refreshedRetryLine(
                        liveSrcs, discovery.sources.filter { it.playbackUrl.isNotBlank() }.map { it.source }.toSet(),
                        refreshed.activeLine,
                    )?.also { triedLines.clear() }
                }
            if (candidate == null) {
                stopForFatal()
                _ui.value = refreshed.copy(fatalMsg = "直播信号暂不可用")
                scheduleLiveAutoRetry()
            } else {
                startSession(candidate, reuseResolvedUrl = true)
            }
        }
    }
    /** 直播：与 lines 平行的后端动态信号源 ID，续签时只重解析当前源。 */
    private suspend fun refreshLiveSource(
        source: String,
        fallbackName: String = "",
    ): LiveRepository.LiveStreamRefreshResult {
    val currentMatchId = liveMatchId
        ?: return LiveRepository.LiveStreamRefreshResult.TemporaryFailure
    val result = Graph.live.refreshLiveStreamSource(
        matchId = currentMatchId,
        source = source,
        fresh = true,
        fallbackName = fallbackName,
        fallbackReferer = liveReferers[source].orEmpty(),
    )
    if (result is LiveRepository.LiveStreamRefreshResult.Success) {
        rememberWindowHint(source, result.source.windowMs, result.source.segmentMs)
    }
    return result
}

private fun rememberWindowHint(source: String, windowMs: Long, segmentMs: Long) {
    if (source.isNotBlank() && windowMs > 0L) {
        liveWindowHints[source] = windowMs to segmentMs
    }
}
private fun installEngine(newEngine: MediaEngine) {
        engine = newEngine
        engineEpochCounter++
        _ui.value = _ui.value.copy(
            engineId = newEngine.engineId,
            engineName = newEngine.displayName,
            engineEpoch = engineEpochCounter,
        )
    }

    /**
     * 进错误兜底态前先停播（2026-09-21）：错误卡是「无法播放」语义，旧版只把画面遮住、
     * 不停引擎，实测「卡片已弹出、背景音照常响」。重试会重新 prepare，不需要保留播放态。
     */
    private fun stopForFatal() {
        awaitingPrepare = false
        runCatching { if (hasEngine()) engine.pause() }
    }

        init {
        if (autoBoot) viewModelScope.launch { boot() }
    }
    private suspend fun bootLive(fresh: Boolean) {
        val matchId = this.matchId
        if (liveMatchId != matchId) liveEndedRecoveries = 0
        liveMatchId = matchId
        cancelBackupPrep(clearPrepared = true)
        lastFreezeAtMs = -1L
        telemetry = PlaybackTelemetry.newSession()
        telemetry.mark(PlaybackTelemetry.Stage.RESOLVE_START)
        // 标题异步补：matches() 冷抓可能 20s+，绝不能挡在起播链路上（LiveScreen 进入过则为缓存命中）
        viewModelScope.launch {
            val m = runCatching { Graph.live.matches().find { it.matchId == matchId } }.getOrNull()
            if (m != null) _ui.value = _ui.value.copy(title = "${m.home} 对阵 ${m.away}")
        }
        // 后端在本次请求内解析、探测所有候选线；按它返回的可播放线路及优先顺序展示。
        scanJob?.cancel()
        scanJob = null
        automaticScanJob?.cancel()
        automaticScanJob = null
        cancelSourceReplacement()
        lastScanAt = null
        completeResolvedLines.clear()
        offlineLines.clear()
        recommendedSourceId = null
        upgradeToLargeWindowDone = false
        lastManualSwitchAtMs = -1L
        activeWindowMs = 0L
        liveSrcs.clear()
        livePlayingUrl = null
        liveWindowHints.clear()
        relayBroken.clear()
        liveReferers.clear()
        _ui.value = _ui.value.copy(
            lines = emptyList(), activeLine = 0, isLive = true, scanningSources = false,
            sourceResolving = true, fatalMsg = null, controlsVisible = false,
        )
        var sources = try {
            val initialDiscovery = Graph.live.liveStreamDiscovery(
                matchId, fresh = fresh, complete = false,
            )
            recommendedSourceId = initialDiscovery.recommendedSource
            initialDiscovery.sources
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            OtvLog.w("bootLive 动态线路解析失败 match=$matchId: ${failure.message}")
            emptyList()
        }
        if (sources.isEmpty()) {
            // 快速窗口只负责尽快起播。加密播放器可能仍在 WebView 队列里排队，
            // 因此空结果必须立刻进入完整扫描，而不是先报错再等 30 秒重试。
            _ui.value = _ui.value.copy(sourceResolving = true, scanningSources = true)
            val discovery = try {
                Graph.live.liveStreamDiscovery(matchId, fresh = true, complete = true)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                OtvLog.w("bootLive 完整线路补搜失败 match=$matchId: ${failure.message}")
                LiveRepository.LiveStreamDiscovery(emptyList(), complete = false, retryable = true)
            }
            sources = discovery.sources
            if (discovery.recommendedSource != null) recommendedSourceId = discovery.recommendedSource
            OtvLog.i(
                "bootLive 完整补搜 match=$matchId 可播放信号源=${sources.size} 个 " +
                    "complete=${discovery.complete} retryable=${discovery.retryable}",
            )
            automaticScanMatches += matchId
            automaticScanJob?.cancel()
            lastScanAt = android.os.SystemClock.elapsedRealtime()
            if (discovery.complete) completeResolvedLines += sources.indices
        }
        currentCoroutineContext().ensureActive()
        _ui.value = _ui.value.copy(sourceResolving = false, scanningSources = false)
        val remembered = runCatching { Graph.settings.liveLastSrc(matchId) }.getOrNull().orEmpty()
        val availableIds = sources.map { it.source }
        val preferred = PlaybackSessionPolicy.initialBootSourceId(
            remembered = remembered,
            recommended = recommendedSourceId,
            availableIds = availableIds,
            windowMsBySource = liveWindowHints.mapValues { it.value.first },
        )
        if (preferred.isNotBlank() && remembered.isNotBlank() && remembered != preferred) {
            runCatching { Graph.settings.rememberLiveLastSrc(matchId, preferred) }
        }
        OtvLog.i("bootLive match=$matchId 可播放信号源=${sources.size} 个")
        if (sources.isEmpty()) {
            OtvLog.w("bootLive 无可用信号 → fatalMsg")
            stopForFatal()
            _ui.value = _ui.value.copy(fatalMsg = "直播信号暂不可用", title = "球迹直播", isLive = true)
            scheduleLiveAutoRetry()
            return
        }
        telemetry.mark(
            PlaybackTelemetry.Stage.RESOLVE_FIRST_SOURCE,
            source = sources.firstOrNull()?.source.orEmpty(),
        )
        liveSrcs.addAll(sources.map { it.source })
        liveReferers.putAll(sources.associate { it.source to it.referer })
        sources.forEach { rememberWindowHint(it.source, it.windowMs, it.segmentMs) }
        val lines = sources.map { LiveSourceLine(it.name, it.playbackUrl) }
        // 重试路径重建：先释放旧引擎（否则每次重试泄漏一个 ExoPlayer 实例）
        if (this::engine.isInitialized) runCatching { engine.release() }
        // 调试注入的引擎强制（am start --es otvEngine vlc，测试软解路径用；一次性消费）
        val engineOverride = com.qiubo.optimaltv.DebugNavBus.pendingEngine?.also {
            com.qiubo.optimaltv.DebugNavBus.pendingEngine = null
        }
        installEngine(EngineRegistry.create(engineOverride ?: settings.current().engineId, Graph.appContext))
        _ui.value = _ui.value.copy(
            title = "球迹直播", lines = lines, isLive = true,
            engineId = engine.engineId, engineName = engine.displayName,
        )
        collectEngineState()
        startLiveRenewal()
        // 记忆线仍存在时继续使用；失效时采用后端返回的首条可用线路。
        val selIdx = liveSrcs.indexOf(preferred).takeIf { it >= 0 } ?: 0
        if (selIdx > 0) {
            val rememberedWin = liveWindowHints[remembered]?.first ?: 0L
            val reason = when {
                preferred == remembered -> "上次记忆线路"
                preferred == recommendedSourceId && remembered.isNotBlank() && rememberedWin in 1L..7_200L -> "避开微窗口记忆，改选健康线路"
                preferred == recommendedSourceId -> "后端推荐健康线路"
                else -> "优选线路"
            }
            OtvLog.i("bootLive：选用$reason $preferred（第 ${selIdx + 1} 条）")
        }
        startSession(selIdx, reuseResolvedUrl = true)
    }

    private var scanJob: Job? = null
    private var lastScanAt: Long? = null

    private fun appendLiveSources(
        scanned: List<LiveStreamSource>,
        completeResolved: Boolean,
    ): List<LiveStreamSource> {
        val extra = LiveSourcePolicy.additions(liveSrcs, scanned)
        val scannedBySource = scanned.associateBy { it.source }
        val updated = _ui.value.lines.toMutableList()
        liveSrcs.forEachIndexed { index, source ->
            val refreshed = scannedBySource[source]
            if (refreshed == null) {
                // Absence from a scan is not proof of removal: the route may only have failed
                // its probe. Only the single-source error_code may mark a stable ID offline.
                return@forEachIndexed
            }
            rememberWindowHint(source, refreshed.windowMs, refreshed.segmentMs)
            updated[index] = LiveSourceLine(refreshed.name, refreshed.playbackUrl)
            liveReferers[source] = refreshed.referer
            offlineLines -= index
            if (completeResolved) {
                completeResolvedLines += index
            }
        }
        _ui.value = _ui.value.copy(lines = updated)
        liveSrcs.addAll(extra.map { it.source })
        liveReferers.putAll(extra.associate { it.source to it.referer })
        extra.forEach { rememberWindowHint(it.source, it.windowMs, it.segmentMs) }
        if (extra.isNotEmpty()) {
            _ui.value = _ui.value.copy(lines = _ui.value.lines + extra.map {
                LiveSourceLine(it.name, it.playbackUrl)
            })
            if (completeResolved) {
                completeResolvedLines += (liveSrcs.size - extra.size until liveSrcs.size)
            }
        }
        OtvLog.i("直播补搜 match=$liveMatchId 新增=${extra.size} 合计=${liveSrcs.size}")
        return extra
    }

    // Add only new IDs. Reordering existing indices would change the active source,
    // the user's focus and the recovery history during playback.
    private fun scanRemainingSources(automatic: Boolean) {
        val id = liveMatchId ?: return
        if (liveSrcs.isEmpty() || scanJob?.isActive == true) return
        if (automatic && !PlaybackSessionPolicy.shouldStartAutomaticScan(id, automaticScanMatches)) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastScanAt?.let { now - it < 20_000 } == true) return
        lastScanAt = now
        // A manual complete scan satisfies the one automatic discovery for this match too.
        automaticScanMatches += id
        automaticScanJob?.cancel()
        scanJob = viewModelScope.launch {
            _ui.value = _ui.value.copy(scanningSources = true)
            try {
                val discovery = Graph.live.liveStreamDiscovery(id, fresh = true, complete = true)
                currentCoroutineContext().ensureActive()
                if (id != liveMatchId) return@launch
                appendLiveSources(discovery.sources, completeResolved = discovery.complete)
                if (discovery.recommendedSource != null) {
                    recommendedSourceId = discovery.recommendedSource
                }
                OtvLog.i(
                    "直播补搜完成 complete=${discovery.complete} retryable=${discovery.retryable}",
                )
                maybeUpgradeToLargerWindowSource()
            } finally {
                if (isActive) _ui.value = _ui.value.copy(scanningSources = false)
            }
        }
    }

    private fun maybeUpgradeToLargerWindowSource() {
        val state = _ui.value
        val curWin = activeWindowMs
        if (!PlaybackSessionPolicy.shouldUpgradeToLargerWindow(
                userPaused = userPaused,
                systemResumeNeeded = systemResumeNeeded,
                fatalMsg = state.fatalMsg,
                sourceResolving = state.sourceResolving,
                awaitingPrepare = awaitingPrepare,
                recoveryInFlight = stallRecoveryJob?.isActive == true,
                replacementInFlight = sourceReplacementJob?.isActive == true,
                upgradeAlreadyAttempted = upgradeToLargeWindowDone,
                lastManualSwitchAtMs = lastManualSwitchAtMs,
                nowMs = android.os.SystemClock.elapsedRealtime(),
            )
        ) return
        val upgradeIdx = PlaybackSessionPolicy.preferredWindowUpgradeCandidate(
            currentLineIdx = state.activeLine,
            currentWindowMs = curWin,
            sourceIds = liveSrcs.toList(),
            completeResolvedLines = completeResolvedLines.toSet(),
            offlineLines = offlineLines.toSet(),
            windowMsBySource = liveSrcs.mapIndexedNotNull { _, s ->
                liveWindowHints[s]?.let { s to it }
            }.toMap(),
            excludedLineIndices = triedLines.toSet(),
        ) ?: return
        upgradeToLargeWindowDone = true
        val upgradeWindowMs = liveWindowHints[liveSrcs[upgradeIdx]]?.first ?: 0L
        OtvLog.i("补搜发现更大窗口线路 line=$upgradeIdx windowMs=${upgradeWindowMs}，当前窗口 ${curWin}ms，自动升级线路")
        telemetry.mark(
            PlaybackTelemetry.Stage.AUTO_SWITCH,
            source = liveSrcs.getOrNull(upgradeIdx).orEmpty(),
            detail = "window_upgrade line=$upgradeIdx",
        )
        markAutoSwitch(upgradeIdx)
        viewModelScope.launch { startSession(upgradeIdx, reuseResolvedUrl = true) }
    }

    /**
     * Complete discovery runs on a fixed post-first-frame deadline (12s), decoupled from short
     * rebuffer spikes. A choppy line would otherwise reset the "continuously stable" counter forever
     * and never let better lines be discovered.
     */
    private fun scheduleAutomaticSourceScan() {
        val id = liveMatchId ?: return
        if (id in automaticScanMatches) return
        automaticScanJob?.cancel()
        automaticScanJob = viewModelScope.launch {
            delay(PlaybackSessionPolicy.AUTOMATIC_SOURCE_SCAN_STABLE_MS)
            while (isActive) {
                val state = _ui.value
                val ready = PlaybackSessionPolicy.shouldForceAutoScanAfterDeadline(
                    elapsedSinceFirstFrameMs = PlaybackSessionPolicy.AUTOMATIC_SOURCE_SCAN_STABLE_MS,
                    sessionActive = startedThisSession && liveMatchId == id,
                    recoveryInFlight = stallRecoveryJob?.isActive == true,
                    replacementInFlight = sourceReplacementJob?.isActive == true,
                    fatal = state.fatalMsg != null,
                ) && !state.sourceResolving && !awaitingPrepare && scanJob?.isActive != true
                if (ready) break
                if (state.fatalMsg != null || liveMatchId != id) return@launch
                delay(2_000)
            }
            if (!isActive) return@launch
            OtvLog.i("首帧后定时触发后台完整补搜 match=$id")
            scanRemainingSources(automatic = true)
        }
    }

    /** Refresh the selected live URL periodically and when a stall recovery requests it. */
    private fun startLiveRenewal() {
        renewJob?.cancel()
        renewJob = viewModelScope.launch {
            while (isActive) {
                // 90s 一轮；期间被 kick（直播卡顿）则立刻进入本轮
                kotlinx.coroutines.withTimeoutOrNull(90_000) { renewKick.receive() }
                if (liveMatchId == null) break
                val idx = _ui.value.activeLine
                val src = liveSrcs.getOrNull(idx) ?: continue
                val s = _ui.value
                if (s.fatalMsg != null) continue
                if (awaitingPrepare || s.sourceResolving || stallRecoveryJob?.isActive == true) continue
                if (s.playState != EnginePlayState.READY && s.playState != EnginePlayState.BUFFERING) continue
                val playingUrl = livePlayingUrl
                if (playingUrl.isNullOrBlank()) continue
                if (!s.isPlaying && s.playState == EnginePlayState.READY) continue
                // A confirmed offline ID must never be requested again on the 90-second loop.
                if (idx in offlineLines) continue
                // Offline replacement owns the session; never race it with a parallel renewal.
                if (!PlaybackSessionPolicy.shouldRunRenewal(
                        sourceReplacementJob?.isActive == true,
                    )
                ) continue

                // Bind this network request to the selected source, session, and engine instance.
                // A slow response from the previous line must never replace a newer selection.
                val expectedEngine = engine
                val expectedEngineEpoch = engineEpochCounter
                val requestGeneration = sessionGen
                val refreshed = try {
                    refreshLiveSource(src)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    OtvLog.w("live renew: source refresh failed: ${failure.message}")
                    LiveRepository.LiveStreamRefreshResult.TemporaryFailure
                }
                if (!isCurrentPlaybackRequest(
                        requestGeneration, idx, expectedEngine, expectedEngineEpoch,
                    )) continue
                // The replacement may have started while this request was in flight.
                if (!PlaybackSessionPolicy.shouldRunRenewal(
                        sourceReplacementJob?.isActive == true,
                    )
                ) continue
                when (refreshed) {
                    is LiveRepository.LiveStreamRefreshResult.Success -> Unit
                    LiveRepository.LiveStreamRefreshResult.SourceOffline -> {
                        OtvLog.w("live renew：src=$src 已确认下线，停止续签并启动换线")
                        offlineLines += idx
                        startOfflineSourceReplacement(idx)
                        continue
                    }
                    LiveRepository.LiveStreamRefreshResult.SourceMismatch -> {
                        OtvLog.w("live renew：src=$src 响应 ID 不一致（继续播当前流，不换线）")
                        continue
                    }
                    LiveRepository.LiveStreamRefreshResult.TemporaryFailure -> {
                        OtvLog.w("live renew：src=$src 暂时解析失败（继续播当前流，下轮再试）")
                        continue
                    }
                }
                val freshUrl = refreshed.source.playbackUrl
                liveReferers[src] = refreshed.source.referer
                if (userPaused || systemResumeNeeded || _ui.value.fatalMsg != null) continue
                if (freshUrl == playingUrl) continue   // 签名未变化，无需动作
                if (awaitingPrepare || _ui.value.sourceResolving || stallRecoveryJob?.isActive == true) continue
                if (!PlaybackSessionPolicy.shouldRunRenewal(
                        sourceReplacementJob?.isActive == true,
                    )
                ) continue
                // HTTP 200 on an old manifest does not prove its signed segments remain usable.
                // Prefer the new URL as soon as signing changes, before the old window expires.
                if (!isCurrentPlaybackRequest(
                        requestGeneration, idx, expectedEngine, expectedEngineEpoch,
                    )) continue
                OtvLog.i("live renew: refreshed URL changed; hot-switch line=$idx source=$src")
                writeBackLineUrl(idx, freshUrl)
                expectedEngine.swapSource(freshUrl)
                OtvLog.i("liveSourceRenewal upstreamFingerprint=${upstreamFingerprint(freshUrl)}")
                livePlayingUrl = freshUrl
            }
        }
    }

    /** 线路表 URL 回写（续签热切换/暂停静默续签后，手动换回该线时用新地址） */
    private fun writeBackLineUrl(idx: Int, freshUrl: String) {
        _ui.value.lines.getOrNull(idx)?.let { old ->
            _ui.value = _ui.value.copy(
                lines = _ui.value.lines.toMutableList().also { it[idx] = old.copy(url = freshUrl) },
            )
        }
    }

    /** Reject results that crossed a newer selection or engine replacement while suspended. */
    private fun isCurrentPlaybackRequest(
        generation: Int,
        lineIndex: Int,
        expectedEngine: MediaEngine,
        expectedEngineEpoch: Int,
    ): Boolean = hasEngine() && engine === expectedEngine &&
        PlaybackSessionPolicy.isCurrent(
            requestGeneration = generation,
            currentGeneration = sessionGen,
            requestLine = lineIndex,
            activeLine = _ui.value.activeLine,
            requestEngineEpoch = expectedEngineEpoch,
            currentEngineEpoch = engineEpochCounter,
        )

    /** 引擎状态镜像收集；重试重建引擎时先取消旧收集协程 */
    private fun collectEngineState() {
    engineStateJob?.cancel()
    val observedEngine = engine
    engineStateJob = viewModelScope.launch {
        observedEngine.uiState.collect { state ->
            if (engine !== observedEngine) return@collect
            val hidden = !_ui.value.controlsVisible
            _ui.value = _ui.value.copy(
                playState = state.state,
                isPlaying = state.isPlaying,
                positionMs = if (hidden) state.positionMs / 1_000 * 1_000 else state.positionMs,
                durationMs = state.durationMs,
                bufferedAheadMs = if (hidden) state.bufferedAheadMs / 1_000 * 1_000 else state.bufferedAheadMs,
            )
            when {
                state.state == EnginePlayState.ENDED && startedThisSession -> handlePlaybackEnded()
                state.state == EnginePlayState.READY && awaitingPrepare && !startedThisSession ->
                    onSessionStarted(state.positionMs)
                state.state == EnginePlayState.ERROR && (startedThisSession || awaitingPrepare) -> {
                    val decodeFailure = state.errorMsg?.contains("DECODING_FAILED") == true
                    if (decodeFailure && engine.engineId == "media3" && !softwareFallbackTried) {
                        softwareFallbackTried = true
                        engine.setSoftwareDecoderPreferred(true)
                        viewModelScope.launch { startSession(_ui.value.activeLine, reuseResolvedUrl = true) }
                    } else if (decodeFailure && engine.engineId == "media3" && !vlcFallbackTried) {
                        vlcFallbackTried = true
                        switchEngine("vlc")
                    } else {
                        onLineFail("引擎错误: ${state.errorMsg}")
                    }
                }
            }
            if (startedThisSession && !firstFrameRecorded && state.firstFrameRendered) {
                onFirstFrameRendered(state.positionMs)
            }
        }
    }
}

private fun handlePlaybackEnded() {
    if (handledEndedSessionGen == sessionGen) return
    handledEndedSessionGen = sessionGen
    if (_ui.value.activeLine in offlineLines) {
        OtvLog.w("live HLS window ended on an offline source; replacing it")
        startOfflineSourceReplacement(_ui.value.activeLine)
        return
    }
    val next = nextUntriedSource()
    when (PlaybackSessionPolicy.actionAfterLiveEnd(liveEndedRecoveries, next != null)) {
        PlaybackSessionPolicy.LiveEndAction.RESTART_CURRENT -> {
            liveEndedRecoveries++
            OtvLog.w("live HLS window ended; fresh-restart current line once")
            viewModelScope.launch { recreateEngineForRecovery(_ui.value.activeLine) }
        }
        PlaybackSessionPolicy.LiveEndAction.SWITCH_SOURCE -> {
            val target = checkNotNull(next)
            markAutoSwitch(target)
            OtvLog.w("live HLS window ended again; switching to line=$target")
            viewModelScope.launch { startSession(target) }
        }
        PlaybackSessionPolicy.LiveEndAction.STOP -> {
            val state = _ui.value
            stopForFatal()
            _ui.value = state.copy(fatalMsg = "直播信号已结束或暂时中断，请切换线路或重试")
        }
    }
}

private suspend fun boot(fresh: Boolean = false) {
    try {
        bootLive(fresh)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        OtvLog.w("球迹直播初始化失败: ${failure.message}")
        stopForFatal()
        _ui.value = _ui.value.copy(sourceResolving = false, fatalMsg = "球迹直播暂不可用，请重试")
        scheduleLiveAutoRetry()
    }
}

/** Resolve and probe a candidate without changing the active session or selected line. */
private suspend fun resolveSession(
    lineIdx: Int,
    reuseResolvedUrl: Boolean,
    showResolving: Boolean = true,
): SessionResolution {
    val requestGeneration = ++sessionRequestGen
    val sessionEngine = engine
    val sessionEngineEpoch = engineEpochCounter
    if (!reuseResolvedUrl && showResolving) {
        _ui.value = _ui.value.copy(sourceResolving = true)
    }
    val line = _ui.value.lines.getOrNull(lineIdx)
    if (line == null) {
        if (showResolving && requestGeneration == sessionRequestGen) {
            _ui.value = _ui.value.copy(sourceResolving = false)
        }
        return SessionResolution.Missing
    }
    val source = liveSrcs.getOrNull(lineIdx)
    var playUrl = line.url
    var referer = source?.let { liveReferers[it] }
    if (!reuseResolvedUrl) {
        if (source.isNullOrBlank()) {
            if (showResolving && requestGeneration == sessionRequestGen) {
                _ui.value = _ui.value.copy(sourceResolving = false)
            }
            return SessionResolution.TemporaryFailure
        }
        val refreshed = try {
            refreshLiveSource(source, line.label)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            OtvLog.w("直播线路刷新失败 ${line.label}: ${failure.message}")
            LiveRepository.LiveStreamRefreshResult.TemporaryFailure
        }
        if (!isCurrentResolutionRequest(
                requestGeneration, sessionEngine, sessionEngineEpoch,
            )
        ) return SessionResolution.Stale
        when (refreshed) {
            is LiveRepository.LiveStreamRefreshResult.Success -> {
                playUrl = refreshed.source.playbackUrl
                referer = refreshed.source.referer
                liveReferers[source] = refreshed.source.referer
                offlineLines -= lineIdx
            }
            LiveRepository.LiveStreamRefreshResult.SourceOffline -> {
                offlineLines += lineIdx
                if (showResolving && requestGeneration == sessionRequestGen) {
                    _ui.value = _ui.value.copy(sourceResolving = false)
                }
                return SessionResolution.SourceOffline
            }
            LiveRepository.LiveStreamRefreshResult.SourceMismatch -> {
                if (showResolving && requestGeneration == sessionRequestGen) {
                    _ui.value = _ui.value.copy(sourceResolving = false)
                }
                return SessionResolution.SourceMismatch
            }
            LiveRepository.LiveStreamRefreshResult.TemporaryFailure -> {
                if (showResolving && requestGeneration == sessionRequestGen) {
                    _ui.value = _ui.value.copy(sourceResolving = false)
                }
                return SessionResolution.TemporaryFailure
            }
        }
    }
    currentCoroutineContext().ensureActive()
    if (!isCurrentResolutionRequest(requestGeneration, sessionEngine, sessionEngineEpoch)) {
        return SessionResolution.Stale
    }
    val (windowMs, segmentMs) = if (playUrl.contains("m3u8", ignoreCase = true)) {
        val hinted = source?.let { liveWindowHints[it] }
        hinted ?: (withTimeoutOrNull(WINDOW_PROBE_TIMEOUT_MS) { probeLiveWindowMs(playUrl) }
            ?: (0L to 0L))
    } else {
        0L to 0L
    }
    currentCoroutineContext().ensureActive()
    if (!isCurrentResolutionRequest(requestGeneration, sessionEngine, sessionEngineEpoch)) {
        return SessionResolution.Stale
    }
    return SessionResolution.Resolved(
        PendingSession(
            lineIdx, line, source, playUrl, windowMs, segmentMs, requestGeneration, referer,
        ),
    )
}

private fun isCurrentResolutionRequest(
    requestGeneration: Int,
    expectedEngine: MediaEngine,
    expectedEngineEpoch: Int,
): Boolean = requestGeneration == sessionRequestGen &&
    engine === expectedEngine && engineEpochCounter == expectedEngineEpoch

/** Commit an already resolved candidate. This is the only place that replaces the live session. */
private fun commitSession(pending: PendingSession) {
    val sessionEngine = engine
    val sessionEngineEpoch = engineEpochCounter
    cancelBackupPrep(clearPrepared = true)
    val generation = ++sessionGen
    awaitingPrepare = false
    startedThisSession = false
    firstFrameRecorded = false
    lastFreezeAtMs = -1L
    stallRecoveries = 0
    triedLines += pending.lineIdx
    _ui.value = _ui.value.copy(
        activeLine = pending.lineIdx,
        fatalMsg = null,
        sourceResolving = false,
        lines = if (pending.playUrl != pending.line.url) {
            _ui.value.lines.toMutableList().also {
                it[pending.lineIdx] = pending.line.copy(url = pending.playUrl)
            }
        } else {
            _ui.value.lines
        },
    )
    if (pending.playUrl.isBlank()) {
        onLineFail("线路解析失败（${pending.line.label}）")
        return
    }
    sessionViaRelay = pending.playUrl.contains("/api/relay")
    livePlayingUrl = pending.playUrl
    sessionUrl = pending.playUrl
    activeWindowMs = pending.windowMs
    if (pending.playUrl.contains("m3u8", ignoreCase = true)) {
        sessionEngine.setLiveWindowHintMs(pending.windowMs, pending.segmentMs)
    }
    val sourceFingerprint = pending.source?.takeIf { it.isNotBlank() }?.let {
        java.security.MessageDigest.getInstance("SHA-256").digest(it.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    } ?: "unknown"
    OtvLog.i("startSession line=${pending.lineIdx} engine=${sessionEngine.engineId} sourceFingerprint=$sourceFingerprint upstreamFingerprint=${upstreamFingerprint(pending.playUrl)}")
    telemetry.mark(
        PlaybackTelemetry.Stage.PLAYER_PREPARE,
        source = pending.playUrl,
        detail = "engine=${sessionEngine.engineId} line=${pending.lineIdx}",
    )
    if (!isCurrentPlaybackRequest(generation, pending.lineIdx, sessionEngine, sessionEngineEpoch)) return
    awaitingPrepare = true
    try {
        sessionEngine.prepare(PrepareRequest(pending.playUrl))
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        awaitingPrepare = false
        throw cancelled
    } catch (failure: Exception) {
        awaitingPrepare = false
        startedThisSession = false
        onLineFail("引擎起播失败: ${failure.message ?: "未知错误"}")
        return
    }
    armWatchdog()
    armFirstFrameWatchdog()
    startStallMonitor()
    startHealthMonitor()
}

private suspend fun startSession(
    lineIdx: Int,
    reuseResolvedUrl: Boolean = false,
) {
    val requestGeneration = sessionRequestGen + 1
    when (val resolution = resolveSession(lineIdx, reuseResolvedUrl)) {
        is SessionResolution.Resolved -> commitSession(resolution.pending)
        SessionResolution.SourceOffline -> {
            if (requestGeneration == sessionRequestGen) startOfflineSourceReplacement(lineIdx)
        }
        SessionResolution.Missing -> {
            if (requestGeneration == sessionRequestGen) onLineFail("线路缺失（index=$lineIdx）")
        }
        SessionResolution.SourceMismatch -> {
            if (requestGeneration == sessionRequestGen) {
                OtvLog.w("线路 $lineIdx 响应 ID 不一致：不切换，继续当前流")
            }
        }
        SessionResolution.TemporaryFailure -> {
            if (requestGeneration == sessionRequestGen) {
                OtvLog.w("线路 $lineIdx 暂时解析失败：不切换，继续当前流")
            }
        }
        SessionResolution.Stale -> Unit
    }
}

private fun armFirstFrameWatchdog() {
    firstFrameJob?.cancel()
    firstFrameJob = viewModelScope.launch {
        var readyAt = -1L
        while (isActive) {
            val state = _ui.value
            if (state.fatalMsg != null || state.playState == EnginePlayState.ERROR || state.playState == EnginePlayState.ENDED) return@launch
            val firstFrame = if (hasEngine()) engine.uiState.value.firstFrameRendered else true
            if (firstFrame) return@launch
            val now = android.os.SystemClock.elapsedRealtime()
            if (state.playState != EnginePlayState.READY) {
                readyAt = -1L
                delay(500)
                continue
            }
            if (readyAt < 0) readyAt = now
            if (!PlaybackRecoveryCoordinationPolicy.firstFrameWatchdogExpired(
                    readyAt, now, firstFrame,
                )) {
                delay(500)
                continue
            }
            OtvLog.w("直播 READY 后 ${PlaybackRecoveryCoordinationPolicy.FIRST_FRAME_GRACE_MS / 1000}s 无首帧")
            if (hasEngine() && engine.engineId == "media3" && !vlcFallbackTried) {
                vlcFallbackTried = true
                switchEngine("vlc")
            } else {
                onLineFail("画面无输出（首帧超时）")
            }
            return@launch
        }
    }
}

private fun nextUntriedSource(): Int? {
    val state = _ui.value
    val now = android.os.SystemClock.elapsedRealtime()
    return state.lines.indices.firstOrNull { index ->
        index != state.activeLine && index !in triedLines && index !in offlineLines &&
            LongPlaybackHealthPolicy.canSwitchNow(now, lastAutoSwitchAt, index, state.activeLine)
    }
}

private fun markAutoSwitch(targetIndex: Int) {
    if (targetIndex != _ui.value.activeLine) lastAutoSwitchAt = android.os.SystemClock.elapsedRealtime()
}

private fun cancelSourceReplacement() {
    sourceReplacementGeneration++
    sourceReplacementJob?.cancel()
    sourceReplacementJob = null
}

/**
 * Replace a server-confirmed offline route without touching the current session until a fresh
 * candidate has resolved. Existing complete-scan URLs are reused only after that scan proved
 * every route, and every other candidate is resolved again before it can become active.
 */
private fun startOfflineSourceReplacement(offlineLine: Int) {
    if (!hasEngine() || liveMatchId == null) return
    offlineLines += offlineLine
    when (
        PlaybackSessionPolicy.liveSourceRefreshAction(
            sourceOffline = true,
            replacementInFlight = sourceReplacementJob?.isActive == true,
        )
    ) {
        PlaybackSessionPolicy.LiveSourceRefreshAction.REPLACE_SOURCE -> Unit
        PlaybackSessionPolicy.LiveSourceRefreshAction.WAIT_FOR_REPLACEMENT,
        PlaybackSessionPolicy.LiveSourceRefreshAction.KEEP_CURRENT -> return
    }
    cancelStallRecovery()
    val replacementGeneration = ++sourceReplacementGeneration
    val originGeneration = sessionGen
    val originLine = _ui.value.activeLine
    val originEngine = engine
    val originEngineEpoch = engineEpochCounter
    sourceReplacementJob = viewModelScope.launch {
        try {
            var rescanned = false
            while (isActive) {
                val candidates = PlaybackSessionPolicy.replacementCandidates(
                    lineCount = _ui.value.lines.size,
                    activeLine = _ui.value.activeLine,
                    offlineLines = offlineLines,
                    completeResolvedLines = completeResolvedLines,
                    triedLines = triedLines,
                )
                var switched = false
                for ((position, candidate) in candidates.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    if (replacementGeneration != sourceReplacementGeneration ||
                        originGeneration != sessionGen || originLine != _ui.value.activeLine ||
                        engine !== originEngine || engineEpochCounter != originEngineEpoch
                    ) return@launch
                    val resolution = resolveSession(
                        candidate,
                        // A complete scan only orders candidates. Resolve again before commit so
                        // an expiring signed URL can never become the active stream.
                        reuseResolvedUrl = false,
                        showResolving = false,
                    )
                    // Another selection, recovery, or engine change owns the session now.
                    // Never let this replacement continue with a stale candidate result.
                    if (resolution is SessionResolution.Stale ||
                        resolution is SessionResolution.Missing
                    ) return@launch
                    when (
                        PlaybackSessionPolicy.replacementCandidateAction(
                            resolved = resolution is SessionResolution.Resolved,
                            hasMoreCandidates = position < candidates.lastIndex,
                            rescanned = rescanned,
                        )
                    ) {
                        PlaybackSessionPolicy.ReplacementCandidateAction.SWITCH -> {
                            val pending = (resolution as SessionResolution.Resolved).pending
                            if (replacementGeneration != sourceReplacementGeneration ||
                                originGeneration != sessionGen ||
                                originLine != _ui.value.activeLine ||
                                engine !== originEngine || engineEpochCounter != originEngineEpoch
                            ) return@launch
                            markAutoSwitch(candidate)
                            commitReplacementSession(pending, originEngine, originEngineEpoch)
                            switched = true
                        }
                        PlaybackSessionPolicy.ReplacementCandidateAction.TRY_NEXT -> Unit
                        PlaybackSessionPolicy.ReplacementCandidateAction.RESCAN -> Unit
                        PlaybackSessionPolicy.ReplacementCandidateAction.KEEP_CURRENT -> Unit
                    }
                    if (switched) return@launch
                }
                if (rescanned) {
                    OtvLog.w("线路 $offlineLine 已下线，候选全部不可用，保留当前会话等待后续重试")
                    return@launch
                }
                if (replacementGeneration != sourceReplacementGeneration ||
                    originGeneration != sessionGen || originLine != _ui.value.activeLine ||
                    engine !== originEngine || engineEpochCounter != originEngineEpoch
                ) return@launch
                rescanned = true
                val replacementMatchId = liveMatchId ?: return@launch
                val discovery = try {
                    Graph.live.liveStreamDiscovery(replacementMatchId, fresh = true, complete = true)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    OtvLog.w("下线换线完整重扫失败: ${failure.message}")
                    LiveRepository.LiveStreamDiscovery(emptyList(), complete = false, retryable = true)
                }
                currentCoroutineContext().ensureActive()
                if (replacementMatchId != liveMatchId) return@launch
                appendLiveSources(discovery.sources, completeResolved = discovery.complete)
                OtvLog.i(
                    "下线换线完整重扫 complete=${discovery.complete} retryable=${discovery.retryable}",
                )
            }
        } finally {
            if (replacementGeneration == sourceReplacementGeneration) sourceReplacementJob = null
        }
    }
}

/**
 * A confirmed offline replacement bypasses the ordinary "original recovered" guard: keeping the
 * dead route must never cancel the only path to a live candidate.
 */
private fun commitReplacementSession(
    pending: PendingSession,
    expectedEngine: MediaEngine,
    expectedEngineEpoch: Int,
) {
    if (!hasEngine() || engine !== expectedEngine || engineEpochCounter != expectedEngineEpoch) return
    cancelBackupPrep(clearPrepared = true)
    val generation = ++sessionGen
    val lineIdx = pending.lineIdx
    startedThisSession = false
    firstFrameRecorded = false
    awaitingPrepare = true
    _ui.value = _ui.value.copy(
        activeLine = lineIdx,
        fatalMsg = null,
        sourceResolving = false,
        lines = _ui.value.lines.toMutableList().also {
            it[lineIdx] = pending.line.copy(url = pending.playUrl)
        },
    )
    triedLines += lineIdx
    offlineLines -= lineIdx
    sessionViaRelay = pending.playUrl.contains("/api/relay")
    livePlayingUrl = pending.playUrl
    sessionUrl = pending.playUrl
    activeWindowMs = pending.windowMs
    pending.source?.let { source ->
        pending.referer?.let { liveReferers[source] = it }
    }
    if (pending.playUrl.contains("m3u8", ignoreCase = true)) {
        expectedEngine.setLiveWindowHintMs(pending.windowMs, pending.segmentMs)
    }
    OtvLog.i(
        "下线换线提交 line=$lineIdx sourceFingerprint=${pending.source.orEmpty()} " +
            "upstreamFingerprint=${upstreamFingerprint(pending.playUrl)}",
    )
    cancelStallRecovery()
    renewJob?.cancel()
    if (!isCurrentPlaybackRequest(generation, lineIdx, expectedEngine, expectedEngineEpoch)) return
    try {
        expectedEngine.swapSource(pending.playUrl)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        awaitingPrepare = false
        throw cancelled
    } catch (failure: Exception) {
        awaitingPrepare = false
        startedThisSession = false
        onLineFail("下线换线起播失败: ${failure.message ?: "未知错误"}")
        return
    }
    armWatchdog()
    armFirstFrameWatchdog()
    startStallMonitor()
    startHealthMonitor()
    startLiveRenewal()
}
private fun armWatchdog() {
    watchdogJob?.cancel()
    watchdogJob = viewModelScope.launch {
        delay(START_WATCHDOG_MS)
        if (!startedThisSession) onLineFail("起播超时（${START_WATCHDOG_MS / 1000}s 无画面）")
    }
}
private fun startStallMonitor() {
        stallJob?.cancel()
        stallJob = viewModelScope.launch {
            var lastPos = -1L
            var lastRendered = -1
            var lastBuf = -1L
            var ticks = 0
            var freezePositionMs = -1L
            var freezeRendered = -1
            var freezeSampleAtMs = -1L
            var freezeElapsedMs = 0L
            // 缓冲/停滞的连续累计时长（毫秒）：交给 LongPlaybackHealthPolicy 判档。
            var bufferingMs = 0L
            // 已在当前缓冲周期里触发过的最高档位，避免同一周期反复重复动作。
            var lastBufferAction = LongPlaybackHealthPolicy.Action.HEALTHY
            val recentShortStalls = ArrayDeque<Long>()
            var lastEngineRebufferCount = if (hasEngine()) engine.rebufferCount() else 0
            while (isActive) {
                delay(1_000)
                val s = _ui.value
                if (!startedThisSession || awaitingPrepare || s.sourceResolving || s.fatalMsg != null) {
                    freezePositionMs = -1L
                    freezeRendered = -1
                    freezeSampleAtMs = -1L
                    freezeElapsedMs = 0L
                    continue
                }
                val renderedFrames = if (hasEngine()) {
                    runCatching { engine.decoderStats()?.rendered ?: -1 }.getOrDefault(-1)
                } else {
                    -1
                }
                val engineState = if (hasEngine()) engine.uiState.value else null
                val positionMs = engineState?.positionMs ?: s.positionMs
                val ready = (engineState?.state ?: s.playState) == EnginePlayState.READY
                val playing = engineState?.isPlaying ?: s.isPlaying
                val freezeNowMs = android.os.SystemClock.elapsedRealtime()
                val freezeTrackable = LongPlaybackHealthPolicy.canTrackFreeze(
                    startedThisSession = startedThisSession,
                    firstFrameRecorded = firstFrameRecorded,
                    awaitingPrepare = awaitingPrepare,
                    fatal = s.fatalMsg != null,
                    userPaused = userPaused,
                    systemResumeNeeded = systemResumeNeeded,
                    ready = ready,
                    playing = playing,
                ) && !LongPlaybackHealthPolicy.freezeCooldownActive(freezeNowMs, lastFreezeAtMs)
                if (!freezeTrackable) {
                    freezePositionMs = -1L
                    freezeRendered = -1
                    freezeSampleAtMs = -1L
                    freezeElapsedMs = 0L
                } else if (renderedFrames < 0 || freezeRendered < 0 || freezeSampleAtMs < 0L) {
                    // rendered < 0（如 VLC）表示引擎不支持帧计数：跳过帧冻结判定，退回位置/缓冲逻辑。
                    freezeElapsedMs = 0L
                    freezePositionMs = if (renderedFrames >= 0) positionMs else -1L
                    freezeRendered = renderedFrames
                    freezeSampleAtMs = if (renderedFrames >= 0) freezeNowMs else -1L
                } else {
                    val positionAdvanced = freezePositionMs >= 0L && positionMs > freezePositionMs
                    val framesAdvanced = renderedFrames > freezeRendered
                    val stepMs = (freezeNowMs - freezeSampleAtMs).coerceIn(1_000L, 2_000L)
                    freezeElapsedMs = LongPlaybackHealthPolicy.nextFreezeMs(
                        previousMs = freezeElapsedMs,
                        positionAdvanced = positionAdvanced,
                        framesUnavailableOrAdvanced = framesAdvanced,
                        stepMs = stepMs,
                    )
                    freezePositionMs = positionMs
                    freezeRendered = renderedFrames
                    freezeSampleAtMs = freezeNowMs
                    if (LongPlaybackHealthPolicy.isFrozen(
                            positionMoving = true,
                            renderedNotIncreasingForMs = freezeElapsedMs,
                        )
                    ) {
                        val frozenMs = freezeElapsedMs
                        freezeElapsedMs = 0L
                        freezePositionMs = -1L
                        freezeRendered = -1
                        freezeSampleAtMs = -1L
                        lastFreezeAtMs = freezeNowMs
                        val secs = frozenMs / 1_000
                        OtvLog.e("画面冻结：位置前进但渲染帧数 ${secs}s 不增")
                        runCatching { PlaybackHealthLog.freeze(healthSnapshot("画面冻结 ${secs}s（时钟前进、无新帧）")) }
                        if (hasEngine() && engine.engineId == "media3" && !vlcFallbackTried) {
                            vlcFallbackTried = true
                            telemetry.mark(
                                PlaybackTelemetry.Stage.ENGINE_FALLBACK,
                                errorClass = PlaybackTelemetry.ErrorClass.DECODE,
                                detail = "frozen ${frozenMs}ms position moving, no new frame",
                            )
                            OtvLog.w("画面冻结 ${secs}s → 切 libVLC（解码类冻结换线无效）")
                            switchEngine("vlc")
                        } else {
                            recoverPlaybackStall("画面冻结 ${secs}s（时钟前进、无新帧）")
                        }
                        lastBuf = s.bufferedAheadMs
                        continue
                    }
                }
                val inBufferingNow = s.playState == EnginePlayState.BUFFERING && !userPaused
                val curRebufferCount = if (hasEngine()) engine.rebufferCount() else 0
                val deltaRebuffers = (curRebufferCount - lastEngineRebufferCount).coerceAtLeast(0)
                lastEngineRebufferCount = curRebufferCount
                val nowStallTs = nowMsForStall()
                repeat(deltaRebuffers) { recentShortStalls.addLast(nowStallTs) }
                while (recentShortStalls.isNotEmpty() &&
                    nowStallTs - recentShortStalls.first() > PlaybackSessionPolicy.CHOPPY_STALL_WINDOW_MS
                ) {
                    recentShortStalls.removeFirst()
                }
                if (inBufferingNow) {
                    bufferingMs += 1_000L
                    // 2026-09-28：buffer 还在涨 = 正常补片，不是卡死。旧版只看
                    // 「BUFFERING 满 8s」就把正常抖动判成卡死并换线（用户侧观感是
                    // 「看十几分钟莫名换台」）。现在交给策略结合 buffer 增长判定。
                    if (PlaybackSessionPolicy.bufferingProgressed(
                            lastBuf, s.bufferedAheadMs, lastPos, s.positionMs, lastRendered, renderedFrames,
                        )
                    ) {
                        if (lastBufferAction != LongPlaybackHealthPolicy.Action.HEALTHY) {
                            telemetry.mark(
                                PlaybackTelemetry.Stage.BUFFER_END,
                                detail = "recovered buf=${s.bufferedAheadMs}ms",
                            )
                        }
                        bufferingMs = 0
                        lastBufferAction = LongPlaybackHealthPolicy.Action.HEALTHY
                        // 缓冲已恢复：取消在途预备，已成功存下的预备结果保留到 TTL 过期。
                        if (backupPrepJob?.isActive == true) backupPrepJob?.cancel()
                        val nowChk = nowMsForStall()
                        if (PlaybackSessionPolicy.isChoppyPlayback(recentShortStalls.toList(), nowChk) &&
                            stallRecoveryJob?.isActive != true &&
                            sourceReplacementJob?.isActive == false &&
                            !userPaused && !systemResumeNeeded
                        ) {
                            recentShortStalls.clear()
                            OtvLog.w("30s 内发生 ${PlaybackSessionPolicy.CHOPPY_STALL_TRIGGER_COUNT}+ 次短卡顿 → 切换备用线路")
                            telemetry.mark(
                                PlaybackTelemetry.Stage.AUTO_SWITCH,
                                detail = "reason=choppy_rebuffer",
                            )
                            recoveryAttempt = 1
                            recoverPlaybackStall("30s 内反复短卡顿（choppy rebuffer）")
                        }
                    } else {
                        val action = LongPlaybackHealthPolicy.action(
                            bufferingMs = bufferingMs,
                            bufferGrowing = false,
                            positionMoving = false,
                            hasBackup = s.lines.indices.any { it != s.activeLine },
                        )
                        telemetry.mark(PlaybackTelemetry.Stage.BUFFER_START, detail = "buf=${s.bufferedAheadMs}ms")
                        // 只在档位「变严重」时动作一次，别在同一档里反复触发。
                        if (action != LongPlaybackHealthPolicy.Action.HEALTHY &&
                            action != lastBufferAction
                        ) {
                            lastBufferAction = action
                            when (action) {
                                LongPlaybackHealthPolicy.Action.PREP_BACKUP -> {
                                    OtvLog.i("缓冲 ${bufferingMs}ms 无增长 → 预备备用线（不打断）")
                                    startBackupPreparation()
                                }
                                LongPlaybackHealthPolicy.Action.SWITCH -> {
                                    OtvLog.w("缓冲 ${bufferingMs}ms 无增长 → 切备用线")
                                    telemetry.mark(PlaybackTelemetry.Stage.AUTO_SWITCH, detail = "reason=buffering")
                                    recoverPlaybackStall("BUFFERING ${bufferingMs / 1000}s 无进展")
                                }
                                LongPlaybackHealthPolicy.Action.DEGRADE_ENGINE -> {
                                    OtvLog.w("缓冲 ${bufferingMs}ms 无增长 → 引擎降级")
                                    if (hasEngine() && engine.engineId == "media3" && !vlcFallbackTried) {
                                        vlcFallbackTried = true
                                        telemetry.mark(
                                            PlaybackTelemetry.Stage.ENGINE_FALLBACK,
                                            errorClass = PlaybackTelemetry.ErrorClass.DECODE,
                                            detail = "buffering ${bufferingMs}ms → vlc",
                                        )
                                        switchEngine("vlc")
                                    } else {
                                        recoverPlaybackStall("BUFFERING ${bufferingMs / 1000}s 无进展")
                                    }
                                }
                                LongPlaybackHealthPolicy.Action.GIVE_UP -> {
                                    OtvLog.e("缓冲 ${bufferingMs}ms 无增长 → 放弃当前线")
                                    recoverPlaybackStall("BUFFERING ${bufferingMs / 1000}s 无进展")
                                }
                                LongPlaybackHealthPolicy.Action.HEALTHY -> Unit
                            }
                        }
                    }
                    ticks = 0
                    lastPos = s.positionMs
                    lastRendered = renderedFrames
                } else if (s.playState == EnginePlayState.READY && s.isPlaying) {
                    if (bufferingMs > 0) {
                        telemetry.mark(PlaybackTelemetry.Stage.BUFFER_END, detail = "buf=${s.bufferedAheadMs}ms")
                    }
                    bufferingMs = 0
                    lastBufferAction = LongPlaybackHealthPolicy.Action.HEALTHY
                    if (backupPrepJob?.isActive == true) backupPrepJob?.cancel()
                    ticks = PlaybackRecoveryCoordinationPolicy.nextReadyStallTicks(
                        ticks = ticks,
                        previousPositionMs = lastPos,
                        positionMs = s.positionMs,
                        previousRenderedFrames = lastRendered,
                        renderedFrames = renderedFrames,
                    )
                    lastPos = s.positionMs
                    lastRendered = renderedFrames
                    if (ticks >= STALL_TICKS_LIMIT) {
                        ticks = 0
                        recoverPlaybackStall("READY 但位置停滞 ${STALL_TICKS_LIMIT}s")
                    }
                } else {
                    ticks = 0
                    lastPos = -1
                    lastRendered = -1
                    bufferingMs = 0
                    lastBufferAction = LongPlaybackHealthPolicy.Action.HEALTHY
                }
                lastBuf = s.bufferedAheadMs
            }
        }
    }

    /**
     * 长时体检（2026-09-16 用户需求①）。
     *
     * 每 10s 采样一次，跑在 viewModelScope 默认的 Main 调度器上——ExoPlayer 的
     * getVideoDecoderCounters() 会校验应用线程，必须主线程取数。
     *
     * - 每 5 分钟一行 [HEALTH]（引擎/位置/缓冲/渲染帧数/丢帧/中继/后端/解密池/内存/网络）：
     *   卡死前那几分钟的走向一眼可见，重启 app 后仍能从 files/logs/otv.log 回看；
     * - 连续 60s 位置或渲染帧前进视为稳定播放，恢复同线重试配额；
     * - 「时钟在走、画面冻住」的秒级检测统一由 [startStallMonitor] 负责，这里不重复触发。
     */
    private fun startHealthMonitor() {
        healthJob?.cancel()
        healthJob = viewModelScope.launch {
            var lastRendered = -1
            var lastPos = -1L
            var healthyTicks = 0
            while (isActive) {
                delay(HEALTH_TICK_MS)
                val s = _ui.value
                if (!hasEngine() || awaitingPrepare || s.sourceResolving || s.fatalMsg != null) {
                    healthyTicks = 0
                    lastRendered = -1; lastPos = -1L
                    continue
                }
                val es = engine.uiState.value
                val dec = runCatching { engine.decoderStats() }.getOrNull()
                val sampleGeneration = sessionGen
                backendAlive = probeBackendAlive()
                if (sampleGeneration != sessionGen || !isActive) continue
                val playing = es.state == EnginePlayState.READY && es.isPlaying && !userPaused
                val renderedFramesAdvanced = PlaybackRecoveryCoordinationPolicy.renderedFramesAdvanced(
                    previous = lastRendered,
                    current = dec?.rendered ?: -1,
                )
                val positionAdvanced = lastPos >= 0 && es.positionMs - lastPos >= HEALTH_FREEZE_MIN_ADVANCE_MS
                val playbackProgressed = PlaybackRecoveryCoordinationPolicy.hasPlaybackProgress(
                    positionAdvanced = positionAdvanced,
                    renderedFramesAdvanced = renderedFramesAdvanced,
                )
                lastRendered = dec?.rendered ?: -1
                lastPos = es.positionMs
                // 僵尸源修复（见 onSessionStarted）：稳定出画满 60s 才恢复同线重试配额
                if (playing && playbackProgressed) {
                    healthyTicks++
                    if (healthyTicks >= HEALTH_HEALTHY_TICKS) {
                        healthyTicks = 0
                        recoveryAttempt = 0
                        liveEndedRecoveries = 0
                        triedLines = PlaybackSessionPolicy.healthyLineHistory(
                            triedLines, s.activeLine,
                        ).toMutableSet()
                        if (sameLineRetries != 0) {
                            sameLineRetries = 0
                            OtvLog.i("本线稳定播放 60s → 同线重试配额恢复")
                        }
                    }
                } else {
                    healthyTicks = 0
                }
                if (android.os.SystemClock.elapsedRealtime() - lastHealthLogAt >= HEALTH_LOG_INTERVAL_MS) {
                    lastHealthLogAt = android.os.SystemClock.elapsedRealtime()
                    PlaybackHealthLog.tick(healthSnapshot("5 分钟体检"))
                }
            }
        }
    }

    /** 体检快照取数（主线程；全部 runCatching，取不到就记 -1）。 */
    private fun healthSnapshot(note: String): PlaybackHealthSnapshot {
        val s = _ui.value
        val es = if (hasEngine()) engine.uiState.value else com.qiubo.optimaltv.playback.EngineUiState()
        val line = s.lines.getOrNull(s.activeLine)
        return PlaybackHealthSnapshot(
            kind = "live",
            content = s.title,
            lineIndex = s.activeLine + 1,
            lineLabel = line?.label.orEmpty().ifBlank { "-" },
            lineCount = s.lines.size,
            url = livePlayingUrl.orEmpty(),
            engineId = if (hasEngine()) engine.engineId else "-",
            engineName = if (hasEngine()) engine.displayName else "-",
            engineEpoch = s.engineEpoch,
            state = es.state.name,
            isPlaying = es.isPlaying,
            positionMs = es.positionMs,
            durationMs = es.durationMs,
            bufferedAheadMs = es.bufferedAheadMs,
            firstFrame = es.firstFrameRendered,
            decoder = if (hasEngine()) runCatching { engine.decoderStats() }.getOrNull() else null,
            viaRelay = sessionViaRelay,
            relayBroken = relayBroken.size,
            backendStarted = backendAlive,
            decryptSlots = runCatching { com.qiubo.optimaltv.playback.StreamDecryptServer.readySlots() }.getOrDefault(-1),
            recoveryStep = recoveryAttempt,
            stallRecoveries = stallRecoveries,
            note = note,
        )
    }

    /**
     * 内嵌后端探活（长时体检用）：后端跑在 `:backend` 独立进程，主进程读不到它的
     * started 标志，因此按「能不能连上本地端口」判断——这也正是播放链路真实依赖的形态。
     * 走 IO 调度器 + 300ms 超时，不阻塞主线程，也不会因为后端线程僵住而卡住体检本身。
     */
    private suspend fun probeBackendAlive(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            java.net.Socket().use {
                it.connect(java.net.InetSocketAddress("127.0.0.1", com.qiubo.optimaltv.EmbeddedBackend.port()), 300)
            }
        }.isSuccess
    }

    /**
     * 直播窗口探测（2026-09-16 长跑卡顿根治）：把媒体清单里所有 `#EXTINF` 时长相加，
     * 得到「可播放窗口」长度（毫秒）。起播前调用一次（走本地中继，约 0.2–0.6s）。
     *
     * 拿不到（主清单 #EXT-X-STREAM-INF / 请求失败 / 超时）返回 0 = 未知，引擎沿用旧档，
     * 行为与修复前一致——探测失败不会让直播更糟。按 playUrl 缓存 30s（容量 16），
     * connect/call 超时 800ms，可选提示 fail-open，绝不阻塞首帧。
     */
    private suspend fun probeLiveWindowMs(url: String): Pair<Long, Long> {
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val cached = synchronized(windowProbeCache) {
            windowProbeCache[url]?.let { (probedAt, value) ->
                if (nowMs - probedAt in 0L until WINDOW_PROBE_CACHE_TTL_MS) value else null
            }
        }
        if (cached != null) return cached
        val probed = runCatching {
            kotlinx.coroutines.suspendCancellableCoroutine<Pair<Long, Long>> { cont ->
                val call = windowProbeClient.newCall(okhttp3.Request.Builder().url(url).build())
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : okhttp3.Callback {
                    override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                        if (cont.isActive) cont.resumeWith(Result.success(0L to 0L))
                    }

                    override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                        val result = runCatching {
                            response.use { resp ->
                                if (!resp.isSuccessful) 0L to 0L
                                else readWindowMs(resp.body?.string().orEmpty())
                            }
                        }.getOrDefault(0L to 0L)
                        if (cont.isActive) cont.resumeWith(Result.success(result))
                    }
                })
            }
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
        }.getOrDefault(0L to 0L)
        currentCoroutineContext().ensureActive()
        synchronized(windowProbeCache) {
            windowProbeCache[url] = android.os.SystemClock.elapsedRealtime() to probed
            while (windowProbeCache.size > WINDOW_PROBE_CACHE_MAX_ENTRIES) {
                val eldest = windowProbeCache.keys.firstOrNull() ?: break
                windowProbeCache.remove(eldest)
            }
        }
        return probed
    }

    /** 纯函数：清单文本 → 窗口毫秒（无 EXTINF 视为未知 0）。 */
    private fun readWindowMs(body: String): Pair<Long, Long> {
        var sum = 0.0
        var longest = 0.0
        var n = 0
        for (line in body.lineSequence()) {
            val t = line.trim()
            if (!t.startsWith("#EXTINF", ignoreCase = true)) continue
            val v = t.substringAfter(":", "").substringBefore(",").trim().toDoubleOrNull() ?: continue
            sum += v
            longest = maxOf(longest, v)
            n++
        }
        return if (n > 0) (sum * 1000).toLong() to (longest * 1000).toLong() else 0L to 0L
    }

    /** Bounded live recovery ladder for the TV player. */
    private fun recoverPlaybackStall(reason: String) {
    val state = _ui.value
    if (!hasEngine() || state.fatalMsg != null) return
    // A confirmed-offline replacement already owns the session; do not start a second recovery.
    if (!PlaybackSessionPolicy.shouldStartStallRecovery(
            sourceReplacementJob?.isActive == true,
        )
    ) {
        OtvLog.i("live recovery skipped: 下线换线进行中 reason=$reason")
        return
    }
    if (state.activeLine in offlineLines) {
        OtvLog.w("live recovery skipped for offline line=${state.activeLine}; replacing it")
        startOfflineSourceReplacement(state.activeLine)
        return
    }
    if (!PlaybackRecoveryCoordinationPolicy.canStartRecovery(
            startedThisSession = startedThisSession,
            awaitingPrepare = awaitingPrepare,
            sourceResolving = state.sourceResolving,
            recoveryInFlight = stallRecoveryJob?.isActive == true,
        )) return
    val requestSessionGeneration = sessionGen
    val requestLine = state.activeLine
    val requestEngine = engine
    val requestEngineEpoch = engineEpochCounter
    val requestToken = ++stallRecoveryGeneration
    val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
        try {
            if (!isCurrentStallRecovery(requestToken, requestSessionGeneration, requestLine, requestEngine, requestEngineEpoch)) return@launch
            val attempt = recoveryAttempt++
            // Exhaust untried live lines before rebuilding a player on a failing CDN.
            val preparedBackupCandidate = findFreshPreparedBackup()
            val hasAlternate = nextUntriedSource() != null || preparedBackupCandidate != null
            val action = PlaybackRecoveryPolicy.action(attempt, hasAlternate = hasAlternate)
            val current = _ui.value.activeLine
            runCatching { PlaybackHealthLog.stall(healthSnapshot(reason)) }
            OtvLog.w("live recovery step=$attempt action=$action reason=$reason")
            when (action) {
                RecoveryAction.REFRESH_CURRENT -> startRecoverySession(requestToken, current)
                RecoveryAction.SWITCH_SOURCE -> {
                    val next = preparedBackupCandidate?.lineIdx
                        ?: PlaybackSessionPolicy.preferredWindowUpgradeCandidate(
                            currentLineIdx = _ui.value.activeLine,
                            currentWindowMs = activeWindowMs,
                            sourceIds = liveSrcs.toList(),
                            completeResolvedLines = completeResolvedLines,
                            offlineLines = offlineLines,
                            windowMsBySource = liveWindowHints.toMap(),
                            excludedLineIndices = triedLines,
                        )
                        ?: nextUntriedSource()
                    if (next == null) recreateEngineForRecovery(current, requestToken)
                    else {
                        markAutoSwitch(next)
                        triedLines += next
                        startRecoverySession(
                            requestToken,
                            next,
                            reuseResolvedUrl = preparedBackupCandidate == null && next in completeResolvedLines,
                            prepared = preparedBackupCandidate?.takeIf { it.lineIdx == next },
                        )
                    }
                }
                RecoveryAction.RECREATE_ENGINE -> recreateEngineForRecovery(current, requestToken)
                RecoveryAction.RESET_RUNTIME ->
                    startRecoverySession(requestToken, current, resetRuntime = true)
                RecoveryAction.GIVE_UP -> {
                    stopForFatal()
                    _ui.value = _ui.value.copy(fatalMsg = "播放持续卡顿，已完成自动恢复")
                    scheduleLiveAutoRetry()
                }
            }
        } finally {
            if (requestToken == stallRecoveryGeneration) stallRecoveryJob = null
        }
    }
    stallRecoveryJob = job
    job.start()
}
private fun isCurrentStallRecovery(
        token: Int,
        generation: Int,
        lineIndex: Int,
        expectedEngine: MediaEngine,
        expectedEngineEpoch: Int,
    ): Boolean = token == stallRecoveryGeneration &&
        isCurrentPlaybackRequest(generation, lineIndex, expectedEngine, expectedEngineEpoch)

    private suspend fun startRecoverySession(
        token: Int,
        line: Int,
        reuseResolvedUrl: Boolean = false,
        recreateEngine: Boolean = false,
        resetRuntime: Boolean = false,
        prepared: PreparedBackup? = null,
    ) {
        if (token != stallRecoveryGeneration) return
        val usablePrepared = prepared?.takeIf { candidate ->
            candidate.lineIdx == line &&
                findFreshPreparedBackup()?.resolvedAtMs == candidate.resolvedAtMs
        }
        val origin = RecoveryOrigin(
            sessionGeneration = sessionGen,
            line = _ui.value.activeLine,
            engine = engine,
            engineEpoch = engineEpochCounter,
            positionMs = engine.uiState.value.positionMs,
            renderedFrames = runCatching { engine.decoderStats()?.rendered ?: -1 }.getOrDefault(-1),
        )
        val pending: PendingSession
        val requestGeneration: Int
        if (usablePrepared != null) {
            val lineRow = _ui.value.lines.getOrNull(usablePrepared.lineIdx) ?: return
            requestGeneration = sessionRequestGen
            pending = PendingSession(
                lineIdx = usablePrepared.lineIdx,
                line = lineRow,
                source = usablePrepared.source.ifBlank { null },
                playUrl = usablePrepared.freshUrl,
                windowMs = usablePrepared.windowMs,
                segmentMs = usablePrepared.segmentMs,
                requestGeneration = requestGeneration,
                referer = usablePrepared.referer,
            )
            usablePrepared.referer?.let { ref -> liveReferers[usablePrepared.source] = ref }
            OtvLog.i("live recovery line=$line 复用已预备备用地址，跳过重复解析")
        } else {
            requestGeneration = sessionRequestGen + 1
            val resolution = resolveSession(line, reuseResolvedUrl)
            pending = when (resolution) {
                is SessionResolution.Resolved -> resolution.pending
                SessionResolution.SourceOffline -> {
                    if (token == stallRecoveryGeneration && requestGeneration == sessionRequestGen) {
                        startOfflineSourceReplacement(line)
                    }
                    return
                }
                SessionResolution.Missing -> {
                    if (token == stallRecoveryGeneration && requestGeneration == sessionRequestGen) {
                        _ui.value = _ui.value.copy(sourceResolving = false)
                        onLineFail("线路缺失（index=$line）")
                    }
                    return
                }
                SessionResolution.SourceMismatch -> {
                    if (token == stallRecoveryGeneration && requestGeneration == sessionRequestGen) {
                        OtvLog.w("live recovery line=$line 响应 ID 不一致：保留当前流")
                    }
                    return
                }
                SessionResolution.TemporaryFailure -> {
                    if (token == stallRecoveryGeneration && requestGeneration == sessionRequestGen) {
                        OtvLog.w("live recovery line=$line 暂时解析失败：保留当前流")
                    }
                    return
                }
                SessionResolution.Stale -> return
            }
        }
        val state = _ui.value
        val engineState = engine.uiState.value
        val renderedFrames = runCatching { engine.decoderStats()?.rendered ?: -1 }.getOrDefault(-1)
        val originalCurrent = sessionGen == origin.sessionGeneration &&
            state.activeLine == origin.line && engine === origin.engine &&
            engineEpochCounter == origin.engineEpoch
        // A reusable prepared URL skips the network resolution window entirely; there is no
        // in-between resolution time for the original stream to recover within, so compare with
        // its own snapshot rather than treating a render right after snapshotting as recovery.
        val positionAdvanced = usablePrepared == null && engineState.positionMs > origin.positionMs
        val renderedAdvanced = usablePrepared == null && renderedFrames > origin.renderedFrames
        if (!PlaybackSessionPolicy.shouldCommitRecovery(
                tokenCurrent = token == stallRecoveryGeneration,
                originalSessionCurrent = originalCurrent,
                ready = engineState.state == EnginePlayState.READY,
                playing = engineState.isPlaying,
                positionAdvanced = positionAdvanced,
                renderedFramesAdvanced = renderedAdvanced,
            )
        ) {
            if (requestGeneration == sessionRequestGen) {
                _ui.value = _ui.value.copy(sourceResolving = false)
            }
            OtvLog.i("live recovery token=$token line=$line cancelled; original playback is current")
            return
        }
        if (recreateEngine) replaceEngineForRecovery()
        if (resetRuntime) {
            com.qiubo.optimaltv.playback.StreamDecryptServer.reset()
            com.qiubo.optimaltv.BackendService.reboot(Graph.appContext, viewModelScope)
            delay(1_800)
        }
        commitSession(pending)
        val generation = sessionGen
        // Keep single-flight through URL resolution and prepare. READY, the 20s watchdog,
        // or onLineFail resolves the latter.
        while (token == stallRecoveryGeneration && generation == sessionGen &&
            PlaybackSessionPolicy.recoveryPending(
                sourceResolving = _ui.value.sourceResolving,
                awaitingPrepare = awaitingPrepare,
            ) && !startedThisSession && _ui.value.fatalMsg == null
        ) {
            delay(100)
        }
    }

    private suspend fun recreateEngineForRecovery(line: Int, recoveryToken: Int? = null) {
    if (recoveryToken != null) {
        startRecoverySession(recoveryToken, line, recreateEngine = true)
        return
    }
    val requestGeneration = sessionRequestGen + 1
    when (val resolution = resolveSession(line, reuseResolvedUrl = false)) {
        is SessionResolution.Resolved -> {
            replaceEngineForRecovery()
            commitSession(resolution.pending)
        }
        SessionResolution.SourceOffline -> {
            if (requestGeneration == sessionRequestGen) startOfflineSourceReplacement(line)
        }
        SessionResolution.Missing -> {
            if (requestGeneration == sessionRequestGen) onLineFail("线路缺失（index=$line）")
        }
        SessionResolution.SourceMismatch -> {
            if (requestGeneration == sessionRequestGen) {
                OtvLog.w("live recovery line=$line 响应 ID 不一致：保留当前流")
            }
        }
        SessionResolution.TemporaryFailure -> {
            if (requestGeneration == sessionRequestGen) {
                OtvLog.w("live recovery line=$line 暂时解析失败：保留当前流")
            }
        }
        SessionResolution.Stale -> Unit
    }
}

    private fun replaceEngineForRecovery() {
        val id = engine.engineId
        runCatching { engine.release() }
        installEngine(EngineRegistry.create(id, Graph.appContext))
        _ui.value = _ui.value.copy(
            engineId = engine.engineId,
            engineName = engine.displayName,
            engineEpoch = engineEpochCounter,
        )
        collectEngineState()
    }

    private fun invalidateSessionRequests() {
        sessionRequestGen++
        _ui.value = _ui.value.copy(sourceResolving = false)
    }

private fun cancelStallRecovery() {
        stallRecoveryGeneration++
        stallRecoveryJob?.cancel()
        stallRecoveryJob = null
        cancelBackupPrep(clearPrepared = true)
        invalidateSessionRequests()
    }

    /**
     * 进入 PREP_BACKUP 档时后台解析一条备用地址（单飞、不碰 sessionRequestGen）。
     * 只写内存 preparedBackup，不改 lines、不 prepare 引擎、不抢音频焦点。
     */
    private fun nowMsForStall(): Long = android.os.SystemClock.elapsedRealtime()

    private fun startBackupPreparation() {
        if (!hasEngine() || _ui.value.fatalMsg != null) return
        if (backupPrepJob?.isActive == true) return
        val activeLine = _ui.value.activeLine
        val candidate = PlaybackSessionPolicy.backupPreparationCandidate(
            lineCount = _ui.value.lines.size,
            activeLine = activeLine,
            offlineLines = offlineLines,
            completeResolvedLines = completeResolvedLines,
            triedLines = triedLines,
            untriedSource = nextUntriedSource(),
        ) ?: return
        val src = liveSrcs.getOrNull(candidate) ?: return
        val label = _ui.value.lines.getOrNull(candidate)?.label.orEmpty()
        val originSessionGen = sessionGen
        val originEngine = engine
        val originEngineEpoch = engineEpochCounter
        val originPositionMs = originEngine.uiState.value.positionMs
        backupPrepJob = viewModelScope.launch {
            try {
                val refreshed = try {
                    refreshLiveSource(src, label)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    OtvLog.w("预备备用线解析异常 line=$candidate: ${failure.message}")
                    LiveRepository.LiveStreamRefreshResult.TemporaryFailure
                }
                currentCoroutineContext().ensureActive()
                val stillCurrent = sessionGen == originSessionGen &&
                    _ui.value.activeLine == activeLine &&
                    hasEngine() && engine === originEngine &&
                    engineEpochCounter == originEngineEpoch &&
                    candidate in _ui.value.lines.indices &&
                    candidate != _ui.value.activeLine
                if (!stillCurrent) return@launch
                when (refreshed) {
                    is LiveRepository.LiveStreamRefreshResult.Success -> {
                        val freshUrl = refreshed.source.playbackUrl
                        if (freshUrl.isBlank()) return@launch
                        preparedBackup = PreparedBackup(
                            lineIdx = candidate,
                            freshUrl = freshUrl,
                            referer = refreshed.source.referer,
                            source = src,
                            windowMs = refreshed.source.windowMs,
                            segmentMs = refreshed.source.segmentMs,
                            sessionGen = originSessionGen,
                            resolvedAtMs = android.os.SystemClock.elapsedRealtime(),
                            originPositionMs = originPositionMs,
                            activeLine = activeLine,
                            engineEpoch = originEngineEpoch,
                        )
                        OtvLog.i("预备备用线成功 line=$candidate（不打断当前播放）")
                        telemetry.mark(
                            PlaybackTelemetry.Stage.AUTO_SWITCH,
                            detail = "backup_ready line=$candidate",
                        )
                    }
                    LiveRepository.LiveStreamRefreshResult.SourceOffline -> {
                        offlineLines += candidate
                        OtvLog.w("预备备用线 line=$candidate 已确认下线，本次跳过")
                    }
                    LiveRepository.LiveStreamRefreshResult.SourceMismatch,
                    LiveRepository.LiveStreamRefreshResult.TemporaryFailure -> {
                        OtvLog.i("预备备用线 line=$candidate 暂未解析成功，保持当前播放")
                    }
                }
            } finally {
                if (coroutineContext[Job] === backupPrepJob) backupPrepJob = null
            }
        }
    }

    /** 同一播放会话、同一条原线路、同一引擎实例下 15s 内的新鲜预备结果才可复用。 */
    private fun findFreshPreparedBackup(): PreparedBackup? {
        val prepared = preparedBackup ?: return null
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val ageMs = nowMs - prepared.resolvedAtMs
        val valid = PlaybackSessionPolicy.canReusePreparedBackup(
            preparedSessionGeneration = prepared.sessionGen,
            currentSessionGeneration = sessionGen,
            preparedActiveLine = prepared.activeLine,
            currentActiveLine = _ui.value.activeLine,
            preparedLine = prepared.lineIdx,
            preparedAgeMs = ageMs,
        ) && prepared.engineEpoch == engineEpochCounter &&
            prepared.lineIdx !in offlineLines &&
            (liveSrcs.getOrNull(prepared.lineIdx)?.let { it == prepared.source } ?: true)
        if (!valid && ageMs >= PlaybackSessionPolicy.PREPARED_BACKUP_TTL_MS) {
            preparedBackup = null
        }
        return if (valid) prepared else null
    }

    private fun cancelBackupPrep(clearPrepared: Boolean) {
        backupPrepJob?.cancel()
        backupPrepJob = null
        if (clearPrepared) preparedBackup = null
    }

    /** 手动切换直播线路时先重建播放器，避免旧请求覆盖当前线路。 */
    private fun recreateEngineForManualSourceChange() {
    if (!hasEngine()) return
    val id = engine.engineId
    runCatching { engine.release() }
    installEngine(EngineRegistry.create(id, Graph.appContext))
    collectEngineState()
}
private suspend fun onSessionStarted(posMs: Long) {
    startedThisSession = true
    awaitingPrepare = false
    watchdogJob?.cancel()
    liveAutoRetries = 0
    liveAutoRetryJob?.cancel()
    Log.i(TAG, "READY line=${_ui.value.activeLine} @$posMs ms")
    OtvLog.i("READY line=${_ui.value.activeLine} @$posMs ms（等待首帧）")
    armLiveAudioCodecCheck()
}

private fun onFirstFrameRendered(posMs: Long) {
    if (firstFrameRecorded) return
    firstFrameRecorded = true
    scheduleAutomaticSourceScan()
    firstFrameJob?.cancel()
    OtvLog.i("首帧输出 line=${_ui.value.activeLine} @$posMs ms")
    runCatching {
        val started = _ui.value.lines.getOrNull(_ui.value.activeLine)
        telemetry.mark(PlaybackTelemetry.Stage.FIRST_FRAME, source = started?.url.orEmpty(), detail = "line=${_ui.value.activeLine}")
        OtvLog.i(telemetry.summary(started?.url.orEmpty()).format())
    }
    runCatching { PlaybackHealthLog.start(healthSnapshot("首帧")) }
}

private fun armLiveAudioCodecCheck() {
    if (audioCodecChecked || !hasEngine() || engine.engineId != "media3") return
    audioCodecChecked = true
    viewModelScope.launch {
        delay(1_500)
        if (!hasEngine() || engine.engineId != "media3") return@launch
        val codecs = runCatching { engine.audioCodecs() }.getOrNull()
        if (codecs != null && Regex("ac-3|eac-3|ec-3|dts", RegexOption.IGNORE_CASE).containsMatchIn(codecs)) {
            OtvLog.w("直播音频编解码不可解（$codecs）→ 切 libVLC 重起")
            switchEngine("vlc")
        }
    }
}
private fun switchEngine(targetId: String) {
    if (!hasEngine()) return
    cancelBackupPrep(clearPrepared = true)
    runCatching { engine.release() }
    installEngine(EngineRegistry.create(targetId, Graph.appContext))
    _ui.value = _ui.value.copy(engineId = engine.engineId, engineName = engine.displayName, engineEpoch = engineEpochCounter)
    collectEngineState()
    viewModelScope.launch { startSession(_ui.value.activeLine, reuseResolvedUrl = true) }
}

private fun onLineFail(reason: String) {
    if (_ui.value.fatalMsg != null) return
    awaitingPrepare = false
    if (reason.contains("DECODING_FAILED")) {
        OtvLog.w("直播解码失败 → 等待 30s 自动重试: $reason")
        stopForFatal()
        _ui.value = _ui.value.copy(fatalMsg = reason)
        scheduleLiveAutoRetry()
        return
    }
    val current = _ui.value.activeLine
    if (current in offlineLines) {
        OtvLog.w("line fail($current): $reason → 当前线路已下线，不再同线重试")
        startOfflineSourceReplacement(current)
        return
    }
    val next = nextUntriedSource()
    val hasAlternate = next != null
    when (PlaybackRecoveryPolicy.liveLineFailureAction(sameLineRetries, hasAlternate)) {
        RecoveryAction.REFRESH_CURRENT -> {
            sameLineRetries++
            OtvLog.w("line fail($current): $reason → 同线 fresh 重解析")
            viewModelScope.launch { startSession(current) }
        }
        RecoveryAction.SWITCH_SOURCE -> {
            sameLineRetries = 0
            if (next == null) {
                stopForFatal()
                _ui.value = _ui.value.copy(fatalMsg = reason)
                scheduleLiveAutoRetry()
            } else {
                OtvLog.w("line fail($current): $reason → 切换备用源 $next")
                viewModelScope.launch { startSession(next) }
            }
        }
        else -> {
            sameLineRetries = 0
            stopForFatal()
            _ui.value = _ui.value.copy(fatalMsg = reason)
            scheduleLiveAutoRetry()
        }
    }
}
// ---------- 用户操作 ----------

    internal fun switchToNextAvailableLine(): Boolean {
        val state = _ui.value
        if (!hasEngine() || state.sourceResolving) return false
        val lineCount = state.lines.size
        val next = (1 until lineCount).firstNotNullOfOrNull { offset ->
            ((state.activeLine + offset) % lineCount).takeUnless { it in offlineLines }
        } ?: return false
        switchLine(next)
        return true
    }

    internal fun reconnectFromVoice(): Boolean {
        if (_ui.value.sourceResolving) return false
        retry()
        return true
    }

    fun retry() {
    liveAutoRetryJob?.cancel()
    cancelStallRecovery()
    cancelSourceReplacement()
    recoveryAttempt = 0
    triedLines.clear()
    sameLineRetries = 0
    lastAutoSwitchAt = -1L
    liveAutoRetries = 0
    liveEndedRecoveries = 0
    softwareFallbackTried = false
    vlcFallbackTried = false
    _ui.value = _ui.value.copy(fatalMsg = null)
    val lines = _ui.value.lines
    if (lines.isEmpty()) viewModelScope.launch { boot(fresh = true) }
    else viewModelScope.launch { startSession(_ui.value.activeLine.coerceIn(lines.indices)) }
}

fun switchLine(idx: Int) {
    val state = _ui.value
    if (idx !in state.lines.indices || idx == state.activeLine) return
    lastManualSwitchAtMs = android.os.SystemClock.elapsedRealtime()
    upgradeToLargeWindowDone = true
    cancelStallRecovery()
    cancelSourceReplacement()
    cancelBackupPrep(clearPrepared = true)
    recoveryAttempt = 0
    renewJob?.cancel()
    liveEndedRecoveries = 0
    triedLines.clear()
    sameLineRetries = 0
    lastAutoSwitchAt = -1L
    val currentMatchId = liveMatchId
    val source = liveSrcs.getOrNull(idx)
    touch()
    val requestGeneration = sessionRequestGen + 1
    val selectedEngine = engine
    val selectedEpoch = engineEpochCounter
    viewModelScope.launch {
        var committed = false
        when (val resolution = resolveSession(idx, reuseResolvedUrl = false)) {
            is SessionResolution.Resolved -> {
                if (requestGeneration != sessionRequestGen ||
                    engine !== selectedEngine || engineEpochCounter != selectedEpoch
                ) return@launch
                if (currentMatchId != null && source != null) {
                    runCatching { settings.rememberLiveLastSrc(currentMatchId, source) }
                }
                recreateEngineForManualSourceChange()
                commitSession(resolution.pending)
                committed = true
                startLiveRenewal()
            }
            SessionResolution.SourceOffline -> {
                if (requestGeneration == sessionRequestGen) {
                    OtvLog.w("手动选择的线路 $idx 已下线，保持当前流，不自动改选其他线路")
                }
            }
            SessionResolution.Missing -> {
                if (requestGeneration == sessionRequestGen) {
                    OtvLog.w("手动选择的线路 $idx 不存在，保持当前流")
                }
            }
            SessionResolution.SourceMismatch -> {
                if (requestGeneration == sessionRequestGen) {
                    OtvLog.w("手动选择的线路 $idx 响应 ID 不一致，保持当前流")
                }
            }
            SessionResolution.TemporaryFailure -> {
                if (requestGeneration == sessionRequestGen) {
                    OtvLog.w("手动选择的线路 $idx 暂时解析失败，保持当前流")
                }
            }
            SessionResolution.Stale -> Unit
        }
        if (committed) return@launch
        // switchLine() cancels renewal before resolving, so every rejected selection must hand the
        // still-current stream back to renewal. A confirmed-offline active line never renews again.
        val activeLine = _ui.value.activeLine
        if (PlaybackSessionPolicy.shouldResumeRenewalAfterManualRejection(
                requestCurrent = requestGeneration == sessionRequestGen,
                activeLineOffline = activeLine in offlineLines,
                replacementInFlight = sourceReplacementJob?.isActive == true,
            )
        ) {
            startLiveRenewal()
        } else if (requestGeneration == sessionRequestGen && activeLine in offlineLines) {
            startOfflineSourceReplacement(activeLine)
        }
    }
}
// ---- 直播信号源选择条（直播播放器唯一控件，需求 足球#14）----

    /** OK/菜单键呼出/收起信号源选择条 */
    fun toggleSrcPicker() {
        _ui.value = _ui.value.copy(srcPickerVisible = !_ui.value.srcPickerVisible)
        if (_ui.value.srcPickerVisible) scanRemainingSources(automatic = false)
        touch()
    }

    fun hideSrcPicker() {
        if (_ui.value.srcPickerVisible) {
            _ui.value = _ui.value.copy(srcPickerVisible = false)
        }
    }

    // ---- v1.21 DLNA 投屏：2026-09-11 随需求⑭追加从 TV 版整体剥离 ----

    private fun touch() = Unit

fun onHostPause() {
    if (hostPausedAtMs == 0L) hostPausedAtMs = android.os.SystemClock.elapsedRealtime()
    if (_ui.value.isPlaying && hasEngine()) {
        systemResumeNeeded = true
        engine.pause()
    }
}

fun onHostResume() {
    val decision = com.qiubo.optimaltv.lifecycle.AppLifecyclePolicy.onForeground(
        backgroundedAtMs = hostPausedAtMs,
        nowMs = android.os.SystemClock.elapsedRealtime(),
        isLive = true,
    )
    hostPausedAtMs = 0L
    if (systemResumeNeeded && !userPaused && hasEngine()) engine.play()
    systemResumeNeeded = false
    when (decision) {
        com.qiubo.optimaltv.lifecycle.ForegroundDecision.REFRESH_AND_RENEW_LIVE -> recoverPlaybackStall("后台超过 30 秒，刷新直播地址")
        com.qiubo.optimaltv.lifecycle.ForegroundDecision.REFRESH -> renewKick.trySend(Unit)
        com.qiubo.optimaltv.lifecycle.ForegroundDecision.NONE -> Unit
    }
}
override fun onCleared() {
    runCatching { if (hasEngine()) engine.release() }
    cancelSourceReplacement()
    cancelBackupPrep(clearPrepared = true)
    renewJob?.cancel()
    liveAutoRetryJob?.cancel()
    firstFrameJob?.cancel()
    stallJob?.cancel()
    healthJob?.cancel()
    watchdogJob?.cancel()
    super.onCleared()
}
}
