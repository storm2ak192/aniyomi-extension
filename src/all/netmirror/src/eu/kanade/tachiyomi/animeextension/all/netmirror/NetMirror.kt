package eu.kanade.tachiyomi.animeextension.all.netmirror

import android.webkit.CookieManager
import android.webkit.WebSettings
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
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
import extensions.utils.post
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.Locale

/**
 * NetMirror - the Netflix, Prime Video, Hotstar and Disney+ catalogues with their own subtitle
 * tracks (Arabic among them) and qualities.
 *
 * The site serves its catalogue as JSON to its own app; a plain request gets a Cloudflare check
 * first, so this source reuses the cookies the app's WebView screen leaves behind, the same way
 * FaselHD does.
 */
class NetMirror : Source() {

    /** The app starts this local server before handing a link to an external player. */
    override fun createHttpServer(): HttpServer? = HttpServer()

    override val name = "NetMirror"

    override val lang = "all"

    override val baseUrl: String
        get() = QualityUtils.normalizeDomain(preferences.getString(PREF_DOMAIN, DEFAULT_DOMAIN), DEFAULT_DOMAIN)

    override val supportsLatest = false

    private val platform: String
        get() = preferences.getString(PREF_PLATFORM, DEFAULT_PLATFORM) ?: DEFAULT_PLATFORM

    private val platformPath: String
        get() = when (platform) {
            "Prime Video" -> "pv"
            "Hotstar" -> "hs"
            "Disney+" -> "hs"
            else -> ""
        }

    private val userAgent: String by lazy {
        runCatching { WebSettings.getDefaultUserAgent(context) }.getOrDefault(FALLBACK_UA)
    }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", userAgent)
        .set("Accept", "application/json, text/plain, */*")
        .set("X-Requested-With", "XMLHttpRequest")
        .add("Referer", "$baseUrl/home?app=1")

