package eu.kanade.tachiyomi.animeextension.ar.mycima

import android.webkit.CookieManager
import android.webkit.WebSettings
import android.widget.Toast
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
import extensions.utils.QualityUtils
import extensions.utils.Source
import extensions.utils.get
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import org.jsoup.Jsoup
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll

/**
 * MyCima / Wecima (ماى سيما) - the big Arabic library of movies and series with Arabic subtitles.
 *
 * The site answers a Cloudflare challenge to anything without a browser session, so the source
 * reuses the cookies the app's WebView screen leaves behind (the FaselHD way). Every player link
 * on a page is encrypted in `data-url` with AES-256-GCM; [MyCimaParsing.decryptLink] opens it with
 * the key the site's own script uses.
 */
class MyCima : Source() {

    override fun createHttpServer(): HttpServer? = HttpServer()

    override val name = "MyCima"

    override val lang = "ar"

    override val baseUrl: String
        get() = QualityUtils.normalizeDomain(preferences.getString(PREF_DOMAIN, DEFAULT_DOMAIN), DEFAULT_DOMAIN)

    override val supportsLatest = true

    private val userAgent: String by lazy {
        runCatching { WebSettings.getDefaultUserAgent(context) }.getOrDefault(FALLBACK_UA)
    }

    // The app's Cloudflare interceptor loops on this site; the WebView cookies are enough.
    /** Poster fetches get their own client so a slow image cannot hold up a page request. */
    private val posterClient: OkHttpClient by lazy {
        plainClient.newBuilder().callTimeout(POSTER_TIMEOUT_SECONDS, TimeUnit.SECONDS).build()
    }

    private val plainClient: OkHttpClient by lazy {
        client.newBuilder().also { builder ->
            builder.interceptors().removeAll { it.javaClass.name.endsWith("CloudflareInterceptor") }
        }.build()
    }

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

    // =============================== Network ==============================

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", userAgent)
        .add("Accept-Language", "ar-EG,ar;q=0.9,en;q=0.7")
        .set("Referer", "$baseUrl/")
        .apply { webViewCookies(baseUrl)?.let { set("Cookie", it) } }

    /**
     * The app loads thumbnails with the source's own headers, and Wecima answers its images with a
     * Cloudflare block unless the request carries the WebView's clearance cookie. Reading the
     * cookies here (instead of once in [headersBuilder]) keeps them fresh after the user passes
     * the check in the WebView.
     */

    private fun webViewCookies(url: String): String? =
        runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()?.takeIf { it.isNotBlank() }

    private suspend fun getHtml(url: String, referer: String = "$baseUrl/"): String? = try {
        val encoded = url.toHttpUrl()
        val headers = headers.newBuilder()
            .set("Referer", referer)
            .apply { webViewCookies(encoded.toString())?.let { set("Cookie", it) } }
            .build()
        val response: Response = plainClient.get(encoded, headers, CacheControl.FORCE_NETWORK, false)
        if (!response.isSuccessful) return null
        val body = response.body.string()
        if (body.contains("Just a moment", ignoreCase = true) || body.contains("cf_chl", ignoreCase = true)) {
            throw Exception(CHALLENGE_MESSAGE)
        }
        body
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (e.message == CHALLENGE_MESSAGE) throw e
        null
    }

    private fun abs(url: String): String = MyCimaParsing.absolute(url, baseUrl)

    private fun pathOf(url: String): String = "/" + url.substringAfter("://").substringAfter("/")

    // =============================== Lists ================================

    private suspend fun toAnimesPage(html: String?): AnimesPage {
        if (html == null) return AnimesPage(emptyList(), false)
        val cards = MyCimaParsing.cards(html, baseUrl)
        val posters = warmPosters(cards)
        val animes = cards.map { card ->
            SAnime.create().apply {
                setUrlWithoutDomain(pathOf(card.url))
                title = card.title
                thumbnail_url = card.poster?.let { posters[it] ?: it }
            }
        }
        return AnimesPage(animes, cards.isNotEmpty())
    }

