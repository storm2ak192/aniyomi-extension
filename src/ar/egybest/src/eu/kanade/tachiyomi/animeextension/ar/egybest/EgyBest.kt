package eu.kanade.tachiyomi.animeextension.ar.egybest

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
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import extensions.utils.QualityUtils
import extensions.utils.Source
import extensions.utils.get
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import java.net.URLEncoder
import java.util.Locale

/**
 * EgyBest (إيجي بست) - foreign and Arabic movies and series with Arabic subtitles.
 *
 * The site is a WordPress install with a custom theme. Listings and details are plain HTML; a
 * season page lists its episodes and links its sibling seasons, so one entry can carry a whole
 * series. Servers sit on the page itself as `a.watch-server` entries pointing at embed players.
 */
class EgyBest : Source() {

    /** The app starts this local server before handing a link to an external player. */
    override fun createHttpServer(): HttpServer? = HttpServer()

    override val name = "EgyBest"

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

    private suspend fun getHtml(url: String, referer: String = "$baseUrl/"): String? = try {
        val encoded = url.toHttpUrl().toString()
        client.get(encoded.toHttpUrl(), headers(referer)).body.string()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private suspend fun getDoc(url: String, referer: String = "$baseUrl/"): Document? =
        getHtml(url, referer)?.let { EgyBestParsing.doc(it, url) }

    private fun abs(url: String): String = if (url.startsWith("http")) url else "$baseUrl/" + url.trimStart('/')

    private fun pathOf(url: String): String = "/" + url.substringAfter("://").substringAfter("/")

    // =============================== Lists ================================

    private fun toAnimesPage(html: String?): AnimesPage {
        if (html == null) return AnimesPage(emptyList(), false)
        val cards = EgyBestParsing.cards(html, baseUrl)
        val animes = cards.map { card ->
            SAnime.create().apply {
                setUrlWithoutDomain(pathOf(card.url))
                title = card.title
                thumbnail_url = card.poster
            }
        }
        return AnimesPage(animes, cards.isNotEmpty())
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage =
        toAnimesPage(getHtml(paged("category/افلام-اجنبي", page)))

    override suspend fun getLatestUpdates(page: Int): AnimesPage = toAnimesPage(getHtml(paged("", page)))

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val q = query.trim()
        if (q.isEmpty()) {
            val category = filters.filterIsInstance<CategoryFilter>().firstOrNull()
                ?.takeIf { it.state > 0 }
                ?.let { CATEGORIES[it.state].path }
            if (category != null) return toAnimesPage(getHtml(paged(category, page)))
            return getPopularAnime(page)
        }
        // The site's search answers a single result page; a paged search URL is a 404.
        return toAnimesPage(getHtml("$baseUrl/?s=${URLEncoder.encode(q, "UTF-8")}"))
    }

    private fun paged(path: String, page: Int): String {
        val clean = path.trim('/')
        val base = if (clean.isEmpty()) "$baseUrl/" else "$baseUrl/$clean/"
        return if (page <= 1) base else "${base}page/$page/"
    }

    // ============================== Filters ===============================

    class CategoryFilter(categories: Array<String>) : AnimeFilter.Select<String>("الأقسام", categories)

    data class Category(val label: String, val path: String)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        CategoryFilter(CATEGORIES.map { it.label }.toTypedArray()),
    )

