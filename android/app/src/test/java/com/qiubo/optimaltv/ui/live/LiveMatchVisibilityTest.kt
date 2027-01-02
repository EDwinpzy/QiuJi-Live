package com.qiubo.optimaltv.ui.live

import com.qiubo.optimaltv.data.model.MatchItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class LiveMatchVisibilityTest {
    @Test
    fun heroStepsUseLatestSelectionAndWrapInBothDirections() {
        val heroes = listOf("a", "b", "c").map { MatchItem(it, "甲队", "乙队") }
        var selected: String? = null
        val sequence = listOf(1, 1, 1, -1).map { step ->
            selected = liveHeroAtOffset(heroes, selected, step)?.matchId
            selected
        }

        assertEquals(listOf("b", "c", "a", "c"), sequence)
        assertEquals("c", liveHeroAtOffset(heroes.reversed(), selected)?.matchId)
        assertEquals("a", liveHeroAtOffset(heroes, "removed")?.matchId)
        assertNull(liveHeroAtOffset(emptyList(), selected, -1))
    }

    @Test
    fun scheduleGroupsKeepEmptyDaysAndOriginalMatchOrder() {
        val first = MatchItem("first", "甲队", "乙队", date = "01-03")
        val unknown = first.copy(matchId = "unknown", date = " ")
        val second = first.copy(matchId = "second")
        val tomorrow = first.copy(matchId = "tomorrow", date = "01-02")
        val groups = groupLiveMatches(listOf(first, unknown, second, tomorrow), "01-01", "01-02")

        assertEquals(listOf("01-01", "01-02", "01-03", "未知"), groups.keys.toList())
        assertTrue(groups.getValue("01-01").isEmpty())
        assertEquals(listOf(tomorrow), groups.getValue("01-02"))
        assertEquals(listOf(first, second), groups.getValue("01-03"))
        assertEquals(listOf(unknown), groups.getValue("未知"))
    }

    @Test
    fun finishedMatchesAreHiddenWhileLiveAndUpcomingRemainVisible() {
        fun match(id: String, status: String) = MatchItem(
            matchId = id,
            home = "甲队",
            away = "乙队",
            league = "英超",
            status = status,
        )
        val live = match("live", "live")
        val upcoming = match("upcoming", "upcoming")
        val finished = match("finished", "finished")

        assertEquals(
            listOf(live, upcoming),
            visibleLiveScheduleMatches(listOf(live, finished, upcoming)),
        )
    }

    @Test
    fun leagueFiltersApplyToUpcomingMatchesAndStillHideFinishedMatches() {
        fun match(
            id: String,
            league: String,
            home: String = "甲队",
            away: String = "乙队",
            status: String = "upcoming",
        ) = MatchItem(
            matchId = id,
            home = home,
            away = away,
            league = league,
            status = status,
        )

        val epl = match("epl", "英超")
        val eplFinished = match("epl-finished", "英超", status = "finished")
        val serieA = match("serie-a", "意甲")
        val important = match("important", "西甲", home = "皇家马德里")
        val championsLeague = match("champions-league", "欧冠淘汰赛")
        val europaLeague = match("europa-league", "欧联杯")
        val conferenceLeague = match("conference-league", "欧协联")
        val national = match("national", "世界杯")
        val all = listOf(
            epl, eplFinished, serieA, important,
            championsLeague, europaLeague, conferenceLeague, national,
        )

        assertEquals(listOf(epl), visibleLiveScheduleMatches(all, "英超"))
        assertEquals(listOf(serieA), visibleLiveScheduleMatches(all, "意甲"))
        assertEquals(listOf(important, national), visibleLiveScheduleMatches(all, "important"))
        assertEquals(
            listOf(championsLeague, europaLeague),
            visibleLiveScheduleMatches(all, "euro"),
        )
        assertEquals(listOf(championsLeague), visibleLiveScheduleMatches(all, "欧冠"))
        assertEquals(listOf(europaLeague), visibleLiveScheduleMatches(all, "欧联"))
        assertEquals(listOf(national), visibleLiveScheduleMatches(all, "national"))
    }

    @Test
    fun beijingClockPromotesUpcomingButNeverFinishesOrOverridesHeldStates() {
        val beijing = TimeZone.getTimeZone("Asia/Shanghai")
        val start = Calendar.getInstance(beijing).apply {
            clear()
            set(2026, Calendar.DECEMBER, 31, 23, 50, 0)
        }.timeInMillis
        val previousZone = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            val kickoff = MatchItem(
                matchId = "year-boundary",
                home = "甲队",
                away = "乙队",
                league = "英超",
                date = "12-31",
                dateFull = "2026-12-31",
                time = "23:50",
                status = "upcoming",
            )
            assertEquals(start, matchStartMillis(kickoff, start + 20 * 60_000L))
            assertEquals("live", MatchClockPolicy.project(kickoff, start, start + 149 * 60_000L).status)
            assertEquals("upcoming", MatchClockPolicy.project(kickoff, start, start + 150 * 60_000L).status)
            assertEquals("live", MatchClockPolicy.project(kickoff.copy(status = "live"), start, start + 180 * 60_000L).status)
            assertEquals("finished", MatchClockPolicy.project(kickoff.copy(status = "finished"), start, start + 20 * 60_000L).status)
            val postponed = kickoff.copy(status = "postponed")
            assertEquals("postponed", MatchClockPolicy.project(postponed, start, start + 240 * 60_000L).status)
            assertEquals("延期", postponed.displayStatus)
            assertEquals("upcoming", MatchClockPolicy.project(kickoff.copy(status = "live"), start, start - 60_000L).status)
        } finally {
            TimeZone.setDefault(previousZone)
        }
    }

    @Test
    fun staleSnapshotCannotReplaceAMatchListAlreadyReturnedByFreshRequest() {
        val cached = listOf(MatchItem("cached", "旧主队", "旧客队", league = "英超"))
        val fresh = LiveUiState(
            loading = false,
            matches = listOf(MatchItem("fresh", "新主队", "新客队")),
            refreshFinished = true,
            freshData = true,
        )

        assertNull(snapshotFallbackState(fresh, cached))
        val restored = snapshotFallbackState(LiveUiState(), cached)
        assertEquals(cached, restored?.matches)
        assertFalse(restored?.refreshFinished ?: true)
        assertFalse(restored?.freshData ?: true)
    }

    @Test
    fun firstSilentLoadFailureLeavesLoadingStateAndShowsTheError() {
        val failed = liveMatchFailureState(LiveUiState(), "赛程接口不可用")

        assertFalse(failed.loading)
        assertTrue(failed.matches.isEmpty())
        assertEquals("赛程接口不可用", failed.error)
    }

    @Test
    fun refreshFailureKeepsPreviouslyLoadedMatches() {
        val previous = MatchItem("live", "甲队", "乙队", league = "英超")
        val failed = liveMatchFailureState(
            LiveUiState(loading = false, matches = listOf(previous), freshData = true),
            "断网",
        )

        assertFalse(failed.loading)
        assertEquals(listOf(previous), failed.matches)
        assertNull(failed.error)
        assertTrue(failed.refreshFinished)
        assertTrue(failed.freshData)
    }

    @Test
    fun coldSnapshotIsNotTreatedAsFreshForVoiceResolution() {
        val cached = MatchItem("snapshot", "国际米兰", "罗马", league = "意甲", status = "upcoming")
        val restored = snapshotFallbackState(LiveUiState(), listOf(cached))

        assertFalse(restored?.refreshFinished ?: true)
        assertFalse(restored?.freshData ?: true)

        val failed = liveMatchFailureState(restored!!, "断网")
        assertTrue(failed.refreshFinished)
        assertFalse(failed.freshData)
    }

    @Test
    fun failedFetchIsRetriedTenSecondsAfterItsCompletion() {
        assertFalse(liveRefreshDue(lastAttemptAt = 1_000L, now = 10_499L))
        assertTrue(liveRefreshDue(lastAttemptAt = 1_000L, now = 10_500L))
    }

    @Test
    fun liveCardPositionMatchesLazyColumnItemLayoutAcrossGroups() {
        fun m(id: String, date: String) = MatchItem(matchId = id, home = "甲", away = "乙", date = date)
        val groups = linkedMapOf(
            "today" to (0 until 5).map { m("t$it", "today") },
            "empty" to emptyList(),
            "tomorrow" to (0 until 9).map { m("m$it", "tomorrow") },
        )

        // hero=0，today 头=1、占位=2，LazyRow 行=3；empty 头=4、占位=5（无内容行）；
        // tomorrow 头=6、占位=7，四列三行分别为 8、9、10；bottom-pad=11。
        assertEquals(LiveCardPosition(3, inFirstGroupRow = true, horizontalIndex = 0), liveCardPosition(groups, "t0"))
        assertEquals(LiveCardPosition(3, inFirstGroupRow = true, horizontalIndex = 4), liveCardPosition(groups, "t4"))
        assertEquals(LiveCardPosition(8, inFirstGroupRow = false, horizontalIndex = 0), liveCardPosition(groups, "m0"))
        assertEquals(LiveCardPosition(8, inFirstGroupRow = false, horizontalIndex = 0), liveCardPosition(groups, "m3"))
        assertEquals(LiveCardPosition(9, inFirstGroupRow = false, horizontalIndex = 0), liveCardPosition(groups, "m4"))
        assertEquals(LiveCardPosition(10, inFirstGroupRow = false, horizontalIndex = 0), liveCardPosition(groups, "m8"))
        assertNull(liveCardPosition(groups, "missing"))
    }

    @Test
    fun liveCardPositionHandlesEmptyFirstGroupBecauseOnlyFirstIndexUsesLazyRow() {
        fun m(id: String, date: String) = MatchItem(matchId = id, home = "甲", away = "乙", date = date)
        // groupLiveMatches 固定保留今日/明日空分区：今日在 index=0 为空时不产内容行，明日 groupIndex=1 按 4 列分行。
        val groups = linkedMapOf(
            "today" to emptyList<MatchItem>(),
            "tomorrow" to (0 until 5).map { m("m$it", "tomorrow") },
        )

        assertEquals(LiveCardPosition(5, inFirstGroupRow = false, horizontalIndex = 0), liveCardPosition(groups, "m0"))
        assertEquals(LiveCardPosition(6, inFirstGroupRow = false, horizontalIndex = 0), liveCardPosition(groups, "m4"))
    }

    @Test
    fun voiceScheduleSettledCoversEmptyMatchesAndTerminalError() {
        assertFalse(voiceScheduleSettled(LiveUiState(loading = true)))
        assertFalse(voiceScheduleSettled(LiveUiState(loading = false, refreshFinished = false)))
        assertTrue(voiceScheduleSettled(LiveUiState(loading = false, refreshFinished = true)))
        assertTrue(voiceScheduleSettled(LiveUiState(loading = true, error = "断网", refreshFinished = true)))
        assertTrue(voiceScheduleSettled(LiveUiState(loading = false, error = "断网", refreshFinished = true)))
    }

    @Test
    fun voiceScheduleResolutionKeepsPromptContractsAndTerminalStates() {
        val live = MatchItem("live-1", "国际米兰", "罗马", league = "意甲", status = "live")
        val upcoming = MatchItem("up-1", "国际米兰", "罗马", league = "意甲", status = "upcoming")

        assertEquals(
            VoiceScheduleResolution.Message("确认赛程超时，请稍后重试"),
            voiceScheduleResolution(null, "国米"),
        )
        assertEquals(
            VoiceScheduleResolution.Message("赛程加载失败，无法打开国米的直播"),
            voiceScheduleResolution(LiveUiState(error = "HTTP 500", refreshFinished = true), "国米"),
        )
        assertEquals(
            VoiceScheduleResolution.Message("当前暂无赛程，无法打开国米的直播"),
            voiceScheduleResolution(LiveUiState(refreshFinished = true, lastRefreshOk = true), "国米"),
        )
        assertEquals(
            VoiceScheduleResolution.Message("赛程刷新失败，无法确认国米是否正在直播"),
            voiceScheduleResolution(
                LiveUiState(matches = listOf(live), refreshFinished = true, freshData = true, lastRefreshOk = false),
                "国米",
            ),
        )
        assertEquals(
            VoiceScheduleResolution.Message("未找到皇马的比赛"),
            voiceScheduleResolution(
                LiveUiState(matches = listOf(live), refreshFinished = true, freshData = true, lastRefreshOk = true),
                "皇马",
            ),
        )
        assertEquals(
            VoiceScheduleResolution.Message("国际米兰 vs 罗马未开赛，暂无可打开的直播画面", "up-1", true),
            voiceScheduleResolution(
                LiveUiState(matches = listOf(upcoming), refreshFinished = true, freshData = true, lastRefreshOk = true),
                "国米",
            ),
        )
        assertEquals(
            VoiceScheduleResolution.Open(live),
            voiceScheduleResolution(
                LiveUiState(matches = listOf(live), refreshFinished = true, freshData = true, lastRefreshOk = true),
                "国米",
            ),
        )
    }
}
