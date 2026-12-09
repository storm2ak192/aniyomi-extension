package eu.kanade.tachiyomi.animeextension.ar.tuktukcinema

import android.webkit.CookieManager
import android.webkit.WebSettings
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.HttpServer
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import extensions.utils.Source
import extensions.utils.get
import kotlinx.coroutines.CancellationException
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * TukTukCinema (Arabic) - movies, series, anime and TV shows.
 *
 * The site is a WordPress theme ("tuktukcima"). Lists, details and episode pages are plain HTML.
 * Every episode and every film is a post; a series is the theme's `series` taxonomy, whose page
 * (`/series/<slug>/`) lists that series' episodes (the site itself only keeps the newest ones).
 * The post page carries a `a.watchAndDownlaod` link to `<post>/watch/`, and that watch page lists
 * its servers in `.watch--servers--list li[data-link]` as direct embeds (doodstream, mixdrop).
 * Stream resolution from those embeds lives in TukTukExtractors.
 */
class TukTukCinema : Source() {

    // The device's own WebView UA, untouched: a Cloudflare clearance (if the site ever asks for
    // one) is issued to this exact agent, and the app's "open in WebView" button uses the same.
    private val userAgent: String by lazy {
        runCatching { WebSettings.getDefaultUserAgent(context) }.getOrDefault(FALLBACK_USER_AGENT)
    }

    override val name = "TukTukCinema"

    override val lang = "ar"

    override val baseUrl: String
        get() = preferences.getString(PREF_DOMAIN, DEFAULT_DOMAIN)
            ?.trim()
            ?.trimEnd('/')
            ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: DEFAULT_DOMAIN

    override val supportsLatest = true

    // Local HTTP server so an episode can be opened in an external player.
    override fun createHttpServer(): HttpServer? = HttpServer()

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", userAgent)
        .add("Referer", "$baseUrl/")

    // The app's own Cloudflare interceptor gives up after 30 s and loops on some mirrors, so this
    // source keeps its requests on the plain client.
    private val plainClient: OkHttpClient by lazy {
        client.newBuilder().also { builder ->
            builder.interceptors().removeAll { it.javaClass.name.endsWith("CloudflareInterceptor") }
        }.build()
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        EditTextPreference(screen.context).apply {
            key = PREF_DOMAIN
            title = "نطاق الموقع"
            summary = "الحالي: %s (يجب أن يبدأ بـ https://)"
            setDefaultValue(DEFAULT_DOMAIN)
            dialogTitle = title
            setOnPreferenceChangeListener { _, newValue ->
                val value = (newValue as? String)?.trim()?.trimEnd('/').orEmpty()
                val ok = value.startsWith("https://") || value.startsWith("http://")
                if (!ok) {
                    displayToast("النطاق غير صالح")
                }
                ok
            }
        }.also(screen::addPreference)
    }

    // =============================== Network ==============================

    // Cookies the app's own WebView screen left for this site (cf_clearance and friends). The
    // extension runs no browser of its own for pages: the user passes the check once through
    // "Open in WebView" and every request here reuses those cookies with the same user agent.
    private fun webViewCookies(url: String): String? =
        runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun headers(url: String, referer: String?): Headers = Headers.Builder()
        .add("User-Agent", userAgent)
        .add("Accept-Language", "ar,en;q=0.9")
        .apply { referer?.let { add("Referer", it) } }
        .apply { webViewCookies(url)?.let { add("Cookie", it) } }
        .build()

    private suspend fun send(url: String, referer: String?): Response =
        plainClient.get(url.toHttpUrl(), headers(url, referer), CacheControl.FORCE_NETWORK, false)

    private suspend fun getDocStrict(url: String, referer: String? = "$baseUrl/"): Document {
        val doc = try {
            val response = send(url, referer)
            if (!response.isSuccessful) {
                val code = response.code
                response.close()
                throw Exception(
                    "TukTukCinema: الموقع رد بـ HTTP $code. افتح شاشة المصادر، اضغط ⋮ على المصدر، " +
                        "اختار \"فتح في WebView\"، عدِّ التحقق، وارجع حدّث.",
                )
            }
            Jsoup.parse(response.body.string(), url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e.message?.startsWith("TukTukCinema:") == true) {
                throw e
            }
            throw Exception("TukTukCinema: could not load the site (${e.message ?: e.javaClass.simpleName})")
        }
        if (doc.title().contains("Just a moment", ignoreCase = true)) {
            throw Exception(
                "TukTukCinema: التحقق (Cloudflare) لسه مش متعدّي. افتح شاشة المصادر، اضغط ⋮ على " +
                    "المصدر، اختار \"فتح في WebView\"، عدِّ التحقق، وارجع حدّث.",
            )
        }
        return doc
    }

