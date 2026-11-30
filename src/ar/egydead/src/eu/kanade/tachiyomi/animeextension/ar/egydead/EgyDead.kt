package eu.kanade.tachiyomi.animeextension.ar.egydead

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import extensions.utils.Source
import extensions.utils.get
import extensions.utils.post
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Response
import kotlin.coroutines.resume
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/**
 * EgyDead (Arabic) - movies and series.
 *
 * The site is a WordPress theme. Lists and details are plain HTML. The watch page hides
 * its server list behind a POST with form field View=1; that list points at a MegaMax
 * aggregator iframe whose mirror links load through its InertiaJS "streams" prop.
 * Stream resolution from the mirror hosts lives in EgyDeadExtractors.
 */
class EgyDead : Source() {

    // The device's own WebView UA, untouched: the clearance is issued to this exact agent and
    // every request reuses it. A rewritten Chrome-style UA did not clear the check (Anime3rb 17.10).
    private val userAgent: String by lazy {
        runCatching { WebSettings.getDefaultUserAgent(context) }.getOrDefault(FALLBACK_USER_AGENT)
    }

    override val name = "EgyDead"

    override val lang = "ar"

    override val baseUrl: String
        get() = preferences.getString(PREF_DOMAIN, DEFAULT_DOMAIN)
            ?.trim()
            ?.trimEnd('/')
            ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: DEFAULT_DOMAIN

    override val supportsLatest = true

    // The app's "open in WebView" button and its own requests take their headers from here. Without
    // this they carry the app's default desktop Firefox UA, which Cloudflare never accepts from a
    // Chromium WebView, so the check looped. Same device UA as every other request below.
    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", userAgent)
        .add("Referer", "$baseUrl/")

    // The app's own Cloudflare interceptor only looks when a page finishes loading and gives up
    // after 30 s, which loops on this site. This source solves the check itself (see
    // fetchClearance), so it uses the app client without that interceptor.
    private val plainClient: OkHttpClient by lazy {
        client.newBuilder().also { builder ->
            builder.interceptors().removeAll { it.javaClass.name.endsWith("CloudflareInterceptor") }
        }.build()
    }

    @Volatile
    private var clearance: String? = null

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

    private fun headers(referer: String? = null): Headers = Headers.Builder()
        .add("User-Agent", userAgent)
        .add("Accept-Language", "ar,en;q=0.9")
        .apply { referer?.let { add("Referer", it) } }
        .apply { clearance?.let { add("Cookie", it) } }
        .build()

    private fun isChallenge(response: Response): Boolean =
        response.code in intArrayOf(403, 503) &&
            (response.header("Server").orEmpty().contains("cloudflare", ignoreCase = true) ||
                response.header("cf-mitigated") != null)

    // GET or POST through the plain client; on a Cloudflare challenge, solve it in a WebView
    // (the page's own check, same user agent) and retry once with the clearance cookie.
    private suspend fun send(url: String, referer: String?, body: FormBody? = null): Response {
        suspend fun once(): Response =
            if (body == null) plainClient.get(url.toHttpUrl(), headers(referer), CacheControl.FORCE_NETWORK, false)
            else plainClient.post(url.toHttpUrl(), headers(referer), body, false)
        var response = once()
        if (isChallenge(response)) {
            response.close()
            val fresh = fetchClearance(url)
            if (fresh != null) {
                clearance = fresh
                response = once()
            } else {
                clearance = null
                response = once()
            }
        }
        return response
    }

