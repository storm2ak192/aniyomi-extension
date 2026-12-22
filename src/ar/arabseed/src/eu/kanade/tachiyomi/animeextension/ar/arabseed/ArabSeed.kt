package eu.kanade.tachiyomi.animeextension.ar.arabseed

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
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import java.net.URLEncoder
import java.util.Locale

/**
 * ArabSeed (عرب سيد) - foreign and Arabic movies and series with Arabic subtitles.
 *
 * Lists, details and episode pages are plain HTML from the site's WordPress theme. A season page
 * lists every episode, and its watch page lists one server per quality: the site's own player
 * (a token page that wraps a gateway player holding a direct mp4/m3u8) and external hosts.
 */
class ArabSeed : Source() {

    /** The app starts this local server before handing a link to an external player. */
    override fun createHttpServer(): HttpServer? = HttpServer()

    override val name = "ArabSeed"

    override val lang = "ar"

    override val baseUrl: String
        get() = QualityUtils.normalizeDomain(preferences.getString(PREF_DOMAIN, DEFAULT_DOMAIN), DEFAULT_DOMAIN)

    override val supportsLatest = true

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 12; SM-A125F) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"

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

    private fun headers(referer: String = "$baseUrl/"): Headers = Headers.Builder()
        .add("User-Agent", userAgent)
        .add("Accept-Language", "ar-EG,ar;q=0.9,en;q=0.7")
        .add("Referer", referer)
        .build()

    private suspend fun getDoc(url: String, referer: String = "$baseUrl/"): Document? = try {
        val encoded = url.toHttpUrl().toString()
        val response = client.get(encoded.toHttpUrl(), headers(referer))
        ArabSeedParsing.doc(response.body.string(), encoded)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private suspend fun getText(url: String, referer: String = "$baseUrl/"): String? = try {
        val encoded = url.toHttpUrl().toString()
        client.get(encoded.toHttpUrl(), headers(referer)).body.string()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private fun abs(url: String): String = if (url.startsWith("http")) url else "$baseUrl/" + url.trimStart('/')

    private fun pathOf(url: String): String = "/" + url.substringAfter("://").substringAfter("/")

    // =============================== Lists ================================

    private fun paged(path: String, page: Int): String =
        if (page <= 1) "$baseUrl/$path/" else "$baseUrl/${path.trimEnd('/')}/page/$page/"

    private fun toAnimesPage(html: String?, page: Int): AnimesPage {
        if (html == null) return AnimesPage(emptyList(), false)
        val cards = ArabSeedParsing.cards(html, baseUrl)
        val animes = cards.map { card ->
            SAnime.create().apply {
                setUrlWithoutDomain(pathOf(card.url))
                title = card.title
                thumbnail_url = card.poster
            }
        }
        return AnimesPage(animes, cards.isNotEmpty())
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage = toAnimesPage(getDoc(paged("movies", page))?.html(), page)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = toAnimesPage(getDoc(paged("recently", page))?.html(), page)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val q = query.trim()
        if (q.isEmpty()) {
            val category = filters.filterIsInstance<CategoryFilter>().firstOrNull()
                ?.takeIf { it.state > 0 }
                ?.let { CATEGORIES[it.state].path }
            if (category != null) return toAnimesPage(getDoc(paged(category, page))?.html(), page)
            return getPopularAnime(page)
        }
        // The site's search has a single result page; a paged search URL answers 404.
        val url = "$baseUrl/?s=${URLEncoder.encode(q, "UTF-8")}"
        return toAnimesPage(getDoc(url)?.html(), page)
    }

    // ============================== Filters ===============================

    class CategoryFilter(categories: Array<String>) : AnimeFilter.Select<String>("الأقسام", categories)

    data class Category(val label: String, val path: String)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        CategoryFilter(CATEGORIES.map { it.label }.toTypedArray()),
    )

    // ============================== Details ===============================

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val document = getDoc(abs(anime.url)) ?: return anime
        return anime.apply {
            title = document.selectFirst("h1")?.text()?.trim()?.ifEmpty { null } ?: title
            thumbnail_url = document.selectFirst("img.poster-img")?.absUrl("src")?.ifEmpty { null }
                ?: document.selectFirst(".image__poster img")?.absUrl("src")?.ifEmpty { null }
                ?: thumbnail_url
            description = document.selectFirst(".post__story")?.text()?.trim()?.ifEmpty { null }
                ?: document.selectFirst("meta[name=description]")?.attr("content")?.trim()?.ifEmpty { null }
            genre = document.select(".tags__list a").eachText().distinct().joinToString(", ").ifEmpty { null }
            status = SAnime.UNKNOWN
        }
    }

    // ============================== Episodes ==============================

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val document = getDoc(abs(anime.url)) ?: return emptyList()
        val episodes = ArabSeedParsing.episodes(document.html(), baseUrl)
        if (episodes.isEmpty()) {
            // A movie page: one watch entry pointing at the page itself.
            return listOf(
                SEpisode.create().apply {
                    url = anime.url
                    name = "مشاهدة"
                    episode_number = 1f
                },
            )
        }
        return episodes.map { ep ->
            SEpisode.create().apply {
                setUrlWithoutDomain(pathOf(ep.url))
                name = ep.name
                episode_number = ep.number
            }
        }
    }

    // =============================== Videos ===============================

    /** One hoster per server and quality, so every quality shows on its own. */
    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val episodeUrl = abs(episode.url)
        val watchUrl = episodeUrl.trimEnd('/') + "/watch/"
        val first = getDoc(watchUrl) ?: return emptyList()
        val qualities = ArabSeedParsing.qualities(first.html()).ifEmpty { listOf("") }

        val hosters = mutableListOf<Hoster>()
        for (quality in qualities) {
            val document = if (quality.isEmpty()) {
                first
            } else {
                getDoc("$watchUrl?quality=$quality") ?: continue
            }
            val servers = ArabSeedParsing.servers(document.html(), baseUrl)
            for (server in servers) {
                val suffix = quality.takeIf { it.isNotEmpty() }?.let { "${it}p" }
                val label = listOfNotNull(server.name, suffix).joinToString(" ")
                if (hosters.any { it.hosterUrl == server.link && it.hosterName == label }) continue
                hosters += Hoster(hosterUrl = server.link, hosterName = label)
            }
        }
        return hosters
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val link = hoster.hosterUrl
        val label = hoster.hosterName
        // The site's own player is a token page on the same host; everything else is an embed.
        val mediaUrl = if (link.contains("/vids.php")) {
            directMediaUrl(link, "$baseUrl/")
        } else {
            embedMediaUrl(link, "$baseUrl/")
        } ?: return emptyList()

        return expand(mediaUrl, label, "$baseUrl/")
    }

    /** The site's own player: token page -> gateway player -> direct file. */
    private suspend fun directMediaUrl(tokenUrl: String, referer: String): String? {
        val tokenHtml = getText(tokenUrl, referer) ?: return null
        val gateway = ArabSeedParsing.iframeSrc(tokenHtml) ?: return null
        val gatewayUrl = ArabSeedParsing.absolute(gateway, tokenUrl)
        val gatewayHtml = getText(gatewayUrl, referer) ?: return null
        return ArabSeedParsing.mediaUrl(gatewayHtml)
    }

    /** External host: read the player page, then the page its own iframe points at. */
    private suspend fun embedMediaUrl(embedUrl: String, referer: String): String? {
        val html = getText(embedUrl, referer) ?: return null
        ArabSeedParsing.mediaUrl(html)?.let { return it }
        val inner = ArabSeedParsing.iframeSrc(html) ?: return null
        val innerUrl = ArabSeedParsing.absolute(inner, embedUrl)
        val innerHtml = getText(innerUrl, embedUrl) ?: return null
        return ArabSeedParsing.mediaUrl(innerHtml)
    }

    /** A master playlist is split into one video per quality; anything else stays one video. */
    private suspend fun expand(url: String, label: String, referer: String): List<Video> {
        val headers = Headers.Builder()
            .add("User-Agent", userAgent)
            .add("Referer", referer)
            .build()

        if (!url.contains(".m3u8")) {
            return listOf(Video(videoUrl = url, videoTitle = label, headers = headers))
        }

        val playlist = getText(url, referer) ?: return listOf(Video(url, label, headers = headers))
        val variants = ArabSeedParsing.variants(playlist, url)
        if (variants.isEmpty()) return listOf(Video(url, label, headers = headers))

        return variants.map { (variantUrl, height) ->
            Video(
                videoUrl = variantUrl,
                videoTitle = listOfNotNull(label, height?.let { "${it}p" }).joinToString(" "),
                resolution = height,
                headers = headers,
            )
        }
    }

}

