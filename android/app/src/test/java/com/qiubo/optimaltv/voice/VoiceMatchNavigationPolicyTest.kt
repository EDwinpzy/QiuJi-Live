package com.qiubo.optimaltv.voice

import com.qiubo.optimaltv.data.model.MatchItem
import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceMatchNavigationPolicyTest {
    private fun match(
        id: String,
        home: String,
        away: String,
        status: String = "live",
        league: String = "英超",
    ) = MatchItem(
        matchId = id,
        home = home,
        away = away,
        league = league,
        status = status,
    )

    @Test
    fun scheduleRouteAlwaysLeavesHandlingToScheduleScreen() {
        val live = match("live-1", "国际米兰", "罗马")

        val decision = VoiceMatchNavigationPolicy.decide(
            currentMatchId = "other",
            matches = listOf(live),
            query = "国际米兰",
            currentRouteIsSchedule = true,
        )

        assertEquals(VoiceMatchNavDecision.HandledBySchedule, decision)
    }

    @Test
    fun alreadyWatchingTargetMatchKeepsCurrentPlayback() {
        val live = match("live-1", "国际米兰", "罗马")

        val decision = VoiceMatchNavigationPolicy.decide(
            currentMatchId = "live-1",
            matches = listOf(live, match("live-2", "曼城", "利物浦")),
            query = "帮我打开国米的比赛",
            currentRouteIsSchedule = false,
        )

        assertEquals(VoiceMatchNavDecision.KeepCurrent(live), decision)
    }

    @Test
    fun differentLiveMatchFromPlayerOpensTargetLiveMatch() {
        val current = match("live-1", "国际米兰", "罗马")
        val target = match("live-2", "曼城", "利物浦")

        val decision = VoiceMatchNavigationPolicy.decide(
            currentMatchId = "live-1",
            matches = listOf(current, target),
            query = "曼城",
            currentRouteIsSchedule = false,
        )

        assertEquals(VoiceMatchNavDecision.OpenLive(target), decision)
    }

    @Test
    fun nonPlayerPageWithLiveTargetOpensLiveMatch() {
        // 设置页等非播放页 currentMatchId 为 null，目标确认直播时直接进入比赛
        val target = match("live-2", "曼城", "利物浦")

        val decision = VoiceMatchNavigationPolicy.decide(
            currentMatchId = null,
            matches = listOf(target),
            query = "曼城",
            currentRouteIsSchedule = false,
        )

        assertEquals(VoiceMatchNavDecision.OpenLive(target), decision)
    }

    @Test
    fun upcomingOrHeldTargetKeepsCurrentPlaybackWhenPlayingAndFallsBackOtherwise() {
        val upcoming = match("upcoming-1", "国际米兰", "罗马", status = "upcoming")
        val postponed = match("postponed-1", "国际米兰", "罗马", status = "postponed")

        assertEquals(
            VoiceMatchNavDecision.RejectKeepCurrent("国际米兰 vs 罗马未开赛，继续播放当前比赛"),
            VoiceMatchNavigationPolicy.decide("cur", listOf(upcoming), "国际米兰", false),
        )
        assertEquals(
            VoiceMatchNavDecision.RejectKeepCurrent("国际米兰 vs 罗马延期，继续播放当前比赛"),
            VoiceMatchNavigationPolicy.decide("cur", listOf(postponed), "国际米兰", false),
        )
        assertEquals(
            VoiceMatchNavDecision.FallbackToSchedule,
            VoiceMatchNavigationPolicy.decide(null, listOf(upcoming), "国际米兰", false),
        )
    }

    @Test
    fun finishedTargetOrUnknownTeamKeepsCurrentPlaybackWhenPlaying() {
        val finished = match("finished-1", "国际米兰", "罗马", status = "finished")
        val live = match("live-9", "拜仁慕尼黑", "多特蒙德")

        val finishedDecision = VoiceMatchNavigationPolicy.decide("live-9", listOf(finished), "国际米兰", false)
        assertEquals(true, finishedDecision is VoiceMatchNavDecision.RejectKeepCurrent)
        assertEquals(
            VoiceMatchNavDecision.RejectKeepCurrent("未找到皇家马德里的比赛，继续播放当前比赛"),
            VoiceMatchNavigationPolicy.decide("live-9", listOf(live), "皇家马德里", false),
        )
        assertEquals(
            VoiceMatchNavDecision.FallbackToSchedule,
            VoiceMatchNavigationPolicy.decide(null, listOf(finished), "国际米兰", false),
        )
    }

    @Test
    fun failedOrEmptyScheduleFetchKeepsCurrentPlaybackWhenPlayingAndFallsBackOtherwise() {
        assertEquals(
            VoiceMatchNavDecision.RejectKeepCurrent("赛程确认失败，继续播放当前比赛"),
            VoiceMatchNavigationPolicy.decide("cur", null, "国际米兰", false),
        )
        assertEquals(
            VoiceMatchNavDecision.RejectKeepCurrent("赛程确认失败，继续播放当前比赛"),
            VoiceMatchNavigationPolicy.decide("cur", emptyList(), "国际米兰", false),
        )
        assertEquals(
            VoiceMatchNavDecision.FallbackToSchedule,
            VoiceMatchNavigationPolicy.decide(null, null, "国际米兰", false),
        )
    }

    @Test
    fun encodedOrDecoratedMatchIdInPlayerStillMatchesCurrent() {
        val live = match("12345", "国际米兰", "罗马")

        val decision = VoiceMatchNavigationPolicy.decide(
            currentMatchId = "12345",
            matches = listOf(live),
            query = "打开国际米兰直播",
            currentRouteIsSchedule = false,
        )

        assertEquals(VoiceMatchNavDecision.KeepCurrent(live), decision)
    }

    @Test
    fun queryMatchingPrefersLiveFixtureOverUpcomingFixtureWithSameTeam() {
        val upcoming = match("up-1", "国际米兰", "罗马", status = "upcoming")
        val live = match("live-2", "国际米兰", "尤文图斯", status = "live")

        val decision = VoiceMatchNavigationPolicy.decide(
            currentMatchId = "up-1",
            matches = listOf(upcoming, live),
            query = "国际米兰",
            currentRouteIsSchedule = false,
        )

        assertEquals(VoiceMatchNavDecision.OpenLive(live), decision)
    }
}
