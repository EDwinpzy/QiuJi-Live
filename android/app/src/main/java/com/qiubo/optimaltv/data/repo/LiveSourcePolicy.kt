package com.qiubo.optimaltv.data.repo

import com.qiubo.optimaltv.data.model.MatchChannel
import com.qiubo.optimaltv.data.model.LiveStreamSource
import java.io.IOException
import java.io.InterruptedIOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** Helpers for backend-discovered live sources. The backend owns availability and ordering. */
internal object LiveSourcePolicy {
    fun additions(existing: Collection<String>, scanned: List<LiveStreamSource>): List<LiveStreamSource> {
        val seen = existing.toMutableSet()
        return scanned.filter { it.source.isNotBlank() && it.playbackUrl.isNotBlank() && seen.add(it.source) }
    }

    data class Discovery(
        val sources: List<LiveStreamPayload>,
        val retryable: Boolean,
        val complete: Boolean = false,
    )

    data class DiscoveryResult(
        val sources: List<LiveStreamPayload>,
        val complete: Boolean,
        val retryable: Boolean,
    )

    /** 仅全量发现可补试。后端繁忙或本地连接中断时，不必等播放器 30 秒后的下一轮。 */
    suspend fun discover(
        fetch: suspend (resume: Boolean) -> Discovery,
        retryTimeoutMs: Long = 6_000,
        retryPartial: Boolean = false,
        resumeAttempts: Int = 0,
    ): DiscoveryResult {
        var firstSources = emptyList<LiveStreamPayload>()
        try {
            val first = fetch(false)
            firstSources = first.sources
            if (!first.retryable || (first.sources.isNotEmpty() && !retryPartial)) {
                return DiscoveryResult(first.sources, first.complete, first.retryable)
            }
        } catch (failure: IOException) {
            currentCoroutineContext().ensureActive()
            // 已用尽网络超时的请求不再叠加等待。
            if (failure is InterruptedIOException) throw failure
        }
        val merged = linkedMapOf<String, LiveStreamPayload>()
        firstSources.forEach { merged[it.source] = it }
        var complete = false
        var retryable = true
        repeat(resumeAttempts.coerceAtLeast(1)) {
            // 给后端释放探测名额。完整补搜的局部结果也补试，并按动态线路 ID
            // 合并；同一 ID 采用后一次响应，保留首次出现的顺序。
            delay(400)
            val retried = withTimeoutOrNull(retryTimeoutMs) { fetch(true) }
                ?: return DiscoveryResult(merged.values.toList(), complete = false, retryable = true)
            retried.sources.forEach { merged[it.source] = it }
            complete = retried.complete
            retryable = retried.retryable
            if (!retried.retryable) {
                return DiscoveryResult(merged.values.toList(), complete, retryable)
            }
        }
        return DiscoveryResult(merged.values.toList(), complete, retryable)
    }

    /** Keep the backend's preferred ordering, including A2/migu/Q3/C4 whenever it returns them. */
    fun orderedIds(sourceIds: Collection<String>): List<String> = sourceIds.toList()

    /** Reuse the last selected source only while this match still exposes it as playable. */
    fun preferred(remembered: String?, available: Collection<String>): String =
        remembered?.takeIf { it.isNotBlank() && it in available } ?: available.firstOrNull().orEmpty()

    /** Match-list channels are informational; playable lines are resolved separately on player open. */
    fun sanitizeChannels(channels: List<MatchChannel>): List<MatchChannel> =
        channels.filter { it.src.isNotBlank() }.distinctBy { it.src }
}
