package com.qiubo.optimaltv.ui.live

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import androidx.compose.animation.togetherWith   // 需求⑦：hero 切换动画 transitionSpec 用
import coil.compose.AsyncImage
import com.qiubo.optimaltv.Graph
import com.qiubo.optimaltv.data.model.MatchItem
import com.qiubo.optimaltv.lifecycle.HomeBackState
import com.qiubo.optimaltv.ui.components.FocusRegistry
import com.qiubo.optimaltv.ui.components.InitialFocusEffect
import com.qiubo.optimaltv.ui.components.NAV_DOWN
import com.qiubo.optimaltv.ui.components.NAV_LEFT
import com.qiubo.optimaltv.ui.components.NAV_RIGHT
import com.qiubo.optimaltv.ui.components.OtvHint
import com.qiubo.optimaltv.ui.components.ProvideNavScrolls
import com.qiubo.optimaltv.ui.components.ReturnFocus
import com.qiubo.optimaltv.ui.components.dpadFocusable
import com.qiubo.optimaltv.ui.components.lazyNavContainer
import com.qiubo.optimaltv.ui.theme.OtvColors
import com.qiubo.optimaltv.ui.theme.rememberUiScale
import com.qiubo.optimaltv.ui.theme.sx
import com.qiubo.optimaltv.ui.theme.sxs
import com.qiubo.optimaltv.voice.ForegroundVoiceCommand
import com.qiubo.optimaltv.voice.PENDING_VOICE_LEAGUE
import com.qiubo.optimaltv.voice.ReceiveForegroundVoiceCommands
import com.qiubo.optimaltv.voice.VoiceMatchRequestBus
import com.qiubo.optimaltv.voice.VoiceMatchSelector
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/* ---------------- VM ---------------- */

data class LiveUiState(
    val loading: Boolean = true,
    val error: String? = null,
    val matches: List<MatchItem> = emptyList(),
    val leagues: List<String> = emptyList(),
    val refreshFinished: Boolean = false,
    val freshData: Boolean = false,
    val refreshSeq: Long = 0L,
    val lastRefreshOk: Boolean = false,
)

internal fun snapshotFallbackState(current: LiveUiState, snapshot: List<MatchItem>): LiveUiState? {
    if (snapshot.isEmpty() || current.matches.isNotEmpty() || (!current.loading && current.error == null)) return null
    return current.copy(
        loading = false,
        error = null,
        matches = snapshot,
        leagues = snapshot.map { it.league }.filter { it.isNotBlank() }.distinct(),
    )
}

internal fun liveMatchFailureState(current: LiveUiState, message: String): LiveUiState =
    if (current.matches.isEmpty()) {
        current.copy(loading = false, error = message, refreshFinished = true)
    } else {
        current.copy(loading = false, error = null, refreshFinished = true)
    }

internal fun liveRefreshDue(lastAttemptAt: Long, now: Long): Boolean =
    lastAttemptAt <= 0L || now - lastAttemptAt >= 9_500L

internal data class LiveCardPosition(
    val verticalIndex: Int,
    val inFirstGroupRow: Boolean,
    val horizontalIndex: Int,
)

/**
 * 计算 LazyColumn 中比赛卡片所在 item 的精确索引，供返回焦点恢复先滚动再聚焦。
 * 与下方 LazyColumn 结构严格一致：hero(0) + 每组（日期头 + row-$date-h 占位 + 内容行） + bottom-pad。
 * 仅 groups 首项（今日，isFirstGroup=true）使用单个 LazyRow item，其余非空组按 4 列逐行分 item。
 */
internal fun liveCardPosition(
    groups: Map<String, List<MatchItem>>,
    matchId: String,
): LiveCardPosition? {
    var index = 1 // hero
    groups.entries.forEachIndexed { groupIndex, (_, matches) ->
        index += 2 // date-$date 头 + row-$date-h 占位
        if (matches.isNotEmpty()) {
            if (groupIndex == 0) {
                val horizontal = matches.indexOfFirst { it.matchId == matchId }
                if (horizontal >= 0) {
                    return LiveCardPosition(index, inFirstGroupRow = true, horizontalIndex = horizontal)
                }
                index += 1
            } else {
                for (row in matches.chunked(TvLiveLayout.Columns)) {
                    if (row.any { it.matchId == matchId }) {
                        return LiveCardPosition(index, inFirstGroupRow = false, horizontalIndex = 0)
                    }
                    index++
                }
            }
        }
    }
    return null
}

internal sealed interface VoiceScheduleResolution {
    data class Open(val match: MatchItem) : VoiceScheduleResolution
    data class Message(
        val hint: String,
        val heroMatchId: String? = null,
        val scrollToTop: Boolean = false,
    ) : VoiceScheduleResolution
}

/** 语音赛程确认是否已到终态：非空列表或真实空列表等待 refreshFinished；明确报错且停止 loading 即可判定失败。 */
internal fun voiceScheduleSettled(state: LiveUiState): Boolean = when {
    state.matches.isNotEmpty() -> state.refreshFinished
    state.error != null -> !state.loading || state.refreshFinished
    else -> state.refreshFinished
}

/** 赛程页语音请求在刷新就绪（或超时）后的终态判定，与历史提示文案和 consume 契约保持一致。 */
internal fun voiceScheduleResolution(
    state: LiveUiState?,
    query: String,
): VoiceScheduleResolution {
    if (state == null) return VoiceScheduleResolution.Message("确认赛程超时，请稍后重试")
    if (state.error != null && state.matches.isEmpty()) {
        return VoiceScheduleResolution.Message("赛程加载失败，无法打开${query}的直播")
    }
    if (state.matches.isEmpty()) {
        return VoiceScheduleResolution.Message("当前暂无赛程，无法打开${query}的直播")
    }
    if (!state.freshData || !state.lastRefreshOk) {
        return VoiceScheduleResolution.Message("赛程刷新失败，无法确认${query}是否正在直播")
    }
    val match = VoiceMatchSelector.select(state.matches, query)
        ?: return VoiceScheduleResolution.Message("未找到${query}的比赛")
    return if (match.isLive && !match.isFinished && !match.isClockHeld) {
        VoiceScheduleResolution.Open(match)
    } else {
        VoiceScheduleResolution.Message(
            "${match.home} vs ${match.away}${match.displayStatus}，暂无可打开的直播画面",
            heroMatchId = match.matchId,
            scrollToTop = true,
        )
    }
}

private const val VOICE_CONFIRM_TIMEOUT_MS = 20_000L

class LiveViewModel : ViewModel() {
    private val _ui = MutableStateFlow(LiveUiState())
    val ui: StateFlow<LiveUiState> = _ui.asStateFlow()

    /** 上次尝试时间 / 刷新进行中标记，失败后仍隔 10 秒自动重试，避免每秒重打上游。 */
    private var lastRefreshAttemptAt = 0L
    @Volatile private var refreshing = false
    private val matchStartCache = mutableMapOf<String, Long>()
    private var matchStartCacheDay = Long.MIN_VALUE
    private var lastProjectedMinute = Long.MIN_VALUE

