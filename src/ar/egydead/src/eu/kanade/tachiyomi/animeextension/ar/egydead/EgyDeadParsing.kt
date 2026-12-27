package eu.kanade.tachiyomi.animeextension.ar.egydead

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/**
 * Pure parsing helpers for EgyDead (no Android classes), so they run as JVM unit tests.
 *
 * The site is a WordPress theme. Lists are `li.movieItem`, a title page carries `div.infoBox`,
 * a series page lists its seasons in `div.seasons-list`, a season page lists its episodes in
 * `div.EpsList`, and the watch page prints its servers as `li[data-link]` pointing at a MegaMax
 * iframe whose per-quality mirror list is served as an InertiaJS "streams" partial.
 */
internal object EgyDeadParsing {

    data class Item(val url: String, val title: String, val thumbnail: String?)

    data class Details(
        val title: String?,
        val thumbnail: String?,
        val description: String?,
        val genre: String?,
        val author: String?,
        val year: String?,
        val ongoing: Boolean,
    )

    data class Link(val url: String, val title: String, val season: Int?)

    data class EpisodeEntry(val url: String, val name: String, val season: Int?, val number: Int?)

    data class Server(val url: String, val label: String)

    data class MegamaxPage(val component: String, val version: String)

    data class Mirror(val driver: String, val link: String)

    data class Quality(val label: String, val height: Int?, val mirrors: List<Mirror>)

    private val json = Json { isLenient = true; ignoreUnknownKeys = true }

    private val SEASON_SLUG = Regex("""-s(\d{1,2})(?:e\d+)?/?$""")
    private val SEASON_WORD = Regex("""الموسم\s+(\S+)""")
    private val EPISODE_NUMBER = Regex("""(?:الحلقة|حلقة|حلقه)\s*([0-9٠-٩]+)""")
    private val DIGITS = Regex("""\d{1,3}""")
    private val RESOLUTION = Regex("""(\d{2,4})\s*[xX×]\s*(\d{3,4})""")
    private val HEIGHT_LABEL = Regex("""(\d{3,4})\s*[pP]\b""")

    /** Site path for a link, e.g. "/episode/x/", so stored URLs survive a domain change. */
    fun pathOf(href: String): String {
        val cleaned = href.trim()
        if (cleaned.isEmpty()) return ""
        val path = if ("://" in cleaned) cleaned.substringAfter("://").substringAfter("/", "") else cleaned
        return "/" + path.trimStart('/')
    }

    fun document(html: String, baseUrl: String): Document = Jsoup.parse(html, baseUrl)

    // =============================== Lists ================================

    fun parseList(html: String, baseUrl: String): List<Item> {
        val doc = document(html, baseUrl)
        return doc.select("li.movieItem").mapNotNull { li ->
            val a = li.selectFirst("a[href]") ?: return@mapNotNull null
            val href = a.absUrl("href").ifBlank { a.attr("href") }
            if (href.isBlank()) return@mapNotNull null
            val title = li.selectFirst("h1.BottomTitle")?.text()?.trim()?.ifEmpty { null }
                ?: a.attr("title").trim().ifEmpty { null }
                ?: a.text().trim().ifEmpty { null }
                ?: return@mapNotNull null
            val img = li.selectFirst("img")
            val thumb = img?.let { it.attr("data-src").ifBlank { it.attr("src") } }
                ?.trim()
                ?.takeIf { it.startsWith("http") }
            Item(pathOf(href), title, thumb)
        }.distinctBy { it.url }
    }

    /** True when the pager offers the page after [page]. */
    fun hasNextPage(html: String, page: Int, baseUrl: String): Boolean {
        val doc = document(html, baseUrl)
        if (doc.selectFirst("a.next.page-numbers, a.next") != null) return true
        val next = page + 1
        return doc.select("a.page-numbers[href]").any { a ->
            val href = a.attr("href")
            "page=$next/" in href || "page=$next&" in href || href.endsWith("page=$next") ||
                "/page/$next/" in href
        }
    }

    // ============================== Details ===============================

    fun parseDetails(html: String, baseUrl: String, isMovie: Boolean): Details {
        val doc = document(html, baseUrl)
        val title = doc.selectFirst("div.infoBox div.singleTitle em")?.text()?.trim()?.ifEmpty { null }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()?.ifEmpty { null }
        val thumbnail = doc.selectFirst("div.single-thumbnail img")
            ?.let { it.attr("data-src").ifBlank { it.attr("src") } }
            ?.trim()
            ?.takeIf { it.startsWith("http") }
            ?: COVER_URL.find(doc.selectFirst("div.singleCover")?.attr("style").orEmpty())
                ?.groupValues?.get(1)
                ?.takeIf { it.startsWith("http") }
        val description = doc.selectFirst("div.singleStory")?.text()?.trim()?.ifEmpty { null }
            ?: doc.selectFirst("div.extra-content p")?.text()?.trim()?.ifEmpty { null }
            ?: doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()?.ifEmpty { null }
        val genre = doc.select("div.LeftBox li")
            .filter { li -> li.selectFirst("span")?.text()?.let { "النوع" in it || "القسم" in it } == true }
            .flatMap { it.select("a") }
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(", ")
            .ifEmpty { null }
        val author = doc.select("div.LeftBox li")
            .firstOrNull { li -> li.selectFirst("span")?.text()?.let { "البلد" in it } == true }
            ?.select("a")
            ?.map { it.text().trim() }
            ?.filter { it.isNotEmpty() }
            ?.joinToString(", ")
            ?.ifEmpty { null }
        val year = doc.select("div.LeftBox li")
            .firstOrNull { li -> li.selectFirst("span")?.text()?.let { "السنه" in it || "السنة" in it } == true }
            ?.select("a")
            ?.firstOrNull()
            ?.text()
            ?.trim()
            ?.ifEmpty { null }
        val pageText = doc.text()
        val ongoing = !isMovie && !pageText.contains("مكتمل")
        return Details(title, thumbnail, description, genre, author, year, ongoing)
    }