    private fun abs(path: String): String =
        if (path.startsWith("http")) path else "$baseUrl/" + path.trimStart('/')

    private fun pathOf(href: String): String = "/" + href.substringAfter("://").substringAfter("/")

    private fun paged(path: String, page: Int): String {
        val clean = path.trim('/')
        return if (page <= 1) "$baseUrl/$clean/" else "$baseUrl/$clean/page/$page/"
    }

    // =============================== Lists ================================

    private fun cleanTitle(raw: String): String {
        var title = EPISODE_SUFFIX.replace(raw, "").trim()
        while (true) {
            val stripped = TRAILING_NOISE.replace(title, "").trim()
            if (stripped == title) break
            title = stripped
        }
        return title.ifEmpty { raw.trim() }
    }

    private fun Document.toAnimesPage(): AnimesPage {
        val items = select(".Block--Item").mapNotNull { el ->
            val a = el.selectFirst("a[href]") ?: return@mapNotNull null
            val href = a.absUrl("href").ifBlank { a.attr("href") }
            if (href.isBlank()) return@mapNotNull null
            val rawTitle = el.selectFirst("h3")?.text()?.trim()?.ifEmpty { null }
                ?: a.attr("title").trim().ifBlank { return@mapNotNull null }
            val img = el.selectFirst("img")
            SAnime.create().apply {
                url = pathOf(href)
                title = cleanTitle(rawTitle)
                thumbnail_url = img?.let { it.attr("data-src").ifBlank { it.attr("src") } }
                    ?.takeIf { it.startsWith("http") }
            }
        }.distinctBy { it.title }
        val hasNext = selectFirst("a.next.page-numbers") != null
        return AnimesPage(items, hasNext)
    }

