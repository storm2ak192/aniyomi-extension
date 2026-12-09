package eu.kanade.tachiyomi.animeextension.ar.egydead

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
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
import okhttp3.OkHttpClient
import okhttp3.Response
import kotlin.coroutines.resume
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/**
 * EgyDead (Arabic) - movies and series.
 *
 * The site is a WordPress theme behind a Cloudflare managed challenge. Lists and details are plain
 * HTML. The watch page hides its server list behind a POST with form field View=1; that list points
 * at a MegaMax aggregator iframe whose mirror links load through its InertiaJS "streams" prop.
 * Stream resolution from the mirror hosts lives in EgyDeadExtractors.
 *
 * Requests go through the plain client first. As soon as the site answers with a challenge, every
 * page is read inside a WebView instead: the clearance belongs to the browser that earned it, so
 * the page that follows the check is read from that same WebView. The app's own Cloudflare
 * interceptor and EgyDead 17.9 both retried OkHttp with the clearance cookie and kept looping.
 */
class EgyDead : Source() {

    // The device's own WebView UA, untouched: the clearance is issued to this exact agent and the
    // hidden WebView below uses the same one (Anime3rb 17.10: a rewritten Chrome UA did not clear).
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

    // Local HTTP server so an episode can be opened in an external player.
    override fun createHttpServer(): HttpServer? = HttpServer()

    // The app's "open in WebView" button and its own requests take their headers from here. Without
    // this they carry the app's default desktop Firefox UA, which Cloudflare never accepts from a
    // Chromium WebView, so the check looped. Same device UA as every other request below.
    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", userAgent)
        .add("Referer", "$baseUrl/")

    private val plainClient: OkHttpClient by lazy {
        client.newBuilder().also { builder ->
            builder.interceptors().removeAll { it.javaClass.name.endsWith("CloudflareInterceptor") }
        }.build()
    }

    // Set once the site has answered with a Cloudflare challenge. From then on the plain client is
    // skipped: it cannot ride the clearance, and every retry costs a wasted request.
    @Volatile
    private var useWebView: Boolean = false

    // Time of the last WebView pass that did not get through the check. The next attempt waits a
    // minute, so pages fail fast with the manual hint instead of stalling again on every screen.
    @Volatile
    private var lastSolveFailure: Long = 0L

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

    // Cookies the app's WebView screen left for this site. The WebView path below shares the same
    // cookie store, so a check solved once by the user in the app keeps working here.
    private fun webViewCookies(url: String): String? =
        runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun headers(url: String, referer: String? = null): Headers = Headers.Builder()
        .add("User-Agent", userAgent)
        .add("Accept-Language", "ar,en;q=0.9")
        .apply { referer?.let { add("Referer", it) } }
        .apply { webViewCookies(url)?.let { add("Cookie", it) } }
        .build()

    private fun isChallenge(response: Response): Boolean =
        response.code in intArrayOf(403, 503) &&
            (response.header("Server").orEmpty().contains("cloudflare", ignoreCase = true) ||
                response.header("cf-mitigated") != null)

    private fun isChallengePage(html: String?): Boolean =
        html != null && ("Just a moment" in html || "window._cf_chl_opt" in html)

    private suspend fun send(url: String, referer: String?, body: FormBody? = null): Response =
        if (body == null) plainClient.get(url.toHttpUrl(), headers(url, referer), CacheControl.FORCE_NETWORK, false)
        else plainClient.post(url.toHttpUrl(), headers(url, referer), body, false)

    /**
     * Returns the page HTML: through the plain client while it works, and inside a hidden WebView
     * once the site has challenged it (or as soon as it does). Null means the page could not be
     * loaded at all.
     */
    private suspend fun loadPage(url: String, referer: String? = "$baseUrl/"): String? {
        if (!useWebView) {
            val challenged = try {
                val response = send(url, referer)
                val text = runCatching { response.body.string() }.getOrNull()
                if (response.isSuccessful && !isChallengePage(text)) {
                    return text
                }
                isChallenge(response) || isChallengePage(text)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                false
            }
            if (!challenged) return null
            useWebView = true
        }
        return fetchWithWebView(url, referer)
    }

    private suspend fun fetchWithWebView(
        url: String,
        referer: String?,
        form: Map<String, String>? = null,
    ): String? {
        if (SystemClock.uptimeMillis() - lastSolveFailure < SOLVE_RETRY_DELAY_MS) return null
        val html = fetchInWebView(url, referer, form)
        if (html == null) lastSolveFailure = SystemClock.uptimeMillis()
        return html
    }

