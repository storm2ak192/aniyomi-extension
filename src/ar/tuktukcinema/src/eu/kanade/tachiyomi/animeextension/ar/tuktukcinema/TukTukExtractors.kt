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
 * The site hands out two shapes of host: its own player (`megatuktuk.top/iframe/<id>`, resolved
 * elsewhere) and the hosts it embeds directly. Each embed page is handled by its own extractor:
 *
 * - doodstream (`/e/<id>`): the stream address comes from the `/pass_md5/` token.
 * - earnvids (`lolololu.website/v/<id>`, also served as `earnvids.com`): a packed page whose
 *   decoded script carries a `links` object; `hls4`/`hls3`/`hls2` are the playlists, and `hls3`
 *   is served with a `.txt` name even though it is HLS.
 * - mixdrop (`/e/<id>`): a packed page whose `MDCore.wurl` is the file. When the uploader's file
 *   is gone the page says so instead, and no extractor can bring it back.
 * - krakenfiles (`/embed-video/<id>`): the page prints the file address; a deleted file answers 404.
 *
 * A page that says the file was deleted is reported as [Extraction.dead] so the caller can drop
 * that server instead of offering a page the player cannot open.
 */
object TukTukExtractors {

    data class Extraction(val videos: List<Video>, val dead: Boolean = false)