    // The site has no view counter, so the anime section stands in for "popular".
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val doc = getDocStrict(paged("category/anime", page))
        return doc.toAnimesPage()
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val doc = getDocStrict(paged("recent", page))
        return doc.toAnimesPage()
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val doc = if (query.isNotBlank()) {
            // The site's own search has no paging: one page of results.
            if (page > 1) return AnimesPage(emptyList(), false)
            val searchUrl = baseUrl.toHttpUrl().newBuilder()
                .addQueryParameter("s", query.trim())
                .build()
                .toString()
            getDocStrict(searchUrl)
        } else {
            val index = filters.filterIsInstance<SectionFilter>().firstOrNull()?.state ?: 0
            val section = SECTIONS.getOrNull(index) ?: SECTIONS[0]
            getDocStrict(paged(section.path, page))
        }
        return doc.toAnimesPage()
    }

    // =============================== Details ==============================

    private fun Document.seriesHref(): String? =
        select(".breadcrumb a[href*=\"/series/\"]").lastOrNull()
            ?.let { it.absUrl("href").ifBlank { it.attr("href") } }
            ?.takeIf { it.isNotBlank() }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        var doc = getDocStrict(abs(anime.url))
        // A listing entry points at the newest episode post; the series page is the real entry.
        val series = doc.seriesHref()
        if (series != null && pathOf(series) != pathOf(anime.url)) {
            anime.url = pathOf(series)
            doc = getDocStrict(series)
        }
        val info = doc.selectFirst("ul.RightTaxContent")?.text().orEmpty()
        anime.apply {
            doc.selectFirst("h1")?.text()?.trim()?.ifEmpty { null }?.let { title = it }
            thumbnail_url = doc.selectFirst(".MainSingle .left .image img")
                ?.let { it.absUrl("src").ifBlank { it.attr("src") } }
                ?.takeIf { it.startsWith("http") }
                ?: doc.selectFirst("meta[property=og:image]")?.attr("content")
                    ?.takeIf { it.startsWith("http") }
                ?: thumbnail_url
            description = doc.selectFirst(".story")?.text()?.trim()?.ifEmpty { null }
                ?: doc.selectFirst("meta[property=og:description]")?.attr("content")
                    ?.takeIf { it.isNotBlank() }
                ?: description
            genre = doc.select(".catssection li a[href*=\"/genre/\"]").joinToString(", ") { it.text().trim() }
                .ifBlank { null }
                ?: genre
            status = if (info.contains("مكتمل")) SAnime.COMPLETED else SAnime.UNKNOWN
        }
        return anime
    }

    // =============================== Episodes =============================

    private fun episodeFrom(a: Element): SEpisode? {
        val href = a.absUrl("href").ifBlank { a.attr("href") }
        if (href.isBlank()) return null
        val label = a.selectFirst(".ep-info h2")?.text()?.trim()?.ifEmpty { null }
            ?: a.attr("title").trim().ifEmpty { null }
            ?: a.text().trim().ifEmpty { null }
            ?: return null
        val number = EPISODE_NUMBER.find(label)?.groupValues?.get(1)?.let(::toInt) ?: 0
        return SEpisode.create().apply {
            url = pathOf(href)
            name = label
            episode_number = number.toFloat()
        }
    }

    private fun toInt(raw: String): Int? = raw
        .map { if (it in '٠'..'٩') ('0' + (it - '٠')) else it }
        .joinToString("")
        .toIntOrNull()

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val doc = getDocStrict(abs(anime.url))
        val episodes = doc.select(".allepcont a[href]")
            .mapNotNull { episodeFrom(it) }
            .distinctBy { it.url }
            .sortedBy { it.episode_number }
            .toMutableList()
        if (episodes.isEmpty()) {
            // Film or single post: the page itself is the watch entry.
            episodes += SEpisode.create().apply {
                url = pathOf(abs(anime.url))
                name = "مشاهدة"
                episode_number = 1f
            }
        }
        return episodes
    }

    // =============================== Videos ===============================

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val pageDoc = getDocStrict(abs(episode.url))
        val watchHref = pageDoc.selectFirst("a.watchAndDownlaod")
            ?.let { it.absUrl("href").ifBlank { it.attr("href") } }
            ?.takeIf { it.isNotBlank() }
            ?: (abs(episode.url).trimEnd('/') + "/watch/")
        val watchDoc = getDocStrict(watchHref, abs(episode.url))
        val counters = mutableMapOf<String, Int>()
        val servers = watchDoc.select(".watch--servers--list li[data-link]")
            .mapNotNull { li ->
                val link = li.attr("data-link").trim()
                if (link.isBlank()) return@mapNotNull null
                val host = li.text().trim().ifBlank { "سيرفر" }
                val index = (counters[host] ?: 0) + 1
                counters[host] = index
                Hoster(link, "$host $index")
            }
        if (servers.isEmpty()) {
            throw Exception("TukTukCinema: no servers on the watch page")
        }
        return servers
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val videos = TukTukExtractors.videosFromHoster(plainClient, hoster, baseUrl, userAgent)
        if (videos.isEmpty()) {
            throw Exception(
                "TukTukCinema: ${hoster.hosterName} did not return a stream. Try another server.",
            )
        }
        return videos
    }

    // =============================== Filters ==============================

    private class SectionFilter(sections: Array<String>) :
        AnimeFilter.Select<String>("الأقسام", sections)

    private data class Section(val label: String, val path: String)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        SectionFilter(SECTIONS.map { it.label }.toTypedArray()),
    )

    companion object {
        private const val FALLBACK_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 12; K) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/142.0.0.0 Mobile Safari/537.36"
        private const val PREF_DOMAIN = "domain_override"
        private const val DEFAULT_DOMAIN = "https://www.tuktukcinemas.com"

        private val EPISODE_SUFFIX = Regex("""\s*(?:الحلقة|حلقة)\s*[0-9٠-٩]+.*$""")
        private val TRAILING_NOISE = Regex("""\s*(?:اون لاين|أون لاين|مشاهدة اون لاين)\s*$""")
        private val EPISODE_NUMBER = Regex("""(?:الحلقة|حلقة)\s*([0-9٠-٩]+)""")

        private val SECTIONS = listOf(
            Section("المضاف حديثًا", "recent"),
            Section("مسلسلات الأنميات", "category/anime/مسلسلات-الأنميات"),
            Section("أفلام أنمي", "category/anime/افلام-انمي"),
            Section("الأنمي", "category/anime"),
            Section("المسلسلات", "category/series"),
            Section("مسلسلات أجنبي", "category/series/مسلسلات-أجنبي"),
            Section("مسلسلات أسيوي", "category/series/مسلسلات-أسيوي"),
            Section("مسلسلات تركي", "category/series/مسلسلات-تركي"),
            Section("مسلسلات هندي", "category/مسلسلات-هندي"),
            Section("الأفلام", "category/movies"),
            Section("أفلام أجنبي", "category/movies/افلام-اجنبي"),
            Section("أفلام هندي", "category/movies/افلام-هندي"),
            Section("أفلام أسيوي", "category/movies/افلام-اسيوي"),
            Section("أفلام مدبلجة", "category/movies/افلام-مدبلجة"),
            Section("أفلام تركي", "category/افلام-تركي"),
            Section("برامج تلفزيونية", "category/برامج-تلفزيونية"),
        )
    }
}