    private val COVER_URL = Regex("""url\(['"]?([^'")]+)""")

    // ============================== Seasons ===============================

    /** Seasons of a series page, ordered by season number. */
    fun parseSeasons(html: String, baseUrl: String): List<Link> {
        val doc = document(html, baseUrl)
        val links = doc.select("div.seasons-list li.movieItem a[href]").mapNotNull { a ->
            val href = a.absUrl("href").ifBlank { a.attr("href") }
            if (href.isBlank()) return@mapNotNull null
            val title = a.selectFirst("h1.BottomTitle")?.text()?.trim()?.ifEmpty { null }
                ?: a.attr("title").trim().ifEmpty { null }
                ?: return@mapNotNull null
            Link(pathOf(href), title, seasonNumber(href, title))
        }.distinctBy { it.url }
        return links.sortedBy { it.season ?: 99 }
    }

    fun seasonNumber(url: String, title: String? = null): Int? {
        SEASON_SLUG.find(url.trimEnd('/'))?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        val word = title?.let { SEASON_WORD.find(it)?.groupValues?.get(1) } ?: return null
        return arabicNumber(word)
    }

    private val ARABIC_NUMBERS = mapOf(
        "الاول" to 1, "الأول" to 1, "الثاني" to 2, "الثالث" to 3, "الرابع" to 4,
        "الخامس" to 5, "السادس" to 6, "السابع" to 7, "الثامن" to 8, "التاسع" to 9,
        "العاشر" to 10, "الحادي عشر" to 11, "الثاني عشر" to 12, "الثالث عشر" to 13,
        "الرابع عشر" to 14, "الخامس عشر" to 15,
    )

    private fun arabicNumber(word: String): Int? =
        ARABIC_NUMBERS[word.trim()] ?: DIGITS.find(word)?.value?.toIntOrNull()

    // ============================== Episodes ==============================

    fun parseEpisodes(html: String, baseUrl: String, season: Int? = null): List<EpisodeEntry> {
        val doc = document(html, baseUrl)
        return doc.select("div.EpsList li a[href], div.watch-episodes li a[href]").mapNotNull { a ->
            val href = a.absUrl("href").ifBlank { a.attr("href") }
            if (href.isBlank()) return@mapNotNull null
            val title = a.attr("title").trim().ifEmpty { null }
            val text = a.text().trim().ifEmpty { null }
            val number = episodeNumber(text) ?: episodeNumber(title)
            val label = title ?: text ?: return@mapNotNull null
            EpisodeEntry(pathOf(href), label, season ?: seasonNumber(href, title), number)
        }.distinctBy { it.url }
    }

    fun episodeNumber(text: String?): Int? {
        val value = text ?: return null
        val raw = EPISODE_NUMBER.find(value)?.groupValues?.get(1) ?: return null
        return toWesternInt(raw)
    }

    fun toWesternInt(raw: String): Int? = raw.map { ch ->
        if (ch in '٠'..'٩') ('0' + (ch - '٠')) else ch
    }.joinToString("").toIntOrNull()

    /** The season page an episode belongs to, from the breadcrumbs. */
    fun seasonLinkOfEpisode(html: String, baseUrl: String): String? {
        val doc = document(html, baseUrl)
        return doc.select("a[href*=/season/]").mapNotNull { a ->
            val href = a.absUrl("href").ifBlank { a.attr("href") }
            val slug = href.substringAfter("/season/").trim('/')
            if (slug.isEmpty()) null else pathOf(href)
        }.firstOrNull()
    }

    /** Entries of a "collection" page (a movie series), each one a title of its own. */
    fun parseCollection(html: String, baseUrl: String): List<EpisodeEntry> {
        val doc = document(html, baseUrl)
        return doc.select("li.movieItem a[href]").mapNotNull { a ->
            val href = a.absUrl("href").ifBlank { a.attr("href") }
            if (href.isBlank()) return@mapNotNull null
            val title = a.selectFirst("h1.BottomTitle")?.text()?.trim()?.ifEmpty { null }
                ?: a.attr("title").trim().ifEmpty { null }
                ?: return@mapNotNull null
            EpisodeEntry(pathOf(href), title, null, null)
        }.distinctBy { it.url }
    }

