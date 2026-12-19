package com.qiubo.optimaltv.playback

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamDecryptPolicyTest {
    @Test fun readsUtf8JsonByByteLengthInsteadOfCharacterCount() {
        val json =
            """{"html":"<html>中文😀</html>","matchId":"133300","baseUrl":"https://player.example/paps.html?id=opaque"}"""
        val body = json.toByteArray(Charsets.UTF_8)
        val request = StreamDecryptHttpPolicy.read(
            ByteArrayInputStream(
                ("POST /decrypt HTTP/1.1\r\nHost: 127.0.0.1:8091\r\n" +
                    "Content-Type: application/json\r\nContent-Length: ${body.size}\r\n\r\n")
                    .toByteArray(Charsets.ISO_8859_1) + body,
            ),
        )

        assertEquals("/decrypt", request.path)
        assertEquals(json, request.body)
        assertTrue(body.size > json.length)
        assertEquals(body.size, json.toByteArray(Charsets.UTF_8).size)
    }

    @Test fun rejectsTruncatedOrOversizedBodies() {
        val truncated = (
            "POST /decrypt HTTP/1.1\r\nContent-Length: 12\r\n\r\n{}"
            ).toByteArray(Charsets.ISO_8859_1)
        assertThrows(IllegalArgumentException::class.java) {
            StreamDecryptHttpPolicy.read(ByteArrayInputStream(truncated))
        }

        val oversized = (
            "POST /decrypt HTTP/1.1\r\nContent-Length: ${8 * 1024 * 1024 + 1}\r\n\r\n"
            ).toByteArray(Charsets.ISO_8859_1)
        assertThrows(IllegalArgumentException::class.java) {
            StreamDecryptHttpPolicy.read(ByteArrayInputStream(oversized))
        }
    }

    @Test fun usesValidatedPublicHttpsPlayerPageAsScriptBase() {
        assertEquals(
            "https://player.example/paps.html?id=opaque",
            StreamDecryptPolicy.baseUrl(
                "https://player.example/paps.html?id=opaque",
                "http://legacy.example/ballbar.php?id=1",
            ),
        )
    }

    @Test fun rejectsCleartextCredentialsAndMalformedScriptBases() {
        val fallback = "http://legacy.example/ballbar.php?id=1"
        listOf(
            "http://player.example/paps.html?id=opaque",
            "https://user:password@player.example/paps.html?id=opaque",
            "not a url",
            "",
        ).forEach { assertEquals(fallback, StreamDecryptPolicy.baseUrl(it, fallback)) }
    }

    @Test fun extractsLegacyWrapperAndResolvedM3u8Urls() {
        assertEquals(
            "https://media.example/live/legacy.m3u8?token=1",
            StreamDecryptPolicy.extractUrl(
                "m3u8.html?id=https%3A%2F%2Fmedia.example%2Flive%2Flegacy.m3u8%3Ftoken%3D1",
            ),
        )
        assertEquals(
            "https://media.example/live/resolved.m3u8?token=2",
            StreamDecryptPolicy.extractUrl(
                "prefix\nhttps://media.example/live/resolved.m3u8?token=2\nsuffix",
            ),
        )
        assertNull(StreamDecryptPolicy.extractUrl("no playable url"))
    }
}
