package eu.kanade.tachiyomi.animeextension.ar.tuktukcinema

import android.util.Base64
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.concurrent.TimeUnit
import extensions.utils.FileSize
import extensions.utils.parallelMap

/**
 * TukTukCinema (Arabic) - movies, series, anime and TV shows.
 *
 * The site is a WordPress theme ("tuktukcima"). Lists, details and episode pages are plain HTML.
 * Every episode and every film is a post; a series is the theme's `series` taxonomy, whose page
 * (`/series/<slug>/`) lists that series' episodes in `a.SeriesEpisodeCard`.
 *
 * Playback: the post page lists its player in `.watch--servers--list li[data-link]`, where the
 * value is the reversed base64 of a player address. That address is the theme's own player
 * (megatuktuk.top/iframe/<id>), and its real stream list - every quality and every host - comes
 * from an Inertia partial reload of the player page. Each host there is offered as a server, and
 * stream resolution from those embeds lives in TukTukExtractors.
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
    // Last transport failure, so a failed playback can name the step and the status code.
    private var lastError: String? = null

    private val plainClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .also { builder ->
                builder.interceptors().removeAll { it.javaClass.name.endsWith("CloudflareInterceptor") }
            }
            .build()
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
        val blocks = select(".Block--Item")
        // The site's search page no longer uses the .Block--Item cards its lists use: results are
        // plain links inside .tt-work-grid (name in <bdi>, section in <small>). Reading only
        // .Block--Item made every search parse to nothing, so the app said "no results" while the
        // site showed them. Lists still carry the old cards, so those stay first and the grid is
        // the fallback.
        val items = if (blocks.isNotEmpty()) {
            blocks.mapNotNull { el ->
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
            }
        } else {
            searchGridItems()
        }
        val hasNext = selectFirst("a.next.page-numbers") != null
        return AnimesPage(items.distinctBy { it.title }, hasNext)
    }

    // One search-result card: <a href="/series/..."><img><bdi>title</bdi><small>section</small></a>.
    // The section label must not end up in the title, so the text fallback reads the link without
    // its <small>.
    private fun Document.searchGridItems(): List<SAnime> =
        select(".tt-work-grid a[href]").mapNotNull { a ->
            val href = a.absUrl("href").ifBlank { a.attr("href") }
            if (href.isBlank() || TAXONOMY_PATH.containsMatchIn(href)) return@mapNotNull null
            val name = a.selectFirst("bdi")
            val img = a.selectFirst("img")
            if (name == null && img == null) return@mapNotNull null
            val rawTitle = name?.text()?.trim()?.ifEmpty { null }
                ?: a.attr("title").trim().ifEmpty { null }
                ?: a.clone().also { it.select("small").remove() }.text().trim().ifEmpty { null }
                ?: return@mapNotNull null
            SAnime.create().apply {
                url = pathOf(href)
                title = cleanTitle(rawTitle)
                thumbnail_url = img?.let { it.attr("data-src").ifBlank { it.attr("src") } }
                    ?.takeIf { it.startsWith("http") }
            }
        }

    // The site has no view counter, so the anime section stands in for "popular".
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val doc = getDocStrict(paged("category/anime-6", page))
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
        val parsed = doc.toAnimesPage()
        if (query.isBlank()) return parsed
        return AnimesPage(parsed.animes.withSeasons(), false)
    }

    // The site's search returns one entry per title, and that entry is the show page, whose
    // episode cards are one season's only: every season sits on a page of its own, slugged
    // `<show>-s01`, `-s02`, ... , and the show page links them all in a seasons switcher. Each
    // season is added as its own result, named after the show and the season number and opening
    // straight onto that season's episodes.
    private suspend fun List<SAnime>.withSeasons(): List<SAnime> = coroutineScope {
        mapIndexed { index, anime ->
            async {
                val expand = index < SEARCH_SEASON_EXPAND &&
                    pathOf(anime.url).startsWith("/series/") &&
                    !isSeasonPath(anime.url)
                if (!expand) return@async listOf(anime)
                val doc = runCatching { getDocStrict(abs(anime.url)) }.getOrNull()
                    ?: return@async listOf(anime)
                val base = anime.title
                val seasons = doc.seasonEntries()
                    .filter { pathOf(it.first) != pathOf(anime.url) }
                    .map { (href, label) ->
                        SAnime.create().apply {
                            url = pathOf(href)
                            title = "$base - $label"
                            thumbnail_url = anime.thumbnail_url
                        }
                    }
                    .distinctBy { it.url }
                // A show with no season switcher stays the single entry it was.
                if (seasons.isEmpty()) listOf(anime) else seasons
            }
        }.awaitAll().flatten().distinctBy { it.url }
    }

    // Every card of the seasons switcher, with the "الموسم N" label it carries. The theme keeps
    // the switcher in a hidden section, so it is read from the markup rather than the visible page.
    private fun Document.seasonEntries(): List<Pair<String, String>> {
        val cards = select("section.SeriesSeasons a[href], section.allseasonss a[href]").ifEmpty {
            select("a[href]").filter {
                val href = it.absUrl("href").ifBlank { it.attr("href") }
                href.isNotBlank() && isSeasonPath(href)
            }
        }
        return cards.mapNotNull { a ->
            val href = a.absUrl("href").ifBlank { a.attr("href") }
            if (href.isBlank()) return@mapNotNull null
            val label = SEASON_LABEL.find(a.text())?.value
                ?: SEASON_LABEL.find(a.selectFirst("img")?.attr("alt").orEmpty())?.value
                ?: return@mapNotNull null
            href to label.replace(Regex("\\s+"), " ").trim()
        }.distinctBy { pathOf(it.first) }
    }

    // =============================== Details ==============================

    // The breadcrumb lists the main series page first and its season pages after it; the main page
    // is the entry whose episodes the site shows.
    private fun Document.seriesHref(): String? {
        // The page prints schema.org JSON-LD in its source; partOfSeason / partOfSeries carry the
        // series addresses there, so they can be read without running any script.
        ldSeriesUrls(this).firstOrNull { it.isNotBlank() }?.let { return it }
        val links = select(".breadcrumb a[href*=\"/series/\"]")
            .mapNotNull { it.absUrl("href").ifBlank { it.attr("href") } }
            .filter { it.isNotBlank() }
            .distinct()
        return links.firstOrNull { !isSeasonPath(it) } ?: links.firstOrNull()
    }

    // A season page is slugged `-s01`, `-s02`, ... (`/series/dragons-race-to-the-edge-s02/`); the
    // Arabic form stays as a fallback for any mirror that spells the season out in the address.
    private fun isSeasonPath(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#')
        return SEASON_SLUG.containsMatchIn(path) ||
            path.contains("الموسم") || path.contains("%d8%a7%d9%84%d9%85%d9%88%d8%b3%d9%85")
    }

    private fun ldSeriesUrls(doc: Document): List<String> {
        var season: String? = null
        var series: String? = null
        for (script in doc.select("script[type=application/ld+json]")) {
            val root = runCatching { json.parseToJsonElement(script.data()) }.getOrNull() ?: continue
            walkLd(root) { obj ->
                if (season == null) {
                    (obj["partOfSeason"] as? JsonObject)?.stringOrNull("url")?.let { season = it }
                }
                if (series == null) {
                    (obj["partOfSeries"] as? JsonObject)?.stringOrNull("url")?.let { series = it }
                }
            }
        }
        return listOfNotNull(season, series)
    }

    private fun walkLd(element: JsonElement, visit: (JsonObject) -> Unit) {
        when (element) {
            is JsonObject -> {
                visit(element)
                element.values.forEach { walkLd(it, visit) }
            }
            is JsonArray -> element.forEach { walkLd(it, visit) }
            else -> Unit
        }
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        var doc = getDocStrict(abs(anime.url))
        // A listing entry points at the newest episode post; the series page is the real entry.
        // A season entry is the exception: its breadcrumb points back at the whole show, and
        // following it would swap this season's episodes for another one's.
        val series = if (isSeasonPath(anime.url)) null else doc.seriesHref()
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
        // Cards carry the number in the title ("... الحلقة 9 ..."); when it is missing, the link
        // itself ends with the number ("-e09/").
        val number = EPISODE_NUMBER.find(label)?.groupValues?.get(1)?.let(::toInt)
            ?: HREF_NUMBER.find(href)?.groupValues?.get(1)?.let(::toInt)
            ?: 0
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
        var doc = getDocStrict(abs(anime.url))
        var nodes = episodeNodes(doc)
        if (nodes.isEmpty() && !isSeasonPath(anime.url)) {
            // An entry opened from an episode page carries that page's address, and an episode
            // page lists no cards at all. The episode cards live on the series page its breadcrumb
            // names, so follow that once before giving up.
            val series = doc.seriesHref()
            if (series != null && pathOf(series) != pathOf(abs(anime.url))) {
                val seriesDoc = runCatching { getDocStrict(series) }.getOrNull()
                if (seriesDoc != null) {
                    val seriesNodes = episodeNodes(seriesDoc)
                    if (seriesNodes.isNotEmpty()) {
                        doc = seriesDoc
                        nodes = seriesNodes
                    }
                }
            }
        }
        val episodes = nodes
            .mapNotNull { episodeFrom(it) }
            .distinctBy { it.url }
            .sortedBy { it.episode_number }
            .toMutableList()
        if (episodes.isEmpty()) {
            // A film or a single post carries its own player on this page, so the page is the entry.
            // A series page with neither cards nor a player is a failure worth reporting, not a
            // made-up episode the reader cannot play.
            val hasPlayer = doc.selectFirst("li[data-link]") != null ||
                doc.selectFirst("a.watchAndDownlaod") != null
            if (!hasPlayer) throw Exception(noEpisodesMsg(abs(anime.url), doc))
            episodes += SEpisode.create().apply {
                url = pathOf(abs(anime.url))
                name = "مشاهدة"
                episode_number = 1f
            }
        }
        return episodes
    }

    private fun episodeNodes(doc: Document): List<Element> = doc.select(".allepcont a[href]")
        .ifEmpty { doc.select("a.SeriesEpisodeCard[href]") }
        .ifEmpty { doc.select(".SeriesEpisodesGrid a[href]") }

    private fun noEpisodesMsg(url: String, doc: Document): String {
        val cards = doc.select("a.SeriesEpisodeCard[href]").size
        val servers = doc.select("li[data-link]").size
        val title = doc.title().take(70)
        return "TukTukCinema: الصفحة مافيهاش حلقات ($url | كروت: $cards | سيرفرات: $servers | $title). " +
            "أول 200 حرف من الصفحة: ${doc.outerHtml().take(200)} "
    }

    // =============================== Videos ===============================

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val pageDoc = getDocStrict(abs(episode.url))
        val servers = linkedMapOf<String, String>()
        collectServers(pageDoc, servers)
        if (servers.isEmpty()) {
            // Older theme: the post page links to a separate /watch/ page that carries the list.
            val watchHref = pageDoc.selectFirst("a.watchAndDownlaod")
                ?.let { it.absUrl("href").ifBlank { it.attr("href") } }
                ?.takeIf { it.isNotBlank() }
            if (watchHref != null) {
                runCatching { getDocStrict(watchHref, abs(episode.url)) }
                    .getOrNull()?.let { collectServers(it, servers) }
            }
        }
        if (servers.isEmpty()) {
            // An older entry cached a whole series page as one "episode": use its newest episode.
            val newest = pageDoc.selectFirst("a.SeriesEpisodeCard[href]")
                ?.let { it.absUrl("href").ifBlank { it.attr("href") } }
                ?.takeIf { it.isNotBlank() }
            if (newest != null) {
                runCatching { getDocStrict(newest, abs(episode.url)) }
                    .getOrNull()?.let { collectServers(it, servers) }
            }
        }
        if (servers.isEmpty()) throw Exception(NO_SERVERS_MSG)
        return servers.map { (raw, label) -> Hoster(decodeServerLink(raw), cleanServerName(label)) }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val url = playerUrl(hoster.hosterUrl)
        if (!url.contains(PLAYER_PATH)) {
            val extraction = TukTukExtractors.videosFromHoster(plainClient, hoster, baseUrl, userAgent)
            if (extraction.videos.isEmpty()) throw Exception(noStreamMsg(hoster.hosterName))
            return extraction.videos
        }

        val mirrors = playerMirrors(url)
        if (mirrors.isEmpty()) throw Exception(playerEmptyMsg())

        // Every host inside the site's own player is its own entry, named "<host> <quality>".
        // They are resolved in parallel, so one slow host costs a single timeout instead of
        // stalling the list. A host whose file the uploader deleted is dropped instead of being
        // offered as a page the player cannot open; a host that merely hands back nothing keeps
        // its entry, pointing at its own page, so nothing disappears silently. Entries that
        // resolved to a real stream are listed first.
        val resolved = coroutineScope {
            mirrors.map { mirror ->
                async {
                    val extraction = withTimeoutOrNull(RESOLVE_TIMEOUT_MS) {
                        TukTukExtractors.videosFromHoster(
                            plainClient,
                            Hoster(mirror.link, mirror.quality),
                            baseUrl,
                            userAgent,
                        )
                    } ?: TukTukExtractors.Extraction(emptyList())
                    mirror to extraction
                }
            }.awaitAll()
        }

        val entries = resolved
            .mapNotNull { (mirror, extraction) ->
                val video = extraction.videos.firstOrNull()
                when {
                    video != null -> Resolved(mirror, video, true)
                    extraction.dead -> null
                    else -> Resolved(mirror, null, false)
                }
            }
            .sortedBy { if (it.playable) 0 else 1 }
        // A direct file carries its own size; an HLS playlist has none, so it stays unlabelled.
        val sizes = entries.parallelMap { entry ->
            entry.video?.let { FileSize.of(plainClient, it.videoUrl, it.headers ?: Headers.headersOf()) }
        }
        return entries.mapIndexed { index, entry ->
            val video = entry.video
            if (video == null) {
                Video(entry.mirror.link, titleFor(entry.mirror), headers = headers(entry.mirror.link, "$baseUrl/"))
            } else {
                Video(video.videoUrl, FileSize.withSize(titleFor(entry.mirror), sizes[index]), headers = video.headers)
            }
        }
    }

    private data class Resolved(val mirror: Mirror, val video: Video?, val playable: Boolean)

    private fun heightOf(quality: String): Int =
        QUALITY_HEIGHT.find(quality)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    private fun titleFor(mirror: Mirror): String {
        val height = heightOf(mirror.quality)
        val quality = if (height > 0) "${height}p" else mirror.quality.ifBlank { "auto" }
        val host = DRIVER_LABELS[driverKeyOf(mirror.driver)] ?: mirror.driver
        return "$host $quality".trim()
    }

    // =============================== Servers ==============================

    private fun collectServers(doc: Document, into: MutableMap<String, String>) {
        val counters = mutableMapOf<String, Int>()
        // The theme used to print the player address in `data-link`; it now prints it in
        // `data-src` on `li.server--item` (checked Dec 30, 2026), and the value is a path on the
        // site itself ("/e/<token>") that redirects to the player. Both shapes are read.
        val items = doc.select(".watch--servers--list li[data-link], .watch--servers--list li[data-src]")
            .ifEmpty { doc.select("li.server--item[data-src], .server--item[data-src]") }
            .ifEmpty { doc.select("li[data-src]") }
        items.forEach { li ->
            val raw = li.attr("data-link").ifBlank { li.attr("data-src") }.trim()
            if (raw.isBlank()) return@forEach
            val link = when {
                raw.startsWith("http://") || raw.startsWith("https://") -> raw
                raw.startsWith("//") -> "https:$raw"
                raw.startsWith("/") -> baseUrl + raw
                else -> raw
            }
            if (into.containsKey(link)) return@forEach
            val host = li.text().trim().ifBlank { "سيرفر" }
            val index = (counters[host] ?: 0) + 1
            counters[host] = index
            into[link] = if (index > 1) "$host $index" else host
        }
    }

    private fun cleanServerName(raw: String): String =
        raw.replace("⭐", " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .ifBlank { "سيرفر" }

    // The theme hides the player address: `data-link` is the reversed base64 of the embed URL with
    // a short junk prefix, plus a random token after "&". Reverse it, then try the few offsets that
    // keep a valid base64 run and take the first result that carries a URL.
    private fun decodeServerLink(raw: String): String {
        val value = raw.trim()
        if (value.startsWith("http://") || value.startsWith("https://")) return value
        if (value.startsWith("//")) return "https:$value"
        val reversed = value.substringBefore('&').reversed()
        for (offset in 0 until minOf(reversed.length, 12)) {
            if ((reversed.length - offset) % 4 != 0) continue
            val text = runCatching {
                String(Base64.decode(reversed.substring(offset), Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull() ?: continue
            URL_IN_TEXT.find(text)?.let { return it.value }
        }
        return value
    }

    private fun driverKeyOf(name: String): String = name.lowercase().replace(" ", "")


    // The site's own watch link ("/e/<token>") is a redirect to the player host; the redirect is
    // followed once so the player page itself is what gets parsed.
    private suspend fun playerUrl(raw: String): String {
        if (raw.contains(PLAYER_PATH)) return raw
        return try {
            plainClient.get(raw.toHttpUrl(), headers(raw, "$baseUrl/"), CacheControl.FORCE_NETWORK, false).use { response ->
                val finalUrl = response.request.url.toString()
                if (finalUrl.contains(PLAYER_PATH)) finalUrl else raw
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            raw
        }
    }

    // The player page is a small app; its real stream list (every quality and host) comes from an
    // Inertia partial reload of the same URL, which is what the site's own player does.
    private suspend fun playerMirrors(iframeUrl: String): List<Mirror> {
        val html = fetchText(iframeUrl, "$baseUrl/") ?: return emptyList()
        val page = Jsoup.parse(html, iframeUrl).selectFirst("script[data-page]")?.data()
            ?.takeIf { it.isNotBlank() } ?: return emptyList()
        val root = runCatching { json.parseToJsonElement(page) as? JsonObject }.getOrNull()
            ?: return emptyList()
        val version = root.stringOrNull("version") ?: return emptyList()
        val component = root.stringOrNull("component") ?: return emptyList()
        val body = fetchText(
            iframeUrl,
            "$baseUrl/",
            mapOf(
                "X-Inertia" to "true",
                "X-Inertia-Version" to version,
                "X-Inertia-Partial-Component" to component,
                "X-Inertia-Partial-Data" to "streams",
                "X-Requested-With" to "XMLHttpRequest",
            ),
        ) ?: return emptyList()
        val props = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?.get("props") as? JsonObject ?: return emptyList()
        val streams = props["streams"] as? JsonObject ?: return emptyList()
        val qualities = streams["data"] as? JsonArray ?: return emptyList()
        val out = mutableListOf<Mirror>()
        for (quality in qualities) {
            val obj = quality as? JsonObject ?: continue
            val label = (obj["label"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val mirrors = obj["mirrors"] as? JsonArray ?: continue
            for (item in mirrors) {
                val mirror = item as? JsonObject ?: continue
                val driver = (mirror["driver"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val link = (mirror["link"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (driver.isBlank() || link.isBlank()) continue
                out += Mirror(label, driver, if (link.startsWith("//")) "https:$link" else link)
            }
        }
        return out
    }

    private suspend fun fetchText(
        url: String,
        referer: String?,
        extra: Map<String, String> = emptyMap(),
    ): String? = try {
        val builder = headers(url, referer).newBuilder()
        extra.forEach { (key, value) -> builder.set(key, value) }
        plainClient.get(url.toHttpUrl(), builder.build(), CacheControl.FORCE_NETWORK, false).use { response ->
            if (response.isSuccessful) {
                response.body.string()
            } else {
                lastError = "${url.toHttpUrl().host} HTTP ${response.code}"
                null
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        lastError = "${url.toHttpUrl().host}: ${e.javaClass.simpleName}"
        null
    }

    private fun JsonObject.stringOrNull(key: String): String? =
        (get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private data class Mirror(val quality: String, val driver: String, val link: String)

    private fun playerEmptyMsg(): String {
        val detail = lastError?.let { " ($it)" } ?: ""
        return "TukTukCinema: صفحة مشغّل الموقع مردتش قايمة الجودات$detail. " +
            "جرّب تحديث الحلقة، ولو كررت افتح الموقع في WebView الأول."
    }

    private fun noStreamMsg(name: String): String {
        val detail = lastError?.let { " ($it)" } ?: ""
        return "TukTukCinema: سيرفر $name مرجّعش لينك تشغيل دلوقتي$detail. جرّب سيرفر تاني."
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
        private const val DRIVER_SEP = "#ttk-driver="
        private const val PLAYER_PATH = "/iframe/"
        // The hosts that reliably hand out a playable stream: those are checked before they are
        // offered. The rest are listed and tried as well, just without the extra check.
        private val DRIVER_LABELS = mapOf(
            "streamruby" to "Streamruby",
            "earnvids" to "EarnVids",
            "lulustream" to "LuluStream",
            "mixdrop" to "MixDrop",
            "doodstream" to "Doodstream",
            "vidara" to "Vidara",
            "firestream" to "Firestream",
            "byse" to "Byse",
            "mp4upload" to "MP4Upload",
        )
        private const val RESOLVE_TIMEOUT_MS = 15_000L
        private val QUALITY_HEIGHT = Regex("""(\d{3,4})""")
        private val URL_IN_TEXT = Regex("""https?://[^\s"'<>]+""")
        private const val NO_SERVERS_MSG =
            "TukTukCinema: مفيش سيرفرات في صفحة الحلقة. حدّث الحلقة، ولو لسه فاضية افتح الموقع في " +
                "WebView وعدّي التحقق الأول."
        private const val DEFAULT_DOMAIN = "https://www.tuktukcinemas.com"

        private val TAXONOMY_PATH = Regex("""/(?:category|channel|sercat|genre|tag|page)/""")
        private val SEASON_LABEL = Regex("""الموسم\s*[0-9٠-٩]+""")
        private val SEASON_SLUG = Regex("""-s\d{1,2}/?$""", RegexOption.IGNORE_CASE)
        private const val SEARCH_SEASON_EXPAND = 8
        private val EPISODE_SUFFIX = Regex("""\s*(?:الحلقة|حلقة)\s*[0-9٠-٩]+.*$""")
        private val TRAILING_NOISE = Regex("""\s*(?:اون لاين|أون لاين|مشاهدة اون لاين)\s*$""")
        private val EPISODE_NUMBER = Regex("""(?:الحلقة|حلقة)\s*([0-9٠-٩]+)""")
        private val HREF_NUMBER = Regex("""-e([0-9٠-٩]+)/?$""")

        private val SECTIONS = listOf(
            Section("المضاف حديثًا", "recent"),
            Section("مسلسلات الأنميات", "sercat/قائمة-الانمي"),
            Section("أفلام أنمي", "category/anime/افلام-انمي"),
            Section("الأنمي", "category/anime-6"),
            Section("المسلسلات", "category/series-1"),
            Section("مسلسلات أجنبي", "sercat/مسلسلات-اجنبي"),
            Section("مسلسلات أسيوي", "sercat/مسلسلات-أسيوي"),
            Section("مسلسلات تركي", "category/series/مسلسلات-تركي"),
            Section("مسلسلات هندي", "sercat/مسلسلات-هندي"),
            Section("الأفلام", "category/movies-2"),
            Section("أفلام أجنبي", "category/movies/افلام-اجنبي"),
            Section("أفلام هندي", "category/movies-2/افلام-هندى"),
            Section("أفلام أسيوي", "category/movies/افلام-اسيوي"),
            Section("أفلام مدبلجة", "category/movies/افلام-مدبلجة"),
            Section("أفلام تركي", "category/افلام-تركي"),
            Section("برامج تلفزيونية", "sercat/برامج-تلفزيونية"),
        )
    }
}
