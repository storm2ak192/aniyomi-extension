package eu.kanade.tachiyomi.animeextension.ar.egybest

import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/**
 * Pure parsing helpers (no Android classes) so they can be unit tested on the JVM.
 *
 * EgyBest is a WordPress site with a custom theme: cards are `a.media-card__link`, a season page
 * lists its episodes as `a.watch-episode` and its other seasons as links carrying "الموسم", and a
 * page's servers are `a.watch-server[data-embed-url]`.
 */
internal object EgyBestParsing {

    data class Card(val title: String, val url: String, val poster: String?)

    data class Episode(val name: String, val url: String, val number: Float)

    data class Season(val label: String, val number: Int, val url: String)

    data class Server(val name: String, val link: String)

    private val WATCH_PREFIX = Regex("""^مشاهدة\s+""")
    private val SEASON_NUMBER = Regex("""الموسم\s*(\d+)""")
    private val SEASON_PREFIX = Regex("""^\s*الموسم\s*(\d+)""")
    private val EPISODE_NUMBER = Regex("""الحلقة\s*(\d+)""")
    private val DIGITS = Regex("""\d+""")
    private val MEDIA_URL = Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)[^\s"'<>\\]*""")
    private val VARIANT_RESOLUTION = Regex("""RESOLUTION=\d+x(\d+)""")
    private val ORIGIN = Regex("""^(https?://[^/]+)""")
    private val WORD = Regex("""\w+""")

    fun doc(html: String, baseUrl: String): Document = Jsoup.parse(html, baseUrl)

    fun cards(html: String, baseUrl: String): List<Card> {
        val document = doc(html, baseUrl)
        return document.select("a.media-card__link[href]").mapNotNull { a ->
            val href = a.absUrl("href").ifBlank { a.attr("href") }.substringBefore('#')
            if (href.isBlank()) return@mapNotNull null
            val img = a.selectFirst("img")
            val title = a.attr("aria-label").trim().replace(WATCH_PREFIX, "").trim()
                .ifBlank { img?.attr("alt")?.trim().orEmpty() }
            if (title.isBlank()) return@mapNotNull null
            val poster = img?.attr("src")?.takeIf { it.startsWith("http") }
                ?: img?.attr("data-src")?.takeIf { it.startsWith("http") }
            Card(title, href, poster)
        }.distinctBy { it.url }
    }

    /** Episodes listed on a season page, oldest first. */
    fun episodes(html: String, baseUrl: String): List<Episode> {
        val document = doc(html, baseUrl)
        return document.select("a.watch-episode[href]").mapNotNull { a ->
            val href = a.absUrl("href").ifBlank { a.attr("href") }.substringBefore('#')
            if (href.isBlank()) return@mapNotNull null
            val name = a.text().trim().ifBlank { a.attr("title").trim() }
            if (name.isBlank()) return@mapNotNull null
            val number = EPISODE_NUMBER.find(name)?.groupValues?.get(1)?.toFloatOrNull()
                ?: DIGITS.find(name)?.value?.toFloatOrNull()
                ?: 0f
            Episode(name, href, number)
        }.distinctBy { it.url }.sortedBy { it.number }
    }

    /** Other seasons of the same series, by season number, excluding the page itself. */
    fun seasons(html: String, baseUrl: String, currentUrl: String): List<Season> {
        val document = doc(html, baseUrl)
        val current = currentUrl.substringBefore('#').trimEnd('/')
        val currentNumber = currentSeasonNumber(html, baseUrl)
        val found = mutableListOf<Season>()
        for (a in document.select("a[href]")) {
            val text = a.text().trim()
            if (text.contains("الحالي")) continue
            val number = SEASON_PREFIX.find(text)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            if (number == currentNumber) continue
            val href = a.absUrl("href").ifBlank { a.attr("href") }.substringBefore('#').trimEnd('/')
            if (href.isBlank() || href == current) continue
            if (found.any { it.number == number }) continue
            found += Season(text, number, href)
        }
        return found.sortedBy { it.number }
    }

    /** The season the page itself is, from its "الموسم N الحالي" tab. Defaults to 1. */
    fun currentSeasonNumber(html: String, baseUrl: String): Int {
        val document = doc(html, baseUrl)
        for (a in document.select("a[href]")) {
            val text = a.text().trim()
            if (!text.contains("الحالي")) continue
            val number = SEASON_NUMBER.find(text)?.groupValues?.get(1)?.toIntOrNull()
                ?: DIGITS.find(text)?.value?.toIntOrNull()
            if (number != null) return number
        }
        return 1
    }

    /** Servers of a watch section, each with the address of its embed player. */
    fun servers(html: String, baseUrl: String): List<Server> {
        val document = doc(html, baseUrl)
        return document.select("a.watch-server[data-embed-url]").mapNotNull { a ->
            val link = a.attr("data-embed-url").trim().ifBlank { a.attr("data-external-url").trim() }
            if (!link.startsWith("http")) return@mapNotNull null
            val name = a.selectFirst(".watch-server__name")?.text()?.trim().orEmpty()
                .ifBlank { a.text().trim() }
                .ifBlank { link.substringAfter("://").substringBefore("/") }
            Server(name, link)
        }.distinctBy { it.link }
    }

    fun details(html: String, baseUrl: String): Detail {
        val document = doc(html, baseUrl)
        val title = document.selectFirst("h1")?.text()?.trim().orEmpty()
        val description = document.selectFirst(".single-story")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("meta[name=description]")?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }
        val genres = document.select("a[href*=\"/genre/\"]").eachText().distinct().joinToString(", ").ifEmpty { null }
        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")?.trim()?.takeIf { it.startsWith("http") }
        return Detail(title, description, genres, poster)
    }

    data class Detail(val title: String, val description: String?, val genre: String?, val poster: String?)

    fun iframeSrc(html: String): String? = doc(html, "https://localhost/")
        .selectFirst("iframe[src]")
        ?.attr("src")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

    fun mediaUrl(html: String): String? {
        val unescaped = html.replace("\\/", "/")
        return MEDIA_URL.find(unescaped)?.value?.takeIf { it.startsWith("http") }
    }

    /** The address a page states outright, or the first one a packed script hides. */
    fun directMedia(html: String): String? {
        val unescaped = html.replace("\\/", "/").replace("\\u0026", "&")
        return MEDIA_URL.find(unescaped)?.value
    }

    /**
     * Unpacks a script compressed by the p.a.c.k.e.r wrapper that most of the site's players use.
     */
    fun unpackPacker(script: String): String {
        val packed = script.substringAfter("}('", "").substringBefore(".split('|'),0,{}))")
        if (packed.isEmpty()) return ""
        val data = packed.substringBefore("',")
        val dictionary = packed.substringAfter("',").substringAfter("'").substringBefore("'").split("|")
        if (data.isEmpty() || dictionary.isEmpty()) return ""
        return WORD.replace(data) { match ->
            val index = parseRadix62(match.value)
            dictionary.getOrNull(index)?.ifEmpty { match.value } ?: match.value
        }
    }

    private fun parseRadix62(text: String): Int {
        var result = 0
        for (ch in text) {
            result = result * 62 + when {
                ch <= '9' -> ch - '0'
                ch >= 'a' -> ch - ('a' - 10)
                else -> ch - ('A' - 36)
            }
        }
        return result
    }

    fun variants(master: String, playlistUrl: String): List<Pair<String, Int?>> {
        val result = mutableListOf<Pair<String, Int?>>()
        var height: Int? = null
        var expectUrl = false
        for (raw in master.lines()) {
            val line = raw.trim()
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                height = VARIANT_RESOLUTION.find(line)?.groupValues?.get(1)?.toIntOrNull()
                expectUrl = true
                continue
            }
            if (line.isEmpty() || line.startsWith("#")) continue
            if (!expectUrl) continue
            result += absolute(line, playlistUrl) to height
            expectUrl = false
        }
        return result.distinctBy { it.first }.sortedByDescending { it.second ?: 0 }
    }

    fun absolute(path: String, base: String): String = when {
        path.startsWith("http") -> path
        path.startsWith("//") -> "https:$path"
        else -> {
            val root = ORIGIN.find(base)?.groupValues?.get(1).orEmpty()
            val dir = base.substringBefore('?').substringBeforeLast('/', "")
            if (path.startsWith("/")) root + path else "$dir/$path"
        }
    }
}
