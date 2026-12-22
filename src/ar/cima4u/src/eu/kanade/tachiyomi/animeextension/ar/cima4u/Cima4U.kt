package eu.kanade.tachiyomi.animeextension.ar.cima4u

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
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.util.Locale

/**
 * Cima4U (السينما للجميع) - Arabic-first movies and series, with Arabic subtitle files.
 *
 * The catalogue is TMDB-backed HTML. Each title page carries its players as `data-src` entries:
 * the site's own `movies2watchtv.live` player, which fans out to several providers, and
 * `vidvault.to`. Those providers stream through their own JavaScript players, so a plain request
 * usually yields no direct address; the source still offers every provider it can see, and reads
 * the Arabic subtitle files the site serves.
 */
class Cima4U : Source() {

    override fun createHttpServer(): HttpServer? = HttpServer()

    override val name = "Cima4U"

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
        client.get(url.toHttpUrl(), headers(referer)).body.string()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private fun abs(url: String): String = Cima4UParsing.absolute(url, baseUrl)

    private fun pathOf(url: String): String = "/" + url.substringAfter("://").substringAfter("/")

    // =============================== Lists ================================

    private fun toAnimesPage(html: String?): AnimesPage {
        if (html == null) return AnimesPage(emptyList(), false)
        val cards = Cima4UParsing.cards(html, baseUrl)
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
        toAnimesPage(getHtml(paged("movies", page)))

    override suspend fun getLatestUpdates(page: Int): AnimesPage =
        toAnimesPage(getHtml(paged("tv", page)))

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val q = query.trim()
        if (q.isEmpty()) {
            val section = filters.filterIsInstance<SectionFilter>().firstOrNull()
                ?.takeIf { it.state > 0 }
                ?.let { SECTIONS[it.state].path }
            if (section != null) return toAnimesPage(getHtml(paged(section, page)))
            return getPopularAnime(page)
        }
        // The site answers /search/<query>; a page parameter is not part of that URL.
        return toAnimesPage(getHtml("$baseUrl/search/${URLEncoder.encode(q, "UTF-8")}"))
    }

    private fun paged(section: String, page: Int): String =
        if (page <= 1) "$baseUrl/$section" else "$baseUrl/$section?page=$page"

    // ============================== Filters ===============================

    class SectionFilter(sections: Array<String>) : AnimeFilter.Select<String>("الأقسام", sections)

    data class Section(val label: String, val path: String)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        SectionFilter(SECTIONS.map { it.label }.toTypedArray()),
    )

    // ============================== Details ===============================

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val html = getHtml(abs(anime.url)) ?: return anime
        val detail = Cima4UParsing.details(html)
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

        if (!Cima4UParsing.isSeries(url)) {
            // A movie: one watch entry pointing at the page itself.
            return listOf(
                SEpisode.create().apply {
                    this.url = anime.url
                    name = "مشاهدة"
                    episode_number = 1f
                },
            )
        }

        val seasons = Cima4UParsing.seasons(html, url)
        val episodes = mutableListOf<SEpisode>()
        val sources = if (seasons.isEmpty()) listOf(Cima4UParsing.Season(1, url)) else seasons

        for (season in sources) {
            val seasonHtml = if (season.url == url) html else getHtml(season.url) ?: continue
            Cima4UParsing.episodes(seasonHtml, season.url).forEach { ep ->
                episodes += SEpisode.create().apply {
                    setUrlWithoutDomain(pathOf(ep.url))
                    name = if (sources.size > 1) "موسم ${ep.season} — ${ep.name}" else ep.name
                    episode_number = (ep.season * 100 + ep.number).toFloat()
                }
            }
        }
        return episodes.distinctBy { it.url }.sortedBy { it.episode_number }
    }

    // =============================== Videos ===============================

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val url = abs(episode.url)
        val html = getHtml(url) ?: return emptyList()
        val hosters = mutableListOf<Hoster>()

        for (server in Cima4UParsing.servers(html, url)) {
            // The site's own player is a wrapper: offer each provider it fans out to instead.
            val providers = if (server.url.contains("movies2watchtv")) {
                getHtml(server.url, url)?.let { Cima4UParsing.providers(it, server.url) }.orEmpty()
            } else {
                emptyList()
            }
            if (providers.isNotEmpty()) {
                providers.forEach { hosters += Hoster(hosterUrl = it.url, hosterName = it.name) }
            } else {
                hosters += Hoster(hosterUrl = server.url, hosterName = server.name)
            }
        }
        return hosters.distinctBy { it.hosterUrl }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        val label = hoster.hosterName

        val subtitles = subtitleTracks(hoster)
        val direct = withContext(Dispatchers.IO) { resolve(url, label) }
        if (direct.isEmpty()) return emptyList()

        return direct.map { media ->
            Video(
                videoUrl = media,
                videoTitle = label,
                headers = headers(url),
                subtitleTracks = subtitles,
            )
        }
    }

    /** Arabic subtitles of the page the hoster came from, when it lists any. */
    private suspend fun subtitleTracks(hoster: Hoster): List<Track> = try {
        val id = Cima4UParsing.idOf(hoster.hosterUrl) ?: return emptyList()
        val page = "$baseUrl/subtitles.php?id=$id"
        val html = getHtml(page) ?: return emptyList()
        Cima4UParsing.subtitles(html, page).map { (language, url) -> Track(url, language) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        emptyList()
    }

    /** A provider page that states its stream outright, or a player its iframe points at. */
    private fun resolve(url: String, label: String): List<String> {
        val html = runBlockingGet(url) ?: return emptyList()
        directMedia(html)?.let { return listOf(it) }

        val document = Jsoup.parse(html, url)
        val iframe = document.selectFirst("iframe[src]")?.attr("src")?.trim()
            ?.takeIf { it.startsWith("http") }
            ?: return emptyList()
        val inner = runBlockingGet(iframe) ?: return emptyList()
        return listOfNotNull(directMedia(inner))
    }

    private fun runBlockingGet(url: String): String? = try {
        client.newCall(
            okhttp3.Request.Builder().url(url).headers(headers(url)).build(),
        ).execute().use { if (it.isSuccessful) it.body?.string() else null }
    } catch (_: Throwable) {
        null
    }

    private fun directMedia(html: String): String? {
        val unescaped = html.replace("\\/", "/").replace("\\u0026", "&")
        return MEDIA_URL.find(unescaped)?.value
    }
}

internal val SECTIONS = listOf(
    Cima4U.Section("اختر القسم", ""),
    Cima4U.Section("أفلام", "movies"),
    Cima4U.Section("مسلسلات", "tv"),
)

private val MEDIA_URL = Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)[^\s"'<>\\]*""")

private const val DEFAULT_DOMAIN = "https://cima4u.org"
private const val PREF_DOMAIN = "domain"
