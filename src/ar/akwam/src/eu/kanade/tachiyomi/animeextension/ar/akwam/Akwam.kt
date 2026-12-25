package eu.kanade.tachiyomi.animeextension.ar.akwam

import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.HttpServer
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import extensions.utils.QualityUtils
import extensions.utils.Source
import extensions.utils.get
import kotlinx.coroutines.CancellationException
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.Locale
import java.net.URLEncoder

class Akwam : Source() {

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        EditTextPreference(screen.context).apply {
            key = PREF_DOMAIN
            title = tr(screen, "نطاق الموقع", "Site domain")
            summary = tr(screen, "الحالي: %s (يجب أن يبدأ بـ https://)", "Current: %s (must start with https://)")
            setDefaultValue(DEFAULT_DOMAIN)
            dialogTitle = title
            setOnPreferenceChangeListener { _, newValue ->
                val value = (newValue as? String)?.trim()?.trimEnd('/').orEmpty()
                val ok = QualityUtils.normalizeDomain(value, "") == value && value.isNotEmpty()
                if (!ok) {
                    Toast.makeText(screen.context, tr(screen, "النطاق غير صالح", "Invalid domain"), Toast.LENGTH_SHORT).show()
                }
                ok
            }
        }.also(screen::addPreference)
    }

    private fun tr(screen: PreferenceScreen, ar: String, en: String): String {
        val lang = runCatching { screen.context.resources.configuration.locales.get(0).language }
            .getOrDefault(Locale.getDefault().language)
        return if (lang == "ar") ar else en
    }

    /** The app starts this local server before handing a link to an external player; without one it reports a start failure. */
    override fun createHttpServer(): HttpServer? = HttpServer()

    // ============================ Properties ==============================

    override val name = "Akwam"

    override val lang = "ar"

    override val baseUrl: String
        get() = QualityUtils.normalizeDomain(preferences.getString(PREF_DOMAIN, DEFAULT_DOMAIN), DEFAULT_DOMAIN)

    override val supportsLatest = true

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/70.0.3538.77 Safari/537.36"

    // =============================== Network ==============================

    private suspend fun getDoc(url: String): Document? = try {
        val response = client.get(
            url.toHttpUrl(),
            Headers.headersOf(
                "User-Agent",
                userAgent,
                "Accept-Language",
                "ar,en;q=0.8",
                "Referer",
                baseUrl + "/",
            ),
        )
        Jsoup.parse(response.body.string(), response.request.url.toString())
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    /**
     * A canonical, percent-encoded http(s) URL, or null when [raw] is not one.
     *
     * Akwam puts Arabic text straight into its links (`/episode/40211/riverdale-الموسم-السادس/الحلقة-1`),
     * and those characters cannot go into a request line or an OkHttp header as they are: the header
     * builder throws and the whole video list comes back empty. Everything is encoded here once.
     */
    private fun ascii(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        val absolute = if (value.startsWith("http://") || value.startsWith("https://")) {
            value
        } else {
            "$baseUrl/${value.trimStart('/')}"
        }
        return absolute.toHttpUrlOrNull()?.toString()
    }

    /** The CDN sends the file over plain HTTP as well; its TLS chain is incomplete, so HTTPS fails on Android. */
    private fun playable(url: String): String? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        return parsed.newBuilder().scheme("http").build().toString()
    }

    // =============================== Cards ================================

    private fun Element.poster(): String? {
        val imgs = select("img")
        if (imgs.isEmpty()) return null
        val el = imgs[0]
        val dataSrc = el.attr("data-src")
        val rawSrc = el.attr("src")
        val src = if (dataSrc.isNotBlank()) dataSrc else rawSrc
        return if (src.startsWith("http")) src else null
    }

    private fun Element.toSAnime(): SAnime? {
        val a = selectFirst("h3.entry-title a") ?: return null
        val title = a.text().trim().takeIf { it.isNotEmpty() } ?: return null
        val href = selectFirst("a")?.attr("abs:href") ?: a.attr("abs:href") ?: return null
        return SAnime.create().apply {
            url = href
            this.title = title
            thumbnail_url = poster()
        }
    }

    private fun Document.cards(): List<SAnime> = select("div.col-lg-auto.col-md-4.col-6").mapNotNull { it.toSAnime() }

    // ============================== Popular ==============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = browse("movies", page)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = browse("series", page)

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val q = query.trim()
        if (q.isEmpty()) return getPopularAnime(page)

        val url = "$baseUrl/search?q=${URLEncoder.encode(q, "UTF-8")}" +
            if (page > 1) "&page=$page" else ""
        val doc = getDoc(url) ?: return AnimesPage(emptyList(), false)
        val items = doc.cards()
        return AnimesPage(items, items.size >= 30)
    }

    private suspend fun browse(path: String, page: Int): AnimesPage {
        val url = "$baseUrl/$path" + if (page > 1) "?page=$page" else ""
        val doc = getDoc(url) ?: return AnimesPage(emptyList(), false)
        val items = doc.cards()
        return AnimesPage(items, items.size >= 24)
    }

    // ============================== Details ===============================

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val url = ascii(QualityUtils.rebase(anime.url, baseUrl)) ?: anime.url
        val doc = getDoc(url) ?: throw Exception("Akwam: تعذر فتح صفحة العمل")

        return anime.apply {
            title = doc.selectFirst("h1.entry-title")?.text()?.trim() ?: title
            description = doc.selectFirst("h2:contains(قصة المسلسل) + div > p")?.text()?.trim()
                ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
            genre = doc.select("div.font-size-16.text-white a[href*='/genre/'], div.font-size-16.text-white a[href*='/category/']")
                .map { it.text() }
                .filter { it.isNotBlank() }
                .joinToString(", ")
                .takeIf { it.isNotBlank() }
            thumbnail_url = doc.poster() ?: thumbnail_url
            status = SAnime.UNKNOWN
        }
    }

    // ============================== Episodes ==============================

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val pageUrl = ascii(QualityUtils.rebase(anime.url, baseUrl)) ?: anime.url
        val doc = getDoc(pageUrl) ?: return emptyList()

        // Movie: single pseudo-episode
        val directEpisodes = doc.select("div#series-episodes div[class*='col-']")
        if (directEpisodes.isEmpty() && doc.selectFirst("a.link-show") != null) {
            return listOf(
                SEpisode.create().apply {
                    url = pageUrl
                    name = "فيلم"
                    episode_number = 1f
                },
            )
        }

        if (directEpisodes.isEmpty()) return emptyList()

        // Series: collect episodes from all seasons
        val episodes = mutableListOf<SEpisode>()
        val seen = mutableSetOf<String>()

        for (el in directEpisodes) {
            val link = el.selectFirst("a[href*='/episode/']") ?: continue
            val epUrl = link.attr("abs:href")
            if (epUrl.isBlank() || !seen.add(epUrl)) continue
            val epName = link.selectFirst("h2")?.text()?.trim() ?: link.text().trim()
            val epNum = Regex("""\d+""").findAll(epName).lastOrNull()?.value?.toIntOrNull()
                ?: (episodes.size + 1)

            episodes += SEpisode.create().apply {
                url = epUrl
                name = epName
                episode_number = epNum.toFloat()
                preview_url = el.poster()
            }
        }

        return episodes.sortedBy { it.episode_number }
    }

    // =============================== Videos ===============================

    /**
     * Akwam groups its watch links by quality tab (720p, 480p, ...) and gives one link per server inside
     * each tab. The app's server picker works from this list, so every server/quality pair is its own
     * hoster; a single hoster would show up as one "server" no matter how many qualities the page has.
     */
    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val episodeUrl = ascii(QualityUtils.rebase(episode.url, baseUrl)) ?: return emptyList()
        val doc = getDoc(episodeUrl)
            ?: return listOf(Hoster(hosterUrl = episodeUrl, hosterName = "Akwam"))

        val qualityOf = HashMap<String, String>()
        for (tab in doc.select("ul.header-tabs a[href^='#tab-']")) {
            qualityOf[tab.attr("href").removePrefix("#")] = tab.text().trim()
        }

        val entries = LinkedHashMap<String, Triple<String, String, String>>()
        for (link in doc.select("a.link-show[href]")) {
            val watch = ascii(link.attr("abs:href").ifBlank { link.attr("href") }) ?: continue
            val block: Element? = link.closest("div[data-server]")
            val tab: Element? = link.closest("div.tab-content")
            val server: String = block?.attr("data-server").orEmpty().ifBlank { watch }
            val quality: String = qualityOf[tab?.id().orEmpty()].orEmpty().ifBlank { "quality" }
            entries.getOrPut("$server|$quality") { Triple(server, quality, watch) }
        }
        if (entries.isEmpty()) return listOf(Hoster(hosterUrl = episodeUrl, hosterName = "Akwam"))

        val servers = entries.values.map { it.first }.distinct()
        return entries.values.map { (server, quality, watch) ->
            val number = servers.indexOf(server) + 1
            val label = if (servers.size > 1) "Akwam $number · $quality" else "Akwam · $quality"
            Hoster(hosterUrl = "$watch#q=$quality", hosterName = label)
        }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val raw = QualityUtils.rebase(hoster.hosterUrl, baseUrl)
        val wanted = raw.substringAfter("#q=", "").takeIf { "#q=" in raw }
        val url = ascii(raw.substringBefore('#')) ?: throw Exception("Akwam: رابط الحلقة غير صالح")

        var referer = url
        var doc = getDoc(url) ?: throw Exception("Akwam: تعذر فتح صفحة المشاهدة")
        var found = doc.mediaLinks()

        // A hoster built before the site showed its watch links points at the episode page itself.
        if (found.isEmpty()) {
            val firstLink: Element? = doc.selectFirst("a.link-show[href]")
            val next: String? = if (firstLink == null) {
                null
            } else {
                ascii(firstLink.attr("abs:href").ifBlank { firstLink.attr("href") })
            }
            if (next != null) {
                val watchDoc = getDoc(next)
                if (watchDoc != null) {
                    referer = next
                    doc = watchDoc
                    found = watchDoc.mediaLinks()
                }
            }
        }

        if (found.isEmpty()) {
            throw Exception("Akwam: صفحة المشاهدة مفيهاش لينكات فيديو — الموقع ممكن بيطلب تسجيل دخول أو غيّر شكله")
        }

        if (wanted != null) {
            val height = QualityUtils.heightOf(wanted)
            val exact = found.filter { QualityUtils.heightOf(it.second) == height }
            if (exact.isNotEmpty()) found = exact
        }

        val videos = mutableListOf<Video>()
        val seen = mutableSetOf<String>()
        for ((rawUrl, label) in found) {
            val playUrl = playable(rawUrl) ?: continue
            if (!seen.add(playUrl)) continue
            videos += Video(
                videoUrl = playUrl,
                videoTitle = "Akwam $label",
                resolution = QualityUtils.heightOf(label),
                headers = Headers.headersOf(
                    "User-Agent",
                    userAgent,
                    "Referer",
                    referer,
                ),
            )
        }

        if (videos.isEmpty()) {
            throw Exception("Akwam: صفحة المشاهدة مفيهاش لينكات فيديو")
        }

        return videos.sortedByDescending { it.resolution ?: 0 }
    }

    /** Direct playable links in a watch page: `<source src>`, `<video src>` and any bare .mp4 URL. */
    private fun Document.mediaLinks(): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val seen = mutableSetOf<String>()

        fun add(raw: String, label: String?) {
            val url = raw.trim().substringBefore('#')
            if (!url.startsWith("http")) return
            if (!seen.add(url)) return
            val given = label?.trim().orEmpty()
            val named = when {
                given.isEmpty() -> QualityUtils.heightOf(url)?.let { "${it}p" } ?: "direct"
                given.all { it.isDigit() } -> "${given}p"
                else -> given
            }
            out += url to named
        }

        for (src in select("source[src]")) {
            add(src.attr("abs:src").ifBlank { src.attr("src") }, src.attr("size").ifBlank { src.attr("label") })
        }
        for (video in select("video[src]")) {
            add(video.attr("abs:src").ifBlank { video.attr("src") }, video.attr("size").ifBlank { video.attr("label") })
        }
        for (match in MP4_URL.findAll(html())) {
            add(match.value, null)
        }
        return out
    }
}

private val MP4_URL = Regex("""https?://[^\s"'<>\\]+\.mp4[^\s"'<>\\]*""")

private const val DEFAULT_DOMAIN = "https://akwam.ss"
private const val PREF_DOMAIN = "domain"