    /**
     * Wecima answers its own poster files with a Cloudflare block for anything that is not the
     * device's browser, so the app's image loader never gets them. The posters are fetched here
     * with the WebView cookies and kept in the cache directory; the thumbnail then points at the
     * local file, which the image loader reads without touching the site.
     */
    private suspend fun warmPosters(cards: List<MyCimaParsing.Card>): Map<String, String> = try {
        val dir = File(context.cacheDir, "mycima-posters").apply { mkdirs() }
        val resolved = ConcurrentHashMap<String, String>()
        val missing = ArrayList<String>()
        for (url in cards.mapNotNull { it.poster }.distinct().take(POSTER_LIMIT)) {
            val file = File(dir, MyCimaParsing.md5(url))
            if (file.isFile && file.length() > 0) {
                resolved[url] = "file://${file.absolutePath}"
            } else {
                missing += url
            }
        }
        if (missing.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                missing.map { url ->
                    async {
                        val file = File(dir, MyCimaParsing.md5(url))
                        val headers = headers.newBuilder()
                            .set("Referer", "$baseUrl/")
                            .apply { webViewCookies(url)?.let { set("Cookie", it) } }
                            .build()
                        val ok = runCatching {
                            posterClient.newCall(
                                okhttp3.Request.Builder().url(url).headers(headers).build(),
                            ).execute().use { response ->
                                if (!response.isSuccessful) return@use false
                                file.outputStream().use { out -> response.body.byteStream().copyTo(out) }
                                true
                            }
                        }.getOrDefault(false)
                        if (ok) resolved[url] = "file://${file.absolutePath}"
                    }
                }.awaitAll()
            }
        }
        resolved
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        emptyMap()
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage =
        toAnimesPage(getHtml(paged("movies", page)))

