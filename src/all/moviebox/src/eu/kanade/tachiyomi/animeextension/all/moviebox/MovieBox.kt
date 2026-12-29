package eu.kanade.tachiyomi.animeextension.all.moviebox

import android.webkit.CookieManager
import androidx.preference.ListPreference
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
import extensions.utils.Source
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.util.UUID
import java.util.TimeZone

class MovieBox : Source() {

    // Local HTTP server so an episode can be opened in an external player.
    override fun createHttpServer(): HttpServer? = HttpServer()


    override val name = "MovieBox"
    override val lang = "all"
    override val baseUrl = "https://movieboxhd.net"
    override val supportsLatest = false

    private val api = "https://h5-api.aoneroom.com/wefeed-h5api-bff"

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_REGION
            title = "Region hint"
            summary = "%s. Sends a country hint to MovieBox, like a VPN for the catalog. Default: Auto (your own network). The video server still decides by your real IP."
            entries = REGION_NAMES
            entryValues = REGION_VALUES
            setDefaultValue("auto")
        }.also(screen::addPreference)
        ListPreference(screen.context).apply {
            key = PREF_SUB
            title = "Preferred subtitle language"
            summary = "%s. Subtitles in this language are listed first."
            entries = arrayOf("Arabic", "English", "French", "Spanish", "Turkish")
            entryValues = arrayOf("ar", "en", "fr", "es", "tr")
            setDefaultValue("ar")
        }.also(screen::addPreference)
    }

    // ============================== Network ===============================

    private val jp = Json { ignoreUnknownKeys = true }

    private fun JsonObject.str(k: String) = this[k]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
    private fun JsonObject.obj(k: String) = this[k] as? JsonObject
    private fun JsonObject.arr(k: String) = (this[k] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

    private val region: String
        get() = preferences.getString(PREF_REGION, "auto") ?: "auto"

    // Stable per-install id, the same header the web player sends (localStorage "ath_loc_uuid").
    private val deviceAid: String
        get() = preferences.getString(PREF_AID, null) ?: UUID.randomUUID().toString().also {
            preferences.edit().putString(PREF_AID, it).apply()
        }

    // The site's own web player sends these four headers on /detail and /subject/play; without
    // them the server answers every play request with a 23-second "update the app" promo clip
    // instead of the real stream list (checked Dec 29, 2026).
    private fun webPlayerHeaders(b: Headers.Builder): Headers.Builder = b
        .add("X-No-High-Risk-Restrict", "0")
        .add("X-Vip-Restrict", "1")
        .add("x-u-aid", deviceAid)
        // The values end with a non-breaking space (U+00A0), exactly like the site's own player;
        // a plain space is rejected with the promo clip.
        .addUnsafeNonAscii("x-fetc-url", "h5sec\u00A0")
        .addUnsafeNonAscii("x-fetch-thief", "everyday\u00A0")

    // A signed-in session from the app's WebView (Open in WebView) is what unlocks the media urls;
    // without it the API answers with the title and the qualities but no url.
    private fun webViewCookies(url: String): String? =
        runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()?.takeIf { it.isNotBlank() }

    // The session cookie is set on the site domain; the API sits on another host, so both are sent.
    private fun sessionCookies(): String? = listOfNotNull(webViewCookies(baseUrl), webViewCookies(api))
        .distinct().joinToString("; ").takeIf { it.isNotBlank() }

    private fun baseHeaders(): Headers = webPlayerHeaders(
        Headers.Builder()
            .add("User-Agent", UA)
            .add("Accept", "application/json")
            .add("Referer", "$baseUrl/")
            .add("Origin", baseUrl)
            .add("X-Client-Info", "{\"timezone\":\"${TimeZone.getDefault().id}\"}")
            .add("X-Request-Lang", "en")
            .apply { if (region != "auto" && region.isNotEmpty()) add("X-Forwarded-For", region) }
            .apply { sessionCookies()?.let { add("Cookie", it) } },
    ).build()

    private fun saveToken(res: Response) {
        val x = res.header("x-user") ?: return
        val t = try {
            jp.parseToJsonElement(x).jsonObject.str("token")
        } catch (e: Exception) {
            null
        }
        if (!t.isNullOrBlank()) preferences.edit().putString(PREF_TOKEN, t).apply()
    }

    private fun token(): String {
        val cached = preferences.getString(PREF_TOKEN, "").orEmpty()
        if (cached.isNotBlank()) return cached
        val req = Request.Builder().url("$api/home?host=moviebox.ph").headers(baseHeaders()).get().build()
        client.newCall(req).execute().use { res ->
            saveToken(res)
            res.body.string()
        }
        return preferences.getString(PREF_TOKEN, "").orEmpty()
    }

    private fun send(build: (String) -> Request): JsonObject {
        var tk = token()
        repeat(2) { attempt ->
            val text = client.newCall(build(tk)).execute().use { res ->
                saveToken(res)
                res.body.string()
            }
            val obj = try {
                jp.parseToJsonElement(text).jsonObject
            } catch (e: Exception) {
                throw Exception("MovieBox: unexpected answer from the server (${text.take(80)})")
            }
            val code = obj["code"]?.jsonPrimitive?.intOrNull ?: 0
            if (code == 0) return obj
            if (attempt == 0) {
                preferences.edit().remove(PREF_TOKEN).apply()
                tk = token()
            } else {
                throw Exception("MovieBox: ${obj.str("message") ?: "request failed"} (code $code)")
            }
        }
        throw Exception("MovieBox: request failed")
    }

    private fun get(path: String): JsonObject = send { tk ->
        Request.Builder().url("$api$path")
            .headers(
                baseHeaders().newBuilder()
                    .add("Authorization", "Bearer $tk")
                    .apply { sessionCookies()?.let { add("Cookie", it) } }
                    .build(),
            )
            .get().build()
    }

    private fun post(path: String, body: String): JsonObject = send { tk ->
        Request.Builder().url("$api$path")
            .headers(baseHeaders().newBuilder().add("Authorization", "Bearer $tk").build())
            .post(body.toRequestBody("application/json".toMediaType())).build()
    }

    // ============================== Listings ==============================

    private fun toAnime(o: JsonObject): SAnime? {
        val id = o.str("subjectId") ?: return null
        val dp = o.str("detailPath") ?: return null
        val type = o["subjectType"]?.jsonPrimitive?.intOrNull ?: 1
        var title = o.str("title") ?: return null
        title = title.replace(Regex("\\s+S\\d+(-S?\\d+)?$"), "")
        return SAnime.create().apply {
            url = "$id|$dp|$type"
            this.title = title
            thumbnail_url = o.obj("cover")?.str("url")
        }
    }

    private fun pageOf(list: List<JsonObject>, hasMore: Boolean): AnimesPage {
        val seen = LinkedHashSet<String>()
        val out = mutableListOf<SAnime>()
        for (o in list) {
            val a = toAnime(o) ?: continue
            if (seen.add(a.url.substringBefore("|"))) out += a
        }
        return AnimesPage(out, hasMore)
    }

    private fun trending(tab: Int, page: Int): AnimesPage {
        val d = get("/subject/trending?tabId=$tab&page=$page&perPage=24").obj("data")
        val items = d?.arr("subjectList").orEmpty()
        val more = d?.obj("pager")?.str("hasMore")?.toBooleanStrictOrNull() ?: (items.size >= 24)
        return pageOf(items, more)
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage = trending(0, page)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = AnimesPage(emptyList(), false)

    private class BrowseFilter : AnimeFilter.Select<String>("Browse (when search is empty)", arrayOf("Trending", "Movies", "TV series", "Animation"))

    override fun getFilterList() = AnimeFilterList(BrowseFilter())

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isBlank()) {
            val sel = filters.filterIsInstance<BrowseFilter>().firstOrNull()?.state ?: 0
            return trending(intArrayOf(0, 2, 5, 8)[sel], page)
        }
        val body = JsonObject(
            mapOf(
                "keyword" to kotlinx.serialization.json.JsonPrimitive(query.trim()),
                "page" to kotlinx.serialization.json.JsonPrimitive(page),
                "perPage" to kotlinx.serialization.json.JsonPrimitive(20),
                "subjectType" to kotlinx.serialization.json.JsonPrimitive(0),
            ),
        ).toString()
        val d = post("/subject/search", body).obj("data")
        val items = d?.arr("items").orEmpty()
        val more = d?.obj("pager")?.str("hasMore")?.toBooleanStrictOrNull() ?: false
        return pageOf(items, more)
    }

    // ============================== Details ===============================

    private fun detail(anime: SAnime): JsonObject {
        val dp = anime.url.split("|").getOrNull(1).orEmpty()
        return get("/detail?detailPath=$dp").obj("data") ?: throw Exception("MovieBox: title not found")
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val d = detail(anime)
        val s = d.obj("subject") ?: return anime
        return anime.apply {
            title = s.str("title")?.replace(Regex("\\s+S\\d+(-S?\\d+)?$"), "") ?: title
            description = buildString {
                append(s.str("description").orEmpty())
                s.str("imdbRatingValue")?.takeIf { it.isNotBlank() && it != "0" && it != "0.0" }?.let { append("\n\nIMDb: $it") }
                s.str("releaseDate")?.takeIf { it.isNotBlank() }?.let { append("\nRelease: $it") }
                s.str("countryName")?.takeIf { it.isNotBlank() }?.let { append("\nCountry: $it") }
            }.trim()
            thumbnail_url = s.obj("cover")?.str("url") ?: thumbnail_url
            genre = s.str("genre")?.split(",")?.joinToString(", ") { it.trim() }
            status = SAnime.UNKNOWN
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val p = anime.url.split("|")
        val id = p[0]
        val dp = p[1]
        val type = p.getOrNull(2)?.toIntOrNull() ?: 1
        if (type == 1) {
            return listOf(
                SEpisode.create().apply {
                    url = "$id|$dp|0|0"
                    name = "Movie"
                    episode_number = 1f
                },
            )
        }
        val seasons = detail(anime).obj("resource")?.arr("seasons").orEmpty()
        val out = mutableListOf<SEpisode>()
        var n = 0
        val list = seasons.mapNotNull { s ->
            val se = s["se"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
            if (se <= 0) null else se to s
        }.sortedBy { it.first }
        for ((se, s) in list) {
            val max = s["maxEp"]?.jsonPrimitive?.intOrNull ?: 0
            val listed = s.str("allEp").orEmpty().split(",").mapNotNull { it.trim().toIntOrNull() }.sorted()
            val eps = if (listed.isNotEmpty()) listed else (1..max).toList()
            for (ep in eps) {
                n++
                out += SEpisode.create().apply {
                    url = "$id|$dp|$se|$ep"
                    name = "S$se E$ep"
                    episode_number = n.toFloat()
                }
            }
        }
        if (out.isEmpty()) {
            out += SEpisode.create().apply {
                url = "$id|$dp|1|1"
                name = "S1 E1"
                episode_number = 1f
            }
        }
        return out.reversed()
    }

    private fun playCall(host: String, id: String, dp: String, se: String, ep: String, nbsp: Boolean): JsonObject? = try {
        val b = Headers.Builder()
            .add("User-Agent", UA)
            .add("Accept", "application/json")
            .add("X-Client-Info", "{\"timezone\":\"${TimeZone.getDefault().id}\"}")
            .add("X-Source", "")
            .add("Referer", "$baseUrl/detail/$dp")
            .add("X-No-High-Risk-Restrict", "0")
            .add("X-Vip-Restrict", "1")
            .add("x-u-aid", deviceAid)
            .apply {
                if (nbsp) {
                    addUnsafeNonAscii("x-fetc-url", "h5sec\u00A0")
                    addUnsafeNonAscii("x-fetch-thief", "everyday\u00A0")
                } else {
                    add("x-fetc-url", "h5sec")
                    add("x-fetch-thief", "everyday")
                }
            }
            .apply { sessionCookies()?.let { add("Cookie", it) } }
            .apply { if (region != "auto" && region.isNotEmpty()) add("X-Forwarded-For", region) }
        val q = "subjectId=$id&detailPath=$dp" + if (se.isNotBlank() && ep.isNotBlank()) "&se=$se&ep=$ep" else ""
        send { tk ->
            Request.Builder()
                .url("$host/wefeed-h5api-bff/subject/play?$q")
                .headers(b.add("Authorization", "Bearer $tk").build())
                .get().build()
        }.obj("data")
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    // =============================== Videos ===============================

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> =
        listOf(Hoster(hosterUrl = episode.url, hosterName = "MovieBox"))

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val p = hoster.hosterUrl.split("|")
        val id = p[0]
        val dp = p[1]
        val se = p[2]
        val ep = p[3]
        val domain = get("/media-player/get-domain").str("data")?.trimEnd('/')
            ?: throw Exception("MovieBox: could not get the player server")
        val referer = "$baseUrl/detail/$dp"
        // The same play call is tried against every host and both spellings of the two marker
        // headers (the site sends a non-breaking space at the end; a plain space is answered with
        // the promo clip), and the first answer with a real media url wins.
        var streams: List<JsonObject> = emptyList()
        var diag = ""
        // A movie asks with se=0&ep=0 and a series with its own se/ep; asking the wrong way round
        // answers with an empty stream list, so both shapes are tried.
        val shapes = if (se == "0" || ep == "0") listOf(se to ep, "1" to "1", "" to "") else listOf(se to ep, "0" to "0", "" to "")
        for (host in listOf(domain, "https://movieboxhd.net", api).distinct()) {
            for (nbsp in listOf(true, false)) {
              for ((se2, ep2) in shapes) {
                val d = playCall(host, id, dp, se2, ep2, nbsp) ?: continue
                val all = d.arr("streams")
                // A real episode is minutes long; the promo clip the server falls back to is 23s.
                val playable = all.filter {
                    (it.str("url") ?: "").isNotBlank() &&
                        ((it["duration"]?.jsonPrimitive?.intOrNull ?: 0) > 120)
                }
                if (playable.isNotEmpty()) {
                    streams = playable
                }
                if (diag.isEmpty()) {
                    diag = "host=${host.substringAfter("//")} nbsp=$nbsp se=$se2 ep=$ep2 streams=${all.size}"
                }
                if (streams.isNotEmpty()) break
              }
              if (streams.isNotEmpty()) break
            }
            if (streams.isNotEmpty()) break
        }
        if (streams.isEmpty()) {
            throw Exception(
                "MovieBox مبيرجّعش روابط تشغيل للحلقة دي. جرّب حلقة تانية أو غيّر «Region hint» في إعدادات الإضافة.\n" +
                    "MovieBox returned no playable stream for this episode.\n[diag $diag]",
            )
        }
        val pref = preferences.getString(PREF_SUB, "ar") ?: "ar"
        val subs = try {
            val first = streams.first()
            val c = send { tk ->
                Request.Builder()
                    .url("$domain/wefeed-h5api-bff/subject/caption?format=${first.str("format") ?: "MP4"}&id=${first.str("id")}&subjectId=$id&detailPath=$dp")
                    .headers(
                        Headers.Builder().add("User-Agent", UA).add("Accept", "application/json")
                            .add("X-Source", "").add("Referer", referer).add("Authorization", "Bearer $tk").build(),
                    ).get().build()
            }
            c.obj("data")?.arr("captions").orEmpty().mapNotNull { o ->
                val u = o.str("url") ?: return@mapNotNull null
                o.str("lan").orEmpty() to Track(u, o.str("lanName") ?: o.str("lan") ?: "sub")
            }.filter { it.first == pref || it.first == "en" }
                .sortedBy { if (it.first == pref) 0 else 1 }.map { it.second }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
        val vh = Headers.Builder().add("User-Agent", UA).add("Referer", "$domain/")
            .apply { if (region != "auto" && region.isNotEmpty()) add("X-Forwarded-For", region) }
            .build()
        // HD qualities come back VIP-locked with an empty url for a guest; keeping them would put
        // an unplayable entry first in the list, which is what the player reports as
        // "no available video".
        return streams.mapNotNull { s ->
            val u = s.str("url")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val h = s.str("resolutions")?.toIntOrNull()
            Video(
                videoUrl = u,
                videoTitle = if (h != null) "${h}p" else "MP4",
                resolution = h,
                headers = vh,
                subtitleTracks = subs,
            )
        }.sortedByDescending { it.resolution ?: 0 }
    }
}

// MovieBox now only hands out media urls to a signed-in session: the title page works, but the
// play call answers with the 23-second promo clip (or no stream) until the account is signed in.
private val SIGN_IN_HINT = (
    "MovieBox بقت محتاجة تسجيل دخول: افتح movieboxhd.net من «فتح في WebView» جوه التطبيق، " +
        "سجّل الدخول مرة واحدة (جوجل أو إيميل)، وبعد كده الإضافة هتشغّل الحلقات عادي.\n" +
        "MovieBox now only plays for a signed-in session: open movieboxhd.net in the app's WebView " +
        "(Open in WebView), sign in once, then this source plays."
    )

private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
private const val PREF_TOKEN = "guest_token"
private const val PREF_REGION = "region_ip"
private const val PREF_SUB = "sub_lang"
private const val PREF_AID = "device_aid"
private val REGION_NAMES = arrayOf("Auto (my own network)", "Saudi Arabia", "Indonesia", "Egypt", "United States")
private val REGION_VALUES = arrayOf("auto", "188.54.10.20", "114.122.10.5", "41.130.12.34", "8.8.8.8")

