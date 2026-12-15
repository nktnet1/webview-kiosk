package uk.nktnet.webviewkiosk.adblock

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceUrlCacheTest {
    @Test
    fun repeatedValidAndInvalidInputsAreParsedOnlyOnce() {
        val parsed = mutableListOf<String>()
        val cache = SourceUrlCache {
            parsed.add(it)
            it.toHttpUrlOrNull()
        }
        val valid = "https://bücher.example:8443/article?x=1"
        val invalid = "https://example.com:65536"
        val address = cache.parse(valid)
        assertEquals(valid.toHttpUrlOrNull(), address)
        repeat(500) {
            assertSame(address, cache.parse(valid))
            assertNull(cache.parse(invalid))
            assertNull(cache.parse(""))
        }
        assertEquals(listOf(valid, invalid), parsed)
    }

    @Test
    fun exactInputsPreserveOkHttpSemanticsAndDoNotShareIncorrectResults() {
        val cache = SourceUrlCache()
        for (value in
            listOf(
                "https://example.com",
                "https://example.com:8443",
                "http://example.com/",
                "https://example.com/one",
                "https://example.com/two?next=1#fragment",
                "http://[2001:db8::1]:8080/",
                "https://bücher.example/",
                "https://xn--bcher-kva.example/",
                "https://user:pass@example.com/",
                "https://example.com:invalid/",
                "file:///local.html",
                "null",
            )) {
            val expected = value.toHttpUrlOrNull()
            assertEquals(value, expected, cache.parse(value))
            assertEquals(value, expected, cache.parse(value))
        }
    }

    @Test
    fun cacheEvictsLeastRecentlyUsedEntriesAndDoesNotRetainOversizedInputs() {
        val parsed = mutableListOf<String>()
        val cache =
            SourceUrlCache(maxEntries = 2, maxLength = 32) {
                parsed.add(it)
                it.toHttpUrlOrNull()
            }
        val first = "https://a.example/"
        val second = "https://b.example/"
        val third = "https://c.example/"
        val large = "https://a.example/" + "x".repeat(64)
        cache.parse(first)
        cache.parse(second)
        cache.parse(first)
        cache.parse(third)
        cache.parse(first)
        cache.parse(second)
        repeat(2) { assertEquals(large.toHttpUrlOrNull(), cache.parse(large)) }
        assertEquals(listOf(first, second, third, second, large, large), parsed)
    }

    @Test
    fun slowCacheMissDoesNotBlockConcurrentHitsOrUnrelatedMisses() {
        val slow = "https://slow.example/"
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cache = SourceUrlCache {
            if (it == slow) {
                started.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
            it.toHttpUrlOrNull()
        }
        val fast = "https://fast.example/"
        val warm = cache.parse(fast)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val pending = executor.submit {
                assertEquals(slow.toHttpUrlOrNull(), cache.parse(slow))
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val concurrent = executor.submit {
                assertSame(warm, cache.parse(fast))
                val unrelated = "https://other.example/"
                assertEquals(unrelated.toHttpUrlOrNull(), cache.parse(unrelated))
            }
            concurrent.get(5, TimeUnit.SECONDS)
            release.countDown()
            pending.get(5, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun sharedSourceParserReturnsTheSameParsedInstance() {
        val source = "https://source-cache.example:8443/same?key=value"
        val first = parseSourceUrl(source)
        assertEquals(source.toHttpUrlOrNull(), first)
        assertSame(first, parseSourceUrl(source))
    }
}
