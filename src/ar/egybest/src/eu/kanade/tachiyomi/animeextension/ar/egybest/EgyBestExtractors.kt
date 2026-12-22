package eu.kanade.tachiyomi.animeextension.ar.egybest

import kotlinx.coroutines.CancellationException
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import java.net.URI
import kotlin.random.Random

/**
 * The site only lists third-party players (`vidara`, `streamtape`, `ok.ru`, `vk`, `doodstream`,
 * `uqload`, ...), so a plain `m3u8|mp4` search over the embed page finds nothing for most of them.
 * Each host gets its own extraction here; anything unknown falls back to a generic pass that reads
 * the page, unpacks a `p.a.c.k.e.r` script when there is one and follows a single iframe.
 *
 * No Android types: the whole file runs on the JVM, so the live checks can exercise it directly.
 */
internal object EgyBestExtractors {

    data class Sub(val url: String, val lang: String)

    data class Media(val url: String, val label: String?, val subtitles: List<Sub> = emptyList())

    private const val JSON = "application/json; charset=utf-8"
    private const val FORM = "application/x-www-form-urlencoded"

    fun videos(client: OkHttpClient, headers: Headers, embedUrl: String, fallbackLabel: String): List<Media> {
        val host = runCatching { URI(embedUrl).host.orEmpty().lowercase() }.getOrDefault("")
        val label = fallbackLabel.ifBlank { host }

        val specific = try {
            when {
                host.contains("vidara") || host.contains("gasobni") -> vidara(client, headers, embedUrl, label)
                host.contains("streamtape") -> streamtape(client, headers, embedUrl, label)
                host.contains("dood") -> dood(client, headers, embedUrl, label)
                host == "ok.ru" || host.endsWith(".ok.ru") -> okru(client, headers, embedUrl, label)
                host.contains("vk.") || host == "vk.com" -> vk(client, headers, embedUrl, label)
                host.contains("uqload") -> uqload(client, headers, embedUrl, label)
                else -> emptyList()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }
        if (specific.isNotEmpty()) return specific

        return try {
            generic(client, headers, embedUrl, label)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }
    }

    // ================================ hosts ================================

    /** vidara / gasobni: the player answers a small JSON API with the HLS address and its captions. */
    private fun vidara(client: OkHttpClient, headers: Headers, embedUrl: String, label: String): List<Media> {
        val code = embedUrl.trimEnd('/').substringAfterLast('/')
        if (code.isBlank()) return emptyList()
        val origin = originOf(embedUrl) ?: return emptyList()
        val body = """{"filecode":"$code","device":"web"}""".toRequestBody(JSON.toMediaType())
        val json = post(client, "$origin/api/stream", headers, body, embedUrl, origin) ?: return emptyList()

        val stream = JSON_URL.find(json.substringAfter("\"streaming_url\"", ""))?.groupValues?.get(1)
            ?: return emptyList()
        val subtitles = SUBTITLE_BLOCK.findAll(json).mapNotNull { m ->
            val file = m.groupValues[1].replace("\\/", "/")
            if (file.isBlank()) null else Sub(file, m.groupValues[2].ifBlank { "Subtitle" })
        }.toList()
        return listOf(Media(stream.replace("\\/", "/"), label, subtitles))
    }

    /** streamtape: the address is assembled in the page from two string fragments. */
    private fun streamtape(client: OkHttpClient, headers: Headers, embedUrl: String, label: String): List<Media> {
        val id = embedUrl.trimEnd('/').substringAfterLast('/')
        if (id.isBlank()) return emptyList()
        val html = fetch(client, "https://streamtape.com/e/$id", headers, embedUrl) ?: return emptyList()
        val script = Jsoup.parse(html).select("script").map { it.data() }
            .firstOrNull { it.contains("robotlink") } ?: return emptyList()
        val match = ROBOTLINK.find(script) ?: return emptyList()
        val url = "https:" + match.groupValues[1] + match.groupValues[2]
        return listOf(Media(url, label))
    }

    /** doodstream and its clones: `/pass_md5/<path>` returns the base of a signed address. */
    private fun dood(client: OkHttpClient, headers: Headers, embedUrl: String, label: String): List<Media> {
        val html = fetch(client, embedUrl, headers, embedUrl) ?: return emptyList()
        val path = PASS_MD5.find(html)?.value ?: return emptyList()
        val origin = originOf(embedUrl) ?: return emptyList()
        val base = fetch(client, origin + path, headers, embedUrl)?.trim() ?: return emptyList()
        if (!base.startsWith("http")) return emptyList()
        val token = path.substringAfterLast('/')
        val random = (1..10).map { ALPHABET.random() }.joinToString("")
        val url = "$base$random?token=$token&expiry=${System.currentTimeMillis()}"
        return listOf(Media(url, label))
    }

    /** ok.ru: the player options sit in a `data-options` attribute as JSON. */
    private fun okru(client: OkHttpClient, headers: Headers, embedUrl: String, label: String): List<Media> {
        val html = fetch(client, embedUrl, headers, embedUrl) ?: return emptyList()
        val options = Jsoup.parse(html).selectFirst("div[data-options]")?.attr("data-options")
            ?: return emptyList()
        val unescaped = options.replace("\\u0026", "&").replace("\\/", "/")

        HLS_OPTION.find(unescaped)?.let { return listOf(Media(it.groupValues[1], label)) }

        val videos = VIDEOS_JSON.find(unescaped)?.groupValues?.get(1) ?: return emptyList()
        return videos.split(NAME_JSON).mapNotNull { chunk ->
            val url = JSON_URL.find(chunk)?.groupValues?.get(1) ?: return@mapNotNull null
            val quality = chunk.substringBefore("\"").trimEnd('\\').ifBlank { null }
            if (!url.startsWith("http")) null else Media(url, listOfNotNull(label, quality).joinToString(" "))
        }.reversed()
    }

    /** vk: the video page answers its own API with the direct files. */
    private fun vk(client: OkHttpClient, headers: Headers, embedUrl: String, label: String): List<Media> {
        val id = VK_ID.find(embedUrl)?.groupValues?.let { "${it[1]}_${it[2]}" } ?: return emptyList()
        val body = "act=show&al=1&video=$id".toRequestBody(FORM.toMediaType())
        val json = post(client, "https://vk.com/al_video.php?act=show", headers, body, embedUrl, "https://vk.com")
            ?: return emptyList()

        val hls = HLS_JSON.find(json)?.groupValues?.get(1)?.replace("\\/", "/")
        val files = VK_FILE.findAll(json).mapNotNull { m ->
            val url = m.groupValues[2].replace("\\/", "/")
            if (!url.startsWith("http")) null else Media(url, listOfNotNull(label, m.groupValues[1] + "p").joinToString(" "))
        }.toList()
        return (if (hls != null) listOf(Media(hls, label)) else emptyList()) + files
    }

    /** uqload: the player address is inside a packed script. */
    private fun uqload(client: OkHttpClient, headers: Headers, embedUrl: String, label: String): List<Media> {
        val html = fetch(client, embedUrl, headers, embedUrl) ?: return emptyList()
        val document = Jsoup.parse(html)
        val direct = document.selectFirst("script:containsData(sources:)")?.data()
            ?.substringAfter("sources: [\"")?.substringBefore('"')
            ?.takeIf { it.startsWith("http") }
        if (direct != null) return listOf(Media(direct, label))

        val packed = document.select("script").map { it.data() }
            .firstOrNull { it.contains("eval(function(p,a,c,k,e,d)") }
            ?: return emptyList()
        val unpacked = EgyBestParsing.unpackPacker(packed)
        return MEDIA_URL.findAll(unpacked).map { Media(it.value, label) }.distinctBy { it.url }.toList()
    }

    /** Anything else: the page itself, a packed script, or the player its iframe points at. */
    private fun generic(client: OkHttpClient, headers: Headers, embedUrl: String, label: String): List<Media> {
        val html = fetch(client, embedUrl, headers, embedUrl) ?: return emptyList()
        EgyBestParsing.directMedia(html)?.let { return listOf(Media(it, label)) }

        val document = Jsoup.parse(html, embedUrl)
        val packed = document.select("script").map { it.data() }
            .firstOrNull { it.contains("eval(function(p,a,c,k,e,d)") }
        if (packed != null) {
            val unpacked = EgyBestParsing.unpackPacker(packed)
            val found = MEDIA_URL.findAll(unpacked).map { Media(it.value, label) }.distinctBy { it.url }.toList()
            if (found.isNotEmpty()) return found
        }

        val iframe = document.selectFirst("iframe[src]")?.attr("src")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return emptyList()
        val innerUrl = absolute(iframe, embedUrl)
        val inner = fetch(client, innerUrl, headers, embedUrl) ?: return emptyList()
        EgyBestParsing.directMedia(inner)?.let { return listOf(Media(it, label)) }
        val innerPacked = Jsoup.parse(inner).select("script").map { it.data() }
            .firstOrNull { it.contains("eval(function(p,a,c,k,e,d)") }
            ?: return emptyList()
        return MEDIA_URL.findAll(EgyBestParsing.unpackPacker(innerPacked)).map { Media(it.value, label) }.distinctBy { it.url }.toList()
    }

    // =============================== helpers ===============================

        private fun fetch(client: OkHttpClient, url: String, headers: Headers, referer: String): String? = runCatching {
        val request = Request.Builder()
            .url(url)
            .headers(headers.newBuilder().set("Referer", referer).build())
            .build()
        client.newCall(request).execute().use { response ->
            if (response.isSuccessful) response.body?.string() else null
        }
    }.getOrNull()

    private fun post(
        client: OkHttpClient,
        url: String,
        headers: Headers,
        body: okhttp3.RequestBody,
        referer: String,
        origin: String,
    ): String? = runCatching {
        val request = Request.Builder()
            .url(url)
            .headers(
                headers.newBuilder()
                    .set("Referer", referer)
                    .set("Origin", origin)
                    .build(),
            )
            .post(body)
            .build()
        client.newCall(request).execute().use { response ->
            if (response.isSuccessful) response.body?.string() else null
        }
    }.getOrNull()

    private fun originOf(url: String): String? = runCatching {
        val uri = URI(url)
        "${uri.scheme}://${uri.host}"
    }.getOrNull()

    fun absolute(path: String, base: String): String = when {
        path.startsWith("http") -> path
        path.startsWith("//") -> "https:$path"
        else -> {
            val origin = originOf(base).orEmpty()
            val dir = base.substringBefore('?').substringBeforeLast('/', "")
            if (path.startsWith("/")) origin + path else "$dir/$path"
        }
    }

    private val ALPHABET = ('A'..'Z') + ('a'..'z') + ('0'..'9')

    private val WORD = Regex("""\w+""")
    private val MEDIA_URL = Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)[^\s"'<>\\]*""")
    private val JSON_URL = Regex(""""(https?://[^"]+)"""")
    private val SUBTITLE_BLOCK = Regex(""""file_path"\s*:\s*"([^"]*)"[^}]*?"language"\s*:\s*"([^"]*)"""")
    private val ROBOTLINK = Regex("""robotlink'\)\.innerHTML\s*=\s*'([^']*)'\s*\+\s*\('([^']*)'\)""")
    private val PASS_MD5 = Regex("""/pass_md5/[^'"]+""")
    private val HLS_OPTION = Regex(""""(?:ondemandHls|ondemandDash)"\s*:\s*"([^"]+)"""")
    private val VIDEOS_JSON = Regex("""videos\\?"\s*:\s*\\?\[(.*?)(?:\]|$)""")
    private val NAME_JSON = Regex("""\{\s*\\?"name\\?"\s*:\s*\\?""")
    private val VK_ID = Regex("""oid=(-?\d+).*?id=(\d+)""")
    private val HLS_JSON = Regex("""\\?"hls\\?"\s*:\s*\\?"(https?://[^"]+)""")
    private val VK_FILE = Regex("""\\?"url(\d+)\\?"\s*:\s*\\?"(https?://[^"]+)""")
}
