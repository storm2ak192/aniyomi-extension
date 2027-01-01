package eu.kanade.tachiyomi.animeextension.ar.animewitcher

import android.widget.Toast
import androidx.preference.EditTextPreference
import eu.kanade.tachiyomi.animesource.model.HttpServer
import extensions.utils.QualityUtils
import java.util.Locale
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import extensions.utils.Source
import extensions.utils.get
import extensions.utils.parseAs
import extensions.utils.post
import extensions.utils.toJsonBody
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import extensions.utils.FileSize

class AnimeWitcher : Source() {

    // ============================== Debug ================================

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



    /** The app starts this local server before handing a link to an external player; without one it reports a start failure. */
    override fun createHttpServer(): HttpServer? = HttpServer()

    // ============================ Properties ==============================

    override val name = "AnimeWitcher"

    override val lang = "ar"

    override val baseUrl: String
        get() = QualityUtils.normalizeDomain(preferences.getString(PREF_DOMAIN, DEFAULT_DOMAIN), DEFAULT_DOMAIN)

    override val supportsLatest = true

    private val firebaseProject = "animewitcher-1c66d"
    private val firebaseApiKey = "AIzaSyAcbWRwfFNnCpoydDXlEALWnM_TYVcJOMU"

    @Volatile
    private var algoliaAppId = "QVHT7NPEJG"

    @Volatile
    private var algoliaApiKey = "ce13098070fa521b536571bafbcfc083"

    private val serverWordsCache = ConcurrentHashMap<String, JsonObject?>()

    // =============================== Json ================================

    // Handles both Algolia (flat: "key":"value") and Firestore (wrapped: "key":{"stringValue":"value"})
    private fun JsonObject.str(key: String): String? {
        val v = this[key] ?: return null
        return when {
            v is JsonPrimitive -> v.contentOrNull?.takeUnless { it.isBlank() }
            v is JsonObject -> (v["stringValue"] as? JsonPrimitive)?.contentOrNull?.takeUnless { it.isBlank() }
            else -> null
        }
    }

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    private fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray

    private suspend fun algoliaQuery(index: String, params: String): JsonObject? = try {
        algoliaQueryInner(index, params)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        refreshAlgoliaKeys()
        try {
            algoliaQueryInner(index, params)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun algoliaQueryInner(index: String, params: String): JsonObject {
        val headers = Headers.headersOf(
            "X-Algolia-Application-Id",
            algoliaAppId,
            "X-Algolia-API-Key",
            algoliaApiKey,
            "User-Agent",
            "Algolia for Android (3.27.0); Android (16)",
            "Content-Type",
            "application/json; charset=UTF-8",
        )
        val body = buildJsonObject { put("params", params) }.toString().toJsonBody()

        // Same fallback chain as the official Algolia SDK: dsn -> direct -> dhn.
        val hosts = listOf(
            "https://$algoliaAppId-dsn.algolia.net",
            "https://$algoliaAppId.algolia.net",
            "https://$algoliaAppId-dhn.algolia.net",
        )
        var lastError: Throwable? = null
        for (host in hosts) {
            try {
                val response = client.post(
                    "$host/1/indexes/$index/query",
                    headers,
                    body,
                    ensureSuccess = false,
                )
                if (!response.isSuccessful) {
                    lastError = IllegalStateException("Algolia HTTP ${response.code}")
                    continue
                }
                val parsed = response.parseAs<JsonObject>()
                return parsed
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("Algolia unreachable")
    }

    private suspend fun refreshAlgoliaKeys() {
        try {
            val res = firestoreGet("Settings/constants") ?: return
            val fields = res.obj("fields") ?: return

            fields.obj("search_settings")?.obj("mapValue")?.obj("fields")?.let { s ->
                val newAppId = s.str("app_id_v3") ?: s.str("app_id") ?: s.str("app_id_v2")
                val newApiKey = s.str("api_key")
                if (!newAppId.isNullOrBlank() && !newApiKey.isNullOrBlank()) {
                    algoliaAppId = newAppId
                    algoliaApiKey = newApiKey
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun firestoreDocUrl(path: String): String = "https://firestore.googleapis.com/v1/projects/$firebaseProject" +
        "/databases/(default)/documents/$path?key=$firebaseApiKey"

    private suspend fun firestoreGet(path: String): JsonObject? {
        repeat(2) { attempt ->
            try {
                val response = client.get(firestoreDocUrl(path), Headers.headersOf(), ensureSuccess = false)
                if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code}")
                return response.parseAs<JsonObject>()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                if (attempt == 1) return null
            }
        }
        return null
    }

    private fun encode(path: String): String = URLEncoder.encode(path, "utf-8").replace("+", "%20")

    private fun qualityInt(quality: String?): Int = quality?.filter { it.isDigit() }?.toIntOrNull() ?: 0

    // =============================== Cards ================================

    private fun JsonObject.toSAnime(): SAnime? {
        val title = str("name") ?: return null
        val id = str("anime_id") ?: str("objectID") ?: return null
        return SAnime.create().apply {
            url = id
            this.title = title
            thumbnail_url = str("poster_uri")
        }
    }

    // ============================== Popular ==============================

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val pageParam = (page - 1).coerceAtLeast(0)
        val attributes =
            URLEncoder.encode(
                "[\"name\",\"anime_id\",\"objectID\",\"poster_uri\",\"episode_id\",\"episode_name\"]",
                "utf-8",
            )
        val res = algoliaQuery("recent", "attributesToRetrieve=$attributes&hitsPerPage=30&page=$pageParam&query=")
            ?: return AnimesPage(emptyList(), false)

        val hits = res.arr("hits") ?: return AnimesPage(emptyList(), false)
        val items = hits.mapNotNull { (it as? JsonObject)?.toSAnime() }
        val nbPages = res["nbPages"]?.jsonPrimitive?.content?.toIntOrNull() ?: pageParam + 1
        return AnimesPage(items, pageParam < nbPages - 1)
    }

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = getPopularAnime(page)

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val attributes =
            URLEncoder.encode("[\"objectID\",\"name\",\"poster_uri\",\"anime_id\"]", "utf-8")
        val res = algoliaQuery("series", "attributesToRetrieve=$attributes&hitsPerPage=50&page=0&query=$q")
            ?: return AnimesPage(emptyList(), false)

        val hits = res.arr("hits") ?: return AnimesPage(emptyList(), false)
        return AnimesPage(hits.mapNotNull { (it as? JsonObject)?.toSAnime() }, false)
    }

    // ============================== Details ===============================

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val animeId = anime.url
        val escaped = animeId.replace("\"", "\\\"")
        val animeJson = algoliaQuery("series", "filters=objectID:\"$escaped\"")
            ?.arr("hits")?.mapNotNull { it as? JsonObject }?.firstOrNull()
            ?: throw Exception("Anime not found")

        val details = animeJson.obj("details")

        return anime.apply {
            title = animeJson.str("name") ?: title
            description = animeJson.str("story")
            genre = animeJson.arr("tags")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.joinToString(", ")
            thumbnail_url = animeJson.str("poster_uri") ?: thumbnail_url
            status = if (details?.str("state") == "مكتمل") SAnime.COMPLETED else SAnime.ONGOING
        }
    }

    // ============================== Episodes ==============================

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val animeId = anime.url
        val escaped = animeId.replace("\"", "\\\"")
        val animeJson = algoliaQuery("series", "filters=objectID:\"$escaped\"")
            ?.arr("hits")?.mapNotNull { it as? JsonObject }?.firstOrNull()
        if (animeJson == null) throw Exception("AnimeWitcher: Algolia query failed for \"$animeId\"")

        val docRef = animeJson.str("doc_ref") ?: animeJson.str("path") ?: "anime_list/$animeId"
        val cleanPath = docRef.substringAfter("anime_list/").removePrefix("/")

        val summary = firestoreGet("anime_list/${encode(cleanPath)}/episodes_summery/summery")
        val summaryValues = summary
            ?.obj("fields")?.obj("episodes")?.obj("arrayValue")?.arr("values")
        if (summaryValues == null) throw Exception("AnimeWitcher: episodes_summery failed for \"$cleanPath\"")
        summaryValues.forEachIndexed { i, v ->
        }
        return summaryValues.mapNotNull { v ->
            val epFields = (v as? JsonObject)?.obj("mapValue")?.obj("fields")
            if (epFields == null) return@mapNotNull null
            val docId = epFields.str("doc_id")
            if (docId == null) return@mapNotNull null
            val translated = epFields.obj("title_translated")?.obj("mapValue")?.obj("fields")
            val epName = translated?.str("ar") ?: epFields.str("name") ?: "الحلقة $docId"
            val numberField = epFields.obj("number")
            val numberStr = numberField?.str("integerValue") ?: numberField?.str("stringValue")

            SEpisode.create().apply {
                url = "$cleanPath|$docId"
                name = epName
                episode_number = (numberStr?.toIntOrNull() ?: 1).toFloat()
                preview_url = epFields.str("thumb_uri") ?: animeJson.str("poster_uri")
            }
        }.sortedBy { it.episode_number }
    }

    // =============================== Videos ===============================

    private data class ServerModel(
        val name: String,
        val link: String,
        val quality: String?,
        val originalLink: String?,
    )

    private suspend fun fetchServers(animePath: String, episodeId: String): List<ServerModel> {
        val path = "anime_list/${encode(animePath)}/episodes/${encode(episodeId)}/servers2/all_servers"
        firestoreGet(path)?.obj("fields")?.obj("servers")?.obj("arrayValue")?.arr("values")
            ?.let { values ->
                val list = values.mapNotNull { v ->
                    val f = (v as? JsonObject)?.obj("mapValue")?.obj("fields") ?: return@mapNotNull null
                    val n = f.str("name") ?: return@mapNotNull null
                    val l = f.str("link") ?: return@mapNotNull null
                    ServerModel(n, l, f.str("quality"), f.str("original_link"))
                }
                if (list.isNotEmpty()) return list.sortedByDescending { qualityInt(it.quality) }
            }

        // Fallback: the per-server collection.
        val coll = "anime_list/${encode(animePath)}/episodes/${encode(episodeId)}/servers"
        firestoreGet(coll)?.arr("documents")?.let { docs ->
            return docs.mapNotNull { d ->
                val f = (d as? JsonObject)?.obj("fields") ?: return@mapNotNull null
                if (f.str("visible") == "false") return@mapNotNull null
                val n = f.str("name") ?: return@mapNotNull null
                val l = f.str("link") ?: return@mapNotNull null
                ServerModel(n, l, f.str("quality"), f.str("original_link"))
            }.sortedByDescending { qualityInt(it.quality) }
        }
        return emptyList()
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val parts = episode.url.split("|")
        if (parts.size < 2) return emptyList()
        val servers = fetchServers(parts[0], parts[1])

        return servers.map { s ->
            Hoster(
                hosterUrl = s.link,
                hosterName = listOf(s.name, s.quality).filterNotNull().joinToString(" "),
                memo = buildJsonObject {
                    put("path", parts[0])
                    put("ep", parts[1])
                    put("name", s.name)
                    put("orig", s.originalLink ?: "")
                },
            )
        }
    }

    private fun String.htmlDecode(): String = replace("&" + "amp;", "&")

    private suspend fun serverWords(serverName: String): JsonObject? {
        serverWordsCache[serverName]?.let { return it }
        val fields = firestoreGet("Settings/servers/servers/${encode(serverName)}")?.obj("fields")
        serverWordsCache[serverName] = fields
        return fields
    }

    // A marker that no longer exists in a page must never hand back the whole page. It used to:
    // substringAfter() returns the full string when the marker is missing, so a server page that
    // changed put an entire HTML document into the video url. That bloat rides along inside the
    // hoster list the player receives, and a list big enough makes the app die with
    // TransactionTooLargeException, which is what picking a server in the chooser could do.
    // Anything that is not a short link is treated as "not found" now.
    private fun String.betweenMarkers(start: String?, end: String?): String? {
        if (start == null || end == null) return null
        val from = indexOf(start)
        if (from < 0) return null
        val afterStart = from + start.length
        val to = indexOf(end, afterStart)
        if (to < 0) return null
        return substring(afterStart, to)
    }

    private fun String?.asUrlPart(maxLength: Int = 512): String? {
        val value = this
            ?.trim()
            ?.replace("\">", "")
            ?.removePrefix("amp;")
            ?.trim()
            ?: return null
        if (value.isEmpty() || value.length > maxLength) return null
        if (value.any { it == '<' || it == '>' || it == ' ' || it == '\n' || it == '\r' }) return null
        return value
    }

    private suspend fun resolveServer(name: String, link: String, originalLink: String?): String? {
        val words = serverWords(name)
        val w1 = words?.str("word1")
        val w2 = words?.str("word2")

        // A server link can point straight at the video file. Reading that body would pull
        // hundreds of megabytes into a string and take the app down, so only markup is read.
        suspend fun pageBody(url: String): String = try {
            client.get(url.toHttpUrl(), Headers.headersOf("User-Agent", "Mozilla/5.0")).use { res ->
                val type = res.header("Content-Type").orEmpty()
                val length = res.body.contentLength()
                val media = type.startsWith("video/", true) || type.startsWith("audio/", true) ||
                    type.contains("octet-stream", true) || type.contains("mpegurl", true)
                when {
                    media -> ""
                    length > MAX_PAGE_BYTES -> ""
                    else -> res.body.string()
                }
            }
        } catch (_: Throwable) {
            ""
        }

        return when (name.uppercase()) {
            // MediaFire: scrape the direct download link off the file page.
            "MF" -> {
                val html = pageBody(link)
                Regex("""https?://download[\\w.-]*\\.mediafire\\.com/[^"'\\s<>]+""").find(html)?.value ?: link
            }

            // StreamTape: the video url is assembled from two script fragments.
            "ST" -> {
                val html = pageBody(link)
                val robot = Regex(
                    """robotlink'\\)\\.innerHTML\\s*=\\s*'([^']+)'\\s*\\+\\s*'([^']+)'""",
                ).find(html)
                when {
                    robot != null -> {
                        val u = robot.groupValues[1] + robot.groupValues[2]
                        when {
                            u.startsWith("//") -> "https:$u"
                            u.startsWith("http") -> u
                            else -> "https://streamtape.com/$u"
                        }
                    }

                    else -> Regex("""id="videolink"[^>]*>([^<]+)<""").find(html)?.groupValues?.get(1)
                        ?.let {
                            when {
                                it.startsWith("//") -> "https:$it"
                                it.startsWith("http") -> it
                                else -> null
                            }
                        }
                }
            }

            "MG", "BU" -> link

            "QI" -> originalLink ?: link

            "PD" -> {
                // A link that already points at pixeldrain's file api plays as it is, and it must
                // never be fetched: reading that body would pull the whole video into memory and
                // take the app down, which is exactly what this server did.
                if (PD_API_FILE.containsMatchIn(link)) return link
                // /u/{id} plays directly through the api endpoint.
                val html = pageBody(link)
                val og = Regex("""<meta property="og:video" content="([^"]+)""").find(html)?.groupValues?.get(1)
                if (!og.isNullOrEmpty()) return og.htmlDecode()
                val uid = PD_LINK.find(link)?.groupValues?.get(1)
                    ?: Regex("(/u/[A-Za-z0-9_-]+)").find(html)?.groupValues?.get(1)?.substringAfter("/")
                    ?: return link
                "https://pixeldrain.com/api/video/$uid"
            }

            "VT" -> {
                val w3 = words?.str("word3")
                val w4 = words?.str("word4")
                if (w1 == null || w2 == null || w3 == null || w4 == null) return null
                val res1 = pageBody(link)
                if (res1.isBlank()) return null
                val part1 = res1.betweenMarkers(w1, w2)?.replace("\">", "")?.trim() ?: return null
                val res2 = pageBody("https://vidtube.one$part1")
                if (res2.isBlank()) return null
                val direct = res2.betweenMarkers(w3, w4) ?: return null
                "https://$direct"
            }

            "AR" -> try {
                client.get(link.toHttpUrl(), Headers.headersOf()).request.url.toString()
            } catch (_: Throwable) {
                null
            }

            "WC" -> try {
                val noRedirect = client.newBuilder().followRedirects(false).build()
                noRedirect.get(link.toHttpUrl(), Headers.headersOf()).header("Location") ?: link
            } catch (_: Throwable) {
                null
            }

            else -> {
                // KF + unknown servers scrape their direct link between two marker words
                if (w1 == null || w2 == null) return null
                val res = pageBody(link)
                if (res.isBlank()) return null
                val extracted = res.betweenMarkers(w1, w2)?.replace("amp;", "") ?: return null
                when {
                    extracted.startsWith("http") -> extracted
                    extracted.isBlank() -> null
                    else -> "https://$extracted"
                }
            }
        }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val memo = hoster.memo
        val name = memo["name"]?.jsonPrimitive?.contentOrNull ?: return emptyList()
        val path = memo["path"]?.jsonPrimitive?.contentOrNull ?: return emptyList()
        val ep = memo["ep"]?.jsonPrimitive?.contentOrNull ?: return emptyList()
        val originalLink = memo["orig"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

        val url = resolveServer(name, hoster.hosterUrl, originalLink)
            ?.trim()
            ?.takeIf { it.isNotBlank() && !it.startsWith("<") && it.length <= MAX_URL_LENGTH && !it.contains("<html", true) && !it.contains('\n') }
            ?: return emptyList()

        val headers = if (name.uppercase() == "KF") {
            Headers.headersOf("Referer", "https://krakenfiles.com/", "User-Agent", "Mozilla/5.0")
        } else {
            Headers.headersOf("User-Agent", "Mozilla/5.0")
        }

        // A direct file carries its own size; an HLS playlist has none, so it stays unlabelled.
        val size = FileSize.of(client, url, headers)
        return listOf(
            Video(
                videoUrl = url,
                videoTitle = FileSize.withSize(hoster.hosterName, size),
                resolution = hoster.hosterName.filter { it.isDigit() }
                    .takeIf { it.isNotBlank() }
                    ?.toIntOrNull(),
                headers = headers,
            ),
        )
    }
}

private val PD_API_FILE = Regex("""pixeldrain\.com/api/(?:file|video)/[A-Za-z0-9_-]+""")
private val PD_LINK = Regex("""pixeldrain\.com/(?:api/(?:file|video)/|u/|l/)([A-Za-z0-9_-]+)""")
private const val MAX_PAGE_BYTES = 8L * 1024L * 1024L
private const val MAX_URL_LENGTH = 4096
private const val DEFAULT_DOMAIN = "https://animewitcher.com"
private const val PREF_DOMAIN = "domain"