    // The app's own Cloudflare interceptor loops on this site; the WebView cookies are enough.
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
                ok
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_PLATFORM
            title = tr(screen, "المنصة", "Platform")
            summary = "%s"
            entries = PLATFORMS.toTypedArray()
            entryValues = PLATFORMS.toTypedArray()
            setDefaultValue(DEFAULT_PLATFORM)
            setOnPreferenceChangeListener { _, _ -> true }
        }.also(screen::addPreference)
    }

    private fun tr(screen: PreferenceScreen, ar: String, en: String): String {
        val lang = runCatching { screen.context.resources.configuration.locales.get(0).language }
            .getOrDefault(Locale.getDefault().language)
        return if (lang == "ar") ar else en
    }

    // =============================== Network ==============================

    private fun webViewCookies(url: String): String? =
        runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun apiUrl(file: String): String {
        val path = if (platformPath.isEmpty()) file else "$platformPath/$file"
        return "$baseUrl/$path?t=${System.currentTimeMillis() / 1000}"
    }

    private suspend fun call(url: String, referer: String? = null): String? = try {
        val encoded = url.toHttpUrl()
        val headers = headers.newBuilder()
            .apply { referer?.let { add("Referer", it) } }
            .apply { webViewCookies(encoded.toString())?.let { add("Cookie", it) } }
            .build()
        val response: Response = plainClient.get(encoded, headers, CacheControl.FORCE_NETWORK, false)
        if (response.isSuccessful) response.body.string() else null
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    /** POST a small url-encoded form, carrying the WebView session cookie. */
    private suspend fun postForm(url: String, form: Map<String, String>): String? = try {
        val encoded = form.entries.joinToString("&") {
            "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}"
        }.toRequestBody("application/x-www-form-urlencoded".toMediaType())
        val h = headers.newBuilder()
            .apply { webViewCookies(url)?.let { add("Cookie", it) } }
            .build()
        val response = plainClient.post(url.toHttpUrl(), h, encoded, false)
        if (response.isSuccessful) response.body.string() else null
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private fun withQuery(url: String, params: Map<String, String>): String {
        val builder = url.toHttpUrl().newBuilder()
        params.forEach { (k, v) -> builder.addQueryParameter(k, v) }
        return builder.build().toString()
    }

    private fun poster(id: String): String = "https://imgcdn.kim/poster/v/$id.jpg"

    // The site now needs a signed-in session for everything (checked Dec 29, 2026): an anonymous
    // request is answered with the sign-in page, so every call comes back empty. Say what to do
    // instead of showing an empty catalogue.
    private fun signIn(): Nothing = throw Exception(
        "NetMirror محتاجة كوكيز الموقع: افتح $baseUrl من «فتح في WebView» جوه التطبيق " +
            "وسيبه يحمّل الصفحة الرئيسية مرة واحدة (مش لازم حساب)، وبعد كده الإضافة هتشتغل.\n" +
            "NetMirror needs the site's own cookies: open $baseUrl in the app's WebView " +
            "(Open in WebView) and let the home page load once (no account needed), then this " +
            "source works. Without them the site answers 403.",
    )

    // =============================== Lists ================================

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val html = call("$baseUrl/home?app=1") ?: signIn()
        val ids = NetMirrorParsing.homeIds(html)
        val slice = ids.drop((page - 1) * PAGE_SIZE).take(PAGE_SIZE)
        if (slice.isEmpty()) return AnimesPage(emptyList(), false)
        val animes = coroutineScope {
            slice.map { id ->
                async {
                    val raw = call(withQuery(apiUrl("post.php"), mapOf("id" to id))) ?: return@async null
                    val post = NetMirrorParsing.post(raw)
                    val title = post.title ?: return@async null
                    SAnime.create().apply {
                        url = id
                        this.title = title
                        thumbnail_url = poster(id)
                    }
                }
            }.awaitAll().filterNotNull()
        }
        return AnimesPage(animes, ids.size > page * PAGE_SIZE)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage = getPopularAnime(page)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val q = query.trim()
        if (q.isEmpty()) return getPopularAnime(page)
        val raw = call(withQuery(apiUrl("search.php"), mapOf("s" to q))) ?: signIn()
        val animes = NetMirrorParsing.searchResults(raw).map { item ->
            SAnime.create().apply {
                url = item.id
                title = item.title
                thumbnail_url = poster(item.id)
            }
        }
        return AnimesPage(animes, false)
    }

    // ============================== Details ===============================

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val raw = call(withQuery(apiUrl("post.php"), mapOf("id" to anime.url))) ?: return anime
        val post = NetMirrorParsing.post(raw)
        return anime.apply {
            title = post.title ?: title
            description = post.description ?: description
            genre = post.genre ?: genre
            thumbnail_url = poster(anime.url)
            status = SAnime.UNKNOWN
        }
    }

    // ============================== Episodes ==============================

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val raw = call(withQuery(apiUrl("post.php"), mapOf("id" to anime.url))) ?: signIn()
        val post = NetMirrorParsing.post(raw)
        val episodes = mutableListOf<SEpisode>()

        fun add(list: List<NetMirrorParsing.Episode>, seasonNumber: Int, prefix: Boolean) {
            for (ep in list) {
                val season = ep.season?.removePrefix("S")?.toIntOrNull() ?: seasonNumber
                episodes += SEpisode.create().apply {
                    url = ep.id
                    name = if (prefix) "موسم $season — ${ep.name}" else ep.name
                    episode_number = season * 100 + ep.number
                }
            }
        }

        if (post.episodes.isEmpty()) {
            // A movie: one entry pointing at the title itself.
            return listOf(
                SEpisode.create().apply {
                    url = anime.url
                    name = "مشاهدة"
                    episode_number = 1f
                },
            )
        }

        val multiSeason = post.seasons.size > 1
        add(post.episodes, post.seasons.lastOrNull()?.number ?: 1, multiSeason)

        // post.php lists the newest season; the earlier ones come from episodes.php.
        for (season in post.seasons.dropLast(1)) {
            val seasonRaw = call(
                withQuery(apiUrl("episodes.php"), mapOf("s" to season.id, "series" to anime.url, "page" to "1")),
            ) ?: continue
            add(NetMirrorParsing.episodes(seasonRaw), season.number, true)
        }

        return episodes.distinctBy { it.url }.sortedBy { it.episode_number }
    }

    // =============================== Videos ===============================

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> = listOf(
        Hoster(hosterUrl = episode.url, hosterName = "NetMirror"),
    )

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val episodeId = hoster.hosterUrl
        // The site's own player asks /play.php for a signed token, then asks playlist.php on the
        // player host with that token; without it every HLS link comes back as "in=unknown" and
        // the playlist is empty (the player then says "unrecognized file format").
        val playRaw = postForm("$baseUrl/play.php", mapOf("id" to episodeId)) ?: signIn()
        val play = NetMirrorParsing.playInfo(playRaw)
        val origin = play?.first?.let { runCatching { it.toHttpUrl().newBuilder().build() }.getOrNull() }
            ?.let { "${it.scheme}://${it.host}" }
        val playToken = play?.second
        val raw = if (origin != null && playToken != null) {
            call(
                withQuery(
                    "$origin/playlist.php",
                    mapOf(
                        "id" to episodeId,
                        "t" to (hoster.hosterUrl),
                        "tm" to (System.currentTimeMillis() / 1000).toString(),
                        "h" to playToken,
                    ),
                ),
            )
        } else {
            null
        } ?: call(withQuery(apiUrl("playlist.php"), mapOf("id" to episodeId))) ?: signIn()

        val playlist = NetMirrorParsing.playlist(raw)
        if (playlist.sources.isEmpty()) return emptyList()

        // The unsigned links ("in=unknown") are an empty playlist; say so instead of handing the
        // player something it can only report as a load failure.
        if (playlist.sources.all { it.url.contains("in=unknown") }) {
            throw Exception(
                "NetMirror: السيرفر رجّع روابط من غير توقيع. سجّل الدخول من «فتح في WebView» " +
                    "على $baseUrl ثم أعد المحاولة.\n" +
                    "NetMirror returned unsigned stream links. Sign in from the app's WebView on " +
                    "$baseUrl and try again.",
            )
        }

        val base = origin ?: baseUrl
        val subtitles = playlist.subtitles.map { Track(it.url, it.label) }
        val headers = headers.newBuilder()
            .add("Referer", "$baseUrl/home?app=1")
            .build()

        val out = mutableListOf<Video>()
        for (source in playlist.sources) {
            val url = if (source.url.startsWith("http")) source.url else "$base$source.url"
            val height = NetMirrorParsing.qualityHeight(source.label)
            // The master playlist only points at the quality playlists; handing those over directly
            // keeps the player off the site's own host.
            val variants = call(url)?.let { NetMirrorParsing.variants(it) }.orEmpty()
            if (variants.isEmpty()) {
                out += Video(
                    videoUrl = url,
                    videoTitle = listOfNotNull(platform, source.label.ifEmpty { null }, height?.let { "${it}p" })
                        .distinct().joinToString(" "),
                    resolution = height,
                    headers = headers,
                    subtitleTracks = subtitles,
                )
            } else {
                for (variant in variants) {
                    val h = Regex("""/(\d{3,4})p/""").find(variant)?.groupValues?.get(1)?.toIntOrNull()
                        ?: height
                    out += Video(
                        videoUrl = variant,
                        videoTitle = listOfNotNull(platform, h?.let { "${it}p" })
                            .distinct().joinToString(" "),
                        resolution = h,
                        headers = headers,
                        subtitleTracks = subtitles,
                    )
                }
            }
        }
        return out.distinctBy { it.videoUrl }.sortedByDescending { it.resolution ?: 0 }
    }
}

private val PLATFORMS = listOf("Netflix", "Prime Video", "Hotstar", "Disney+")
private const val DEFAULT_PLATFORM = "Netflix"
private const val PAGE_SIZE = 20
private const val DEFAULT_DOMAIN = "https://net11.cc"
private const val PREF_DOMAIN = "domain"
private const val PREF_PLATFORM = "platform"
private const val FALLBACK_UA =
    "Mozilla/5.0 (Linux; Android 12; SM-A125F) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
