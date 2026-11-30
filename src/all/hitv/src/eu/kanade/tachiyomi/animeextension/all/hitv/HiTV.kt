package eu.kanade.tachiyomi.animeextension.all.hitv

import android.util.Base64
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.HttpServer
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import extensions.utils.Source
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

class HiTV : Source() {

    override val name = "HiTV"
    override val lang = "all"
    override val baseUrl = "https://h5-api.hitv.ltd"
    override val supportsLatest = false

    override fun createHttpServer(): HttpServer? = HttpServer()

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        EditTextPreference(screen.context).apply {
            key = PREF_EMAIL
            title = "Email (optional, for login)"
            summary = "Your HiTV account email. Free titles also play without logging in."
            dialogTitle = title
            setOnPreferenceChangeListener { _, _ ->
                preferences.edit().remove(PREF_CACHED_TOKEN).apply()
                true
            }
        }.also(screen::addPreference)
        EditTextPreference(screen.context).apply {
            key = PREF_PASSWORD
            title = "Password"
            summary = "Stored only on this device. Used to log in inside the extension."
            dialogTitle = title
            setOnPreferenceChangeListener { _, _ ->
                preferences.edit().remove(PREF_CACHED_TOKEN).apply()
                true
            }
        }.also(screen::addPreference)
        EditTextPreference(screen.context).apply {
            key = PREF_TOKEN
            title = "Pasted token (fallback)"
            summary = "Optional. If set, this token is used instead of email/password. Clear it to go back to the login."
            dialogTitle = title
            setOnPreferenceChangeListener { _, _ ->
                Toast.makeText(screen.context, "Token saved", Toast.LENGTH_SHORT).show()
                true
            }
        }.also(screen::addPreference)
    }

    // =============================== Signing ==============================

    private val rsaKey by lazy {
        KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(Base64.decode(PUB_B64, Base64.DEFAULT)))
    }

    private val deviceId: String
        get() = preferences.getString(PREF_DEVICE, null) ?: run {
            val chars = "0123456789abcdef"
            val r = SecureRandom()
            val id = (1..32).map { chars[r.nextInt(16)] }.joinToString("")
            preferences.edit().putString(PREF_DEVICE, id).apply()
            id
        }

    private fun convert(map: Map<String, Any?>): String {
        val groups = java.util.TreeMap<String, MutableList<String>>()
        for ((k, v) in map) {
            if (v == null) continue
            groups.getOrPut(k) { mutableListOf() }.add(v.toString())
        }
        return groups.entries.joinToString("") { it.value.joinToString("") }
    }

    private fun signedHeaders(params: Map<String, Any?>, token: String?): Headers {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        val rnd = SecureRandom()
        val key = (1..16).map { chars[rnd.nextInt(62)] }.joinToString("")
        val time = System.currentTimeMillis().toString()
        val b64 = Base64.encodeToString(convert(params).toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val r = (time + b64).replace('+', '-').replace('/', '_')
        val aes = Cipher.getInstance("AES/ECB/PKCS5Padding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key.toByteArray(), "AES"))
        }
        val enc = Base64.encodeToString(aes.doFinal(r.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        val sign = MessageDigest.getInstance("MD5").digest(enc.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(Cipher.ENCRYPT_MODE, rsaKey) }
        val aesKey = Base64.encodeToString(rsa.doFinal(key.toByteArray()), Base64.NO_WRAP)
        return Headers.Builder()
            .add("currentTime", time)
            .add("sign", sign)
            .add("aesKey", aesKey)
            .add("lang", "en")
            .add("clientType", "H5")
            .add("versionCode", VERSION_CODE)
            .add("deviceid", deviceId)
            .add("adid", "")
            .add("timezone", "GMT+2")
            .add("Accept", "application/json, text/plain, */*")
            .add("User-Agent", UA)
            .apply { if (!token.isNullOrBlank()) add("token", token) }
            .build()
    }

    /** One signed call. The server sometimes answers "Request parameter error." for a valid request, so that one is retried. */
    private fun api(method: String, path: String, params: Map<String, Any?>, token: String?): JsonObject {
        var last = ""
        repeat(6) {
            val headers = signedHeaders(params, token)
            val req = if (method == "GET") {
                val url = (baseUrl + path).toHttpUrl().newBuilder().apply {
                    params.forEach { (k, v) -> if (v != null) addQueryParameter(k, v.toString()) }
                }.build()
                Request.Builder().url(url).headers(headers).get().build()
            } else {
                val body = JsonObject(
                    params.mapValues { (_, v) ->
                        when (v) {
                            is Number -> JsonPrimitive(v)
                            else -> JsonPrimitive(v?.toString() ?: "")
                        }
                    },
                ).toString().toRequestBody("application/json".toMediaType())
                Request.Builder().url(baseUrl + path).headers(headers).post(body).build()
            }
            val text = client.newCall(req).execute().use { it.body.string() }
            val obj = try {
                Json.parseToJsonElement(text).jsonObject
            } catch (e: Exception) {
                throw Exception("HiTV: unexpected response from the server")
            }
            val msg = obj["msg"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (obj["code"]?.jsonPrimitive?.contentOrNull == "A0201" && msg.startsWith("Request parameter error")) {
                last = msg
                return@repeat
            }
            return obj
        }
        throw Exception("HiTV: the server rejected the request ($last). Try again.")
    }

    // ============================== Login =================================

    private fun login(): String {
        val email = preferences.getString(PREF_EMAIL, "").orEmpty().trim()
        val pw = preferences.getString(PREF_PASSWORD, "").orEmpty()
        if (email.isEmpty() || pw.isEmpty()) throw Exception("HiTV: enter your email and password in the extension settings, or paste a token.")
        val res = api("POST", "/user/h5/auth/email/login", mapOf("email" to email, "pwd" to pw), null)
        val code = res["code"]?.jsonPrimitive?.contentOrNull
        val data = res["data"] as? JsonObject
        val token = data?.get("token")?.jsonPrimitive?.contentOrNull
        if (code != "00000" || token.isNullOrBlank()) {
            val msg = res["msg"]?.jsonPrimitive?.contentOrNull.orEmpty()
            throw Exception("HiTV login failed: ${msg.ifBlank { "unknown error" }}. Check your email and password in the extension settings.")
        }
        preferences.edit().putString(PREF_CACHED_TOKEN, token).apply()
        return token
    }

    /** Pasted token wins; otherwise a cached login token; otherwise a fresh login if credentials exist; otherwise anonymous. */
    private fun currentToken(): String? {
        val pasted = preferences.getString(PREF_TOKEN, "").orEmpty().trim()
        if (pasted.isNotEmpty()) return pasted
        val cached = preferences.getString(PREF_CACHED_TOKEN, "").orEmpty()
        if (cached.isNotEmpty()) return cached
        val email = preferences.getString(PREF_EMAIL, "").orEmpty().trim()
        val pw = preferences.getString(PREF_PASSWORD, "").orEmpty()
        return if (email.isNotEmpty() && pw.isNotEmpty()) login() else null
    }

    private fun isAuthFailure(res: JsonObject): Boolean {
        val code = res["code"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val msg = res["msg"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
        return code != "00000" && (code.startsWith("A02") || "token" in msg || "login" in msg || "expire" in msg)
    }

    /** Signed call with the user's token. On an auth failure: re-login once if credentials exist, else say the token expired. */
    private fun authed(method: String, path: String, params: Map<String, Any?>): JsonObject {
        val res = api(method, path, params, currentToken())
        if (!isAuthFailure(res)) return res
        val pasted = preferences.getString(PREF_TOKEN, "").orEmpty().trim()
        if (pasted.isNotEmpty()) {
            throw Exception("HiTV: the pasted token was rejected or has expired. Paste a new one or clear it and use email/password.")
        }
        preferences.edit().remove(PREF_CACHED_TOKEN).apply()
        return api(method, path, params, login())
    }

    // ============================== Listings ==============================

    private fun JsonObject.str(k: String) = this[k]?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.jsonPrimitive?.contentOrNull

    private fun toAnime(o: JsonObject): SAnime? {
        val id = o.str("id") ?: return null
        val title = o.str("name") ?: return null
        val cat = o["domainType"]?.jsonPrimitive?.intOrNull ?: o["category"]?.jsonPrimitive?.intOrNull ?: 0
        return SAnime.create().apply {
            url = "$cat/$id"
            this.title = title
            thumbnail_url = o.str("coverVerticalUrl") ?: o.str("coverHorizontalUrl")
        }
    }

    private fun search(query: String, page: Int): AnimesPage {
        // The server ignores "page", so ask for page*PAGE items and keep the newest slice.
        val size = (page * PAGE).coerceAtMost(100)
        val res = authed(
            "POST",
            "/cms/v2/h5/search/searchWithKeyWord",
            mapOf("searchKeyWord" to query, "size" to size, "sort" to "", "searchType" to ""),
        )
        val all = (res["data"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::toAnime) }
        val from = (page - 1) * PAGE
        val slice = if (from >= all.size) emptyList() else all.drop(from).take(PAGE)
        return AnimesPage(slice, all.size >= size && size < 100)
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val res = authed("GET", "/cms/h5/popular/list", mapOf("page" to page, "size" to PAGE))
        val names = (res["data"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.str("name") }
        val out = mutableListOf<SAnime>()
        for (n in names) {
            val r = authed("POST", "/cms/v2/h5/search/searchWithKeyWord", mapOf("searchKeyWord" to n, "size" to 5, "sort" to "", "searchType" to ""))
            val items = (r["data"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::toAnime) }
            (items.firstOrNull { it.title.equals(n, true) } ?: items.firstOrNull())?.let { a -> if (out.none { it.url == a.url }) out += a }
        }
        return AnimesPage(out, names.size >= PAGE)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage = AnimesPage(emptyList(), false)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isBlank()) return getPopularAnime(page)
        return search(query.trim(), page)
    }

    // ============================== Details ===============================

    private fun detail(anime: SAnime): JsonObject {
        val (cat, id) = anime.url.split("/").let { (it.getOrNull(0) ?: "0") to (it.getOrNull(1) ?: "") }
        val res = authed("GET", "/cms/web/movieDrama/get", mapOf("category" to cat, "id" to id))
        return res["data"] as? JsonObject
            ?: throw Exception("HiTV: title not found (${res["msg"]?.jsonPrimitive?.contentOrNull.orEmpty()})")
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val d = detail(anime)
        return anime.apply {
            title = d.str("name") ?: title
            description = d.str("introduction")
            thumbnail_url = d.str("coverVerticalUrl") ?: thumbnail_url
            genre = (d["tagNameList"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }?.joinToString(", ")
            status = SAnime.UNKNOWN
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val d = detail(anime)
        val cat = d["category"]?.jsonPrimitive?.intOrNull ?: 0
        val id = d.str("id") ?: anime.url.substringAfter("/")
        val eps = (d["episodeVo"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        return eps.map { e ->
            val no = e["seriesNo"]?.jsonPrimitive?.intOrNull ?: 0
            val defs = (e["definitionList"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.str("code") }
            SEpisode.create().apply {
                url = "$cat/$id/${e.str("id")}/${defs.joinToString(",")}"
                name = if (eps.size == 1 && no == 0) anime.title else "Episode ${if (no == 0) 1 else no}"
                episode_number = if (no == 0) 1f else no.toFloat()
            }
        }.sortedByDescending { it.episode_number }
    }

    // =============================== Videos ===============================

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> =
        listOf(Hoster(hosterUrl = episode.url, hosterName = "HiTV"))

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val p = hoster.hosterUrl.split("/")
        val cat = p[0]
        val id = p[1]
        val ep = p[2]
        val defs = p.getOrNull(3).orEmpty().split(",").filter { it.isNotBlank() }.ifEmpty { listOf("GROOT_LD") }
        val videos = mutableListOf<Video>()
        var lastMsg = ""
        var locked = false
        for (def in defs) {
            val res = authed(
                "GET",
                "/cms/app/media/previewInfo",
                mapOf("category" to cat, "contentId" to id, "episodeId" to ep, "definition" to def),
            )
            val data = res["data"] as? JsonObject
            val url = data?.str("mediaUrl")
            if (url.isNullOrBlank()) {
                lastMsg = res["msg"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val cur = (data?.get("definitionList") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                    .firstOrNull { it.str("code") == def }
                if (cur?.str("vip") == "true" || cur?.str("login") == "true") locked = true
                continue
            }
            val subs = (data["subtitlingList"] as? JsonArray).orEmpty().mapNotNull { s ->
                val o = s as? JsonObject ?: return@mapNotNull null
                val u = o.str("subtitlingUrl") ?: return@mapNotNull null
                Track(u, o.str("language") ?: o.str("languageAbbr") ?: "sub")
            }
            val label = data["definitionList"]?.jsonArray?.mapNotNull { it as? JsonObject }
                ?.firstOrNull { it.str("code") == def }?.str("description") ?: def
            val height = label.filter { it.isDigit() }.toIntOrNull()
            videos += Video(
                videoUrl = url,
                videoTitle = label,
                resolution = height,
                headers = Headers.headersOf("User-Agent", UA),
                subtitleTracks = subs,
            )
        }
        if (videos.isEmpty()) {
            throw Exception(
                if (locked) "HiTV: this title is VIP-only or needs a logged-in account. Log in (or upgrade) in the extension settings."
                else "HiTV: no playable stream returned${if (lastMsg.isNotBlank()) " ($lastMsg)" else ""}. It may be VIP-locked, region-blocked, or your token expired.",
            )
        }
        return videos.sortedByDescending { it.resolution ?: 0 }
    }
}

private const val PAGE = 20
private const val VERSION_CODE = "32"
private const val UA = "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
private const val PREF_EMAIL = "email"
private const val PREF_PASSWORD = "password"
private const val PREF_TOKEN = "pasted_token"
private const val PREF_CACHED_TOKEN = "cached_token"
private const val PREF_DEVICE = "device_id"
private const val PUB_B64 = "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQC7GW1zgx9/ssgCjoZhuCvISy5Ns9T2UgAzjJqS2uTGuCVtZsN3TE5wd4OIeiVG2TVDH2Gxlzrxd5jg7P6IiUKqsliSdZxx/ceqLDawKgvO8mJ+hJJsuIxSL7Bi6T0p+xH6ibw4orGfCFUJhGryE9hqp9qTRiHOMvgC2si1VqrgaQIDAQAB"
