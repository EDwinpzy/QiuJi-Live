package com.qiubo.optimaltv.voice

import com.qiubo.optimaltv.data.prefs.AspectMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ForegroundVoiceCommandTest {
    @Test
    fun acceptsTheAssistantPlaybackAndScheduleCommands() {
        val commands = mapOf(
            "source_next" to ForegroundVoiceCommand.NextSource,
            "reconnect" to ForegroundVoiceCommand.Reconnect,
            "return_schedule" to ForegroundVoiceCommand.ReturnSchedule,
            "aspect_cycle" to ForegroundVoiceCommand.CycleAspect,
            "aspect_fill" to ForegroundVoiceCommand.SetAspect(AspectMode.ZOOM),
            "aspect_original" to ForegroundVoiceCommand.SetAspect(AspectMode.FIT),
        )
        commands.forEach { (operation, expected) ->
            assertEquals(expected, ForegroundVoiceCommand.parse(operation, null))
            assertNull(ForegroundVoiceCommand.parse(operation, "unused"))
        }
    }

    @Test
    fun parsesExplicitRatiosAndLeagueKeys() {
        assertEquals(
            ForegroundVoiceCommand.SetAspect(AspectMode.R16_9),
            ForegroundVoiceCommand.parse("aspect", "16:9"),
        )
        assertEquals(
            ForegroundVoiceCommand.SetAspect(AspectMode.R4_3),
            ForegroundVoiceCommand.parse("aspect", "4:3"),
        )
        assertEquals(
            ForegroundVoiceCommand.FilterLeague("欧冠"),
            ForegroundVoiceCommand.parse("filter_league", " 欧冠 "),
        )
        assertNull(ForegroundVoiceCommand.parse("filter_league", ""))
        assertNull(ForegroundVoiceCommand.parse("aspect", "2:1"))
        assertNull(ForegroundVoiceCommand.parse("other", null))
    }
}
