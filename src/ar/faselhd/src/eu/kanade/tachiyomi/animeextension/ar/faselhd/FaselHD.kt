package eu.kanade.tachiyomi.animeextension.ar.faselhd

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceResponse
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import kotlin.coroutines.resume

/**
 * FaselHD (Arabic) - movies, series, TV shows and anime.
 *
 * Lists and details are plain HTML from a WordPress theme. A watch page lists its servers in
 * `ul.tabs-ul li[onclick]`, each one pointing at `/video_player?player_token=...`. That player
 * page builds its m3u8 addresses inside an obfuscated inline script, so the addresses are read
 * from a WebView that runs the page, the same way the site's own browser does.
 */
class FaselHD : Source() {

    // The device's own WebView UA, untouched: any Cloudflare clearance is issued to this exact
    // agent and every request reuses it.
    private val userAgent: String by lazy {
        runCatching { WebSettings.getDefaultUserAgent(context) }.getOrDefault(FALLBACK_USER_AGENT)
    }

    override val name = "FaselHD"

    override val lang = "ar"

    override val baseUrl: String
        get() = preferences.getString(PREF_DOMAIN, DEFAULT_DOMAIN)
            ?.trim()
            ?.trimEnd('/')
            ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: DEFAULT_DOMAIN

    override val supportsLatest = true

    // The app's "open in WebView" button and its own requests take their headers from here.
    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", userAgent)
        .add("Referer", "$baseUrl/")

