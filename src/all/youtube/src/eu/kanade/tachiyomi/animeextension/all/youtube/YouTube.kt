package eu.kanade.tachiyomi.animeextension.all.youtube

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.HttpServer
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import extensions.utils.Source
import extensions.utils.get
import extensions.utils.post
import extensions.utils.toJsonBody
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * YouTube through the public InnerTube API (no account, no API key).
 * Search (videos / playlists), playlists as episode lists, HLS playback up to 1080p and
 * YouTube's own captions: manual tracks, auto-generated tracks and Arabic auto-translation.
 */
class YouTube : Source() {

    override val name = "YouTube"

    override val lang = "all"

    override val baseUrl = "https://www.youtube.com"

    override val supportsLatest = false

    override fun setupPreferenceScreen(screen: androidx.preference.PreferenceScreen) {}

    override fun createHttpServer(): HttpServer? = HttpServer()

    // =============================== Json ================================

    private fun JsonElement?.obj(): JsonObject? = this as? JsonObject

    private fun JsonElement?.arr(): JsonArray? = this as? JsonArray

    private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.obj(key: String): JsonObject? = this[key].obj()

    private fun JsonObject.arr(key: String): JsonArray? = this[key].arr()

    private fun JsonObject.str(key: String): String? = this[key].str()

    /** "Hello" from {"simpleText": "Hello"} or {"runs": [{"text": "Hello"}]}. */
    private fun JsonElement?.text(): String? {
        val o = this.obj() ?: return this.str()
        o.str("simpleText")?.let { return it }
        o.str("content")?.let { return it }
        val runs = o.arr("runs") ?: return null
        return runs.mapNotNull { it.obj()?.str("text") }.joinToString("").ifBlank { null }
    }

    /** Every object stored under one of [keys], in document order, without descending into a match. */
    private fun JsonElement.collect(keys: Set<String>, out: MutableList<Pair<String, JsonObject>> = mutableListOf()): List<Pair<String, JsonObject>> {
        when (this) {
            is JsonObject -> for ((k, v) in this) {
                if (k in keys && v is JsonObject) out.add(k to v) else v.collect(keys, out)
            }
            is JsonArray -> forEach { it.collect(keys, out) }
            else -> {}
        }
        return out
    }

    private fun JsonElement.firstContinuation(): String? {
        collect(setOf("continuationItemRenderer")).firstNotNullOfOrNull { (_, o) ->
            o.obj("continuationEndpoint")?.obj("continuationCommand")?.str("token")
        }?.let { return it }
        // Newer layouts: continuationItemViewModel > ... > continuationCommand > token
        var token: String? = null
        collect(setOf("continuationItemViewModel")).forEach { (_, o) ->
            o.collect(setOf("continuationCommand")).forEach { (_, c) ->
                c.str("token")?.let { token = it }
            }
        }
        return token
    }

    private fun JsonElement.lastImage(): String? {
        var found: String? = null
        fun walk(e: JsonElement) {
            when (e) {
                is JsonObject -> {
                    val sources = e.arr("sources") ?: e.arr("thumbnails")
                    val url = sources?.lastOrNull().obj()?.str("url")
                    if (found == null && url != null) found = url
                    if (found == null) e.values.forEach { walk(it) }
                }
                is JsonArray -> e.forEach { if (found == null) walk(it) }
                else -> {}
            }
        }
        walk(this)
        return found?.let { if (it.startsWith("//")) "https:$it" else it }
    }

    // ============================== Network ==============================

    private fun webClient() = buildJsonObject {
        put("clientName", "WEB")
        put("clientVersion", "2.20250310.01.00")
        put("hl", "en")
        put("gl", "US")
    }

    private fun iosClient() = buildJsonObject {
        put("clientName", "IOS")
        put("clientVersion", IOS_VERSION)
        put("deviceMake", "Apple")
        put("deviceModel", "iPhone16,2")
        put("osName", "iPhone")
        put("osVersion", "18.3.2.22D82")
        put("hl", "en")
    }

    private fun androidVrClient() = buildJsonObject {
        put("clientName", "ANDROID_VR")
        put("clientVersion", ANDROID_VR_VERSION)
        put("deviceMake", "Oculus")
        put("deviceModel", "Quest 3")
        put("osName", "Android")
        put("osVersion", "12L")
        put("androidSdkVersion", 32)
        put("hl", "en")
    }

