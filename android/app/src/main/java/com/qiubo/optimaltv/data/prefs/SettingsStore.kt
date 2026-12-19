package com.qiubo.optimaltv.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

private val Context.dataStore by preferencesDataStore(name = "settings")

/** 线路记忆最多保留的场次数；超出后淘汰最久未写入的那一场。 */
private const val LIVE_LAST_SRC_LIMIT = 50

/** 画幅模式（技术方案 §3.4 画面比例切换） */
enum class AspectMode(val label: String, val ratio: Float?) {
    FIT("原始", null),
    ZOOM("裁切填充", null),
    R16_9("16:9", 16f / 9f),
    R4_3("4:3", 4f / 3f),
    ;
    companion object { fun of(i: Int) = entries.getOrElse(i) { FIT } }
}

data class AppSettings(
    /** 球迹直播 API。 */
    val liveApiBaseUrl: String = "http://127.0.0.1:8090",
    val engineId: String = "media3",
    val aspectOrdinal: Int = 0,
    val speed: Float = 1.0f,
)

class SettingsStore internal constructor(private val store: DataStore<Preferences>) {

    constructor(context: Context) : this(context.dataStore)

    private object K {
        val LIVE_API_BASE = stringPreferencesKey("live_api_base")
        val ENGINE = stringPreferencesKey("engine_id")
        val ASPECT = intPreferencesKey("aspect_mode")
        val SPEED = floatPreferencesKey("speed")
        val LIVE_LAST_SRC_BY_MATCH = stringPreferencesKey("live_last_src_by_match")
        val LEGACY_LIVE_LAST_SRC = stringPreferencesKey("live_last_src")
    }

    val settings: Flow<AppSettings> = store.data.map { p ->
        AppSettings(
            liveApiBaseUrl = p[K.LIVE_API_BASE] ?: "http://127.0.0.1:8090",
            engineId = p[K.ENGINE] ?: "media3",
            aspectOrdinal = p[K.ASPECT] ?: 0,
            speed = p[K.SPEED] ?: 1.0f,
        )
    }

    suspend fun current(): AppSettings = settings.first()

    suspend fun setEngine(id: String) = store.edit { it[K.ENGINE] = id }
    suspend fun setAspect(ord: Int) = store.edit { it[K.ASPECT] = ord }
    suspend fun setSpeed(v: Float) = store.edit { it[K.SPEED] = v }

    // 球迹直播：按 matchId 记忆用户上次手动选定的线路标识。
    // 旧全局键 live_last_src 存的是位置型 ID（同一 ID 在不同场次指向不同线路），
    // 因此只清理、不读取、不迁移。
    private data class LiveLastSrc(val matchId: String, val src: String)

    suspend fun liveLastSrc(matchId: String): String? {
        if (matchId.isBlank()) return null
        return decode(store.data.first()[K.LIVE_LAST_SRC_BY_MATCH]).lastOrNull { it.matchId == matchId }?.src
    }

    suspend fun rememberLiveLastSrc(matchId: String, src: String) {
        if (matchId.isBlank() || src.isBlank()) return
        store.edit { prefs ->
            // 重新写入同一场即视为最近使用：先摘掉旧条目，再追加到队尾。
            val entries = decode(prefs[K.LIVE_LAST_SRC_BY_MATCH]).filterNot { it.matchId == matchId } +
                LiveLastSrc(matchId, src)
            prefs[K.LIVE_LAST_SRC_BY_MATCH] = encode(entries.takeLast(LIVE_LAST_SRC_LIMIT))
            prefs.remove(K.LEGACY_LIVE_LAST_SRC)
        }
    }

    private fun decode(raw: String?): List<LiveLastSrc> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val matchId = item.optString("matchId")
                val src = item.optString("src")
                if (matchId.isBlank() || src.isBlank()) null else LiveLastSrc(matchId, src)
            }
        }.getOrDefault(emptyList())
    }

    private fun encode(entries: List<LiveLastSrc>): String {
        val array = JSONArray()
        entries.forEach { array.put(JSONObject().put("matchId", it.matchId).put("src", it.src)) }
        return array.toString()
    }
}