    // The app's own Cloudflare interceptor gives up after 30 s and loops on some mirrors, so this
    // source solves the check itself (see fetchClearance) with the plain client.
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

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_BLOCK_ADS
            title = "حظر الإعلانات والنوافذ المنبثقة"
            summary = "داخل متصفح الإضافة (WebView): يمنع الإعلانات وأي نافذة جديدة أو انتقال لموقع آخر"
            setDefaultValue(true)
        }.also(screen::addPreference)
    }

    private val blockAds: Boolean
        get() = preferences.getBoolean(PREF_BLOCK_ADS, true)

    private fun hostAllowed(host: String?): Boolean {
        val h = host?.lowercase() ?: return false
        val own = runCatching { baseUrl.toHttpUrl().host.removePrefix("www.") }.getOrDefault("faselhd.cc")
        return ALLOWED_HOSTS.any { h == it || h.endsWith(".$it") } || h == own || h.endsWith(".$own")
    }

    // =============================== Network ==============================

    private fun headers(referer: String? = null): Headers = Headers.Builder()
        .add("User-Agent", userAgent)
        .add("Accept-Language", "ar,en;q=0.9")
        .apply { referer?.let { add("Referer", it) } }
        .apply { clearance?.let { add("Cookie", it) } }
        .build()

    private fun isChallenge(response: Response): Boolean = response.code in intArrayOf(403, 429, 503)

    private suspend fun send(url: String, referer: String?): Response {
        suspend fun once(): Response =
            plainClient.get(url.toHttpUrl(), headers(referer), CacheControl.FORCE_NETWORK, false)
        var response = once()
        if (isChallenge(response)) {
            response.close()
            val fresh = fetchClearance(url)
            clearance = fresh
            response = once()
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

    /**
     * Loads the page in a WebView, lets the site's check run, and returns the page HTML once it
     * shows real content. Gives up after 40 seconds.
     */
    private suspend fun webViewHtml(pageUrl: String, needItems: Boolean = false): String? =
        suspendCancellableCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            handler.post {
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
                val block = blockAds
                webView.settings.setSupportMultipleWindows(false)
                webView.settings.javaScriptCanOpenWindowsAutomatically = false
                webView.webChromeClient = object : WebChromeClient() {
                    // A page asking for a new window or tab never gets one.
                    override fun onCreateWindow(
                        view: WebView?,
                        isDialog: Boolean,
                        isUserGesture: Boolean,
                        resultMsg: android.os.Message?,
                    ): Boolean = false
                }
                webView.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val target = request?.url ?: return false
                        // Redirects to other sites (ad pages) are dropped.
                        return block && request.isForMainFrame && !hostAllowed(target.host)
                    }

                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): WebResourceResponse? {
                        val host = request?.url?.host
                        return if (block && !hostAllowed(host)) {
                            WebResourceResponse("text/plain", "utf-8", java.io.ByteArrayInputStream(ByteArray(0)))
                        } else {
                            null
                        }
                    }
                }
                val cookieManager = CookieManager.getInstance()
                cookieManager.setAcceptCookie(true)
                cookieManager.setAcceptThirdPartyCookies(webView, true)
                val started = SystemClock.uptimeMillis()
                val deadline = started + 40_000
                val poll = object : Runnable {
                    override fun run() {
                        if (finished) return
                        webView.evaluateJavascript(
                            "(function(){return document.title+'\\u0001'+document.documentElement.outerHTML})()",
                        ) { raw ->
                            val text = runCatching {
                                Json.parseToJsonElement(raw).jsonPrimitive.content
                            }.getOrNull().orEmpty()
                            val title = text.substringBefore('\u0001')
                            val html = text.substringAfter('\u0001', "")
                            val blocked = title.contains("Just a moment", ignoreCase = true) ||
                                title.contains("Attention Required", ignoreCase = true) ||
                                title.contains("Access denied", ignoreCase = true) ||
                                title.startsWith("403")
                            if (!finished) {
                                when {
                                    !blocked && html.length > 4000 && html.contains("</body>") &&
                                        (!needItems || html.contains("postDiv") || html.contains("blockMovie")) -> finish(html)
                                    // A search with no hits is a real page without items: stop waiting.
                                    needItems && !blocked && html.length > 4000 && html.contains("</body>") &&
                                        SystemClock.uptimeMillis() > started + 15_000 -> finish(html)
                                    SystemClock.uptimeMillis() > deadline -> finish(null)
                                    else -> handler.postDelayed(this, 700)
                                }
                            }
                        }
                    }
                }
                cont.invokeOnCancellation { handler.post { finish(null) } }
                webView.loadUrl(pageUrl)
                handler.postDelayed(poll, 1500)
            }
        }

    private suspend fun getDoc(url: String, referer: String? = "$baseUrl/"): Document? {
        return try {
            val response = send(url, referer)
            if (!response.isSuccessful) {
                response.close()
                webViewHtml(url)?.let { Jsoup.parse(it, url) }
            } else {
                Jsoup.parse(response.body.string(), url)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun getDocStrict(url: String, referer: String? = "$baseUrl/"): Document {
        val doc = try {
            val response = send(url, referer)
            if (!response.isSuccessful) {
                val code = response.code
                response.close()
                // The plain client is still refused: load the page in the app's own browser
                // and read the HTML from it.
                val html = webViewHtml(url)
                    ?: throw Exception(
                        "FaselHD: the site answered HTTP $code. " +
                            "Try another domain in the extension settings.",
                    )
                Jsoup.parse(html, url)
            } else {
                Jsoup.parse(response.body.string(), url)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e.message?.startsWith("FaselHD:") == true) {
                throw e
            }
            throw Exception("FaselHD: could not load the site (${e.message ?: e.javaClass.simpleName})")
        }
        if (doc.title().contains("Just a moment", ignoreCase = true)) {
            throw Exception("FaselHD: Cloudflare check not solved. Open the source in WebView once and try again.")
        }
        return doc
    }

    /**
     * A list or search page. When the plain request comes back without any items (a check page
     * answered with HTTP 200), the page is read again through the WebView.
     */
    private suspend fun getListDoc(url: String): Document {
        val doc = getDocStrict(url)
        if (doc.select("div.postDiv, div.blockMovie").isNotEmpty()) return doc
        val html = webViewHtml(url, needItems = true) ?: return doc
        return Jsoup.parse(html, url)
    }

    private fun abs(path: String): String =
        if (path.startsWith("http")) path else baseUrl + "/" + path.trimStart('/')

    private fun pathOf(href: String): String = "/" + href.substringAfter("://").substringAfter("/")

    // =============================== Lists ================================

    private fun Document.toAnimesPage(page: Int): AnimesPage {
        val items = select("div.postDiv, div.blockMovie").mapNotNull { el ->
            val a = el.selectFirst("a[href]") ?: return@mapNotNull null
            val img = el.selectFirst("img")
            val title = el.selectFirst("div.h1, div.h5")?.text()?.trim()?.ifEmpty { null }
                ?: img?.attr("alt")?.trim()?.ifEmpty { null }
                ?: a.attr("title").trim().ifBlank { return@mapNotNull null }
            SAnime.create().apply {
                url = pathOf(a.absUrl("href").ifBlank { a.attr("href") })
                this.title = title
                thumbnail_url = img?.let { it.attr("data-src").ifBlank { it.attr("src") } }
                    ?.takeIf { it.startsWith("http") }
            }
        }.distinctBy { it.url }
        val hasNext = select("a[href*=\"/page/${page + 1}\"]").isNotEmpty()
        return AnimesPage(items, hasNext)
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage =
        getListDoc("$baseUrl/movies/page/$page").toAnimesPage(page)

    override suspend fun getLatestUpdates(page: Int): AnimesPage =
        getListDoc("$baseUrl/most_recent/page/$page").toAnimesPage(page)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val doc = if (query.isNotBlank()) {
            // The site's own search is /?s=<q> (page N: /page/N?s=<q>). The /search/<q> path
            // ignores the query and returns the latest additions.
            val searchUrl = baseUrl.toHttpUrl().newBuilder()
                .apply { if (page > 1) addPathSegments("page/$page") }
                .addQueryParameter("s", query.trim())
                .build()
                .toString()
            getListDoc(searchUrl)
        } else {
            val index = filters.filterIsInstance<SectionFilter>().firstOrNull()?.state ?: 0
            val section = SECTIONS.getOrNull(index)?.path ?: SECTIONS[0].path
            getListDoc("$baseUrl/$section/page/$page")
        }
        return doc.toAnimesPage(page)
    }

    // Local HTTP server so an episode can be opened in an external player.
    override fun createHttpServer(): HttpServer? = HttpServer()

    // =============================== Details ==============================

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val doc = getDocStrict(abs(anime.url))
        val info = doc.selectFirst("#singleList")?.text().orEmpty()
        val isMovie = "/movies/" in anime.url
        anime.apply {
            doc.selectFirst("h1")?.text()?.trim()?.ifEmpty { null }?.let { title = it }
            thumbnail_url = doc.selectFirst("div.posterImg img")
                ?.let { it.attr("data-src").ifBlank { it.attr("src") } }
                ?.takeIf { it.startsWith("http") }
                ?: thumbnail_url
            description = doc.selectFirst("div.singleDesc div.story")?.text()?.trim()?.ifEmpty { null }
                ?: doc.selectFirst("div.singleDesc")?.text()?.trim()?.ifEmpty { null }
                ?: description
            genre = doc.select("#singleList a[href*=genres]").joinToString(", ") { it.text().trim() }
                .ifBlank { null }
                ?: genre
            status = when {
                isMovie -> SAnime.COMPLETED
                info.contains("مكتمل") -> SAnime.COMPLETED
                info.contains("حالة المسلسل") -> SAnime.ONGOING
                else -> SAnime.UNKNOWN
            }
        }
        return anime
    }

    // =============================== Episodes =============================

    private fun Document.episodeLinks(): List<Element> =
        select("a[href*=episodes/]").filter { EPISODE_WORD.containsMatchIn(it.text()) }

    private fun episodeFrom(a: Element, season: Int?): SEpisode? {
        val href = a.absUrl("href").ifBlank { a.attr("href") }
        if (href.isBlank()) return null
        val label = a.text().trim()
        if (label.isEmpty()) return null
        val number = EPISODE_NUMBER.find(label)?.groupValues?.get(1)?.let(::toInt) ?: 0
        return SEpisode.create().apply {
            url = pathOf(href)
            episode_number = (if (season != null) season * 1000 + number else number).toFloat()
            name = if (season != null) "الموسم $season - $label" else label
        }
    }

    private fun Document.seasonUrls(): List<String> = select("div.seasonDiv[onclick]").mapNotNull { el ->
        URL_IN_JS.find(el.attr("onclick"))?.groupValues?.get(1)
    }.distinct()

    private fun Document.seasonNumber(): Int? {
        val div = selectFirst("div.seasonDiv.active") ?: return null
        return SEASON_LABEL.find(div.text())?.groupValues?.get(1)?.let(::toInt)
    }

    private fun toInt(raw: String): Int? = raw
        .map { if (it in '٠'..'٩') ('0' + (it - '٠')) else it }
        .joinToString("")
        .toIntOrNull()

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val url = abs(anime.url)
        val doc = getDocStrict(url)
        val episodes = mutableListOf<SEpisode>()

        fun addFrom(document: Document, season: Int?) {
            document.episodeLinks().mapNotNullTo(episodes) { episodeFrom(it, season) }
        }

        addFrom(doc, doc.seasonNumber())
        for (seasonUrl in doc.seasonUrls()) {
            if (seasonUrl == url) continue
            val seasonDoc = getDoc(seasonUrl) ?: continue
            addFrom(seasonDoc, seasonDoc.seasonNumber())
        }

        if (episodes.isEmpty() && doc.select("ul.tabs-ul li").isNotEmpty()) {
            // Movie page: one watch entry pointing at the page itself.
            episodes += SEpisode.create().apply {
                this.url = pathOf(url)
                name = "مشاهدة"
                episode_number = 1f
            }
        }

        return episodes.distinctBy { it.url }.sortedBy { it.episode_number }
    }

    // =============================== Videos ===============================

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val doc = getDocStrict(abs(episode.url))
        val servers = doc.select("ul.tabs-ul li").mapNotNull { li ->
            val url = URL_IN_JS.find(li.attr("onclick"))?.groupValues?.get(1)
                ?: return@mapNotNull null
            Hoster(url, li.text().trim().ifBlank { "سيرفر" })
        }.distinctBy { it.hosterUrl }
        if (servers.isEmpty()) {
            throw Exception("FaselHD: no servers found on the watch page")
        }
        return servers
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val urls = m3u8Urls(hoster.hosterUrl)
        if (urls.isEmpty()) {
            throw Exception("FaselHD: the player did not return a stream. Try another server.")
        }
        val videoHeaders = Headers.Builder()
            .add("User-Agent", userAgent)
            .add("Referer", "$baseUrl/")
            .build()

        val videos = mutableListOf<Video>()
        val master = urls.firstOrNull { it.contains("master.m3u8") }
        if (master != null) {
            val playlist = runCatching {
                plainClient.get(master.toHttpUrl(), videoHeaders, CacheControl.FORCE_NETWORK, false)
                    .use { response -> if (response.isSuccessful) response.body.string() else "" }
            }.getOrDefault("")
            videos += parseMasterPlaylist(playlist, videoHeaders)
        }
        if (videos.isEmpty()) {
            urls.filter { !it.contains("master.m3u8") }.forEach { url ->
                val quality = QUALITY_HD.find(url)?.groupValues?.get(1)?.toIntOrNull()
                    ?: QUALITY_SD.find(url)?.groupValues?.get(1)?.toIntOrNull()
                    ?: return@forEach
                videos += Video(
                    videoUrl = url,
                    videoTitle = "FaselHD - ${quality}p",
                    resolution = quality,
                    headers = videoHeaders,
                )
            }
        }
        if (videos.isEmpty()) {
            throw Exception("FaselHD: the stream list is empty. Try another server.")
        }
        return videos.sortedByDescending { it.resolution ?: 0 }
    }

    private fun parseMasterPlaylist(playlist: String, videoHeaders: Headers): List<Video> {
        if (playlist.isBlank()) return emptyList()
        val videos = mutableListOf<Video>()
        var quality: Int? = null
        playlist.lineSequence().forEach { line ->
            val trimmed = line.trim()
            when {
                trimmed.startsWith("#EXT-X-STREAM-INF") ->
                    quality = RESOLUTION.find(trimmed)?.groupValues?.get(1)?.toIntOrNull()
                trimmed.startsWith("#") || trimmed.isEmpty() -> Unit
                trimmed.startsWith("http") -> {
                    val resolution = quality ?: return@forEach
                    videos += Video(
                        videoUrl = trimmed,
                        videoTitle = "FaselHD - ${resolution}p",
                        resolution = resolution,
                        headers = videoHeaders,
                    )
                }
            }
        }
        return videos
    }

    /**
     * The player page builds its stream addresses inside an obfuscated inline script, so they are
     * read from a WebView that runs the page like the site's own browser. Gives up after 30 s.
     */
    private suspend fun m3u8Urls(playerUrl: String): List<String> =
        suspendCancellableCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            handler.post {
                val webView = WebView(context)
                var finished = false
                fun finish(value: List<String>) {
                    if (finished) return
                    finished = true
                    handler.removeCallbacksAndMessages(null)
                    webView.stopLoading()
                    webView.destroy()
                    if (cont.isActive) cont.resume(value)
                }
                val playerHost = playerUrl.toHttpUrlOrNull()?.host
                webView.settings.javaScriptEnabled = true
                webView.settings.domStorageEnabled = true
                webView.settings.allowFileAccess = false
                webView.settings.allowContentAccess = false
                webView.settings.userAgentString = userAgent
                webView.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                        request.isForMainFrame && request.url.host != playerHost
                }
                val deadline = SystemClock.uptimeMillis() + 30_000
                val poll = object : Runnable {
                    override fun run() {
                        if (finished) return
                        webView.evaluateJavascript(READ_SOURCES_JS) { result ->
                            val text = runCatching {
                                json.parseToJsonElement(result).jsonPrimitive.contentOrNull
                            }.getOrNull().orEmpty()
                            val list = runCatching {
                                json.parseToJsonElement(text).jsonArray
                                    .mapNotNull { it.jsonPrimitive.contentOrNull }
                            }.getOrDefault(emptyList())
                            when {
                                list.isNotEmpty() -> finish(list)
                                SystemClock.uptimeMillis() > deadline -> finish(emptyList())
                                else -> handler.postDelayed(this, 700)
                            }
                        }
                    }
                }
                cont.invokeOnCancellation { handler.post { finish(emptyList()) } }
                webView.loadUrl(playerUrl, mapOf("Referer" to "$baseUrl/"))
                handler.postDelayed(poll, 1500)
            }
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
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/158.0.0.0 Mobile Safari/537.36"
        private const val PREF_DOMAIN = "domain_override"
        private const val PREF_BLOCK_ADS = "block_ads"
        private val ALLOWED_HOSTS = listOf(
            "faselhd.cc", "faselhdcdn.com", "cloudflare.com", "cloudflareinsights.com",
            "gstatic.com", "google.com", "googleapis.com", "recaptcha.net", "hcaptcha.com",
            "jsdelivr.net", "unpkg.com",
        )
        private const val DEFAULT_DOMAIN = "https://www.faselhd.cc"

        private val EPISODE_WORD = Regex("الحلقة")
        private val EPISODE_NUMBER = Regex("الحلقة\\s*([0-9٠-٩]+)")
        private val SEASON_LABEL = Regex("موسم\\s*([0-9٠-٩]+)")
        private val URL_IN_JS = Regex("'(https?://[^']+)'")
        private val YEAR = Regex("موعد الصدور\\s*:\\s*([0-9]{4})")
        private val RESOLUTION = Regex("RESOLUTION=\\d+x(\\d+)")
        private val QUALITY_HD = Regex("_hd(\\d+)b_")
        private val QUALITY_SD = Regex("_sd(\\d+)b_")

        private const val READ_SOURCES_JS =
            "(function(){try{var h=document.documentElement.outerHTML;" +
                "var m=h.match(/https?:\\/\\/[^\"'\\s<>\\\\]*\\.m3u8/g)||[];" +
                "return JSON.stringify(Array.from(new Set(m)))}catch(e){return '[]'}})()"

        private val SECTIONS = listOf(
            Section("المضاف حديثا", "most_recent"),
            Section("الأفلام", "movies"),
            Section("المسلسلات", "series"),
            Section("الأنمي", "anime"),
            Section("البرامج التلفزيونية", "tvshows"),
            Section("أحدث الحلقات", "episodes"),
            Section("الأفلام المدبلجة", "dubbed-movies"),
            Section("المسلسلات الآسيوية", "asian-series"),
            Section("أفلام الأنمي", "anime-movies"),
        )
    }
}