    private fun apiHeaders(userAgent: String): Headers = Headers.Builder()
        .add("User-Agent", userAgent)
        .add("Origin", baseUrl)
        .add("Accept-Language", "en-US,en;q=0.9")
        .add("Cookie", "SOCS=CAI; CONSENT=YES+1")
        .build()

    private suspend fun innerTube(
        endpoint: String,
        clientCtx: JsonObject,
        userAgent: String,
        build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
    ): JsonObject {
        val body = buildJsonObject {
            put("context", buildJsonObject { put("client", clientCtx) })
            build()
        }
        val url = "$baseUrl/youtubei/v1/$endpoint?prettyPrint=false".toHttpUrl()
        val response = client.post(url, apiHeaders(userAgent), body.toString().toJsonBody())
        return response.use {
            json.parseToJsonElement(it.body.string()) as? JsonObject ?: throw Exception("Unexpected YouTube response")
        }
    }

    private suspend fun webCall(endpoint: String, build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
        innerTube(endpoint, webClient(), WEB_UA, build)

    // ============================ Popular/Search =========================

    // Continuation tokens for the next page of the latest search, kept per query/filter.
    private var pageKey: String? = null
    private var pageToken: String? = null

    override suspend fun getPopularAnime(page: Int): AnimesPage = searchPage(page, "trending", "")

    private class TypeFilter : AnimeFilter.Select<String>("Type", arrayOf("All", "Videos", "Playlists"))

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(TypeFilter())

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val type = filters.filterIsInstance<TypeFilter>().firstOrNull()?.state ?: 0
        val params = when (type) {
            1 -> "EgIQAQ=="
            2 -> "EgIQAw=="
            else -> ""
        }
        val text = query.trim()
        if (text.startsWith("http")) {
            videoIdFromUrl(text)?.let { return AnimesPage(listOf(videoAnime(it, it)), false) }
            playlistIdFromUrl(text)?.let { return AnimesPage(listOf(playlistAnime(it, "Playlist $it", null)), false) }
        }
        return searchPage(page, text.ifBlank { "trending" }, params)
    }

    private suspend fun searchPage(page: Int, query: String, params: String): AnimesPage {
        val key = "$query|$params"
        val token = if (page > 1 && pageKey == key) pageToken else null
        if (page > 1 && token == null) return AnimesPage(emptyList(), false)

        val response = webCall("search") {
            if (token != null) {
                put("continuation", token)
            } else {
                put("query", query)
                if (params.isNotEmpty()) put("params", params)
            }
        }

        val animes = response.collect(setOf("videoRenderer", "lockupViewModel"))
            .mapNotNull { (kind, o) ->
                if (kind == "videoRenderer") o.toVideoAnime() else o.toLockupAnime()
            }
            .distinctBy { it.url }

        val next = response.firstContinuation()
        pageKey = key
        pageToken = next
        return AnimesPage(animes, next != null && animes.isNotEmpty())
    }

    private fun videoAnime(id: String, title: String, thumb: String? = null, author: String? = null) = SAnime.create().apply {
        url = "v:$id"
        this.title = title
        thumbnail_url = thumb ?: "https://i.ytimg.com/vi/$id/hqdefault.jpg"
        this.author = author
    }

    private fun playlistAnime(id: String, title: String, thumb: String?) = SAnime.create().apply {
        url = "p:$id"
        this.title = title
        thumbnail_url = thumb
    }

    private fun JsonObject.toVideoAnime(): SAnime? {
        val id = str("videoId") ?: return null
        val title = this["title"].text() ?: return null
        return videoAnime(id, title, lastImageOf("thumbnail"), this["ownerText"].text() ?: this["longBylineText"].text())
    }

    private fun JsonObject.lastImageOf(key: String): String? = this[key]?.lastImage()