    init {
        // v1.10（2026-08-31 低端机秒开）：先恢复磁盘快照立即上屏——冷启动链路
        // （后端冷抓期间）不再白屏转圈；后台 refresh 到货后替换。
        // v1.19 流畅度：快照读盘+JSON 解析挪 IO（旧版在 VM 构造=组合期主线程同步执行）
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { Graph.live.matchesFromSnapshot() }.getOrNull()?.let { cached ->
                while (true) {
                    val current = _ui.value
                    val restored = snapshotFallbackState(current, cached) ?: break
                    if (_ui.compareAndSet(current, restored)) {
                        com.qiubo.optimaltv.OtvLog.i("matches 快照恢复上屏 ${cached.size} 场（后台刷新中）")
                        break
                    }
                }
            }
        }
        refresh(silent = true, fresh = false, forceLocal = true)
    }

    fun refresh(
        silent: Boolean = false,
        fresh: Boolean = true,
        forceLocal: Boolean = true,
    ) {
        if (refreshing) return
        refreshing = true
        viewModelScope.launch {
            try {
                if (!silent) _ui.value = _ui.value.copy(loading = true, error = null)
                val matches = Graph.live.matches(force = forceLocal, fresh = fresh)
                val leagues = matches.map { it.league }.filter { it.isNotBlank() }.distinct()
                com.qiubo.optimaltv.OtvLog.i("matches 加载成功 ${matches.size} 场")
                _ui.value = LiveUiState(
                    loading = false,
                    matches = matches,
                    leagues = leagues,
                    refreshFinished = true,
                    freshData = true,
                    refreshSeq = _ui.value.refreshSeq + 1,
                    lastRefreshOk = true,
                )
                // New server data should be projected once on the next tick.
                lastProjectedMinute = Long.MIN_VALUE
            } catch (e: Exception) {
                com.qiubo.optimaltv.OtvLog.e("matches 加载失败: ${e.message}")
                // 初次请求即使由静默轮询触发，空页面也要结束 loading 并显示错误；已有数据则保留。
                val failed = liveMatchFailureState(_ui.value, e.message ?: "加载失败")
                _ui.value = failed.copy(refreshSeq = failed.refreshSeq + 1, lastRefreshOk = false)
            } finally {
                lastRefreshAttemptAt = System.currentTimeMillis()
                refreshing = false
            }
        }
    }

    /**
     * 语音切台确认前确保有一轮最新请求落地：返回需要等待的新 refreshSeq 目标。
     * 已在刷新或数据不新鲜/刚失败时，等下一次刷新完成；刚刷新成功过则直接用当前状态。
     */
    fun refreshSeqForVoiceConfirm(): Long {
        val current = _ui.value
        if (refreshing) return current.refreshSeq + 1
        val freshEnough = current.refreshFinished && current.lastRefreshOk &&
            System.currentTimeMillis() - lastRefreshAttemptAt < 5_000L
        if (freshEnough) return current.refreshSeq
        refresh(silent = true, fresh = false, forceLocal = true)
        return _ui.value.refreshSeq + 1
    }

    /** 前台每 10 秒静默刷新；后端同时按本机时间投影缓存状态，开球不再等待源站缓存。 */
    fun refreshIfStale() {
        if (liveRefreshDue(lastRefreshAttemptAt, System.currentTimeMillis())) {
            refresh(silent = true, fresh = false, forceLocal = true)
        }
    }

    fun projectClock(nowMillis: Long = System.currentTimeMillis()) {
        // Minute-level labels only need one projection per minute; waking every
        // few seconds must not re-parse 30+ kickoff timestamps on the main thread.
        val minute = nowMillis / 60_000L
        if (minute == lastProjectedMinute) return
        lastProjectedMinute = minute
        val current = _ui.value
        val projected = current.matches.map { MatchClockPolicy.project(it, cachedMatchStartMillis(it, nowMillis), nowMillis) }
        if (projected != current.matches) _ui.value = current.copy(matches = projected)
    }

    private fun cachedMatchStartMillis(m: MatchItem, nowMillis: Long): Long? {
        val day = nowMillis / 86_400_000L
        if (day != matchStartCacheDay) {
            matchStartCache.clear()
            matchStartCacheDay = day
        }
        val key = "${m.matchId}|${m.dateFull}|${m.date}|${m.time}"
        val cached = matchStartCache[key]
        if (cached != null) return cached.takeUnless { it == NO_MATCH_START }
        val value = matchStartMillis(m, nowMillis) ?: NO_MATCH_START
        matchStartCache[key] = value
        return value.takeUnless { it == NO_MATCH_START }
    }

    private companion object {
        const val NO_MATCH_START = Long.MIN_VALUE
    }

    /** hero 榜（原版 renderLiveHero：今日/明日优先，重要度排序，前 6） */
    fun heroList(all: List<MatchItem>): List<MatchItem> {
        val zone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
        val fmt = SimpleDateFormat("MM-dd", Locale.CHINA).apply { timeZone = zone }
        val today = fmt.format(Date())
        val cal = java.util.Calendar.getInstance(zone); cal.add(java.util.Calendar.DAY_OF_MONTH, 1)
        val tomorrow = fmt.format(cal.time)
        fun isMyTeam(m: MatchItem) = m.home.contains("国际米兰") || m.away.contains("国际米兰")
        val visible = visibleLiveScheduleMatches(all)
        val tt = visible.filter { matchDateMonthDay(it.date) == today || matchDateMonthDay(it.date) == tomorrow }
            .sortedWith(compareByDescending<MatchItem> { if (isMyTeam(it)) 1 else 0 }.thenByDescending { LiveViewModelImportance.of(it) })
        val others = visible.filter { matchDateMonthDay(it.date) != today && matchDateMonthDay(it.date) != tomorrow }
            .sortedWith(compareByDescending<MatchItem> { if (isMyTeam(it)) 1 else 0 }.thenByDescending { LiveViewModelImportance.of(it) })
        return (tt + others).take(6)
    }
}

/** 重要度（原版 heroImportance：live+1000 有比分+100 五大联赛+50 欧战/国赛+40） */
private object LiveViewModelImportance {
    private val top5 = Regex("^(英超|西甲|意甲|德甲|法甲)")
    private val nat = Regex("欧冠|欧联|欧罗巴|欧国联|世预赛|欧预赛|欧洲杯|亚洲杯|美洲杯|世界杯|友谊赛|国家队")
    fun of(m: MatchItem): Int {
        var s = 0
        if (m.isLive) s += 1000
        if (m.hasScore) s += 100
        if (top5.containsMatchIn(m.league)) s += 50
        if (nat.containsMatchIn(m.league)) s += 40
        return s
    }
}

/* ---------------- Screen ---------------- */

/** hero 海报带高度（2026-08-28：并入 LazyColumn 首项，随内容滚动，不再固定顶部） */
private const val LIVE_BAND = 640f

/** TV 首页横向栅格：1920 画布内严格四等列，避免分页时露出下一组卡片。 */
internal object TvLiveLayout {
    const val CanvasWidth = 1920f
    const val HorizontalInset = 84f
    const val CardGap = 24f
    const val Columns = 4
    const val CardWidth = (CanvasWidth - HorizontalInset * 2 - CardGap * (Columns - 1)) / Columns
    const val TodayPageWidth = CanvasWidth - HorizontalInset
}

internal fun liveHeroAtOffset(heroes: List<MatchItem>, selectedId: String?, offset: Int = 0): MatchItem? {
    if (heroes.isEmpty()) return null
    val current = heroes.indexOfFirst { it.matchId == selectedId }.coerceAtLeast(0)
    return heroes[(current + offset).mod(heroes.size)]
}

