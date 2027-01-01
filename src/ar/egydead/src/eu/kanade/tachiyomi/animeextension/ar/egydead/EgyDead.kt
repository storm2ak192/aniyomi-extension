package eu.kanade.tachiyomi.animeextension.ar.egydead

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
import extensions.utils.post
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import extensions.utils.FileSize

/**
 * EgyDead (Arabic) - movies, series and anime, subtitled and dubbed.
 *
 * Written from scratch on the site's current theme (tv10.egydead.live). Lists and titles are plain
 * WordPress HTML. A watch page prints its servers only when asked for the watch view: the episode
 * pages answer `?view=watch`, every other title answers a POST with `View=1`. Each server points at
 * a MegaMax iframe whose per-quality mirror list is an InertiaJS "streams" partial.
 *
 * Cloudflare: the site sits behind a managed challenge, and an in-extension WebView looped on it.
 * This source runs no browser of its own. Every request reuses the cookies the app's own WebView
 * screen left for the site (the "open in WebView" button), with the device's own user agent, which
 * is the setup that works for FaselHD. When a page still comes back as a challenge, the error tells
 * the user to pass the check once in the app's WebView and refresh.
 */
class EgyDead : Source() {

    private val userAgent: String by lazy {
        runCatching { WebSettings.getDefaultUserAgent(context) }.getOrDefault(FALLBACK_USER_AGENT)
    }

    override val name = "EgyDead"

    override val lang = "ar"

    override val baseUrl: String
        get() = preferences.getString(PREF_DOMAIN, null)
            ?.trim()
            ?.trimEnd('/')
            ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: DEFAULT_DOMAIN

    override val supportsLatest = true

    // Local HTTP server, so an episode can be handed to an external player.
    override fun createHttpServer(): HttpServer? = HttpServer()

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", userAgent)
        .add("Referer", "$baseUrl/")