    /**
     * Reads a page inside a hidden WebView. The site's Cloudflare check runs there like it does in
     * a browser, and the page that follows the check is read from the same WebView, so no clearance
     * is ever carried over to OkHttp. Gives up after [WEBVIEW_TIMEOUT_MS].
     */
    private suspend fun fetchInWebView(
        url: String,
        referer: String?,
        form: Map<String, String>? = null,
    ): String? = suspendCancellableCoroutine { cont ->
        val handler = Handler(Looper.getMainLooper())
        handler.post {
            val webView = runCatching { WebView(context) }.getOrNull()
            if (webView == null) {
                if (cont.isActive) cont.resume(null)
                return@post
            }

            var finished = false
            var submitted = false
            var phase = if (form == null) PHASE_PAGE else PHASE_CLEAR

            fun finish(value: String?) {
                if (finished) return
                finished = true
                handler.removeCallbacksAndMessages(null)
                runCatching { webView.stopLoading() }
                runCatching { webView.destroy() }
                if (cont.isActive) cont.resume(value)
            }

            val deadline = SystemClock.uptimeMillis() + WEBVIEW_TIMEOUT_MS

            fun readHtml(onHtml: (String?) -> Unit) {
                if (finished) return
                webView.evaluateJavascript(READ_HTML_JS) { result ->
                    val html = runCatching {
                        json.parseToJsonElement(result).jsonPrimitive.contentOrNull
                    }.getOrNull()
                    if (!finished) onHtml(html)
                }
            }

            // Waits for the page to stop being a challenge page, then hands over to onCleared.
            fun waitForPage(onCleared: () -> Unit) {
                readHtml { html ->
                    when {
                        finished -> Unit
                        html != null && !isChallengePage(html) -> onCleared()
                        SystemClock.uptimeMillis() > deadline -> finish(null)
                        else -> handler.postDelayed({ waitForPage(onCleared) }, POLL_INTERVAL_MS)
                    }
                }
            }

            // The page the WebView is on is the answer (challenge pages are still waited out).
            fun collectPage() {
                readHtml { html ->
                    when {
                        finished -> Unit
                        html != null && !isChallengePage(html) -> finish(html)
                        SystemClock.uptimeMillis() > deadline -> finish(null)
                        else -> handler.postDelayed({ collectPage() }, POLL_INTERVAL_MS)
                    }
                }
            }

            // One step of the load: wait out the check and submit the form, or read the page.
            fun step() {
                if (finished) return
                when (phase) {
                    PHASE_CLEAR -> waitForPage {
                        if (submitted) return@waitForPage
                        submitted = true
                        phase = PHASE_PAGE
                        webView.evaluateJavascript(submitFormJs(url, form.orEmpty()), null)
                    }
                    else -> collectPage()
                }
            }

            with(webView.settings) {
                javaScriptEnabled = true
                domStorageEnabled = true
                userAgentString = userAgent
                allowFileAccess = false
                allowContentAccess = false
            }
            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(webView, true)

            webView.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, pageUrl: String) = step()
            }

            cont.invokeOnCancellation { handler.post { finish(null) } }

            if (form == null) {
                val extraHeaders: Map<String, String> = if (referer != null) {
                    mapOf("Referer" to referer)
                } else {
                    emptyMap()
                }
                webView.loadUrl(url, extraHeaders)
            } else {
                // The watch page only answers its POST from the site's own origin, so the home
                // page is loaded first and the form is submitted from it.
                webView.loadUrl("$baseUrl/")
            }

            // onPageFinished is not guaranteed (a hung load or a page that keeps its own
            // navigation), so the load is also stepped on a timer until the deadline.
            handler.postDelayed({ step() }, FIRST_POLL_MS)
        }
    }

    private fun submitFormJs(url: String, form: Map<String, String>): String {
        val fields = form.entries.joinToString("") { (name, value) ->
            "f.appendChild(Object.assign(document.createElement('input')," +
                "{type:'hidden',name:'${escapeJs(name)}',value:'${escapeJs(value)}'}));"
        }
        return "(function(){try{var f=document.createElement('form');f.method='POST';" +
            "f.action='${escapeJs(url)}';$fields" +
            "(document.body||document.documentElement).appendChild(f);f.submit();}catch(e){}})()"
    }

    private fun escapeJs(value: String): String =
        value.replace("\\", "\\\\").replace("'", "\\'")

    private suspend fun getDoc(url: String, referer: String? = "$baseUrl/"): Document? =
        loadPage(url, referer)?.let { Jsoup.parse(it, url) }

    // Like getDoc but reports why a page failed instead of silently returning an empty list.
    private suspend fun getDocStrict(url: String, referer: String? = "$baseUrl/"): Document =
        loadPage(url, referer)?.let { Jsoup.parse(it, url) }
            ?: throw Exception("EgyDead: تعذر تحميل الصفحة. لو الموقع بيطلب تحقق Cloudflare: $MANUAL_HINT")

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

    // The watch page answers its server list only to a POST with View=1. While the plain client
    // works that POST is sent directly; once the site challenges, the same form is submitted
    // inside the WebView, from the site's own origin.
    private suspend fun watchPage(watchUrl: String): String? {
        if (!useWebView) {
            try {
                val body = FormBody.Builder().add("View", "1").build()
                val response = send(watchUrl, "$baseUrl/", body)
                val text = runCatching { response.body.string() }.getOrNull()
                if (response.isSuccessful && !isChallengePage(text)) return text
                if (!isChallenge(response) && !isChallengePage(text)) return null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                return null
            }
            useWebView = true
        }
        return fetchWithWebView(watchUrl, "$baseUrl/", form = mapOf("View" to "1"))
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val watchUrl = abs(episode.url)
        val bodyText = watchPage(watchUrl)
            ?: throw Exception("EgyDead: تعذر فتح صفحة المشاهدة. لو الموقع بيطلب تحقق Cloudflare: $MANUAL_HINT")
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

        private const val PHASE_PAGE = 0
        private const val PHASE_CLEAR = 1
        private const val WEBVIEW_TIMEOUT_MS = 45_000L
        private const val SOLVE_RETRY_DELAY_MS = 60_000L
        private const val FIRST_POLL_MS = 3_000L
        private const val POLL_INTERVAL_MS = 800L

        private const val MANUAL_HINT =
            "افتح المصدر من شاشة المصادر، اضغط ⋮، اختر «فتح في WebView»، عدّي التحقق، وارجع واضغط تحديث."

        private const val READ_HTML_JS =
            "(function(){try{return document.documentElement.outerHTML}catch(e){return ''}})()"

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