    // ============================== Details ===============================

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val html = getHtml(abs(anime.url)) ?: return anime
        val detail = EgyBestParsing.details(html, abs(anime.url))
        return anime.apply {
            title = detail.title.ifBlank { title }
            description = detail.description ?: description
            genre = detail.genre ?: genre
            thumbnail_url = detail.poster ?: thumbnail_url
            status = SAnime.UNKNOWN
        }
    }

    // ============================== Episodes ==============================

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val url = abs(anime.url)
        val html = getHtml(url) ?: return emptyList()
        val ownEpisodes = EgyBestParsing.episodes(html, url)

        if (ownEpisodes.isEmpty()) {
            // A movie page: one watch entry pointing at the page itself.
            return listOf(
                SEpisode.create().apply {
                    this.url = anime.url
                    name = "مشاهدة"
                    episode_number = 1f
                },
            )
        }

        val currentSeason = EgyBestParsing.currentSeasonNumber(html, url)
        val siblings = EgyBestParsing.seasons(html, url, url)
        val episodes = mutableListOf<SEpisode>()

        fun addSeason(seasonNumber: Int, items: List<EgyBestParsing.Episode>, prefix: String) {
            items.forEach { ep ->
                episodes += SEpisode.create().apply {
                    setUrlWithoutDomain(pathOf(ep.url))
                    name = if (prefix.isEmpty()) ep.name else "$prefix — ${ep.name}"
                    episode_number = seasonNumber * 100 + ep.number
                }
            }
        }

        addSeason(currentSeason, ownEpisodes, if (siblings.isEmpty()) "" else "موسم $currentSeason")

        // A season page links its sibling seasons, so the entry carries the whole series.
        for (season in siblings) {
            val seasonHtml = getHtml(season.url) ?: continue
            addSeason(season.number, EgyBestParsing.episodes(seasonHtml, season.url), "موسم ${season.number}")
        }

        return episodes.distinctBy { it.url }.sortedBy { it.episode_number }
    }

    // =============================== Videos ===============================

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val url = abs(episode.url)
        val html = getHtml(url) ?: return emptyList()
        return EgyBestParsing.servers(html, url)
            // The players that answer a plain request come first, so the working ones are on top
            .sortedBy { server ->
                HOST_ORDER.indexOfFirst { server.link.contains(it) }.takeIf { it >= 0 } ?: HOST_ORDER.size
            }
            .map { server -> Hoster(hosterUrl = server.link, hosterName = server.name) }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val link = hoster.hosterUrl
        val label = hoster.hosterName
        val media = withContext(Dispatchers.IO) {
            EgyBestExtractors.videos(client, headers(link), link, label)
        }
        if (media.isEmpty()) return emptyList()

        val result = mutableListOf<Video>()
        for (item in media) {
            val subtitles = item.subtitles.map { Track(it.url, it.lang) }
            val title = item.label?.takeIf { it.isNotBlank() } ?: label
            if (!item.url.contains(".m3u8")) {
                result += Video(
                    videoUrl = item.url,
                    videoTitle = title,
                    headers = headers(link),
                    subtitleTracks = subtitles,
                )
            } else {
                result += expand(item.url, title, subtitles, link)
            }
        }
        return result
    }

    private suspend fun expand(
        url: String,
        label: String,
        subtitles: List<Track> = emptyList(),
        referer: String = "$baseUrl/",
    ): List<Video> {
        val videoHeaders = headers(referer)

        if (!url.contains(".m3u8")) {
            return listOf(Video(url, label, headers = videoHeaders, subtitleTracks = subtitles))
        }

        val playlist = getHtml(url, referer)
            ?: return listOf(Video(url, label, headers = videoHeaders, subtitleTracks = subtitles))
        val variants = EgyBestParsing.variants(playlist, url)
        if (variants.isEmpty()) {
            return listOf(Video(url, label, headers = videoHeaders, subtitleTracks = subtitles))
        }

        return variants.map { (variantUrl, height) ->
            Video(
                videoUrl = variantUrl,
                videoTitle = listOfNotNull(label, height?.let { "${it}p" }).joinToString(" "),
                resolution = height,
                headers = videoHeaders,
                subtitleTracks = subtitles,
            )
        }
    }
}

internal val CATEGORIES = listOf(
    EgyBest.Category("اختر القسم", ""),
    EgyBest.Category("أفلام أجنبي", "category/افلام-اجنبي"),
    EgyBest.Category("مسلسلات أجنبي", "category/مسلسلات-اجنبي"),
    EgyBest.Category("أفلام عربي", "category/افلام-عربي"),
    EgyBest.Category("مسلسلات عربي", "category/مسلسلات-عربي"),
    EgyBest.Category("أفلام تركية", "category/افلام-تركية"),
    EgyBest.Category("مسلسلات تركية", "category/مسلسلات-تركية"),
    EgyBest.Category("أفلام هندي", "category/افلام-هندي"),
    EgyBest.Category("أفلام اسيوية", "category/افلام-اسيوية"),
    EgyBest.Category("أفلام أنمي", "category/افلام-انمي"),
    EgyBest.Category("مسلسلات أنمي", "category/مسلسلات-انمي"),
)

private val HOST_ORDER = listOf("vidara", "gasobni", "streamtape", "voe", "uqload", "bysesayeveum", "ok.ru", "vk.")

private const val DEFAULT_DOMAIN = "https://egbest.net"
private const val PREF_DOMAIN = "domain"