    // The app's own Cloudflare interceptor retries with a clearance cookie and loops on this site,
    // so pages are read with a plain client that reuses the WebView cookies instead.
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
                if (!ok) displayToast("النطاق غير صالح")
                ok
            }
        }.also(screen::addPreference)
    }

    // =============================== Network ==============================

    private fun webViewCookies(url: String): String? =
        runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun headersFor(url: String, referer: String?): Headers = Headers.Builder()
        .add("User-Agent", userAgent)
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .add("Accept-Language", "ar,en;q=0.9")
        .apply { referer?.let { add("Referer", it) } }
        .apply { webViewCookies(url)?.let { add("Cookie", it) } }
        .build()

    private suspend fun send(url: String, referer: String?, body: FormBody? = null): Response =
        if (body == null) {
            plainClient.get(url.toHttpUrl(), headersFor(url, referer), CacheControl.FORCE_NETWORK, false)
        } else {
            plainClient.post(url.toHttpUrl(), headersFor(url, referer), body, false)
        }

    private fun isChallenge(response: Response): Boolean =
        response.code in intArrayOf(403, 503) &&
            (response.header("Server").orEmpty().contains("cloudflare", ignoreCase = true) ||
                response.header("cf-mitigated") != null)

    /**
     * A page's HTML. Fails with a message the user can act on: a challenge means the app's WebView
     * has to pass it once, and anything else reports the HTTP code.
     */
    private suspend fun fetchPage(url: String, referer: String? = "$baseUrl/"): String {
        val response = try {
            send(url, referer)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw Exception("EgyDead: تعذر الوصول للموقع (${e.message ?: e.javaClass.simpleName})")
        }
        val html = runCatching { response.body.string() }.getOrNull()
        if (isChallenge(response) || EgyDeadParsing.isChallengePage(html)) {
            response.close()
            throw Exception("EgyDead: الموقع طلب تحقق Cloudflare. $WEBVIEW_HINT")
        }
        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            throw Exception("EgyDead: الموقع رد بـ HTTP $code. $WEBVIEW_HINT")
        }
        return html.orEmpty()
    }

    private suspend fun doc(url: String, referer: String? = "$baseUrl/"): Document =
        Jsoup.parse(fetchPage(url, referer), url)

    private fun abs(path: String): String =
        if (path.startsWith("http")) path else baseUrl + "/" + path.trimStart('/')

    private fun toAnimesPage(pageNumber: Int, html: String): AnimesPage {
        val items = EgyDeadParsing.parseList(html, baseUrl).map { item ->
            SAnime.create().apply {
                url = item.url
                title = item.title
                thumbnail_url = item.thumbnail
            }
        }
        return AnimesPage(items, EgyDeadParsing.hasNextPage(html, pageNumber, baseUrl))
    }

    // =============================== Lists ================================

    override suspend fun getPopularAnime(page: Int): AnimesPage =
        toAnimesPage(page, fetchPage(listUrl(page)))

    override suspend fun getLatestUpdates(page: Int): AnimesPage =
        toAnimesPage(page, fetchPage(listUrl(page)))

    private fun listUrl(page: Int): String = if (page <= 1) "$baseUrl/" else "$baseUrl/page/$page/"

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val trimmed = query.trim()
        if (trimmed.isNotEmpty()) {
            val url = baseUrl.toHttpUrl().newBuilder()
                .apply { if (page > 1) addPathSegments("page/$page") }
                .addQueryParameter("s", trimmed)
                .build()
                .toString()
            return toAnimesPage(page, fetchPage(url))
        }
        val index = filters.filterIsInstance<CategoryFilter>().firstOrNull()?.state ?: 0
        val path = CATEGORIES.getOrNull(index)?.path.orEmpty()
        if (path.isEmpty()) return getLatestUpdates(page)
        val url = if (page <= 1) "$baseUrl/$path" else "$baseUrl/${path.trimEnd('/')}/page/$page/"
        return toAnimesPage(page, fetchPage(url))
    }

    // =============================== Details ==============================

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val url = abs(anime.url)
        val isMovie = isMoviePath(anime.url)
        val details = EgyDeadParsing.parseDetails(fetchPage(url), url, isMovie)
        return anime.apply {
            details.title?.let { title = it }
            details.thumbnail?.let { thumbnail_url = it }
            details.description?.let { description = it }
            details.genre?.let { genre = it }
            details.author?.let { author = it }
            status = when {
                isMovie -> SAnime.COMPLETED
                details.ongoing -> SAnime.ONGOING
                else -> SAnime.COMPLETED
            }
        }
    }

    private fun isMoviePath(path: String): Boolean = MOVIE_SECTIONS.none { it in path }

    // =============================== Episodes =============================

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val path = anime.url
        val url = abs(path)
        val episodes = mutableListOf<SEpisode>()

        fun add(entries: List<EgyDeadParsing.EpisodeEntry>) {
            entries.mapNotNullTo(episodes) { entry ->
                val number = entry.number ?: 0
                val season = entry.season
                SEpisode.create().apply {
                    this.url = entry.url
                    name = entry.name
                    episode_number = if (season != null) (season * 1000 + number).toFloat() else number.toFloat()
                }
            }
        }

        when {
            "/episode/" in path -> {
                // An episode page: its season page holds the whole season.
                val html = fetchPage(url)
                val seasonPath = EgyDeadParsing.seasonLinkOfEpisode(html, url)
                if (seasonPath != null) {
                    val seasonUrl = abs(seasonPath)
                    val season = EgyDeadParsing.seasonNumber(seasonPath)
                    add(EgyDeadParsing.parseEpisodes(fetchPage(seasonUrl), seasonUrl, season))
                }
                if (episodes.isEmpty()) {
                    episodes += SEpisode.create().apply {
                        this.url = path
                        name = "مشاهدة"
                        episode_number = 0f
                    }
                }
            }
            "/season/" in path -> {
                val season = EgyDeadParsing.seasonNumber(path)
                add(EgyDeadParsing.parseEpisodes(fetchPage(url), url, season))
            }
            "/serie/" in path -> {
                val html = fetchPage(url)
                var seasons = EgyDeadParsing.parseSeasons(html, url)
                if (seasons.isEmpty()) {
                    EgyDeadParsing.seasonLinkOfEpisode(html, url)?.let { single ->
                        seasons = listOf(
                            EgyDeadParsing.Link(single, "", EgyDeadParsing.seasonNumber(single)),
                        )
                    }
                }
                for (season in seasons) {
                    val seasonUrl = abs(season.url)
                    runCatching {
                        add(EgyDeadParsing.parseEpisodes(fetchPage(seasonUrl), seasonUrl, season.season))
                    }
                }
                if (episodes.isEmpty()) add(EgyDeadParsing.parseEpisodes(html, url, null))
            }
            "/assembly/" in path -> {
                add(EgyDeadParsing.parseCollection(fetchPage(url), url))
            }
            else -> {
                // A single movie: one watch entry pointing at the title page itself.
                episodes += SEpisode.create().apply {
                    this.url = path
                    name = "مشاهدة"
                    episode_number = 1f
                }
            }
        }

        if (episodes.isEmpty()) {
            episodes += SEpisode.create().apply {
                this.url = path
                name = "مشاهدة"
                episode_number = 1f
            }
        }
        return episodes.distinctBy { it.url }.sortedBy { it.episode_number }
    }

    // =============================== Videos ===============================

    /**
     * The watch page's server list. Episode pages answer the watch view with a plain GET, every
     * other title answers a POST with `View=1`, so both are tried before giving up.
     */
    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val url = abs(episode.url)
        val viewUrl = url.toHttpUrl().newBuilder().addQueryParameter("view", "watch").build().toString()
        val fromWatchView = runCatching { EgyDeadParsing.parseServers(fetchPage(viewUrl), url) }.getOrDefault(emptyList())
        val servers = if (fromWatchView.isNotEmpty()) {
            fromWatchView
        } else {
            val body = FormBody.Builder().add("View", "1").build()
            val response = runCatching { send(url, "$baseUrl/", body) }.getOrNull()
            val html = response?.let { runCatching { it.body.string() }.getOrNull() }.orEmpty()
            EgyDeadParsing.parseServers(html, url)
        }
        if (servers.isEmpty()) {
            throw Exception("EgyDead: مفيش سيرفرات على صفحة المشاهدة. $WEBVIEW_HINT")
        }
        return servers.map { Hoster(it.url, it.label) }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val referer = "$baseUrl/"
        val videos = if (MEGAMAX_IFRAME in hoster.hosterUrl || "/mirror/" in hoster.hosterUrl) {
            megamaxVideos(hoster.hosterUrl, referer)
        } else {
            resolveMirror(hoster.hosterUrl, referer, hoster.hosterName)
        }
        if (videos.isEmpty()) {
            throw Exception("EgyDead: السيرفر ده مجابش أي جودة شغالة. جرّب سيرفر تاني.")
        }
        return videos.distinctBy { it.videoUrl }.sortedByDescending { it.resolution ?: 0 }
    }

    /**
     * MegaMax: the player page carries its qualities and mirrors as an InertiaJS partial. Each
     * quality is resolved through its mirrors in preference order, and the label keeps the driver
     * name, so the user sees which host each quality comes from.
     */
    private suspend fun megamaxVideos(iframeUrl: String, referer: String): List<Video> {
        val url = if ("/mirror/" in iframeUrl) iframeUrl.replace("/mirror/", "/iframe/") else iframeUrl
        val html = fetchPage(url, referer)
        val meta = EgyDeadParsing.parseMegamaxPage(html)
            ?: throw Exception("EgyDead: صفحة السيرفر اتغيرت. $WEBVIEW_HINT")
        val streams = streamsJson(url, meta, referer)
        val qualities = EgyDeadParsing.parseStreams(streams)
        if (qualities.isEmpty()) throw Exception("EgyDead: السيرفر مرجّعش أي جودة.")

        // The player waits on this list, so the whole sweep has a hard budget: whatever resolved
        // before it runs out is returned, instead of the user staring at a spinner per mirror.
        val videos = mutableListOf<Video>()
        withTimeoutOrNull(TOTAL_RESOLVE_TIMEOUT_MS) {
            var attempts = 0
            for (quality in qualities) {
                val label = quality.label.ifBlank { quality.height?.let { "${it}p" } ?: "جودة" }
                val mirrors = quality.mirrors.sortedBy { mirrorRank(it.driver) }
                var resolved = 0
                for (mirror in mirrors) {
                    if (resolved >= MAX_MIRRORS_PER_QUALITY || attempts >= MAX_RESOLVE_ATTEMPTS) break
                    attempts++
                    val found = withTimeoutOrNull(RESOLVE_TIMEOUT_MS) {
                        runCatching { resolveMirror(mirror.link, url, "$label • ${mirror.driver}") }
                            .getOrDefault(emptyList())
                    }.orEmpty()
                    if (found.isNotEmpty()) {
                        videos += found
                        resolved++
                    }
                }
                if (attempts >= MAX_RESOLVE_ATTEMPTS) break
            }
        }
        return videos
    }

    private suspend fun streamsJson(iframeUrl: String, meta: EgyDeadParsing.MegamaxPage, referer: String): String {
        val headers = headersFor(iframeUrl, referer).newBuilder()
            .add("X-Inertia", "true")
            .add("X-Inertia-Partial-Data", "streams")
            .add("X-Inertia-Partial-Component", meta.component)
            .add("X-Inertia-Version", meta.version)
            .add("X-Requested-With", "XMLHttpRequest")
            .add("Accept", "text/html, application/xhtml+xml")
            .build()
        val response = plainClient.get(iframeUrl.toHttpUrl(), headers, CacheControl.FORCE_NETWORK, false)
        val body = runCatching { response.body.string() }.getOrNull().orEmpty()
        if (!response.isSuccessful || !EgyDeadParsing.isJsonObject(body)) {
            response.close()
            throw Exception("EgyDead: السيرفر مش راجع قايمة الجودات (HTTP ${response.code}).")
        }
        return body
    }

    private fun mirrorRank(driver: String): Int {
        val index = DRIVER_ORDER.indexOf(driver.lowercase())
        return if (index >= 0) index else DRIVER_ORDER.size
    }

    /** One mirror host page, unpacked down to its m3u8/mp4 address. */
    private suspend fun resolveMirror(link: String, referer: String, label: String): List<Video> {
        if (link.isBlank()) return emptyList()
        val url = EgyDeadParsing.fixScheme(link)
        val host = runCatching { "https://" + url.toHttpUrl().host }.getOrDefault(baseUrl)
        val html = runCatching { fetchPage(url, host) }.getOrNull() ?: return emptyList()
        val stream = EgyDeadParsing.findStreamUrl(html) ?: return emptyList()
        val videoHeaders = Headers.Builder()
            .add("User-Agent", userAgent)
            .add("Referer", url)
            .add("Accept", "*/*")
            .build()
        // A direct file carries its own size; an HLS playlist has none, so it stays unlabelled.
        val size = FileSize.of(client, stream, videoHeaders)
        return listOf(
            Video(
                videoUrl = stream,
                videoTitle = FileSize.withSize(label.ifBlank { host }, size),
                resolution = EgyDeadParsing.heightOf(label, null),
                headers = videoHeaders,
            ),
        )
    }

    // =============================== Filters ==============================

    private class CategoryFilter(categories: Array<String>) :
        AnimeFilter.Select<String>("الأقسام", categories)

    private data class Category(val label: String, val path: String)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        CategoryFilter(CATEGORIES.map { it.label }.toTypedArray()),
    )

    companion object {
        private const val PREF_DOMAIN = "domain_override"
        private const val DEFAULT_DOMAIN = "https://tv10.egydead.live"

        private const val FALLBACK_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0.0.0 Mobile Safari/537.36"

        private const val WEBVIEW_HINT =
            "افتح المصدر من شاشة المصادر، اضغط ⋮، اختر «فتح في WebView»، عدّي التحقق، وارجع واضغط تحديث."

        private const val MEGAMAX_IFRAME = "/iframe/"
        private const val RESOLVE_TIMEOUT_MS = 8_000L
        private const val TOTAL_RESOLVE_TIMEOUT_MS = 25_000L
        private const val MAX_MIRRORS_PER_QUALITY = 2
        private const val MAX_RESOLVE_ATTEMPTS = 9

        // Hosts that answer with a plain page first; the rest are tried last.
        private val DRIVER_ORDER = listOf("streamruby", "mixdrop", "uqload", "voe", "doodstream", "streamhg")

        private val MOVIE_SECTIONS = listOf("/episode/", "/season/", "/serie/", "/assembly/")

        private val CATEGORIES = listOf(
            Category("اختر القسم", ""),
            Category("افلام اجنبي", "category/english-movies/"),
            Category("افلام اجنبية مدبلجة", "category/english-movies/english-movies-dubbed/"),
            Category("افلام اسيوية", "category/افلام-اسيوية/"),
            Category("افلام انمي", "category/افلام-انمي/"),
            Category("افلام تركية", "category/افلام-تركية/"),
            Category("افلام تركية مدبلجة", "category/افلام-تركية/افلام-تركية-مدبلجة/"),
            Category("افلام عربي", "category/افلام-عربي/"),
            Category("افلام مصرية", "category/افلام-عربي/افلام-مصرية/"),
            Category("افلام كرتون", "category/افلام-كرتون/"),
            Category("افلام هندية", "category/hindi-movies/"),
            Category("افلام وثائقية", "category/افلام-وثائقية/"),
            Category("سلاسل الافلام", "assembly/"),
            Category("مسلسلات اجنبي", "series-category/english-series/"),
            Category("مسلسلات اجنبي مدبلجة", "series-category/english-series-dubbed/"),
            Category("مسلسلات اسيوية", "series-category/asian-series/"),
            Category("مسلسلات انمي", "series-category/anime-series/"),
            Category("مسلسلات تركية", "series-category/turkish-series/"),
            Category("مسلسلات عربي", "series-category/arabic-series/"),
            Category("مسلسلات كرتون", "series-category/cartoon-series/"),
            Category("مسلسلات لاتينية", "series-category/latino-series/"),
            Category("مسلسلات هندية", "series-category/indian-series/"),
            Category("برامج تلفزيونية", "series-category/tv-shows/"),
        )
    }
}
