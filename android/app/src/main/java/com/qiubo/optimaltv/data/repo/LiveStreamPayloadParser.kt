package com.qiubo.optimaltv.data.repo

import org.json.JSONObject
import java.net.URLEncoder

internal object LiveStreamRequestPath {
    fun build(matchId: String, source: String, fresh: Boolean): String = buildString {
        append("/api/stream/")
        append(URLEncoder.encode(matchId, "UTF-8"))
        append("?src=")
        append(URLEncoder.encode(source, "UTF-8"))
        if (fresh) append("&fresh=1")
    }
}

/** Raw stream fields returned by /api/stream before the local relay is applied. */
internal data class LiveStreamPayload(
    val source: String,
    val name: String,
    val url: String,
    val referer: String,
    val windowMs: Long = 0L,
    val segmentMs: Long = 0L,
)

/** Result of resolving one known source ID again. Only [SourceOffline] permits switching away. */
internal sealed interface LiveStreamRefresh {
    data class Success(val payload: LiveStreamPayload) : LiveStreamRefresh
    object SourceOffline : LiveStreamRefresh
    object SourceMismatch : LiveStreamRefresh
    object TemporaryFailure : LiveStreamRefresh
}

/** Parses only server-confirmed playable HLS entries; source identifiers and labels stay dynamic. */
internal object LiveStreamPayloadParser {
    private const val DEFAULT_REFERER = "https://www.88kanqiu.cx/"
    private const val SOURCE_OFFLINE = "source_offline"

    fun available(root: JSONObject): List<LiveStreamPayload> {
        val entries = root.optJSONArray("sources") ?: return emptyList()
        val seen = HashSet<String>()
        return (0 until entries.length()).mapNotNull { index ->
            val entry = entries.optJSONObject(index) ?: return@mapNotNull null
            if (!text(entry, "player").equals("m3u8", ignoreCase = true)) return@mapNotNull null
            val source = text(entry, "source")
            val url = text(entry, "url")
            if (source.isBlank() || !isHttpUrl(url) || !seen.add(source)) return@mapNotNull null
            LiveStreamPayload(
                source = source,
                name = text(entry, "name").ifBlank { source },
                url = url,
                referer = text(entry, "referer").ifBlank { DEFAULT_REFERER },
                windowMs = positiveMs(entry, "window_ms"),
                segmentMs = positiveMs(entry, "segment_ms"),
            )
        }
    }

    fun renewed(
        root: JSONObject,
        requestedSource: String,
        fallbackName: String = "",
        fallbackReferer: String = "",
    ): LiveStreamPayload? {
        if (requestedSource.isBlank()) return null
        val payload = refresh(root, requestedSource, fallbackName, fallbackReferer)
        return (payload as? LiveStreamRefresh.Success)?.payload
    }

    /** Classify a renewal response without turning temporary failures into an offline route. */
    fun refresh(
        root: JSONObject,
        requestedSource: String,
        fallbackName: String = "",
        fallbackReferer: String = "",
    ): LiveStreamRefresh {
        if (requestedSource.isBlank()) return LiveStreamRefresh.TemporaryFailure
        val responseSource = text(root, "source").ifBlank { requestedSource }
        if (responseSource != requestedSource) return LiveStreamRefresh.SourceMismatch
        if (text(root, "error_code") == SOURCE_OFFLINE) return LiveStreamRefresh.SourceOffline
        val player = text(root, "player")
        if (player.isNotBlank() && !player.equals("m3u8", ignoreCase = true)) {
            return LiveStreamRefresh.TemporaryFailure
        }
        val url = text(root, "url").ifBlank { text(root, "m3u8") }
        if (!isHttpUrl(url)) return LiveStreamRefresh.TemporaryFailure
        return LiveStreamRefresh.Success(
            LiveStreamPayload(
            source = requestedSource,
            name = text(root, "name").ifBlank { fallbackName.ifBlank { requestedSource } },
            url = url,
            referer = text(root, "referer").ifBlank {
                fallbackReferer.ifBlank { DEFAULT_REFERER }
            },
            windowMs = positiveMs(root, "window_ms"),
            segmentMs = positiveMs(root, "segment_ms"),
            ),
        )
    }

    private fun positiveMs(json: JSONObject, key: String): Long {
        if (json.isNull(key)) return 0L
        val value = json.optLong(key, 0L)
        return if (value > 0L && value <= 600_000L) value else 0L
    }

    private fun text(json: JSONObject, key: String): String =
        if (json.isNull(key)) "" else json.optString(key).takeUnless { it == "null" }.orEmpty().trim()

    private fun isHttpUrl(value: String): Boolean =
        value.startsWith("https://", ignoreCase = true) || value.startsWith("http://", ignoreCase = true)
}