    private fun JsonObject.toLockupAnime(): SAnime? {
        val id = str("contentId") ?: return null
        val type = str("contentType") ?: return null
        val title = obj("metadata")?.obj("lockupMetadataViewModel")?.get("title").text() ?: return null
        val thumb = this["contentImage"]?.lastImage()
        return when (type) {
            "LOCKUP_CONTENT_TYPE_VIDEO" -> videoAnime(id, title, thumb)
            "LOCKUP_CONTENT_TYPE_PLAYLIST", "LOCKUP_CONTENT_TYPE_COURSE" -> if (id.startsWith("RD")) null else playlistAnime(id, title, thumb)
            else -> null
        }
    }

    private fun videoIdFromUrl(text: String): String? =
        Regex("""(?:youtu\.be/|[?&]v=|/shorts/|/embed/|/live/)([A-Za-z0-9_-]{11})""").find(text)?.groupValues?.get(1)

    private fun playlistIdFromUrl(text: String): String? =
        Regex("""[?&]list=([A-Za-z0-9_-]{10,})""").find(text)?.groupValues?.get(1)?.takeUnless { it.startsWith("RD") }

    // ============================== Details ===============================

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val id = anime.url.substringAfter(":")
        return if (anime.url.startsWith("p:")) {
            val response = webCall("browse") { put("browseId", "VL$id") }
            val header = response.collect(setOf("playlistHeaderRenderer", "pageHeaderRenderer")).firstOrNull()?.second
            anime.apply {
                header?.let { h ->
                    (h["title"].text() ?: h.str("pageTitle"))?.let { title = it }
                    h["descriptionText"].text()?.let { description = it }
                    h["ownerText"].text()?.let { author = it }
                }
                status = SAnime.COMPLETED
            }
        } else {
            val d = player(id).obj("videoDetails")
            anime.apply {
                d?.str("title")?.let { title = it }
                d?.str("author")?.let { author = it }
                d?.str("shortDescription")?.let { description = it }
                d?.arr("keywords")?.mapNotNull { it.str() }?.take(10)?.joinToString(", ")?.let { genre = it }
                thumbnail_url = "https://i.ytimg.com/vi/$id/hqdefault.jpg"
                status = if (d?.str("isLiveContent") == "true") SAnime.ONGOING else SAnime.COMPLETED
            }
        }
    }

    // ============================== Episodes ==============================

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val id = anime.url.substringAfter(":")
        if (!anime.url.startsWith("p:")) {
            return listOf(
                SEpisode.create().apply {
                    url = id
                    name = anime.title
                    episode_number = 1f
                },
            )
        }

        val episodes = mutableListOf<SEpisode>()
        var token: String? = null
        var pages = 0
        do {
            val response = webCall("browse") {
                if (token != null) put("continuation", token!!) else put("browseId", "VL$id")
            }
            val before = episodes.size
            response.collect(setOf("playlistVideoRenderer", "lockupViewModel")).forEach { (kind, o) ->
                val videoId: String
                val title: String
                if (kind == "playlistVideoRenderer") {
                    videoId = o.str("videoId") ?: return@forEach
                    title = o["title"].text() ?: return@forEach
                    // Hidden/deleted entries are not playable.
                    if (o.str("isPlayable") == "false") return@forEach
                } else {
                    if (o.str("contentType") != "LOCKUP_CONTENT_TYPE_VIDEO") return@forEach
                    videoId = o.str("contentId") ?: return@forEach
                    title = o.obj("metadata")?.obj("lockupMetadataViewModel")?.get("title").text() ?: return@forEach
                }
                if (episodes.any { it.url == videoId }) return@forEach
                episodes += SEpisode.create().apply {
                    url = videoId
                    name = title
                    episode_number = (episodes.size + 1).toFloat()
                    scanlator = o["shortBylineText"].text()
                    preview_url = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
                }
            }
            val gained = episodes.size - before
            token = if (gained > 0) response.firstContinuation() else null
            pages++
        } while (token != null && pages < 40)

        // Lists come newest-position-last; Aniyomi shows highest number first, so keep playlist order as numbers.
        return episodes
    }

    // =============================== Videos ===============================

    private suspend fun player(videoId: String): JsonObject = innerTube("player", iosClient(), IOS_UA) {
        put("videoId", videoId)
        put("contentCheckOk", true)
        put("racyCheckOk", true)
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> = listOf(
        Hoster(hosterUrl = episode.url, hosterName = "YouTube"),
    )

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val videoId = hoster.hosterUrl.substringAfterLast("/").substringAfter("v=").substringBefore("&")

        // Three routes are tried in order and everything they return is kept. YouTube treats
        // "made for kids" uploads differently: the VR client is refused outright, the iOS client
        // answers without an HLS manifest, and only the watch page itself still carries a muxed
        // MP4. Each attempt leaves a short note that is shown when nothing playable comes back.
        data class Found(val url: String, val title: String, val resolution: Int, val userAgent: String)

        val found = mutableListOf<Found>()
        var captions: List<Track> = emptyList()
        var iosNote = "not tried"
        var vrNote = "not tried"
        var pageNote = "not tried"

        fun addFormats(streaming: JsonObject?, userAgent: String) {
            streaming?.arr("formats")?.mapNotNull { it.obj() }.orEmpty().forEach { f ->
                val url = f.str("url") ?: return@forEach
                val height = f.str("height")?.toIntOrNull() ?: 360
                found += Found(url, "YouTube ${height}p (MP4)", height, userAgent)
            }
        }

        // 1) ANDROID_VR: plain MP4 with the audio muxed in, no HLS involved.
        runCatching {
            val response = innerTube("player", androidVrClient(), ANDROID_VR_UA) {
                put("videoId", videoId)
                put("contentCheckOk", true)
                put("racyCheckOk", true)
            }
            val status = response.obj("playabilityStatus")
            if (status?.str("status") != "OK") {
                vrNote = "refused: " + (status?.str("reason") ?: status?.str("status") ?: "no status")
                return@runCatching
            }
            addFormats(response.obj("streamingData"), ANDROID_VR_UA)
            vrNote = "ok, ${found.size} mp4"
            if (captions.isEmpty()) captions = captionTracks(response)
        }.onFailure { vrNote = "failed: " + (it.message ?: it.javaClass.simpleName) }

        // 2) IOS: HLS up to 1080p, its muxed formats, and YouTube's own caption tracks.
        runCatching {
            val before = found.size
            val response = player(videoId)
            val status = response.obj("playabilityStatus")
            if (status?.str("status") != "OK") {
                val reason = status?.str("reason")
                    ?: status?.obj("errorScreen")?.get("playerErrorMessageRenderer")?.obj()?.get("reason").text()
                iosNote = "refused: " + (reason ?: status?.str("status") ?: "no status")
                return@runCatching
            }
            captions = captionTracks(response)
            val streaming = response.obj("streamingData")
            val hls = streaming?.str("hlsManifestUrl")
            if (hls != null) found += Found(hls, "YouTube Auto (HLS, up to 1080p)", 1080, IOS_UA)
            addFormats(streaming, IOS_UA)
            iosNote = if (found.size > before) "ok, ${found.size - before} stream(s)" else "ok, no hls, no mp4"
        }.onFailure { iosNote = "failed: " + (it.message ?: it.javaClass.simpleName) }

        // 3) The watch page itself: the same data a browser gets, which still carries a muxed MP4
        // for the videos the API clients refuse.
        if (found.isEmpty()) {
            runCatching {
                val pageHeaders = Headers.Builder()
                    .add("User-Agent", WEB_UA)
                    .add("Accept-Language", "en-US,en;q=0.9")
                    .add("Cookie", "SOCS=CAI; CONSENT=YES+1")
                    .build()
                val html = client.get("$baseUrl/watch?v=$videoId", pageHeaders).use { it.body.string() }
                val response = playerResponseFromPage(html)
                if (response == null) {
                    pageNote = "no player response in page"
                    return@runCatching
                }
                val status = response.obj("playabilityStatus")
                if (status?.str("status") != "OK") {
                    pageNote = "refused: " + (status?.str("reason") ?: status?.str("status") ?: "no status")
                    return@runCatching
                }
                val streaming = response.obj("streamingData")
                val hls = streaming?.str("hlsManifestUrl")
                if (hls != null) found += Found(hls, "YouTube (HLS, up to 1080p)", 1080, WEB_UA)
                addFormats(streaming, WEB_UA)
                pageNote = if (found.isEmpty()) "ok, no streams in page" else "ok, ${found.size} stream(s)"
                if (captions.isEmpty()) captions = captionTracks(response)
            }.onFailure { pageNote = "failed: " + (it.message ?: it.javaClass.simpleName) }
        }

        if (found.isEmpty()) {
            // Diagnostic entry: the app shows this as a pickable quality, so the reason is visible
            // on the device without a log. Replaced by real streams as soon as one is returned.
            return listOf(
                Video(
                    videoUrl = "https://www.youtube.com/watch?v=$videoId",
                    videoTitle = "DIAG iOS $iosNote | VR $vrNote | page $pageNote".take(240),
                    resolution = 0,
                    headers = Headers.headersOf("User-Agent", IOS_UA),
                ),
            )
        }

        return found.distinctBy { it.url }.map {
            Video(
                videoUrl = it.url,
                videoTitle = it.title,
                resolution = it.resolution,
                headers = Headers.headersOf("User-Agent", it.userAgent),
                subtitleTracks = captions,
            )
        }
    }

    /** Reads ytInitialPlayerResponse out of a watch page, skipping over strings when matching braces. */
    private fun playerResponseFromPage(html: String): JsonObject? {
        var from = 0
        while (true) {
            val at = html.indexOf("ytInitialPlayerResponse", from)
            if (at < 0) return null
            val brace = html.indexOf('{', at)
            if (brace < 0) return null
            jsonObjectAt(html, brace)?.let { text ->
                val parsed = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()
                if (parsed != null) return parsed
            }
            from = at + 1
        }
    }

    private fun jsonObjectAt(text: String, start: Int): String? {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == BACKSLASH -> escaped = true
                    c == '"' -> inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return text.substring(start, i + 1)
                }
            }
        }
        return null
    }

    // =============================== Captions =============================

    /**
     * Manual captions, auto-generated captions and an Arabic auto-translation.
     * Arabic entries come first so they are easy to pick; the translation uses a manual
     * track as its source when one exists, otherwise the auto-generated one.
     */
    private fun captionTracks(player: JsonObject): List<Track> {
        val renderer = player.obj("captions")?.obj("playerCaptionsTracklistRenderer") ?: return emptyList()
        val raw = renderer.arr("captionTracks")?.mapNotNull { it.obj() } ?: return emptyList()
        val canTranslateToArabic = renderer.arr("translationLanguages")
            ?.any { it.obj()?.str("languageCode") == "ar" } ?: false

        data class Cap(val url: String, val code: String, val label: String, val auto: Boolean, val translatable: Boolean)

        val caps = raw.mapNotNull { t ->
            val base = t.str("baseUrl") ?: return@mapNotNull null
            val code = t.str("languageCode") ?: return@mapNotNull null
            val auto = t.str("kind") == "asr"
            val label = (t["name"].text() ?: code).let { if (auto && !it.contains("auto", true)) "$it (auto-generated)" else it }
            Cap(base.withVtt(), code, label, auto, t.str("isTranslatable") != "false")
        }

        val arabic = mutableListOf<Track>()
        val others = mutableListOf<Track>()

        caps.filter { it.code.startsWith("ar") }.forEach { arabic += Track(it.url, it.label) }

        if (canTranslateToArabic && caps.none { it.code.startsWith("ar") && !it.auto }) {
            val source = caps.firstOrNull { !it.auto && it.translatable }
                ?: caps.firstOrNull { it.auto && it.translatable }
            if (source != null && !source.code.startsWith("ar")) {
                arabic += Track("${source.url}&tlang=ar", "العربية (ترجمة تلقائية من YouTube)")
            }
        }

        caps.filterNot { it.code.startsWith("ar") }.take(12).forEach { others += Track(it.url, it.label) }
        return arabic + others
    }

    private fun String.withVtt(): String = if (contains("fmt=")) this else "$this&fmt=vtt"

    // ============================ Helpers/constants =======================

    private companion object {
        const val IOS_VERSION = "20.10.4"
        const val IOS_UA = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"
        const val ANDROID_VR_VERSION = "1.62.27"
        const val ANDROID_VR_UA = "com.google.android.apps.youtube.vr.oculus/1.62.27 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
        const val BACKSLASH = '\\'
        const val WEB_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}

