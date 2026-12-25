package eu.kanade.tachiyomi.animeextension.ar.movizland

import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLEncoder
import java.util.Locale

/**
 * MovizLand (movizland.show): an Arabic catalogue of translated and dubbed foreign films and
 * series, about 76k titles. The site is WordPress, so the catalogue, the search and the paging
 * come from its REST API as JSON; the episode lists and the server list are read from the pages.
 */
class MovizLand : Source() {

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

    override fun createHttpServer(): HttpServer? = HttpServer()

    // ============================ Properties ==============================

    override val name = "MovizLand"

    override val lang = "ar"

    override val baseUrl: String
        get() = QualityUtils.normalizeDomain(preferences.getString(PREF_DOMAIN, DEFAULT_DOMAIN), DEFAULT_DOMAIN)

    override val supportsLatest = true

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    // =============================== Network ==============================

    private fun headers(referer: String = "$baseUrl/"): Headers = Headers.headersOf(
        "User-Agent",
        userAgent,
        "Accept-Language",
        "ar,en;q=0.8",
        "Referer",
        referer,
    )

    private suspend fun getDoc(url: String): Document? = try {
        val response = client.get(url.toHttpUrl(), headers())
        Jsoup.parse(response.body.string(), response.request.url.toString())
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private suspend fun getJson(url: String): String? = try {
        client.get(url.toHttpUrl(), headers()).body.string()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    /** Arabic links go into request lines as they are, so every URL is encoded once here. */
    private fun ascii(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        val absolute = if (value.startsWith("http://") || value.startsWith("https://")) {
            value
        } else {
            "$baseUrl/${value.trimStart('/')}"
        }
        return absolute.toHttpUrlOrNull()?.toString()
    }

    private fun api(page: Int, query: String? = null, category: Int? = null): String {
        val builder = StringBuilder("$baseUrl/wp-json/wp/v2/posts?per_page=$PAGE_SIZE&page=$page&_embed=1")
        if (!query.isNullOrBlank()) {
            builder.append("&search=").append(URLEncoder.encode(query.trim(), "UTF-8"))
        } else {
            builder.append("&orderby=date&order=desc")
        }
        if (category != null) {
            builder.append("&categories=").append(category)
        }
        return builder.toString()
    }

    // =============================== Lists ================================

    private suspend fun listing(page: Int, query: String? = null, category: Int? = null): AnimesPage {
        val raw = getJson(api(page, query, category)) ?: return AnimesPage(emptyList(), false)
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return AnimesPage(emptyList(), false)
        val items = mutableListOf<SAnime>()
        for (i in 0 until array.length()) {
            val post = array.optJSONObject(i) ?: continue
            val title = cleanTitle(post.optJSONObject("title")?.optString("rendered").orEmpty())
            val link = post.optString("link")
            if (title.isEmpty() || link.isEmpty()) continue
            items += SAnime.create().apply {
                url = link
                this.title = title
                thumbnail_url = poster(post)
            }
        }
        return AnimesPage(items, items.size >= PAGE_SIZE)
    }

    private fun poster(post: JSONObject): String? {
        val media = post.optJSONObject("_embedded")
            ?.optJSONArray("wp:featuredmedia")
            ?.optJSONObject(0)
            ?: return null
        return media.optString("source_url").takeIf { it.startsWith("http") }
    }

    /** "مشاهدة مسلسل Riverdale الموسم الخامس الحلقة 3 مترجمة" -> "Riverdale الموسم الخامس الحلقة 3". */
    private fun cleanTitle(raw: String): String {
        var value = Jsoup.parse(raw).text().trim()
        for (prefix in PREFIXES) {
            if (value.startsWith(prefix)) {
                value = value.removePrefix(prefix).trim()
            }
        }
        for (suffix in SUFFIXES) {
            if (value.endsWith(suffix)) {
                value = value.removeSuffix(suffix).trim()
            }
        }
        return value
    }

    /** أفلام أجنبية — the foreign-film category (13,600 titles). */
    override suspend fun getPopularAnime(page: Int): AnimesPage = listing(page, category = CAT_MOVIES)

    /** مسلسلات أجنبية — the foreign-series category (7,700 titles). */
    override suspend fun getLatestUpdates(page: Int): AnimesPage = listing(page, category = CAT_SERIES)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val q = query.trim()
        if (q.isEmpty()) return getPopularAnime(page)
        return listing(page, q)
    }

    // ============================== Details ===============================

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val url = ascii(anime.url) ?: anime.url
        val doc = getDoc(url) ?: return anime
        return anime.apply {
            doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }?.let { title = cleanTitle(it) }
            description = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
                ?.takeIf { it.isNotEmpty() } ?: description
            doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
                ?.takeIf { it.startsWith("http") }?.let { thumbnail_url = it }
            genre = doc.select("a[href*='/category/'], a[href*='/genre/']").map { it.text().trim() }
                .filter { it.isNotEmpty() && it.length < 30 }
                .distinct()
                .take(8)
                .joinToString(", ")
                .takeIf { it.isNotEmpty() }
            status = SAnime.UNKNOWN
        }
    }

    // ============================== Episodes ==============================

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val pageUrl = ascii(anime.url) ?: return emptyList()
        val doc = getDoc(pageUrl) ?: return emptyList()

        // Every season of the title links to its own page (/series/<name>-الموسم-N/).
        val seasonUrls = LinkedHashSet<String>()
        for (a in doc.select("a[href*='/series/']")) {
            val href = ascii(a.attr("abs:href").ifBlank { a.attr("href") }) ?: continue
            if (href.contains("/category/")) continue
            seasonUrls += href
        }

        if (seasonUrls.isEmpty()) {
            // A film: one entry that opens its own page.
            return listOf(
                SEpisode.create().apply {
                    url = pageUrl
                    name = "فيلم"
                    episode_number = 1f
                },
            )
        }

        val episodes = mutableListOf<SEpisode>()
        val seen = mutableSetOf<String>()
        for (seasonUrl in seasonUrls) {
            val seasonDoc = getDoc(seasonUrl) ?: continue
            val seasonNumber = seasonOf(seasonUrl)
            for (a in seasonDoc.select("a.episode-card, a[href*='الحلقة'], a[href*='%d8%a7%d9%84%d8%ad%d9%84%d9%82%d8%a9']")) {
                val href = ascii(a.attr("abs:href").ifBlank { a.attr("href") }) ?: continue
                if (!seen.add(href)) continue
                val label = a.selectFirst(".episode-title, h2, h3")?.text()?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: a.attr("aria-label").trim()
                val name = label.takeIf { it.isNotEmpty() } ?: "الحلقة"
                val number = EPISODE_RE.find(name)?.groupValues?.get(1)?.toIntOrNull()
                    ?: EPISODE_RE.find(href)?.groupValues?.get(1)?.toIntOrNull()
                    ?: (episodes.size + 1)
                episodes += SEpisode.create().apply {
                    url = href
                    this.name = if (seasonNumber > 0) "موسم $seasonNumber · $name" else name
                    episode_number = (if (seasonNumber > 0) seasonNumber * 1000 else 0) + number.toFloat()
                }
            }
        }

        return episodes.sortedBy { it.episode_number }
    }

    private fun seasonOf(url: String): Int {
        val decoded = runCatching { java.net.URLDecoder.decode(url, "UTF-8") }.getOrDefault(url)
        return SEASON_DIGIT_RE.find(decoded)?.groupValues?.get(1)?.toIntOrNull()
            ?: SEASON_WORD_RE.firstOrNull { decoded.contains(it.first) }?.second
            ?: 0
    }

    // =============================== Videos ===============================

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val url = ascii(episode.url) ?: return emptyList()
        return listOf(Hoster(hosterUrl = url, hosterName = "MovizLand"))
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val pageUrl = ascii(hoster.hosterUrl) ?: throw Exception("MovizLand: رابط غير صالح")
        val watchUrl = if (pageUrl.contains("/watch")) pageUrl else "${pageUrl.trimEnd('/')}/watch/"
        val doc = getDoc(watchUrl) ?: throw Exception("MovizLand: تعذر فتح صفحة المشاهدة")

        val servers = doc.select("button.server-card[data-src], .server-card[data-src]")
        if (servers.isEmpty()) throw Exception("MovizLand: مفيش سيرفرات في صفحة المشاهدة")

        val videos = mutableListOf<Video>()
        val seen = mutableSetOf<String>()
        for (card in servers) {
            val raw = card.attr("data-src").trim()
            if (raw.isEmpty()) continue
            val serverUrl = if (raw.startsWith("//")) "https:$raw" else raw
            val label = card.selectFirst("strong")?.text()?.trim()
                ?: card.selectFirst(".server-text")?.text()?.trim()
                ?: "سيرفر"
            val quality = card.attr("data-quality").toIntOrNull()?.takeIf { it > 0 }

            val resolved = runCatching {
                MovizLandExtractors.resolve(client, serverUrl, watchUrl, label, quality)
            }.getOrElse { emptyList() }

            for (video in resolved) {
                if (!seen.add(video.videoUrl)) continue
                videos += Video(
                    videoUrl = video.videoUrl,
                    videoTitle = if (video.videoTitle.contains(label)) video.videoTitle else "$label · ${video.videoTitle}",
                    resolution = video.resolution,
                    headers = video.headers,
                    subtitleTracks = video.subtitleTracks,
                )
            }
        }

        if (videos.isEmpty()) {
            throw Exception("MovizLand: السيرفرات موجودة بس مفيش لينك مباشر اتفك — جرّب سيرفر تاني أو حدّث الإضافة")
        }
        return videos.sortedByDescending { it.resolution ?: 0 }
    }
}

private val EPISODE_RE = Regex("""الحلقة\s*(\d+)""")
private val SEASON_DIGIT_RE = Regex("""الموسم[-\s]*(\d+)""")
private val SEASON_WORD_RE = listOf(
    "الموسم الاول" to 1, "الموسم الأول" to 1,
    "الموسم الثاني" to 2, "الموسم الثالث" to 3, "الموسم الرابع" to 4,
    "الموسم الخامس" to 5, "الموسم السادس" to 6, "الموسم السابع" to 7,
    "الموسم الثامن" to 8, "الموسم التاسع" to 9, "الموسم العاشر" to 10,
)
private val PREFIXES = listOf("مشاهدة وتحميل", "مشاهدة", "تحميل", "مشاهده")
private val SUFFIXES = listOf("مترجمة", "مترجم", "مدبلجة", "مدبلج", "اون لاين", "أون لاين")
private const val PAGE_SIZE = 24
private const val CAT_MOVIES = 159
private const val CAT_SERIES = 17866
private const val DEFAULT_DOMAIN = "https://movizland.show"
private const val PREF_DOMAIN = "domain"