    suspend fun videosFromHoster(
        client: OkHttpClient,
        hoster: Hoster,
        referer: String,
        userAgent: String,
        cookies: String? = null,
    ): Extraction {
        val url = hoster.hosterUrl
        return try {
            when {
                DOOD_REGEX.containsMatchIn(url) ->
                    Extraction(dood(client, url, hoster.hosterName, userAgent, referer, cookies))
                "krakenfiles" in url ->
                    krakenfiles(client, url, hoster.hosterName, userAgent, referer, cookies)
                "mixdrop" in url ->
                    mixdrop(client, url, hoster.hosterName, userAgent, referer, cookies)
                EARNY_REGEX.containsMatchIn(url) ->
                    earnvids(client, url, hoster.hosterName, userAgent, referer, cookies)
                else -> packed(client, url, hoster.hosterName, userAgent, referer, STREAM, cookies)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            Extraction(emptyList())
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
    // behind a Cloudflare check only answers with its own clearance cookie.
    private fun cookiesFor(url: String): String? =
        runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()?.takeIf { it.isNotBlank() }

    private data class Page(val status: Int, val html: String)

    private suspend fun page(
        client: OkHttpClient,
        url: String,
        userAgent: String,
        referer: String,
        cookies: String? = null,
    ): Page? {
        val fixed = if (url.startsWith("//")) "https:$url" else url
        val cookieHeader = cookies ?: cookiesFor(fixed)
        return try {
            val response = client.get(
                fixed.toHttpUrl(),
                pageHeaders(userAgent, referer, cookieHeader),
                ensureSuccess = false,
            )
            Page(response.code, response.body.string())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    private fun qualityOf(html: String): String? =
        QUALITY.find(html)?.groupValues?.get(1)?.let { "${it}p" }

    // Hosts that answer with a page instead of the file once the uploader's copy is gone.
    private fun isDead(html: String): Boolean = DEAD_MARKERS.any { it in html.lowercase() }

    // ============================== earnvids ==============================

    // The page carries the playlists in a packed script: `var links={"hls3":"...txt","hls2":"...
    // m3u8?..."}`. `hls4` is offered when present, then `hls3`, then `hls2`.
    private suspend fun earnvids(
        client: OkHttpClient,
        url: String,
        label: String,
        userAgent: String,
        referer: String,
        cookies: String? = null,
    ): Extraction {
        val fetched = page(client, url, userAgent, referer, cookies) ?: return Extraction(emptyList())
        if (isDead(fetched.html)) return Extraction(emptyList(), dead = true)
        val text = (unpackFirst(fetched.html) ?: fetched.html).replace("\\/", "/")
        val streams = EARNY_LINK.findAll(text).associate { it.groupValues[1] to it.groupValues[2] }
        val stream = listOf("hls4", "hls3", "hls2").firstNotNullOfOrNull { streams[it] }
            ?: STREAM.find(text)?.let { if (it.groupValues.size > 1) it.groupValues[1] else it.value }
            ?: return Extraction(emptyList())
        val fixed = if (stream.startsWith("//")) "https:$stream" else stream
        return Extraction(listOf(video(fixed, label, qualityOf(fetched.html), "earnvids", url, userAgent)))
    }

    // =============================== mixdrop ==============================

    private suspend fun mixdrop(
        client: OkHttpClient,
        url: String,
        label: String,
        userAgent: String,
        referer: String,
        cookies: String? = null,
    ): Extraction {
        val fetched = page(client, url, userAgent, referer, cookies) ?: return Extraction(emptyList())
        if (isDead(fetched.html)) return Extraction(emptyList(), dead = true)
        val text = (unpackFirst(fetched.html) ?: fetched.html).replace("\\/", "/")
        val stream = MIXDROP_STREAM.find(text)?.groupValues?.get(1)
            ?: STREAM.find(text)?.let { if (it.groupValues.size > 1) it.groupValues[1] else it.value }
            ?: return Extraction(emptyList())
        val fixed = if (stream.startsWith("//")) "https:$stream" else stream
        return Extraction(listOf(video(fixed, label, qualityOf(fetched.html), "mixdrop", url, userAgent)))
    }

    // ============================= krakenfiles ============================

    // The embed page prints the file address (a plain mp4) in its markup. A deleted file answers
    // 404 before there is any markup at all.
    private suspend fun krakenfiles(
        client: OkHttpClient,
        url: String,
        label: String,
        userAgent: String,
        referer: String,
        cookies: String? = null,
    ): Extraction {
        val fetched = page(client, url, userAgent, referer, cookies) ?: return Extraction(emptyList())
        if (fetched.status == 404 || isDead(fetched.html)) return Extraction(emptyList(), dead = true)
        val text = (unpackFirst(fetched.html) ?: fetched.html).replace("\\/", "/")
        val stream = STREAM.find(text)?.let { if (it.groupValues.size > 1) it.groupValues[1] else it.value }
            ?: PROTO_STREAM.find(text)?.value
            ?: return Extraction(emptyList())
        val fixed = if (stream.startsWith("//")) "https:$stream" else stream
        return Extraction(listOf(video(fixed, label, qualityOf(fetched.html), "krakenfiles", url, userAgent)))
    }

    // =============================== packed ===============================

    // The remaining packed hosts: the embed page carries a packed script that decodes to the
    // stream URL.
    private suspend fun packed(
        client: OkHttpClient,
        url: String,
        label: String,
        userAgent: String,
        referer: String,
        streamRegex: Regex,
        cookies: String? = null,
    ): Extraction {
        val fetched = page(client, url, userAgent, referer, cookies) ?: return Extraction(emptyList())
        if (isDead(fetched.html)) return Extraction(emptyList(), dead = true)
        val text = (unpackFirst(fetched.html) ?: fetched.html).replace("\\/", "/")
        val stream = streamRegex.find(text)?.let { match ->
            if (match.groupValues.size > 1) match.groupValues[1] else match.value
        } ?: PROTO_STREAM.find(text)?.value ?: return Extraction(emptyList())
        val fixed = if (stream.startsWith("//")) "https:$stream" else stream
        return Extraction(listOf(video(fixed, label, qualityOf(fetched.html), "", url, userAgent)))
    }

    private fun video(
        stream: String,
        label: String,
        quality: String?,
        hostName: String,
        url: String,
        userAgent: String,
    ): Video {
        val host = hostName.ifBlank { runCatching { "https://" + url.toHttpUrl().host }.getOrDefault("") }
        val title = when {
            quality != null && host.isNotBlank() -> "$host $quality"
            quality != null -> quality
            host.isNotBlank() -> host
            else -> label.ifBlank { "سيرفر" }
        }
        return Video(stream, title, headers = pageHeaders(userAgent, host))
    }

    private val MIXDROP_STREAM = Regex("""MDCore\.wurl\s*=\s*"([^"]+)"""")

    // earnvids prints its playlists as `"hls2":"https://…"` (hls4/hls3/hls2, best first).
    private val EARNY_LINK = Regex(""""(hls[0-9])"\s*:\s*"([^"]+)"""")

    private val EARNY_REGEX = Regex("""earnvids|lolololu|lolololo|videonivora""", RegexOption.IGNORE_CASE)

    private val STREAM = Regex("""(https?://[^"'\s\\/]+/[^"'\s\\]*\.(?:m3u8|mp4)(?:\?[^"'\s\\]*)?)""")

    private val PROTO_STREAM = Regex("""(//[^"'\s\\/]+/[^"'\s\\]*\.(?:m3u8|mp4)(?:\?[^"'\s\\]*)?)""")

    private val QUALITY = Regex("""\[(\d{3,4})p\]""")

    private val DOOD_REGEX = Regex(
        """do*d(?:stream)?\.(?:com?|watch|to|s[ho]|cx|la|w[sf]|pm|re|yt|stream)|ds2play|dood\.""",
    )

    private val PASS_MD5 = Regex("""(/pass_md5/[^'"<>]+)""")

    private val DEAD_MARKERS = listOf(
        "can't find the video",
        "no longer available",
        "has been deleted",
        "file was deleted",
        "file not found",
    )

    private suspend fun dood(
        client: OkHttpClient,
        url: String,
        label: String,
        userAgent: String,
        referer: String,
        cookies: String? = null,
    ): List<Video> {
        val host = "https://" + url.toHttpUrl().host
        val fetched = page(client, url, userAgent, referer, cookies) ?: return emptyList()
        val passPath = PASS_MD5.find(fetched.html)?.groupValues?.get(1) ?: return emptyList()
        val token = passPath.substringAfterLast("/")
        val body = page(client, host + passPath, userAgent, url, cookies)?.html ?: return emptyList()
        val expiry = System.currentTimeMillis()
        val random = (1..10).map { "abcdefghijklmnopqrstuvwxyz0123456789".random() }.joinToString("")
        val stream = "$body$random?token=$token&expiry=$expiry"
        val quality = qualityOf(fetched.html)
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