internal fun groupLiveMatches(
    matches: List<MatchItem>,
    today: String,
    tomorrow: String,
): Map<String, List<MatchItem>> {
    // 保留今日、明日空分区，同日比赛按输入顺序追加，避免每次追加都复制整组。
    val groups = linkedMapOf(today to mutableListOf<MatchItem>(), tomorrow to mutableListOf<MatchItem>())
    return matches.groupByTo(groups) { it.date.ifBlank { "未知" } }
}

@Composable
fun LiveScreen(
    nav: NavController,
    scheduleState: SavedStateHandle,
    vm: LiveViewModel = viewModel(),
) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val voiceRequest by VoiceMatchRequestBus.pending.collectAsState()
    val refreshEpoch by com.qiubo.optimaltv.lifecycle.AppLifecycleManager.refreshEpoch.collectAsStateWithLifecycle()
    val s = rememberUiScale()
    // 400 设计像素卡宽给队名和联赛名留出空间；1920 宽下每行 4 张并留出安全边距。
    val liveCols = TvLiveLayout.Columns
    LaunchedEffect(refreshEpoch) {
        if (refreshEpoch > 0L) vm.refresh(silent = true, fresh = false, forceLocal = true)
    }
    // 从播放页返回时回到上次聚焦的比赛卡或 hero 按钮。
    val returnKey = remember { ReturnFocus.take("live") }
    val cardReg = remember { FocusRegistry() }
    var restoredFocus by remember { mutableStateOf(false) }
    var initialFocusDone by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val firstGroupRowState = rememberLazyListState()
    val atTop by remember {
        derivedStateOf {
            listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
        }
    }
    var leagueFilter by rememberSaveable { mutableStateOf("all") }
    val filterFocusRequesters = remember {
        LEAGUE_FILTERS.associate { (key, _) -> key to FocusRequester() }
    }
    val pendingVoiceLeague by remember(scheduleState) {
        scheduleState.getStateFlow<String?>(PENDING_VOICE_LEAGUE, null)
    }.collectAsStateWithLifecycle()
    val backScope = androidx.compose.runtime.rememberCoroutineScope()
    var heroFocused by remember { mutableStateOf(false) }
    val retryFocus = remember { FocusRequester() }
    val visibleMatches = remember(ui.matches, leagueFilter) {
        visibleLiveScheduleMatches(ui.matches, leagueFilter)
    }
    val groups = remember(visibleMatches) {
        val zone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
        val fmt = SimpleDateFormat("MM-dd", Locale.CHINA).apply { timeZone = zone }
        val cal = java.util.Calendar.getInstance(zone)
        val today = fmt.format(cal.time)
        cal.add(java.util.Calendar.DAY_OF_MONTH, 1)
        groupLiveMatches(visibleMatches, today, fmt.format(cal.time))
    }
    val firstVisibleMatchId = groups.values.firstOrNull { it.isNotEmpty() }?.firstOrNull()?.matchId
    val firstCardFocus = firstVisibleMatchId?.let { cardReg.fr(it) }
    val firstCardRowItemIndex = remember(groups) {
        var index = 1 // immersive hero (filters live inside the hero)
        var found = false
        for (matches in groups.values) {
            index += 2 // date header + empty-row placeholder
            if (matches.isNotEmpty()) {
                found = true
                break
            }
        }
        if (found) index else null
    }

    // hero 状态：仅手动左右键切换；按 matchId 记忆（列表刷新重排时海报不再自动换比赛，需求 #11）
    var heroId by rememberSaveable { mutableStateOf<String?>(null) }
    val heroes = remember(ui.matches) { vm.heroList(ui.matches) }
    val heroesPresent = rememberUpdatedState(heroes.isNotEmpty())
    val backEnabled = remember {
        derivedStateOf { !atTop || (heroesPresent.value && !heroFocused) }
    }
    val heroBtnFocus = remember { FocusRequester() }
    LaunchedEffect(atTop, heroes.isEmpty()) {
        HomeBackState.update(atTop && (heroes.isEmpty() || heroFocused))
    }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { HomeBackState.update(false) }
    }
    // 数据就绪后优先落到“立即观看”；没有 hero 时落到第一张可见比赛卡。
    InitialFocusEffect(
        heroBtnFocus,
        "live-primary",
        enabled = returnKey == null && heroes.isNotEmpty(),
    )

    suspend fun focusFirstVisibleCard(): Boolean {
        val requester = firstCardFocus ?: return false
        repeat(20) { attempt ->
            if (runCatching { requester.requestFocus() }.isSuccess) return true
            if (attempt == 0) firstCardRowItemIndex?.let { listState.scrollToItem(it) }
            delay(50)
        }
        return false
    }

    suspend fun focusLeagueFilters(): Boolean {
        val requester = filterFocusRequesters[leagueFilter] ?: return false
        repeat(20) { attempt ->
            if (runCatching { requester.requestFocus() }.isSuccess) return true
            if (attempt == 0) listState.scrollToItem(0)
            delay(50)
        }
        return false
    }

    LaunchedEffect(returnKey, heroes.isNotEmpty(), firstCardFocus, firstCardRowItemIndex) {
        if (initialFocusDone || returnKey != null || heroes.isNotEmpty() ||
            firstCardFocus == null || firstCardRowItemIndex == null
        ) return@LaunchedEffect
        initialFocusDone = focusFirstVisibleCard()
    }

    // 底部轻提示（需求 足球#5：半透明灰底纯文字，替代系统 Toast）
    var hint by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(hint) {
        if (hint != null) {
            delay(2500)
            hint = null
        }
    }

    fun selectVoiceLeague(key: String): Boolean {
        val label = LEAGUE_FILTERS.firstOrNull { it.first == key }?.second ?: return false
        leagueFilter = key
        restoredFocus = true
        hint = "赛程：$label"
        if (ui.matches.isNotEmpty()) {
            backScope.launch {
                listState.scrollToItem(0)
                focusLeagueFilters()
            }
        }
        return true
    }

    LaunchedEffect(pendingVoiceLeague) {
        val key = pendingVoiceLeague ?: return@LaunchedEffect
        scheduleState[PENDING_VOICE_LEAGUE] = null
        selectVoiceLeague(key)
    }

    ReceiveForegroundVoiceCommands { command ->
        when (command) {
            is ForegroundVoiceCommand.FilterLeague -> selectVoiceLeague(command.key)
            ForegroundVoiceCommand.ReturnSchedule -> true
            else -> false
        }
    }

    // 页面前台每 5 秒检查刷新与时钟投影；分钟级展示无需每秒重算整页数据。
    // 成功或失败后约 10 秒再拉取；严格绑定 RESUMED 生命周期，进入播放页或退后台即取消。
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            vm.projectClock()
            vm.refreshIfStale()
            while (true) {
                delay(5_000)
                vm.projectClock()
                vm.refreshIfStale()
            }
        }
    }

    fun playMatch(m: MatchItem) {
        // 需求 足球#4：开赛前 10 分钟内才允许进入直播，其余情况提示；已完场提示结束
        // v1.23：后端完场状态值是 "finished"（parse_matches），旧版误查 "ended"
        // 判定从未生效——完场卡还能点进播放页再吃「未开播」报错（状态不准观感来源之一）
        if (m.isFinished) {
            hint = "比赛已结束"
            return
        }
        if (m.isClockHeld) {
            hint = m.displayStatus
            return
        }
        if (!m.isLive) {
            val start = matchStartMillis(m)
            if (start != null && System.currentTimeMillis() < start - 10 * 60_000L) {
                hint = "比赛未开始"
                return
            }
        }
        nav.navigate("player/" + URLEncoder.encode(m.matchId, "UTF-8"))
    }
    // 本地函数引用每次重组都会新建实例，会让整列比赛卡失去可跳过性。
    val stableOnPlay: (MatchItem) -> Unit = remember { { m -> playMatch(m) } }

    // Voice commands must land on the live picture itself. A scheduled or finished fixture is not
    // treated as a success; the user gets a status hint instead of a fake player screen.
    LaunchedEffect(voiceRequest?.id) {
        val request = voiceRequest ?: return@LaunchedEffect
        hint = "正在确认${request.query}的直播赛程…"
        val targetSeq = vm.refreshSeqForVoiceConfirm()
        val terminalState = withTimeoutOrNull(VOICE_CONFIRM_TIMEOUT_MS) {
            vm.ui.first { state -> state.refreshSeq >= targetSeq && voiceScheduleSettled(state) }
        }
        if (!VoiceMatchRequestBus.consume(request.id)) return@LaunchedEffect
        when (val resolution = voiceScheduleResolution(terminalState, request.query)) {
            is VoiceScheduleResolution.Open -> {
                heroId = resolution.match.matchId
                com.qiubo.optimaltv.OtvLog.i(
                    "voice-match → player ${resolution.match.home} vs ${resolution.match.away} matchId=${resolution.match.matchId}",
                )
                nav.navigate("player/" + URLEncoder.encode(resolution.match.matchId, "UTF-8"))
            }
            is VoiceScheduleResolution.Message -> {
                resolution.heroMatchId?.let { heroId = it }
                if (resolution.scrollToTop) listState.scrollToItem(0)
                hint = resolution.hint
            }
        }
    }

    InitialFocusEffect(
        retryFocus,
        "live-retry",
        enabled = returnKey == null && !ui.loading && ui.error != null && ui.matches.isEmpty(),
    )
    // 顶栏删除后，OtvNav 的顶层自愈锚点直接指向首个真实内容控件。
    androidx.compose.runtime.DisposableEffect(heroes.isNotEmpty(), ui.loading, ui.error) {
        com.qiubo.optimaltv.ui.components.OtvNav.topFocus = when {
            heroes.isNotEmpty() -> heroBtnFocus
            firstCardFocus != null -> firstCardFocus
            !ui.loading && ui.error != null -> retryFocus
            else -> null
        }
        onDispose { }
    }

    // 只在需要从列表深处回到 Hero 时消费返回键；Hero 顶层交回 Activity，
    // 否则 Compose BackHandler 会把双击退出的按键一起吞掉。
    // backEnabled 在独立子组合里读取：Hero 焦点变化不再让整页重组。
    LiveBackHandler(backEnabled = backEnabled) {
        when {
            // 卡片等深层内容 BACK → 返回 hero；hero BACK → 双击退出。
            heroes.isNotEmpty() && (!atTop || !heroFocused) -> backScope.launch {
                listState.scrollToItem(0)
                repeat(10) {
                    if (runCatching { heroBtnFocus.requestFocus() }.isSuccess) return@launch
                    delay(50)
                }
            }
            heroes.isEmpty() && !atTop -> backScope.launch {
                listState.scrollToItem(0)
                focusFirstVisibleCard()
            }
            // 顶层由 MainActivity 接收；保留这个分支仅防止状态在按键分发瞬间变化。
            else -> Unit
        }
    }

    Box(Modifier.fillMaxSize().background(Color(0xFF05060B))) {
        when {
            // 规范加载态：居中 brand 色 3 点呼吸 + caption
            ui.loading && ui.matches.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                com.qiubo.optimaltv.ui.components.BreathingDots(caption = "正在获取赛程")
            }
            ui.error != null && ui.matches.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("直播数据加载失败：${ui.error}", color = OtvColors.TextSecondary, fontSize = 20f.sxs(s))
                    Spacer(Modifier.height(24f.sx(s)))
                    Box(
                        Modifier
                            .focusRequester(retryFocus)
                            .dpadFocusable(
                                scaleFocused = 1.04f,
                                onClick = { vm.refresh() },
                            )
                            .background(OtvColors.Brand, RoundedCornerShape(12f.sx(s)))
                            .padding(horizontal = 36f.sx(s), vertical = 18f.sx(s)),
                    ) {
                        Text("重新加载", color = OtvColors.Bg, fontSize = 20f.sxs(s), fontWeight = FontWeight.Medium)
                    }
                }
            }
            else -> {
                HomeBackdrop()
                // 数据就绪后找回上次聚焦的比赛卡；找不回则落到首屏主操作。
                LaunchedEffect(returnKey, groups, leagueFilter) {
                    val key = returnKey ?: return@LaunchedEffect
                    if (restoredFocus || ui.matches.isEmpty()) return@LaunchedEffect
                    restoredFocus = true
                    // "hero" 用播放钮自带的 heroBtnFocus（registry 里没有注册该 key）
                    if (key == "hero") {
                        repeat(6) {
                            if (runCatching { heroBtnFocus.requestFocus() }.isSuccess) return@LaunchedEffect
                            delay(40)
                        }
                    } else {
                        val position = liveCardPosition(groups, key)
                        if (position != null) {
                            listState.scrollToItem(position.verticalIndex)
                            if (position.inFirstGroupRow) {
                                firstGroupRowState.scrollToItem(position.horizontalIndex)
                            }
                            val target = cardReg.fr(key)
                            withFrameNanos { }
                            repeat(6) {
                                if (runCatching { target.requestFocus() }.isSuccess) return@LaunchedEffect
                                delay(40)
                            }
                        }
                    }
                    if (heroes.isNotEmpty()) runCatching { heroBtnFocus.requestFocus() }
                    else focusFirstVisibleCard()
                }
                // 整页一个 LazyColumn：hero 海报带 → 按日期分组比赛
                // v1.13：方向导航统一 OtvNav 引擎，容器仅声明滚动挂靠
                val liveScroll = remember(listState) { lazyNavContainer(listState) }
                // 比赛分组（今日/明日固定分区 + 按日期分组，原版 renderGameRow）
                // 需求 足球#8：今日 = 双行横滑（LazyRow 每列上下两卡）；明日及以后每行 4 卡，
                // 行数不限，避免固定 5 列把卡片挤窄。
                // v1.19 流畅度：分组结果在 LazyColumn 外 remember，避免状态变化时反复建组。
                ProvideNavScrolls(vertical = liveScroll) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize(),
                ) {
                    item(key = "hero") {
                        // 只在首项读取选中状态，连按时从最新 ID 继续移动，不依赖上一帧的索引。
                        HomeHeroBand(
                            hero = liveHeroAtOffset(heroes, heroId),
                            heroes = heroes,
                            s = s,
                            heroBtnFocus = heroBtnFocus,
                            backScope = backScope,
                            selectedFilter = leagueFilter,
                            onSelectFilter = { key ->
                                if (leagueFilter != key) {
                                    leagueFilter = key
                                    if (!atTop) backScope.launch { listState.animateScrollToItem(0) }
                                }
                            },
                            filterFocusRequesters = filterFocusRequesters,
                            onHeroFocused = { focused ->
                                heroFocused = focused
                                HomeBackState.update(atTop && (heroes.isEmpty() || focused))
                            },
                            listState = listState,
                            onFocusFilters = { backScope.launch { focusLeagueFilters() } },
                            onPlay = stableOnPlay,
                            onPrev = { heroId = liveHeroAtOffset(heroes, heroId, -1)?.matchId },
                            onNext = { heroId = liveHeroAtOffset(heroes, heroId, 1)?.matchId },
                        )
                    }
                    // 比赛分组结果见 LazyColumn 外的 groups（v1.19 提级 remember）
                    var groupIdx = 0
                    groups.forEach { (date, ms) ->
                        val isFirstGroup = groupIdx++ == 0
                        item(key = "date-$date") {
                            // 规范「日期分组头」：放大 brand 圆点 + label 字号，上下留白充足
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(
                                    start = TvLiveLayout.HorizontalInset.sx(s),
                                    top = 22f.sx(s),
                                    bottom = 14f.sx(s),
                                ),
                            ) {
                                Box(
                                    Modifier
                                        .size(16f.sx(s))
                                        .background(OtvColors.AccentGreen, CircleShape),
                                )
                                Spacer(Modifier.width(18f.sx(s)))
                                Text(dateLabel(date), color = OtvColors.TextPrimary, fontSize = 28f.sxs(s), fontWeight = FontWeight.SemiBold)
                            }
                        }
                        item(key = "row-$date-h") {
                            if (ms.isEmpty()) {
                                // 规范空分组：caption 居中
                                Text(
                                    "暂无比赛", color = OtvColors.TextDisabled, fontSize = 13f.sxs(s),
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth().padding(top = 20f.sx(s), bottom = 20f.sx(s)),
                                )
                            }
                        }
                        if (ms.isNotEmpty() && isFirstGroup) {
                            // 首页今日赛程固定单行；更多比赛通过横向移动查看，不再露出第二行残卡。
                            item(key = "row-$date") {
                                val rowScroll = remember(firstGroupRowState) { lazyNavContainer(firstGroupRowState) }
                                ProvideNavScrolls(horizontal = rowScroll) {
                                    LazyRow(
                                        state = firstGroupRowState,
                                        contentPadding = PaddingValues(start = TvLiveLayout.HorizontalInset.sx(s)),
                                        horizontalArrangement = Arrangement.spacedBy(TvLiveLayout.CardGap.sx(s)),
                                        modifier = Modifier
                                            .width(TvLiveLayout.TodayPageWidth.sx(s))
                                            .padding(top = 14f.sx(s), bottom = 28f.sx(s)),
                                    ) {
                                        items(ms.size, key = { index -> "today-${ms[index].matchId}" }) { index ->
                                            HomeMatchCard(ms[index], s, stableOnPlay, cardReg = cardReg)
                                        }
                                    }
                                }
                            }
                        } else if (ms.isNotEmpty()) {
                            // 明日及以后：按 420 设计像素卡宽计算列数；1920 宽下保持 4 列。
                            // v1.10（2026-08-31）：逐行独立 item（原为单个巨 item 内非 lazy Column，
                            // 比赛多时整页一次性组合全部行，低端机切页/滚动卡顿）；间距 1:1 保留
                            // （首行 top24 / 行距 28 / 组间由下一组日期标题 top40 衔接）
                            ms.chunked(liveCols).forEachIndexed { ri, rowMs ->
                                item(key = "row-$date-$ri") {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(TvLiveLayout.CardGap.sx(s)),
                                        modifier = Modifier
                                            .padding(top = if (ri == 0) 14f.sx(s) else 24f.sx(s))
                                            .padding(horizontal = TvLiveLayout.HorizontalInset.sx(s)),
                                    ) {
                                        rowMs.forEach { m ->
                                            androidx.compose.runtime.key(m.matchId) {
                                                HomeMatchCard(m, s, stableOnPlay, cardReg = cardReg)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    item(key = "bottom-pad") { Spacer(Modifier.height(80f.sx(s))) }
                }
                } // ProvideNavScrolls(liveScroll)
            }
        }
        OtvHint(hint)
    }
}

