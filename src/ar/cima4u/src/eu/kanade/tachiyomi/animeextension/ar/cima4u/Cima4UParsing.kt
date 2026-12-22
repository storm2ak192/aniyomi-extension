package eu.kanade.tachiyomi.animeextension.ar.cima4u

import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/**
 * Pure parsing helpers for Cima4U (no Android types), so the JVM tests can run them.
 *
 * The site is a TMDB-backed catalogue: cards are `article.item`, a title lives at
 * `/movie/<id>/<slug>` or `/tv/<id>/<slug>`, an episode at
 * `/episodes/<id>-<season>-<episode>/<slug>`, and the players are `data-src` entries on the page
 * (`movies2watchtv.live` and `vidvault.to`, which themselves fan out to other providers).
 */
internal object Cima4UParsing {

    data class Card(val title: String, val url: String, val poster: String?)

    data class Detail(val title: String, val description: String?, val poster: String?)

    data class Season(val number: Int, val url: String)

    data class Episode(val name: String, val url: String, val season: Int, val number: Int)

    data class Server(val name: String, val url: String)

    fun cards(html: String, baseUrl: String): List<Card> {
        val document = Jsoup.parse(html, baseUrl)
        return document.select("article.item").mapNotNull { article ->
            val link = article.selectFirst("h3 a[href]") ?: article.selectFirst("a[href]") ?: return@mapNotNull null
            val href = link.absUrl("href").ifBlank { link.attr("href") }
            if (!href.contains("/movie/") && !href.contains("/tv/")) return@mapNotNull null
            val img = article.selectFirst("img")
            val title = link.text().trim().ifBlank { img?.attr("alt")?.trim().orEmpty() }
            if (title.isBlank()) return@mapNotNull null
            val poster = img?.attr("src")?.takeIf { it.startsWith("http") }
                ?: img?.attr("data-src")?.takeIf { it.startsWith("http") }
            Card(title, href, poster)
        }.distinctBy { it.url }
    }

    fun details(html: String): Detail {
        val document = Jsoup.parse(html)
        val title = document.selectFirst("h1")?.text()?.trim()
            ?.substringBefore(" - ")
            ?.trim()
            .orEmpty()
        val description = document.selectFirst("meta[name=description]")?.attr("content")?.trim()
            ?.takeIf { it.isNotEmpty() }
        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
            ?.takeIf { it.startsWith("http") }
        return Detail(title, description, poster)
    }

    /** The players a page offers, without the trailer and the subtitle download page. */
    fun servers(html: String, baseUrl: String): List<Server> {
        val document = Jsoup.parse(html, baseUrl)
        return document.select("[data-src]").mapNotNull { element ->
            val raw = element.attr("data-src").trim()
            if (raw.isBlank()) return@mapNotNull null
            if (raw.contains("youtube.com") || raw.contains("youtu.be")) return@mapNotNull null
            if (raw.contains("subtitles.php")) return@mapNotNull null
            val url = if (raw.startsWith("http")) raw else absolute(raw, baseUrl)
            Server(hostName(url), url)
        }.distinctBy { it.url }
    }

    /**
     * The providers the site's own player fans out to. Its page carries them as a JSON map
     * (`embedUrls`), so each one can be offered on its own.
     */
    fun providers(html: String, baseUrl: String): List<Server> {
        val found = EMBED_URLS.find(html)?.groupValues?.get(1) ?: return emptyList()
        // the map sits inside a JSON string, so its slashes are escaped
        val block = found.replace("\\/", "/")
        return PAIR.findAll(block).mapNotNull { match ->
            val name = match.groupValues[1].trim()
            val url = match.groupValues[2].trim()
            if (!url.startsWith("http")) return@mapNotNull null
            Server(name.ifBlank { hostName(url) }, url)
        }.distinctBy { it.url }.toList()
    }

    /** Seasons of a series, from the season tabs of its page. */
    fun seasons(html: String, baseUrl: String): List<Season> {
        val document = Jsoup.parse(html, baseUrl)
        return document.select("a[href*=/episodes/]").mapNotNull { a ->
            val href = a.absUrl("href").ifBlank { a.attr("href") }
            val season = SEASON_IN_PATH.find(href)?.groupValues?.get(2)?.toIntOrNull() ?: return@mapNotNull null
            Season(season, href)
        }.distinctBy { it.number }.sortedBy { it.number }
    }

    /** The episodes a season page lists. */
    fun episodes(html: String, baseUrl: String): List<Episode> {
        val document = Jsoup.parse(html, baseUrl)
        return document.select("a[href*=/episodes/]").mapNotNull { a ->
            val href = a.absUrl("href").ifBlank { a.attr("href") }
            val match = SEASON_IN_PATH.find(href) ?: return@mapNotNull null
            val season = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
            val number = match.groupValues[3].toIntOrNull() ?: return@mapNotNull null
            Episode(a.text().trim().ifBlank { "الحلقة $number" }, href, season, number)
        }.distinctBy { it.url }.sortedBy { it.number }
    }

    /** Arabic subtitle files offered for a title or an episode, from its subtitles page. */
    fun subtitles(html: String, baseUrl: String): List<Pair<String, String>> {
        val document = Jsoup.parse(html, baseUrl)
        return document.select("a[href*=subtitles.php][href*=download]").mapNotNull { a ->
            val href = a.absUrl("href").ifBlank { a.attr("href") }
            val label = a.text().trim()
            val arabic = label.contains("عرب") || href.contains("-ar")
            if (!arabic) return@mapNotNull null
            val language = when {
                href.contains("ar-SA") -> "العربية (السعودية)"
                href.contains("-ar-ar") -> "العربية (مصر)"
                href.contains("ai-ar") -> "العربية (آلي)"
                else -> "العربية"
            }
            language to href
        }.distinctBy { it.first }.toList()
    }

    fun isSeries(url: String): Boolean = url.contains("/tv/")

    fun idOf(url: String): String? = ID_IN_PATH.find(url)?.groupValues?.get(1)

    fun absolute(path: String, base: String): String = when {
        path.startsWith("http") -> path
        path.startsWith("//") -> "https:$path"
        path.startsWith("/") -> (ORIGIN.find(base)?.groupValues?.get(1).orEmpty()) + path
        else -> base.trimEnd('/') + "/" + path
    }

    private fun hostName(url: String): String = HOST.find(url)?.groupValues?.get(1)
        ?.removePrefix("www.")
        ?.substringBefore('.')
        ?.replaceFirstChar { it.uppercase() }
        ?: url

    private val ID_IN_PATH = Regex("""/(?:movie|tv)/(\d+)""")
    private val SEASON_IN_PATH = Regex("""/episodes/(\d+)-(\d+)-(\d+)""")
    private val ORIGIN = Regex("""^(https?://[^/]+)""")
    private val HOST = Regex("""^https?://([^/]+)""")
    private val EMBED_URLS = Regex("""embedUrls\\?"\s*:\s*\{([^}]*)\}""")
    private val PAIR = Regex("""["']([A-Za-z0-9 _-]+)["']\s*:\s*["'](https?://[^"']+)["']""")
}