    override suspend fun getLatestUpdates(page: Int): AnimesPage =
        toAnimesPage(getHtml(paged("", page)))

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val q = query.trim()
        if (q.isEmpty()) {
            val section = filters.filterIsInstance<SectionFilter>().firstOrNull()
                ?.takeIf { it.state > 0 }
                ?.let { SECTIONS[it.state].path }
            if (section != null) return toAnimesPage(getHtml(paged(section, page)))
            return getPopularAnime(page)
        }
        // The site's own search box ignores its query and answers the latest listing, so the
        // sections are read here and filtered by title (or slug) instead.
        val cards = LinkedHashMap<String, MyCimaParsing.Card>()
        val sources = listOf("", "movies", "seriestv", "category/foreign-movies", "category/foreign-series")
        for (section in sources) {
            val html = getHtml(paged(section, page)) ?: continue
            for (card in MyCimaParsing.cards(html, baseUrl)) {
                if (cards.containsKey(card.url)) continue
                if (MyCimaParsing.matches(card, q)) cards[card.url] = card
            }
            if (cards.size >= SEARCH_LIMIT) break
        }
        val posters = warmPosters(cards.values.toList())
        val animes = cards.values.map { card ->
            SAnime.create().apply {
                setUrlWithoutDomain(pathOf(card.url))
                title = card.title
                thumbnail_url = card.poster?.let { posters[it] ?: it }
            }
        }
        return AnimesPage(animes, false)
    }

    private fun paged(section: String, page: Int): String {
        val clean = section.trim('/')
        val base = if (clean.isEmpty()) "$baseUrl/" else "$baseUrl/$clean"
        return if (page <= 1) base else "$base/page/$page/"
    }

    // ============================== Filters ===============================

    class SectionFilter(sections: Array<String>) : AnimeFilter.Select<String>("الأقسام", sections)

    data class Section(val label: String, val path: String)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        SectionFilter(SECTIONS.map { it.label }.toTypedArray()),
    )

    // ============================== Details ===============================

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val html = getHtml(abs(anime.url)) ?: return anime
        val detail = MyCimaParsing.details(html)
        return anime.apply {
            title = detail.title.ifBlank { title }
            description = detail.description ?: description
            thumbnail_url = detail.poster ?: thumbnail_url
            status = SAnime.UNKNOWN
        }
    }

    // ============================== Episodes ==============================

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val url = abs(anime.url)
        val html = getHtml(url) ?: return emptyList()

        if (!MyCimaParsing.isEpisode(url)) {
            // A movie: one watch entry pointing at the page itself.
            return listOf(
                SEpisode.create().apply {
                    this.url = anime.url
                    name = "مشاهدة"
                    episode_number = 1f
                },
            )
        }

        val episodes = MyCimaParsing.episodes(html, url, url)
        if (episodes.isEmpty()) {
            return listOf(
                SEpisode.create().apply {
                    this.url = anime.url
                    name = "مشاهدة"
                    episode_number = 1f
                },
            )
        }

        val multiSeason = episodes.map { it.season }.distinct().size > 1
        return episodes.map { ep ->
            SEpisode.create().apply {
                setUrlWithoutDomain(pathOf(ep.url))
                name = if (multiSeason) "موسم ${ep.season} — ${ep.name}" else ep.name
                episode_number = (ep.season * 100 + ep.number).toFloat()
            }
        }
    }

    // =============================== Videos ===============================

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val url = abs(episode.url)
        val html = getHtml(url) ?: return emptyList()
        return MyCimaParsing.servers(html, url, MyCimaParsing.LINK_KEY).map { server ->
            Hoster(hosterUrl = server.url, hosterName = server.name)
        }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val link = hoster.hosterUrl
        val label = hoster.hosterName
        val media = withContext(Dispatchers.IO) { resolve(link) }
        if (media.isEmpty()) return emptyList()

        return media.map { url ->
            Video(
                videoUrl = url,
                videoTitle = label,
                headers = headers.newBuilder().set("Referer", link).build(),
            )
        }
    }

    /**
     * The player page states its stream, or its iframe does.
     *
     * Three shapes cover the hosts Wecima embeds: a plain address (some write it protocol-relative),
     * a packed script (mixdrop packs the address with Dean Edwards' packer), and doodstream's
     * `/pass_md5/` handshake, which answers the base of a signed address.
     */
    private fun resolve(url: String): List<String> {
        val html = blockingGet(url) ?: return emptyList()
        MyCimaParsing.mediaUrl(html)?.let { return listOf(it) }
        dood(html, url)?.let { return listOf(it) }

        val document = Jsoup.parse(html, url)
        val iframe = document.selectFirst("iframe[src]")?.attr("src")?.trim()
            ?.takeIf { it.startsWith("http") }
            ?: return emptyList()
        val inner = blockingGet(iframe) ?: return emptyList()
        MyCimaParsing.mediaUrl(inner)?.let { return listOf(it) }
        return emptyList()
    }

    /** doodstream and its clones: `/pass_md5/<path>` answers the base of a signed address. */
    private fun dood(html: String, pageUrl: String): String? {
        val path = MyCimaParsing.passMd5(html) ?: return null
        val origin = runCatching { java.net.URI(pageUrl) }
            .getOrNull()?.let { "${it.scheme}://${it.host}" } ?: return null
        val base = blockingGet(origin + path)?.trim()?.takeIf { it.startsWith("http") } ?: return null
        val token = path.substringAfterLast('/')
        val random = (1..10).map { ALPHABET.random() }.joinToString("")
        return "$base$random?token=$token&expiry=${System.currentTimeMillis()}"
    }

    private fun blockingGet(url: String): String? = try {
        val encoded = url.toHttpUrl()
        // Player hosts answer their own pages only when the referer is their own origin.
        val referer = runCatching { java.net.URI(url) }.getOrNull()
            ?.let { "${it.scheme}://${it.host}/" }
            ?: "$baseUrl/"
        val headers = headers.newBuilder()
            .set("Referer", referer)
            .apply { webViewCookies(encoded.toString())?.let { set("Cookie", it) } }
            .build()
        plainClient.newCall(okhttp3.Request.Builder().url(encoded).headers(headers).build())
            .execute().use { if (it.isSuccessful) it.body?.string() else null }
    } catch (_: Throwable) {
        null
    }

}

internal val SECTIONS = listOf(
    MyCima.Section("اختر القسم", ""),
    MyCima.Section("أفلام", "movies"),
    MyCima.Section("مسلسلات", "seriestv"),
    MyCima.Section("أفلام أجنبي", "category/foreign-movies"),
    MyCima.Section("مسلسلات أجنبي", "category/foreign-series"),
    MyCima.Section("مسلسلات عربي", "category/arabic-series"),
    MyCima.Section("مسلسلات تركية", "category/turkish-series"),
    MyCima.Section("مسلسلات كورية", "category/korean-series"),
    MyCima.Section("انمي وكرتون", "category/anime"),
)

private const val ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"

private const val SEARCH_LIMIT = 60
private const val POSTER_LIMIT = 60
private const val POSTER_TIMEOUT_SECONDS = 8L
private const val CHALLENGE_MESSAGE =
    "MyCima: الموقع طلب تحقق Cloudflare. افتح المصدر في WebView (زر Open in WebView) وعدّي التحقق، وبعدها ارجع وحدّث."
private const val DEFAULT_DOMAIN = "https://wecima.tips"
private const val PREF_DOMAIN = "domain"
private const val FALLBACK_UA =
    "Mozilla/5.0 (Linux; Android 12; SM-A125F) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