    // ============================== Servers ===============================

    fun parseServers(html: String, baseUrl: String): List<Server> {
        val doc = document(html, baseUrl)
        return doc.select("li[data-link]").mapNotNull { li ->
            val link = li.attr("data-link").trim()
            if (link.isBlank()) return@mapNotNull null
            val label = li.selectFirst("span p")?.text()?.trim()?.ifEmpty { null }
                ?: li.selectFirst("span em")?.text()?.trim()?.ifEmpty { null }
                ?: li.text().trim().ifEmpty { null }
                ?: "سيرفر"
            Server(link, label)
        }.distinctBy { it.url }
    }

    // ============================== MegaMax ===============================

    /** The InertiaJS page object of a MegaMax player page: its component and version. */
    fun parseMegamaxPage(html: String): MegamaxPage? {
        val doc = Jsoup.parse(html)
        val raw = doc.selectFirst("script[data-page]")?.data()?.trim()?.takeIf { it.startsWith("{") }
            ?: return null
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
        val component = root["component"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return null
        val version = root["version"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return null
        return MegamaxPage(component, version)
    }

    /** Qualities and mirrors from the "streams" partial of a MegaMax player. */
    fun parseStreams(raw: String): List<Quality> {
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return emptyList()
        val data = runCatching {
            root.getValue("props").jsonObject
                .getValue("streams").jsonObject
                .getValue("data").jsonArray
        }.getOrNull() ?: return emptyList()
        return data.mapNotNull { element ->
            val quality = runCatching { element.jsonObject }.getOrNull() ?: return@mapNotNull null
            val label = quality["label"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val resolution = quality["resolution"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val mirrors = (quality["mirrors"]?.jsonArray ?: return@mapNotNull null).mapNotNull { m ->
                val mirror = runCatching { m.jsonObject }.getOrNull() ?: return@mapNotNull null
                val driver = mirror["driver"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                var link = mirror["link"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                if (link.startsWith("//")) link = "https:$link"
                if (link.isBlank()) null else Mirror(driver, link)
            }
            Quality(label, heightOf(label, resolution), mirrors)
        }.sortedByDescending { it.height ?: 0 }
    }

    fun heightOf(label: String, resolution: String?): Int? {
        RESOLUTION.find(resolution.orEmpty())?.groupValues?.get(2)?.toIntOrNull()?.let { return it }
        HEIGHT_LABEL.find(label)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        return DIGITS.find(label)?.value?.toIntOrNull()
    }

    // ============================== Streams ===============================

    private val PACKED = Regex("""\}\('([\s\S]*?)',(\d+),(\d+),'([\s\S]*?)'\.split\('\|'\)""")
    private val STREAM = Regex("""(https?://[^"'\s\\]+?\.(?:m3u8|mp4)[^"'\s\\]*)""")
    private val PROTO_STREAM = Regex("""(//[^"'\s\\]+?\.(?:m3u8|mp4)[^"'\s\\]*)""")
    private val MIXDROP_WURL = Regex("""MDCore\.wurl\s*=\s*"([^"]+)"""")
    private const val BASE62 = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"

    /** Unpacks the first `eval(function(p,a,c,k,e,d)…)` block of a page, when it has one. */
    fun unpackPacker(html: String): String? {
        val match = PACKED.find(html) ?: return null
        val payload = match.groupValues[1]
        val radix = match.groupValues[2].toIntOrNull() ?: 62
        val count = match.groupValues[3].toIntOrNull() ?: 0
        val keywords = match.groupValues[4].split("|")
        return unpack(payload, radix, count, keywords)
    }

    fun unpack(payload: String, radix: Int, count: Int, keywords: List<String>): String {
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

    /**
     * The playable address inside a host page: the unpacked script when the page is packed,
     * then the plain page, then the protocol-relative form.
     */
    fun findStreamUrl(html: String): String? {
        val plain = html.replace("\\/", "/")
        val unpacked = unpackPacker(plain)?.replace("\\/", "/")
        val candidates = listOfNotNull(unpacked, plain)
        for (text in candidates) {
            MIXDROP_WURL.find(text)?.groupValues?.get(1)?.let { return fixScheme(it) }
            STREAM.find(text)?.groupValues?.get(1)?.let { return fixScheme(it) }
            PROTO_STREAM.find(text)?.groupValues?.get(1)?.let { return fixScheme(it) }
        }
        return null
    }

    fun fixScheme(url: String): String = when {
        url.startsWith("//") -> "https:$url"
        else -> url
    }

    /** True when the page is a Cloudflare interstitial rather than the site. */
    fun isChallengePage(html: String?): Boolean =
        html != null && ("Just a moment" in html || "window._cf_chl_opt" in html || "cf_chl_opt" in html)

    fun isJsonObject(raw: String): Boolean = runCatching {
        json.parseToJsonElement(raw) is JsonObject
    }.getOrDefault(false)
}