    private suspend fun fetchClearance(pageUrl: String): String? =
        suspendCancellableCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            handler.post {
                clearStaleCookies(pageUrl)
                val webView = WebView(context)
                var finished = false
                fun finish(value: String?) {
                    if (finished) return
                    finished = true
                    handler.removeCallbacksAndMessages(null)
                    webView.stopLoading()
                    webView.destroy()
                    if (cont.isActive) cont.resume(value)
                }
                webView.settings.javaScriptEnabled = true
                webView.settings.domStorageEnabled = true
                webView.settings.userAgentString = userAgent
                val cookieManager = CookieManager.getInstance()
                cookieManager.setAcceptCookie(true)
                cookieManager.setAcceptThirdPartyCookies(webView, true)
                val deadline = SystemClock.uptimeMillis() + 30_000
                val poll = object : Runnable {
                    override fun run() {
                        if (finished) return
                        val cookies = cookieManager.getCookie(pageUrl)
                        when {
                            cookies != null && cookies.contains("cf_clearance=") -> finish(cookies)
                            SystemClock.uptimeMillis() > deadline -> finish(null)
                            else -> handler.postDelayed(this, 500)
                        }
                    }
                }
                cont.invokeOnCancellation { handler.post { finish(null) } }
                webView.loadUrl(pageUrl)
                handler.postDelayed(poll, 800)
            }
        }

    // A clearance issued for another user agent keeps the check looping, so old cookies go first.
    private fun clearStaleCookies(pageUrl: String) {
        val domain = pageUrl.toHttpUrlOrNull()?.host ?: return
        val cookieManager = CookieManager.getInstance()
        listOf("https://$domain", "https://www.$domain").forEach { url ->
            cookieManager.getCookie(url)?.split(";")?.forEach { cookieStr ->
                val name = cookieStr.substringBefore("=").trim()
                if (name.isNotEmpty()) {
                    cookieManager.setCookie(url, "$name=; Max-Age=0; path=/")
                    cookieManager.setCookie(url, "$name=; Max-Age=0; path=/; domain=.$domain")
                }
            }
        }
        cookieManager.flush()
    }

    private suspend fun getDoc(url: String, referer: String? = "$baseUrl/"): Document? = try {
        val response = send(url, referer)
        if (!response.isSuccessful) return null
        Jsoup.parse(response.body.string(), url)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    // Like getDoc but reports why a page failed (network error, HTTP error or an unsolved
    // Cloudflare challenge) instead of silently returning an empty list.
    private suspend fun getDocStrict(url: String, referer: String? = "$baseUrl/"): Document {
        val doc = try {
            val response = send(url, referer)
            if (!response.isSuccessful) {
                throw Exception("EgyDead: the site answered HTTP ${response.code} (Cloudflare check or blocked). Open the source in WebView once, or set the site domain in the extension settings.")
            }
            Jsoup.parse(response.body.string(), url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw if (e.message?.startsWith("EgyDead:") == true) e else Exception("EgyDead: could not load the site (${e.message ?: e.javaClass.simpleName})")
        }
        if (doc.title().contains("Just a moment", ignoreCase = true)) {
            throw Exception("EgyDead: Cloudflare check not solved. Open the source in WebView once and try again.")
        }
        return doc
    }

    private fun abs(path: String): String = if (path.startsWith("http")) path else baseUrl + "/" + path.trimStart('/')

    private fun pathOf(href: String): String = "/" + href.substringAfter("://").substringAfter("/")

    // =============================== Lists ================================

    private fun Document.toAnimesPage(selector: String): AnimesPage {
        val items = select(selector).mapNotNull { el ->
            val a = el.selectFirst("a[href]") ?: return@mapNotNull null
            val title = el.selectFirst("h1.BottomTitle")?.text()?.trim()
                ?.ifEmpty { null } ?: a.attr("title").ifBlank { a.text() }.trim()
            if (title.isEmpty()) return@mapNotNull null
            SAnime.create().apply {
                url = pathOf(a.absUrl("href").ifBlank { a.attr("href") })
                this.title = title
                thumbnail_url = el.selectFirst("img")?.let {
                    it.attr("src").ifBlank { it.attr("data-src") }
                }?.takeIf { src -> src.startsWith("http") }
            }
        }.distinctBy { it.url }
        val hasNext = select("div.pagination a.next, ul.page-numbers a.next, a:contains(›)").isNotEmpty()
        return AnimesPage(items, hasNext)
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val doc = getDocStrict(baseUrl)
        return doc.toAnimesPage("div.pin-posts-list li.movieItem")
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val doc = getDocStrict("$baseUrl/?page=$page/")
        return doc.toAnimesPage("section.main-section li.movieItem")
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) {
            val doc = getDocStrict("$baseUrl/page/$page/?s=$query")
            return doc.toAnimesPage("li.movieItem")
        }
        val category = filters.filterIsInstance<CategoryFilter>().firstOrNull()
            ?.takeIf { it.state > 0 }
            ?.let { CATEGORIES[it.state].path }
        if (category == null) return getLatestUpdates(page)
        val doc = getDocStrict("$baseUrl/$category?page=$page/")
        return doc.toAnimesPage("li.movieItem")
    }

    // =============================== Details ==============================

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val doc = getDoc(abs(anime.url)) ?: return anime
        return anime.apply {
            doc.selectFirst("div.infoBox div.singleTitle")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() }?.let { title = it }
            thumbnail_url = doc.selectFirst("div.single-thumbnail img")?.attr("src")
                ?.takeIf { it.startsWith("http") } ?: thumbnail_url
            author = doc.select("div.LeftBox li:contains(البلد) a").text().ifBlank { null } ?: author
            genre = doc.select("div.LeftBox li:contains(النوع) a, div.LeftBox li:contains(القسم) a, div.LeftBox li:contains(السنه) a")
                .joinToString(", ") { it.text() }.ifBlank { null } ?: genre
            description = doc.selectFirst("div.infoBox div.extra-content p")?.text()?.trim()
                ?.ifEmpty { null } ?: description
            status = if (title.contains("فيلم") || title.contains("كامل")) SAnime.COMPLETED else SAnime.UNKNOWN
        }
    }

    // =============================== Episodes =============================

    private fun episodeFromA(a: org.jsoup.nodes.Element, seasonPrefix: String = ""): SEpisode? {
        val href = a.absUrl("href").ifBlank { a.attr("href") }
        if (href.isBlank()) return null
        val name = a.text().trim().ifBlank { a.attr("title").trim() }
        if (name.isEmpty()) return null
        return SEpisode.create().apply {
            url = pathOf(href)
            this.name = if (seasonPrefix.isNotEmpty()) "$seasonPrefix $name" else name
            episode_number = name.filter { it.isDigit() }.toFloatOrNull() ?: 0f
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val url = abs(anime.url)
        val episodes = mutableListOf<SEpisode>()

        suspend fun episodesFromSeason(seasonUrl: String, prefix: String = "") {
            val doc = getDoc(seasonUrl) ?: return
            doc.select("div.EpsList li a").mapNotNullTo(episodes) { episodeFromA(it, prefix) }
        }

        when {
            "/episode/" in url -> {
                // Episode page: jump to its season page from the breadcrumbs.
                val doc = getDoc(url)
                // The breadcrumb also has a bare ".../season/" category link; only a link
                // with a slug after /season/ is the real season page.
                val season = doc?.select("a[href*='/season/']").orEmpty()
                    .map { it.absUrl("href").ifBlank { it.attr("href") } }
                    .firstOrNull { it.substringAfter("/season/").trim('/').isNotEmpty() }
                if (season != null) {
                    episodesFromSeason(season)
                } else {
                    episodes += SEpisode.create().apply {
                        this.url = pathOf(url)
                        name = "مشاهدة"
                        episode_number = 0f
                    }
                }
            }
            "/season/" in url -> episodesFromSeason(url)
            "/serie/" in url -> {
                val doc = getDoc(url)
                val seasons = doc?.select("div.seasons-list li.movieItem a").orEmpty()
                    .mapNotNull { it.absUrl("href").ifBlank { it.attr("href") }.ifBlank { null } }
                    .filter { "/season/" in it }
                    .distinct()
                for (seasonUrl in seasons) {
                    val seasonName = getDoc(seasonUrl)
                        ?.selectFirst("div.infoBox div.singleTitle")?.text()
                        ?.substringAfter("الموسم")?.trim().orEmpty()
                    val prefix = if (seasonName.isNotEmpty()) "الموسم $seasonName" else ""
                    episodesFromSeason(seasonUrl, prefix)
                }
                if (episodes.isEmpty()) episodesFromSeason(url)
            }
            "/assembly" in url -> {
                // Movie collection: each entry is a movie with its own watch page.
                val doc = getDoc(url)
                doc?.select("div.salery-list li.movieItem a, li.movieItem a").orEmpty()
                    .mapNotNullTo(episodes) { episodeFromA(it) }
            }
            else -> {
                // Movie: one watch entry pointing at the page itself.
                episodes += SEpisode.create().apply {
                    this.url = pathOf(url)
                    name = "مشاهدة"
                    episode_number = 1f
                }
            }
        }

        return episodes.distinctBy { it.url }.sortedBy { it.episode_number }
    }

    // =============================== Videos ===============================

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val watchUrl = abs(episode.url)
        val body = FormBody.Builder().add("View", "1").build()
        // Let network errors (including the app's Cloudflare bypass failure) propagate so the
        // app shows the real cause instead of a silent "no available video".
        val response = send(watchUrl, "$baseUrl/", body)
        val bodyText = response.body.string()
        if (!response.isSuccessful) {
            throw Exception("EgyDead: watch page answered HTTP ${response.code}")
        }
        val doc = Jsoup.parse(bodyText, watchUrl)
        val hosters = doc.select("ul.serversList li").mapNotNull { li ->
            val link = li.attr("data-link").ifBlank {
                li.selectFirst("[data-link]")?.attr("data-link")
            }.orEmpty()
            if (link.isBlank()) return@mapNotNull null
            val label = li.text().trim().ifBlank { "server" }
            Hoster(link, label)
        }.distinctBy { it.hosterUrl }
        if (hosters.isEmpty()) {
            throw Exception("EgyDead: no servers found on the watch page")
        }
        return hosters
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> =
        EgyDeadExtractors.videosFromHoster(client, hoster, "$baseUrl/", userAgent, json)

    // =============================== Filters ==============================

    private class CategoryFilter(categories: Array<String>) : AnimeFilter.Select<String>("الأقسام", categories)

    private data class Category(val label: String, val path: String)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        CategoryFilter(CATEGORIES.map { it.label }.toTypedArray()),
    )

    companion object {
        private const val FALLBACK_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.0.0 Mobile Safari/537.36"
        private const val PREF_DOMAIN = "domain_override"
        private const val DEFAULT_DOMAIN = "https://tv11.egydead.live"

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
