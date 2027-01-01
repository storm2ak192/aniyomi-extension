@file:Suppress("unused")

package extensions.utils

import eu.kanade.tachiyomi.network.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap

/**
 * The size of one video file, read from the server that serves it.
 *
 * Only a single-file video has a size: an HLS playlist (m3u8) or a segmented source is many parts,
 * so those answer null and the caller shows no number instead of a made-up or summed one.
 */
object FileSize {

    private val cache = ConcurrentHashMap<String, String>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    /** A direct file ends in a media extension; a playlist does not. */
    fun isDirectFile(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        if (path.contains(".m3u8")) return false
        return DIRECT.containsMatchIn(path)
    }

    /**
     * Reads the size of [url] when it is one file, formatted for a title ("240 MB").
     *
     * Answers null for a playlist, for a server that sends no length, and for a failed request.
     * The answer is cached, so a second look at the same file costs nothing.
     */
    suspend fun of(client: OkHttpClient, url: String, headers: Headers = Headers.headersOf()): String? {
        if (!isDirectFile(url)) return null
        cache[url]?.let { return it.ifEmpty { null } }
        val lock = locks.getOrPut(url) { Mutex() }
        return lock.withLock {
            cache[url]?.let { return@withLock it.ifEmpty { null } }
            val bytes = runCatching { lengthOf(client, url, headers) }.getOrNull()
            cache[url] = bytes?.let { format(it) }.orEmpty()
            bytes?.let { format(it) }
        }
    }

    private suspend fun lengthOf(client: OkHttpClient, url: String, headers: Headers): Long? {
        // A HEAD is enough where the host answers one; file hosts that refuse it get a one-byte
        // range instead, and the whole length is read from Content-Range.
        val head = client.newCall(Request.Builder().url(url).headers(headers).head().build()).await()
        val headLength = head.use { response ->
            if (response.isSuccessful) response.header("Content-Length")?.toLongOrNull() ?: 0L else 0L
        }
        if (headLength > 0L) return headLength

        val probe = Request.Builder()
            .url(url)
            .headers(headers)
            .header("Range", "bytes=0-0")
            .get()
            .build()
        return client.newCall(probe).await().use { response ->
            val total = response.header("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull()
            val length = response.header("Content-Length")?.toLongOrNull() ?: 0L
            when {
                total != null && total > 0L -> total
                length > 1L -> length
                else -> null
            }
        }
    }

    fun format(bytes: Long): String = when {
        bytes >= 1_000_000_000L -> trim(bytes / 1_000_000_000.0) + " GB"
        bytes >= 1_000_000L -> trim(bytes / 1_000_000.0) + " MB"
        bytes >= 1_000L -> "${bytes / 1_000} KB"
        else -> ""
    }

    /** The title a video is listed under: "<title> — 240 MB" when the file has a size. */
    fun withSize(title: String, size: String?): String =
        if (size.isNullOrBlank()) title else "$title — $size"

    private fun trim(value: Double): String {
        val text = if (value >= 10) "%.0f".format(value) else "%.1f".format(value)
        return text.removeSuffix(".0")
    }

    private val DIRECT = Regex("""\.(mp4|mkv|m4v|webm|mov)$""")
}
