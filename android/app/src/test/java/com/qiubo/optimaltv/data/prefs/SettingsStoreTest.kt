package com.qiubo.optimaltv.data.prefs

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [30])
class SettingsStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class Fixture(val dataStore: DataStore<Preferences>, val settings: SettingsStore)

    private fun fixture(): Fixture {
        val file = File(tempFolder.newFolder(), "settings.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create { file }
        return Fixture(dataStore, SettingsStore(dataStore))
    }

    private fun rawEntries(fixture: Fixture): Int = runBlocking {
        val raw = fixture.dataStore.data.first()[stringPreferencesKey("live_last_src_by_match")]
        if (raw.isNullOrBlank()) 0 else JSONArray(raw).length()
    }

    @Test fun sameMatchReadsBackRememberedSource() {
        val fixture = fixture()
        runBlocking { fixture.settings.rememberLiveLastSrc("match-a", "A2") }
        assertEquals("A2", runBlocking { fixture.settings.liveLastSrc("match-a") })
        assertEquals(1, rawEntries(fixture))
    }

    @Test fun differentMatchesKeepIndependentSources() {
        val fixture = fixture()
        runBlocking {
            fixture.settings.rememberLiveLastSrc("match-a", "A2")
            fixture.settings.rememberLiveLastSrc("match-b", "C4")
        }
        assertEquals("A2", runBlocking { fixture.settings.liveLastSrc("match-a") })
        assertEquals("C4", runBlocking { fixture.settings.liveLastSrc("match-b") })
        assertNull(runBlocking { fixture.settings.liveLastSrc("match-c") })
    }

    @Test fun blankMatchIdOrSourceIsNeverStoredOrReturned() {
        val fixture = fixture()
        runBlocking {
            fixture.settings.rememberLiveLastSrc("", "A2")
            fixture.settings.rememberLiveLastSrc("   ", "A2")
            fixture.settings.rememberLiveLastSrc("match-a", "")
            fixture.settings.rememberLiveLastSrc("match-a", "   ")
        }
        assertNull(runBlocking { fixture.settings.liveLastSrc("") })
        assertNull(runBlocking { fixture.settings.liveLastSrc("   ") })
        assertNull(runBlocking { fixture.settings.liveLastSrc("match-a") })
        assertEquals(0, rawEntries(fixture))
    }

    @Test fun keepsAtMostFiftyMatchesAndEvictsOldest() {
        val fixture = fixture()
        runBlocking { (1..60).forEach { fixture.settings.rememberLiveLastSrc("match-$it", "src-$it") } }
        assertEquals(50, rawEntries(fixture))
        assertNull(runBlocking { fixture.settings.liveLastSrc("match-1") })
        assertNull(runBlocking { fixture.settings.liveLastSrc("match-10") })
        assertEquals("src-11", runBlocking { fixture.settings.liveLastSrc("match-11") })
        assertEquals("src-60", runBlocking { fixture.settings.liveLastSrc("match-60") })
    }

    @Test fun rewritingSameMatchRefreshesRecencyWithoutGrowing() {
        val fixture = fixture()
        runBlocking {
            (1..50).forEach { fixture.settings.rememberLiveLastSrc("match-$it", "src-$it") }
            fixture.settings.rememberLiveLastSrc("match-1", "src-1b")
            fixture.settings.rememberLiveLastSrc("match-51", "src-51")
        }
        assertEquals(50, rawEntries(fixture))
        assertEquals("src-1b", runBlocking { fixture.settings.liveLastSrc("match-1") })
        assertNull(runBlocking { fixture.settings.liveLastSrc("match-2") })
        assertEquals("src-51", runBlocking { fixture.settings.liveLastSrc("match-51") })
    }

    @Test fun legacyGlobalKeyIsIgnoredAndClearedOnFirstNewWrite() {
        val fixture = fixture()
        val legacy = stringPreferencesKey("live_last_src")
        runBlocking { fixture.dataStore.edit { it[legacy] = "A2" } }

        assertNull(runBlocking { fixture.settings.liveLastSrc("match-a") })
        assertNull(runBlocking { fixture.settings.liveLastSrc("") })
        assertTrue("读取不得清理旧键", runBlocking { fixture.dataStore.data.first().contains(legacy) })

        runBlocking { fixture.settings.rememberLiveLastSrc("match-a", "C4") }
        assertFalse(runBlocking { fixture.dataStore.data.first().contains(legacy) })
        assertEquals("C4", runBlocking { fixture.settings.liveLastSrc("match-a") })
    }

    @Test fun blankWriteDoesNotClearLegacyGlobalKey() {
        val fixture = fixture()
        val legacy = stringPreferencesKey("live_last_src")
        runBlocking { fixture.dataStore.edit { it[legacy] = "A2" } }
        runBlocking { fixture.settings.rememberLiveLastSrc("", "C4") }
        assertTrue(runBlocking { fixture.dataStore.data.first().contains(legacy) })
    }
}