internal val CATEGORIES = listOf(
    ArabSeed.Category("اختر القسم", ""),
    ArabSeed.Category("أفلام أجنبية", "category/foreign-movies"),
    ArabSeed.Category("مسلسلات أجنبية", "category/foreign-series"),
    ArabSeed.Category("أفلام نتفليكس", "category/netflix/netflix-movies"),
    ArabSeed.Category("مسلسلات نتفليكس", "category/netflix/netflix-series"),
    ArabSeed.Category("أفلام تركية", "category/turkish-movies"),
    ArabSeed.Category("مسلسلات تركية", "category/turkish-series"),
    ArabSeed.Category("أفلام آسيوية", "category/asian-movies"),
    ArabSeed.Category("مسلسلات كورية", "category/مسلسلات-كوريه"),
    ArabSeed.Category("أفلام هندية", "category/indian-movies"),
    ArabSeed.Category("مسلسلات هندية", "category/مسلسلات-هندية"),
    ArabSeed.Category("أفلام مدبلجة", "category/dubbed-movies"),
    ArabSeed.Category("مسلسلات مدبلجة", "category/dubbed-series"),
    ArabSeed.Category("أفلام أنيميشن", "category/animation-movies"),
)

private const val DEFAULT_DOMAIN = "https://myseed.sbs"
private const val PREF_DOMAIN = "domain"