@Composable
private fun LiveBackHandler(
    backEnabled: State<Boolean>,
    onBack: () -> Unit,
) {
    BackHandler(enabled = backEnabled.value, onBack = onBack)
}

/**
 * 联赛筛选行。每个 chip 使用稳定的 FocusRequester，避免切换选中项时重建焦点节点；
 * hero 的 DOWN 直接落到当前选中项，左右移动时会沿用旧版 hover-select 语义自动筛选。
 */
@Composable
private fun LeagueFilterBar(
    selected: String,
    onSelect: (String) -> Unit,
    s: Float,
    focusRequesters: Map<String, FocusRequester>,
) {
    val rowState = rememberLazyListState()
    val rowScroll = remember(rowState) { lazyNavContainer(rowState) }
    ProvideNavScrolls(horizontal = rowScroll) {
        LazyRow(
            state = rowState,
            horizontalArrangement = Arrangement.spacedBy(12f.sx(s)),
            contentPadding = PaddingValues(
                start = TvLiveLayout.HorizontalInset.sx(s),
                end = TvLiveLayout.HorizontalInset.sx(s),
            ),
            modifier = Modifier.padding(top = 14f.sx(s), bottom = 14f.sx(s)),
        ) {
            items(LEAGUE_FILTERS.size, key = { i -> "league-${LEAGUE_FILTERS[i].first}" }) { i ->
                val (key, label) = LEAGUE_FILTERS[i]
                val active = selected == key
                Box(
                    Modifier
                        .focusRequester(focusRequesters.getValue(key))
                        .dpadFocusable(
                            scaleFocused = 1f,
                            // 未选中项用绘制层白底反色；所有焦点项再用品牌绿环明确落点。
                            focusedBg = if (active) null else OtvColors.PureWhite,
                            focusedBgBlendMode = BlendMode.Difference,
                            ringColor = OtvColors.AccentGreen,
                            floating = true,
                            autoSelect = true,
                            // 快速横移时不要在途经分类上连续重建整页列表；
                            // 停留片刻仍保留原来的 hover-select 行为。
                            autoSelectDelayMs = 420L,
                            onClick = { onSelect(key) },
                        )
                        .background(
                            if (active) OtvColors.PureWhite else OtvColors.Surface,
                            RoundedCornerShape(50),
                        )
                        .padding(horizontal = 26f.sx(s), vertical = 10f.sx(s)),
                ) {
                    Text(
                        label,
                        color = if (active) OtvColors.Bg else OtvColors.TextSecondary,
                        fontSize = 20f.sxs(s),
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/**
 * hero 海报带：海报顶到屏幕最顶 + 半透明白雾；带高 LIVE_BAND；
 * 海报=启动时随机固定一张（需求 足球#2：左右切比赛不换海报，仅每次启动 app 时更换）。
 */
@Composable
private fun LiveHeroBand(
    hero: MatchItem?,
    heroes: List<MatchItem>,
    heroIdx: Int,
    s: Float,
    heroBtnFocus: FocusRequester,
    backScope: kotlinx.coroutines.CoroutineScope,
    listState: androidx.compose.foundation.lazy.LazyListState,
    onFocusFilters: () -> Unit,
    onHeroFocused: (Boolean) -> Unit,
    onPlay: (MatchItem) -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
) {
    Box(Modifier.fillMaxWidth().height(LIVE_BAND.sx(s))) {
        HeroPosterCarousel(s)
        // 半透明白雾
        Box(Modifier.fillMaxSize().background(Color.White.copy(alpha = 0.10f)))
        // 左侧压暗（保证比分文字可读）
        Box(
            Modifier
                .fillMaxSize()
                .background(Brush.horizontalGradient(listOf(Color(0x66000000), Color(0x26000000), Color.Transparent))),
        )
        // 底部渐黑：与下方内容区（实底 Bg）自然衔接
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(160f.sx(s))
                .background(Brush.verticalGradient(listOf(Color(0x00000000), OtvColors.Bg))),
        )
        if (hero != null) {
            // 需求⑦（2026-09-07）：左右切换比赛时比分/状态内容淡入+轻位移
            // （足球 hero 海报为启动固定池图不随场次换，动画落在内容列上）
            androidx.compose.animation.AnimatedContent(
                targetState = hero,
                contentKey = { it.matchId },
                modifier = Modifier.align(Alignment.TopStart),
                transitionSpec = {
                    (androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(360)) +
                        androidx.compose.animation.slideInVertically(androidx.compose.animation.core.tween(360)) { it / 8 })
                        .togetherWith(androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(200)))
                },
                label = "liveHeroContent",
            ) { animatedHero ->
                Column(
                    Modifier
                        .padding(start = 80f.sx(s), top = 170f.sx(s))
                        .width(980f.sx(s)),
                ) {
                    ScoreRow(animatedHero.home, animatedHero.homeScore, s)
                    ScoreRow(animatedHero.away, animatedHero.awayScore, s)
                    Spacer(Modifier.height(24f.sx(s)))
                    // sb-meta（需求 #4）：直播中 = LIVE 徽章 + 联赛 + 分钟（「LIVE 西甲 35」）；
                    // 未开赛/完场 = 状态 + 联赛 月日 时间
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (animatedHero.isLive) {
                            LiveBadge(s)
                            Spacer(Modifier.width(14f.sx(s)))
                            Text(
                                listOf(animatedHero.league, if (animatedHero.minute.isNotBlank()) animatedHero.minute + "'" else animatedHero.time)
                                    .filter { it.isNotBlank() }
                                    .joinToString("  "),
                                color = OtvColors.TextPrimary, fontSize = 20f.sxs(s), fontWeight = FontWeight.SemiBold,
                            )
                        } else {
                            Text(
                                animatedHero.displayStatus,
                                color = OtvColors.TextPrimary, fontSize = 20f.sxs(s), fontWeight = FontWeight.SemiBold,
                            )
                            Spacer(Modifier.width(14f.sx(s)))
                            Text(
                                matchTimeLabel(animatedHero),
                                color = OtvColors.TextPrimary, fontSize = 20f.sxs(s), fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
            // cta：btn-play 纯白底 268×94 r12 + 实心播放三角
            Box(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(start = 80f.sx(s), top = 500f.sx(s)),
            ) {
                Box(
                    Modifier
                        .focusRequester(heroBtnFocus)
                        .dpadFocusable(
                            scaleFocused = 1f,
                            ringWidth = 3f.sx(s),
                            ringColor = OtvColors.AccentGreen,
                            ringBackdropColor = Color.Black.copy(alpha = 0.22f),
                            // 焦点环使用球迹直播品牌绿，沿按钮外缘轻量绘制
                            // v1.13 方向语义声明：L/R=切换比赛（hero 海报固定不换，仅比分换）；
                            // DOWN=直达当前联赛筛选 chip；
                            // UP=顶部无更多控件时由引擎原地封锁，不离开首屏主操作。
                            navOverride = { dir ->
                                when (dir) {
                                    NAV_LEFT -> if (heroes.size > 1) { onPrev(); true } else false
                                    NAV_RIGHT -> if (heroes.size > 1) { onNext(); true } else false
                                    NAV_DOWN -> {
                                        onFocusFilters()
                                        true
                                    }
                                    else -> false
                                }
                            },
                            // 需求 足球#7：光标移到立即观看按钮时页面滚动回最上方
                            onFocusedChange = {
                                onHeroFocused(it)
                                if (it) {
                                    ReturnFocus.mark("live", "hero")
                                    backScope.launch { listState.animateScrollToItem(0) }
                                }
                            },
                        ) { onPlay(hero) }
                        .background(OtvColors.Brand, RoundedCornerShape(14f.sx(s)))
                        .width(300f.sx(s))
                        .height(104f.sx(s)),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Canvas(Modifier.size(38f.sx(s))) {
                            val p = Path().apply {
                                moveTo(0f, 0f); lineTo(size.width, size.height / 2f); lineTo(0f, size.height); close()
                            }
                            drawPath(p, OtvColors.Bg)
                        }
                        Spacer(Modifier.width(16f.sx(s)))
                        Text("立即观看", color = OtvColors.Bg, fontSize = 20f.sxs(s), fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
        // hero-dots（带内底部，胶囊底）
        if (heroes.size > 1) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10f.sx(s)),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 40f.sx(s), bottom = 30f.sx(s))
                    .background(OtvColors.Overlay, RoundedCornerShape(26f.sx(s)))
                    .padding(horizontal = 12f.sx(s), vertical = 8f.sx(s)),
            ) {
                heroes.forEachIndexed { i, _ ->
                    Box(
                        Modifier
                            .size(10f.sx(s))
                            .background(if (i == heroIdx) OtvColors.TextPrimary else OtvColors.TextDisabled, CircleShape),
                    )
                }
            }
        }
    }
}

/** LIVE 徽标（红色底白字胶囊 + 左侧静态白点；投影仪上避免无限动画持续刷新图层） */
@Composable
private fun LiveBadge(s: Float) {
    Box(
        Modifier
            .background(OtvColors.Live, RoundedCornerShape(50f.sx(s)))
            .padding(horizontal = 14f.sx(s), vertical = 6f.sx(s)),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            LiveBadgeDot(s)
            Spacer(Modifier.width(7f.sx(s)))
            Text(
                "LIVE", color = OtvColors.PureWhite, fontSize = 15f.sxs(s), fontWeight = FontWeight.Bold,
                lineHeight = 18f.sxs(s),
            )
        }
    }
}

@Composable
private fun LiveBadgeDot(s: Float) {
    Box(Modifier.size(7f.sx(s)).background(OtvColors.PureWhite, CircleShape))
}

/** sb-row（原版 hero scoreboard 行：队徽84 + 队名动态76/60/50/42 + 比分76右对齐） */
@Composable
private fun ScoreRow(team: String, pts: String, s: Float) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.height(112f.sx(s)),
    ) {
        Box(
            Modifier.size(92f.sx(s)),
            contentAlignment = Alignment.Center,
        ) {
            // 2026-09-18 队标重叠修复：首字兜底只在图标未就绪时绘制。透明底队徽（尤文图斯
            // 等 SVG）会把压在下面的白字切成碎片，看上去就是"队标重叠"。
            var iconReady by remember(team) { mutableStateOf(false) }
            if (!iconReady) {
                Text(team.take(1), color = OtvColors.TextPrimary, fontSize = 40f.sxs(s), fontWeight = FontWeight.Bold)
            }
            coil.compose.AsyncImage(
                model = remember(team) { Graph.live.teamIconUrl(team) },
                contentDescription = team,
                contentScale = ContentScale.Fit,
                onSuccess = { state ->
                    // v1.32：后端 1×1 占位像素不算就绪（保持首字兜底）——旧版占位像素实为
                    // 半透明黄色且此处无条件置 ready，1px 被 Fit 拉伸成整格「黄色方块」。
                    // intrinsicWidth=-1（SVG 无固有尺寸）按就绪处理，仅 1..2px 判占位。
                    val w = state.result.drawable.intrinsicWidth
                    iconReady = w !in 1..2
                },
                onError = { iconReady = false },
                modifier = Modifier.fillMaxSize().padding(8f.sx(s)),
            )
        }
        Spacer(Modifier.width(16f.sx(s)))
        val nameSize = heroTeamNameFontSize(team, hasScore = pts.isNotBlank())
        Text(team, color = OtvColors.TextPrimary, fontSize = nameSize.sxs(s), fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (pts.isNotBlank()) {
            Spacer(Modifier.width(12f.sx(s)))
            Text(pts, color = OtvColors.TextPrimary, fontSize = 76f.sxs(s), fontWeight = FontWeight.Bold)
        }
    }
}

/**
 * Hero 队名按可用宽度和字符权重预估字号。CJK 按 1、拉丁字母/数字按 0.58、
 * 空格按 0.35 计算；上限从 76 收紧到 68，为投影梯形校正和字体度量差异留余量。
 */
internal fun heroTeamNameFontSize(team: String, hasScore: Boolean): Float {
    val availableWidth = 980f - 92f - 16f - (if (hasScore) 76f + 12f else 0f)
    val units = team.trim().fold(0f) { total, ch ->
        total + when {
            ch.isWhitespace() -> 0.35f
            ch.code <= 0x7F -> 0.58f
            else -> 1f
        }
    }.coerceAtLeast(1f)
    return (availableWidth / units).coerceIn(36f, 68f)
}

/** 固定分类集：常用联赛、聚合类目与国家队/国际大赛。 */
val LEAGUE_FILTERS = listOf(
    "all" to "全部",
    "important" to "重要",
    "英超" to "英超",
    "西甲" to "西甲",
    "意甲" to "意甲",
    "德甲" to "德甲",
    "法甲" to "法甲",
    "euro" to "欧战",
    "欧冠" to "欧冠",
    "欧联" to "欧联",
    "national" to "国家队",
)

private val EURO_RE = Regex("欧冠|欧洲冠军联赛|欧联|欧罗巴")
private val NATIONAL_RE = Regex("世预赛|欧预赛|欧洲杯|亚洲杯|美洲杯|世界杯|友谊赛|国家队|欧国联|东亚杯")

/** 筛选语义：重要按球队/国家队大赛，欧战只归并欧冠/欧联，国家队按赛事名归并。 */
fun matchLeagueFilter(match: MatchItem, key: String): Boolean = when (key) {
    "all" -> true
    "important" -> ImportantTeamPolicy.isImportant(match)
    "euro" -> EURO_RE.containsMatchIn(match.league)
    "欧冠" -> match.league.contains("欧冠") || match.league.contains("欧洲冠军联赛")
    "欧联" -> match.league.contains("欧联") || match.league.contains("欧罗巴")
    "national" -> NATIONAL_RE.containsMatchIn(match.league)
    else -> match.league.contains(key)
}

/** 直播列表仅显示未开赛或正在进行的赛事，并应用联赛筛选。 */
fun visibleLiveScheduleMatches(
    matches: List<MatchItem>,
    leagueFilter: String = "all",
): List<MatchItem> =
    matches.filter { !it.isFinished && matchLeagueFilter(it, leagueFilter) }

private val MATCH_DATE_FULL_RE = Regex("^(\\d{4})-(\\d{2})-(\\d{2})$")
private val MATCH_DATE_SHORT_RE = Regex("^(\\d{2})-(\\d{2})$")
private val MATCH_TIME_RE = Regex("^(\\d{1,2}):(\\d{2})")

fun matchDateMonthDay(value: String): String {
    val full = MATCH_DATE_FULL_RE.find(value.trim())
    if (full != null) return "${full.groupValues[2]}-${full.groupValues[3]}"
    return MATCH_DATE_SHORT_RE.find(value.trim())?.value.orEmpty()
}

private fun matchDateDisplay(value: String): String {
    val full = MATCH_DATE_FULL_RE.find(value.trim())
    val monthDay = full?.let { "${it.groupValues[2]}-${it.groupValues[3]}" } ?: value.trim()
    val short = MATCH_DATE_SHORT_RE.find(monthDay) ?: return value
    return "${short.groupValues[1].toInt()}月${short.groupValues[2].toInt()}日"
}

fun dateLabel(date: String): String {
    val zone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
    val fmt = SimpleDateFormat("MM-dd", Locale.CHINA).apply { timeZone = zone }
    val today = fmt.format(Date())
    val cal = java.util.Calendar.getInstance(zone); cal.add(java.util.Calendar.DAY_OF_MONTH, 1)
    val tomorrow = fmt.format(cal.time)
    return when (matchDateMonthDay(date)) {
        today -> "今日 · ${matchDateDisplay(date)}"
        tomorrow -> "明日 · ${matchDateDisplay(date)}"
        else -> matchDateDisplay(date).takeIf(String::isNotBlank) ?: "比赛"
    }
}

private val CARD_LEAGUE_ROUND_RE = Regex("^(.+?)\\s*第(\\d+)轮$")

/** 卡片中间栏优先展示联赛；轮次另起一行，避免长名称被省略号吞掉。 */
internal fun cardLeagueLabel(value: String): String {
    val compact = value.trim().replace("法甲联赛", "法甲")
    val round = CARD_LEAGUE_ROUND_RE.find(compact) ?: return compact
    return "${round.groupValues[1].trim()}\n第${round.groupValues[2]}轮"
}

/** 比赛卡（427×184，严格四等分 1920 画布；
 *  需求 #2：去掉中部「联赛 日期 时间」文案；
 *  需求 #3：直播 = LIVE 徽章(上下居中)/分钟/比分；未开赛 = VS；完场 = 比分。
 *  需求 #6：中部加入联赛名（意甲/意大利杯等）。
 *  需求 足球#3/#1：选中环内缩白色描边（贴卡内缘；行边缘不裁剪）。
 */
@Composable
private fun GameCard(
    m: MatchItem,
    s: Float,
    onPlay: (MatchItem) -> Unit = {},
    cardReg: FocusRegistry? = null,
) {
    // 规范焦点态：surfaceFocus 背景 + brand 描边（dpadFocusable 环）+ scale 1.02，无阴影发光堆叠
    Column(Modifier.width(TvLiveLayout.CardWidth.sx(s))) {
        Box(
            Modifier
                .dpadFocusable(
                    scaleFocused = 1f,
                    focusedBg = OtvColors.SurfaceFocus,
                    focusedBgRadius = 20f.sx(s),
                    onFocusedChange = {
                        if (it) ReturnFocus.mark("live", m.matchId)
                    },
                    externalFocusRequester = cardReg?.fr(m.matchId),
                ) { onPlay(m) }
                .background(
                    OtvColors.Surface,
                    RoundedCornerShape(20f.sx(s)),
                )
                .fillMaxWidth()
                .height(184f.sx(s))
                .padding(horizontal = 22f.sx(s)),
            contentAlignment = Alignment.Center,
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                TeamBlock(m.home, s, width = 120f)
                Column(
                    modifier = Modifier.weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    // 需求 2026-09-11：联赛/VS/时间三行上下收紧——行距 5→3，各文本显式紧凑行高
                    //（不设行高时中文联赛名按 CJK 字体度量撑高，三行整体偏松）
                    verticalArrangement = Arrangement.spacedBy(3f.sx(s)),
                ) {
                    // 需求 足球#6：卡内中部显示联赛/杯赛名（意甲、意大利杯等）
                    if (m.league.isNotBlank()) {
                        Text(
                            cardLeagueLabel(m.league),
                            color = OtvColors.TextSecondary,
                            fontSize = 22f.sxs(s),
                            lineHeight = 24f.sxs(s),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                    }
                    if (m.isLive) {
                        LiveBadge(s)
                        if (m.minute.isNotBlank()) {
                            Text(m.minute + "'", color = OtvColors.TextPrimary, fontSize = 30f.sxs(s), lineHeight = 32f.sxs(s), fontWeight = FontWeight.SemiBold)
                        }
                        if (m.hasScore) {
                            Text(
                                "${m.homeScore} - ${m.awayScore}",
                                color = OtvColors.TextPrimary, fontSize = 40f.sxs(s), lineHeight = 42f.sxs(s), fontWeight = FontWeight.Bold,
                            )
                        }
                    } else if (m.isFinished) {
                        // 完赛：比分灰（规范——比分不做胜负语义色）
                        if (m.hasScore) {
                            Text(
                                "${m.homeScore} - ${m.awayScore}",
                                color = OtvColors.TextSecondary, fontSize = 40f.sxs(s), lineHeight = 42f.sxs(s), fontWeight = FontWeight.Bold,
                            )
                        } else {
                            Text("完场", color = OtvColors.TextDisabled, fontSize = 34f.sxs(s), lineHeight = 36f.sxs(s), fontWeight = FontWeight.Bold)
                        }
                    } else if (m.isClockHeld) {
                        Text(m.displayStatus, color = OtvColors.TextDisabled, fontSize = 34f.sxs(s), lineHeight = 36f.sxs(s), fontWeight = FontWeight.Bold)
                    } else if (m.hasScore) {
                        Text(
                            "${m.homeScore} - ${m.awayScore}",
                            color = OtvColors.TextPrimary, fontSize = 40f.sxs(s), lineHeight = 42f.sxs(s), fontWeight = FontWeight.Bold,
                        )
                    } else {
                        Text("VS", color = OtvColors.TextDisabled, fontSize = 34f.sxs(s), lineHeight = 36f.sxs(s), fontWeight = FontWeight.Bold)
                    }
                    // 2026-09-05：未开赛/完场卡片显示开赛时间（直播中已有 LIVE 徽章/分钟数）
                    if (!m.isLive && m.time.isNotBlank()) {
                        Text(m.time, color = OtvColors.TextDisabled, fontSize = 22f.sxs(s), lineHeight = 24f.sxs(s), fontWeight = FontWeight.Medium)
                    }
                }
                TeamBlock(m.away, s, width = 120f)
            }
        }
    }
}

/** 未开赛时间文案 = 「联赛 8月12日 7:00」；直播中 = 分钟数（卡片内已不用，hero 保留） */
fun matchTimeLabel(m: MatchItem): String {
    if (m.isLive) return if (m.minute.isNotBlank()) "${m.minute}'" else m.time
    val t = m.time.ifBlank { "" }
    val league = m.league.ifBlank { "" }
    val dateLabel = matchDateDisplay(m.date)
    return listOf(league, dateLabel, t).filter { it.isNotBlank() }.joinToString(" ")
}

/** 按北京时间解析开赛时刻；完整日期来自后端，旧 MM-dd 快照仅在跨年邻近窗口内纠正年份。 */
fun matchStartMillis(m: MatchItem, nowMillis: Long = System.currentTimeMillis()): Long? {
    val exactDate = m.dateFull.ifBlank { m.date }.trim()
    val fullDate = MATCH_DATE_FULL_RE.find(exactDate)
    val shortDate = MATCH_DATE_SHORT_RE.find(exactDate)
    if (fullDate == null && shortDate == null) return null
    val tm = MATCH_TIME_RE.find(m.time.trim()) ?: return null
    val zone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
    fun makeMillis(year: Int, month: Int, day: Int): Long? = runCatching {
        java.util.Calendar.getInstance(zone, Locale.CHINA).apply {
            clear()
            set(year, month - 1, day, tm.groupValues[1].toInt(), tm.groupValues[2].toInt(), 0)
        }.timeInMillis
    }.getOrNull()
    if (fullDate != null) {
        return makeMillis(fullDate.groupValues[1].toInt(), fullDate.groupValues[2].toInt(), fullDate.groupValues[3].toInt())
    }
    val month = shortDate!!.groupValues[1].toInt()
    val day = shortDate.groupValues[2].toInt()
    val nowCal = java.util.Calendar.getInstance(zone, Locale.CHINA).apply { timeInMillis = nowMillis }
    val candidates = (nowCal.get(java.util.Calendar.YEAR) - 1..nowCal.get(java.util.Calendar.YEAR) + 1)
        .mapNotNull { makeMillis(it, month, day) }
    val nearby = candidates.filter { kotlin.math.abs(it - nowMillis) <= 31L * 24 * 60 * 60 * 1000 }
    return nearby.minByOrNull { kotlin.math.abs(it - nowMillis) }
        ?: makeMillis(nowCal.get(java.util.Calendar.YEAR), month, day)
}

/** 队标+队名（原版 gc-team-wrap：72 队标 + 动态队名，加载失败首字兜底）
 *  需求 足球#6：一行放得下就优先只放一行——字号按列宽/字数自适应收缩，超 8 字才折行 */
@Composable
private fun TeamBlock(team: String, s: Float, width: Float = 120f) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(width.sx(s))) {
        Box(
            Modifier.size(80f.sx(s)),
            contentAlignment = Alignment.Center,
        ) {
            // 2026-09-18 队标重叠修复：同 TeamIcon 行，兜底首字只在未加载出队徽时显示
            var iconReady by remember(team) { mutableStateOf(false) }
            if (!iconReady) {
                Text(team.take(1), color = OtvColors.TextPrimary, fontSize = 34f.sxs(s), fontWeight = FontWeight.Bold)
            }
            coil.compose.AsyncImage(
                model = remember(team) { Graph.live.teamIconUrl(team) },
                contentDescription = team,
                contentScale = ContentScale.Fit,
                onSuccess = { state ->
                    // v1.32：后端 1×1 占位像素不算就绪（保持首字兜底）——旧版占位像素实为
                    // 半透明黄色且此处无条件置 ready，1px 被 Fit 拉伸成整格「黄色方块」。
                    // intrinsicWidth=-1（SVG 无固有尺寸）按就绪处理，仅 1..2px 判占位。
                    val w = state.result.drawable.intrinsicWidth
                    iconReady = w !in 1..2
                },
                onError = { iconReady = false },
                modifier = Modifier.fillMaxSize().padding(8f.sx(s)),
            )
        }
        Spacer(Modifier.height(6f.sx(s)))
        val wrap = team.length > 8
        // 单行可容纳字号 ≈ 可用宽度/字数；上限 22，保底 13（再长折行）
        val fitSize = ((width - 16f) / team.length).coerceIn(13f, 22f)
        Text(
            team, color = OtvColors.TextPrimary, textAlign = TextAlign.Center,
            maxLines = if (wrap) 2 else 1,
            overflow = if (wrap) TextOverflow.Ellipsis else TextOverflow.Clip,
            lineHeight = (if (wrap) 18f else fitSize).sxs(s),
            fontSize = (if (wrap) 15f else fitSize).sxs(s),
        )
    }
}
