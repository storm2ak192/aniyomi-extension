package eu.kanade.tachiyomi.animeextension.ar.tuktukcinema

import android.webkit.CookieManager
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Video
import extensions.utils.get
import kotlinx.coroutines.CancellationException
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

/**
 * Resolves TukTukCinema watch links down to playable streams.
 *
 * The watch page lists two hosts, each embed being one file: doodstream (`/e/<id>`, the stream
 * address comes from the `/pass_md5/` token) and mixdrop (`/e/<id>`, a packed page whose
 * `MDCore.wurl` is the mp4). Both carry the quality in their page title, e.g. "[480p]".
 */
object TukTukExtractors {

    suspend fun videosFromHoster(
        client: OkHttpClient,
        hoster: Hoster,
        referer: String,
        userAgent: String,
        cookies: String? = null,
    ): List<Video> {
        val url = hoster.hosterUrl
        return try {
            when {
                DOOD_REGEX.containsMatchIn(url) -> dood(client, url, hoster.hosterName, userAgent, referer, cookies)
                "mixdrop" in url -> packed(client, url, hoster.hosterName, userAgent, referer, MIXDROP_STREAM, cookies)
                else -> packed(client, url, hoster.hosterName, userAgent, referer, STREAM, cookies)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun pageHeaders(userAgent: String, referer: String, cookies: String? = null): Headers =
        Headers.Builder()
            .add("User-Agent", userAgent)
            .add("Referer", referer)
            .add("Accept", "*/*")
            .apply { cookies?.takeIf { it.isNotBlank() }?.let { add("Cookie", it) } }
            .build()

    // Cookies the app's own WebView left for this host, if the user ever opened it there. A host
    // behind a Cloudflare check (doodstream) only answers with its own clearance cookie.
    private fun cookiesFor(url: String): String? =
        runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()?.takeIf { it.isNotBlank() }

    private suspend fun fetch(
        client: OkHttpClient,
        url: String,
        userAgent: String,
        referer: String,
        cookies: String? = null,
    ): String? {
        val fixed = if (url.startsWith("//")) "https:$url" else url
        val cookieHeader = cookies ?: cookiesFor(fixed)
        return try {
            client.get(fixed.toHttpUrl(), pageHeaders(userAgent, referer, cookieHeader)).body.string()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    private fun qualityOf(html: String): String? =
        QUALITY.find(html)?.groupValues?.get(1)?.let { "${it}p" }

    // mixdrop and the other packed hosts: the embed page carries a packed script that decodes to
    // the stream URL.
    private suspend fun packed(
        client: OkHttpClient,
        url: String,
        label: String,
        userAgent: String,
        referer: String,
        streamRegex: Regex,
        cookies: String? = null,
    ): List<Video> {
        val host = "https://" + url.toHttpUrl().host
        val html = fetch(client, url, userAgent, referer, cookies) ?: return emptyList()
        val unpacked = unpackFirst(html) ?: html
        val text = unpacked.replace("\\/", "/")
        val stream = streamRegex.find(text)?.let { match ->
            if (match.groupValues.size > 1) match.groupValues[1] else match.value
        } ?: PROTO_STREAM.find(text)?.value ?: return emptyList()
        val fixed = if (stream.startsWith("//")) "https:$stream" else stream
        val quality = qualityOf(html)
        val title = if (quality != null) "$label $quality" else label.ifBlank { host }
        return listOf(Video(fixed, title, headers = pageHeaders(userAgent, host)))
    }

    private val MIXDROP_STREAM = Regex("""MDCore\.wurl\s*=\s*"([^"]+)"""")

    private val STREAM = Regex("""(https?://[^"'\s\\/]+/[^"'\s\\]*\.(?:m3u8|mp4)(?:\?[^"'\s\\]*)?)""")

    private val PROTO_STREAM = Regex("""(//[^"'\s\\/]+/[^"'\s\\]*\.(?:m3u8|mp4)(?:\?[^"'\s\\]*)?)""")

    private val QUALITY = Regex("""\[(\d{3,4})p\]""")

    private val DOOD_REGEX = Regex(
        """do*d(?:stream)?\.(?:com?|watch|to|s[ho]|cx|la|w[sf]|pm|re|yt|stream)|ds2play|dood\.""",
    )

    private val PASS_MD5 = Regex("""(/pass_md5/[^'"<>]+)""")

    private suspend fun dood(
        client: OkHttpClient,
        url: String,
        label: String,
        userAgent: String,
        referer: String,
        cookies: String? = null,
    ): List<Video> {
        val host = "https://" + url.toHttpUrl().host
        val html = fetch(client, url, userAgent, referer, cookies) ?: return emptyList()
        val passPath = PASS_MD5.find(html)?.groupValues?.get(1) ?: return emptyList()
        val token = passPath.substringAfterLast("/")
        val body = fetch(client, host + passPath, userAgent, url, cookies) ?: return emptyList()
        val expiry = System.currentTimeMillis()
        val random = (1..10).map { "abcdefghijklmnopqrstuvwxyz0123456789".random() }.joinToString("")
        val stream = "$body$random?token=$token&expiry=$expiry"
        val quality = qualityOf(html)
        val title = if (quality != null) "$label $quality" else label.ifBlank { "doodstream" }
        return listOf(Video(stream, title, headers = pageHeaders(userAgent, host)))
    }

    // ============================ Packer ==================================

    private const val BASE62 = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"

    private val PACKED = Regex("""\}\('([\s\S]*?)',(\d+),(\d+),'([\s\S]*?)'\.split\('\|'\)""")

    private fun unpackFirst(html: String): String? {
        val match = PACKED.find(html) ?: return null
        val payload = match.groupValues[1]
        val radix = match.groupValues[2].toIntOrNull() ?: 62
        val count = match.groupValues[3].toIntOrNull() ?: 0
        val keywords = match.groupValues[4].split("|")
        return unpack(payload, radix, count, keywords)
    }

    private fun unpack(payload: String, radix: Int, count: Int, keywords: List<String>): String {
        fun encode(number: Int): String {
            if (number <= 0) return BASE62[0].toString()
            var value = number
            val builder = StringBuilder()
            while (value > 0) {
                builder.append(BASE62[value % radix])
                value /= radix
            }
            return builder.reverse().toString()
        }

        var result = payload
        for (index in (count - 1) downTo 0) {
            val word = keywords.getOrNull(index)
            if (word.isNullOrEmpty()) continue
            val token = Regex("\\b" + Regex.escape(encode(index)) + "\\b")
            result = result.replace(token, Regex.escapeReplacement(word))
        }
        return result
    }
}
