package eu.kanade.tachiyomi.animeextension.ar.arabseed

import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/**
 * Pure parsing helpers (no Android classes) so they can be unit tested on the JVM.
 *
 * The site is a WordPress theme: lists are anchors carrying the `movie__block` class, a season
 * page holds one list item per episode (`li` containing `.epi__num`), and a watch page holds one
 * `li[data-link]` per server plus a `[data-quality]` list.
 */
internal object ArabSeedParsing {

    data class Card(val title: String, val url: String, val poster: String?)

    data class Episode(val name: String, val url: String, val number: Float)

    data class Server(val name: String, val link: String, val quality: String?, val direct: Boolean)

    private val EPISODE_NUMBER = Regex("""الحلقة\s*(\d+)""")
    private val MEDIA_URL = Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)[^\s"'<>\\]*""")
    private val VARIANT_RESOLUTION = Regex("""RESOLUTION=\d+x(\d+)""")
    private val ORIGIN = Regex("""^(https?://[^/]+)""")

    fun doc(html: String, baseUrl: String): Document = Jsoup.parse(html, baseUrl)

    /** Cards from a list page (movies, series, search results). */
    fun cards(html: String, baseUrl: String): List<Card> {
        val document = doc(html, baseUrl)
        return document.select("a.movie__block[href]").mapNotNull { a ->
            val href = a.absUrl("href").ifBlank { a.attr("href") }
            if (href.isBlank()) return@mapNotNull null
            val title = a.attr("title").trim()
                .ifBlank { a.selectFirst("h3")?.text()?.trim().orEmpty() }
                .ifBlank { a.selectFirst("img")?.attr("alt")?.trim().orEmpty() }
            if (title.isBlank()) return@mapNotNull null
            val img = a.selectFirst("img")
            val poster = img?.attr("data-src")?.ifBlank { img.attr("src") }?.takeIf { it.startsWith("http") }
            Card(title, href, poster)
        }.distinctBy { it.url }
    }

    /** Episodes of a season page, oldest first. Empty for a movie page. */
    fun episodes(html: String, baseUrl: String): List<Episode> {
        val document = doc(html, baseUrl)
        val items = document.select("li:has(.epi__num) a[href]").mapNotNull { a ->
            val href = a.absUrl("href").ifBlank { a.attr("href") }
            if (href.isBlank()) return@mapNotNull null
            val li = a.parents().firstOrNull { it.selectFirst(".epi__num") != null } ?: a.parent() ?: a
            val name = li.selectFirst(".epi__num")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: a.attr("title").trim().ifBlank { a.text().trim() }
            if (name.isBlank()) return@mapNotNull null
            val number = EPISODE_NUMBER.find(name)?.groupValues?.get(1)?.toFloatOrNull() ?: 0f
            Episode(name, href, number)
        }
        return items.distinctBy { it.url }.sortedBy { it.number }
    }

    /** Quality values offered by a watch page, e.g. ["480", "720"]. */
    fun qualities(html: String): List<String> = doc(html, "https://localhost/")
        .select("[data-quality]")
        .mapNotNull { it.attr("data-quality").trim().takeIf { q -> q.isNotEmpty() } }
        .distinct()

    /** Servers of a watch page. `data-link` is relative for the site's own player. */
    fun servers(html: String, baseUrl: String): List<Server> {
        val document = doc(html, baseUrl)
        return document.select("li[data-link]").mapNotNull { li ->
            val link = li.attr("data-link").trim()
            if (link.isBlank()) return@mapNotNull null
            val absolute = if (link.startsWith("http")) link else baseUrl.trimEnd('/') + "/" + link.trimStart('/')
            val name = li.attr("data-server-name").trim().ifBlank { li.text().trim() }.ifBlank { "سيرفر" }
            val quality = li.attr("data-qu").trim().takeIf { it.isNotEmpty() }
            Server(name, absolute, quality, li.attr("data-direct-arabseed") == "1")
        }.distinctBy { it.link }
    }

    /** The site's player page wraps the real player in one iframe. */
    fun iframeSrc(html: String): String? = doc(html, "https://localhost/")
        .selectFirst("iframe[src]")
        ?.attr("src")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

    /** First playable address found in a player page. */
    fun mediaUrl(html: String): String? {
        val unescaped = html.replace("\\/", "/")
        return MEDIA_URL.find(unescaped)?.value?.takeIf { it.startsWith("http") }
    }

    /** Qualities of a master playlist as (url, height), best first. Empty for a media playlist. */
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
