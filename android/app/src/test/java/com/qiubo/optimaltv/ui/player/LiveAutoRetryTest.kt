package com.qiubo.optimaltv.ui.player

import android.app.Application
import android.os.Looper
import androidx.lifecycle.viewModelScope
import com.qiubo.optimaltv.Graph
import com.qiubo.optimaltv.data.repo.LiveRepository
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [30])
@LooperMode(LooperMode.Mode.PAUSED)
class LiveAutoRetryTest {
    @Test
    fun emptyQuickAndCompleteScansRecoverWithOneSourceAfterThirtySeconds() {
        val context = RuntimeEnvironment.getApplication()
        Graph.init(context)
        val original = Graph.live
        val requests = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = when (request.url.encodedPath) {
                "/api/stream/123" -> if (requests.incrementAndGet() <= 2) {
                    """{"sources":[],"retryable":false}"""
                } else {
                    """{"sources":[{"player":"m3u8","source":"recovered","url":"https://example.invalid/live.m3u8"}]}"""
                }
                "/api/matches" -> """{"matches":[]}"""
                else -> """{"ok":true}"""
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        val field = Graph::class.java.getDeclaredField("live").apply { isAccessible = true }
        field.set(Graph, LiveRepository(Graph.settings, client, context))
        val player = PlayerViewModel("123", Graph.settings)
        val main = shadowOf(Looper.getMainLooper())
        fun awaitState(condition: () -> Boolean) {
            val deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos()
            while (!condition() && System.nanoTime() < deadline) {
                Thread.sleep(5)
                main.idle()
            }
            assertTrue("requests=${requests.get()} state=${player.ui.value}", condition())
        }
        try {
            awaitState { player.ui.value.fatalMsg != null }
            assertFalse(player.hasEngine())
            main.idleFor(Duration.ofSeconds(29))
            assertEquals(2, requests.get())
            main.idleFor(Duration.ofSeconds(1))
            awaitState { player.hasEngine() && player.ui.value.lines.size == 1 }
            assertEquals(3, requests.get())
            assertEquals("recovered", player.ui.value.lines.single().label)
            assertEquals(null, player.ui.value.fatalMsg)
        } finally {
            player.viewModelScope.cancel()
            if (player.hasEngine()) player.engine.release()
            field.set(Graph, original)
        }
    }
}
