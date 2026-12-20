package com.junkfood.seal.util

import org.junit.Assert.*
import org.junit.Test

class UrlInputTest {
    @Test
    fun trimsSplitsAndDeduplicatesLinksInOrder() {
        val input =
            listOf(
                "  https://a.example/video  https://b.example/watch?v=1&list=2  ",
                "https://a.example/video",
                "\n\thttps://c.example/path#section\r\n",
            )
        assertEquals(
            listOf(
                "https://a.example/video",
                "https://b.example/watch?v=1&list=2",
                "https://c.example/path#section",
            ),
            normalizeDownloadUrls(input),
        )
    }

    @Test
    fun acceptsHttpHttpsIpAddressesAndQueryPunctuation() {
        val urls =
            listOf(
                "HTTP://example.com/video",
                "https://127.0.0.1:8080/video",
                "https://[::1]/video",
                "http://localhost/video",
                "https://example.com/watch?name=(test)&a=1+b#part",
                "https://例え.テスト/動画",
            )
        assertEquals(urls, normalizeDownloadUrls(urls))
    }

    @Test
    fun rejectsEmptyOrWhitespaceInput() {
        assertTrue(normalizeDownloadUrls(emptyList()).isEmpty())
        assertTrue(normalizeDownloadUrls(listOf(" ", "\n\t")).isEmpty())
    }

    @Test
    fun rejectsUnsupportedOrMalformedUrls() {
        listOf(
                "not-a-link",
                "ftp://example.com/video",
                "javascript:alert(1)",
                "https://",
                "https:example.com/video",
                "https://example.com:99999/video",
            )
            .forEach {
                assertTrue("Expected invalid: $it", normalizeDownloadUrls(listOf(it)).isEmpty())
            }
    }

    @Test
    fun rejectsTheEntireBatchRatherThanSilentlyDroppingInvalidInput() {
        assertTrue(
            normalizeDownloadUrls(listOf("https://example.com/video", "not-a-link")).isEmpty()
        )
    }
}
