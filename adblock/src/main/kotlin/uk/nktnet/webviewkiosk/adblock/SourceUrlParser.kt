package uk.nktnet.webviewkiosk.adblock

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private val sourceUrls = SourceUrlCache()

/** Reuse source URL parsing between request validation and network rule matching. */
fun parseSourceUrl(value: String): HttpUrl? = sourceUrls.parse(value)

/**
 * Source URLs recur across subresources. Cache exact strings, including invalid
 * results, independently of the current filter rules. Oversized inputs still receive
 * the same validation, but are not retained in memory.
 */
internal class SourceUrlCache(
    private val maxEntries: Int = 256,
    private val maxLength: Int = 2048,
    private val parser: (String) -> HttpUrl? = { it.toHttpUrlOrNull() },
) {
    private data class Entry(val address: HttpUrl?)

    private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)

    fun parse(value: String): HttpUrl? {
        if (value.isEmpty()) {
            return null
        }
        if (value.length > maxLength) {
            return parser(value)
        }
        synchronized(entries) { entries[value] }
            ?.let {
                return it.address
            }

        // OkHttp parsing may be expensive. Never hold the cache lock while
        // parsing, even if concurrent misses occasionally duplicate work.
        val address = parser(value)
        synchronized(entries) {
            entries[value] = Entry(address)
            if (entries.size > maxEntries) {
                val iterator = entries.entries.iterator()
                val _ = iterator.next()
                iterator.remove()
            }
        }
        return address
    }
}
