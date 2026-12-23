package eu.kanade.tachiyomi.animeextension.all.hitv

import android.util.Base64
import android.util.Log
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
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
import java.io.File
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
        ListPreference(screen.context).apply {
            key = PREF_REGION
            title = "Catalog region"
            summary = "%s. HiTV shows a different catalog per country. This sends a country hint to HiTV (like a VPN for the listing). Default: Saudi Arabia, the catalog that matched the HiTV app on an Egyptian phone."
            entries = REGION_NAMES
            entryValues = REGION_VALUES
            setDefaultValue(DEFAULT_REGION)
            setOnPreferenceChangeListener { _, _ ->
                poolCache = null
                true
            }
        }.also(screen::addPreference)
        ListPreference(screen.context).apply {
            key = PREF_LANG
            title = "Titles language"
            summary = "%s. Search matches the titles in this language (the app showed Arabic titles)."
            entries = arrayOf("Arabic", "English", "French")
            entryValues = arrayOf("ar", "en", "fr")
            setDefaultValue(DEFAULT_LANG)
            setOnPreferenceChangeListener { _, _ ->
                poolCache = null
                true
            }
        }.also(screen::addPreference)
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
        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_CLEAR_INDEX
            title = "Clear the local search index"
            runCatching { idxLoad() }
            summary = "Titles saved on this device: ${if (idxLoaded) idx.size else 0}. The extension keeps them so it can find the ones HiTV's own search misses. Turn this on to erase them."
            setDefaultValue(false)
            setOnPreferenceChangeListener { _, value ->
                if (value == true) {
                    idxLoad()
                    idx.clear()
                    idxFile.delete()
                    idxBackup.delete()
                    idxSaveSoon()
                    Toast.makeText(screen.context, "Local index cleared", Toast.LENGTH_SHORT).show()
                }
                false
            }
        }.also(screen::addPreference)
    }

    // =========================== Local index ==============================
    //
    // HiTV's own search index is incomplete: some whole titles (Riverdale, and several of
    // HiTV's own "most watched") are not in it at all, so typing their exact name returns
    // nothing or unrelated titles. This keeps a small index on the device of every title
    // seen while browsing (popular, search results, title pages, related lists) and searches
    // that together with the server, so those titles stay findable.

    private class Idx(
        val url: String,
        val names: MutableList<String>,
        var root: String?,
        var thumb: String?,
        var type: Int,
        var year: Int,
        var score: Double,
        var season: Int,
        var at: Long,
    )

    private val idxFile by lazy { File(context.filesDir, "hitv-local-index.json") }
    private val idxBackup by lazy { File(context.filesDir, "hitv-local-index.bak.json") }
    private val idx = ConcurrentHashMap<String, Idx>()

    @Volatile
    private var idxLoaded = false
    private var idxDirty = false
    private val idxSaver = Executors.newSingleThreadExecutor { r -> Thread(r).apply { isDaemon = true } }
    private val idxSaveQueued = AtomicBoolean(false)

    private fun idxLoad() {
        if (idxLoaded) return
        synchronized(idx) {
            if (idxLoaded) return
            idxLoaded = true
            if (idxRead(idxFile)) {
                Log.i(TAG, "HiTV: local index loaded, ${idx.size} titles")
                return
            }
            // A damaged file must never cost the whole index: fall back to the copy kept before
            // the last write, and leave both files in place for inspection.
            if (idxRead(idxBackup)) {
                Log.w(TAG, "HiTV: local index was unreadable, restored ${idx.size} titles from the backup")
            } else if (idxFile.isFile) {
                Log.w(TAG, "HiTV: local index could not be read; starting empty and leaving the file in place")
            }
        }
    }

    /** Reads one index file into memory. False when the file is missing or damaged. */
    private fun idxRead(f: File): Boolean {
        if (!f.isFile) return false
        return try {
            val arr = Json.parseToJsonElement(f.readText()) as? JsonArray ?: return false
            for (el in arr) {
                val o = el as? JsonObject ?: continue
                val url = o.str("u") ?: continue
                val names = (o["n"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                if (names.isEmpty()) continue
                idx[url] = Idx(
                    url = url,
                    names = names.toMutableList(),
                    root = o.str("r"),
                    thumb = o.str("t"),
                    type = o.str("y")?.toIntOrNull() ?: 0,
                    year = o.str("yr")?.toIntOrNull() ?: 0,
                    score = o.str("s")?.toDoubleOrNull() ?: 0.0,
                    season = o.str("sn")?.toIntOrNull() ?: 0,
                    at = o.str("d")?.toLongOrNull() ?: 0L,
                )
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "HiTV: ${f.name} is unreadable (${e.javaClass.simpleName}); ignoring it")
            idx.clear()
            false
        }
    }

    private fun idxWrite() {
        // One temp file per write, so two source instances can never write into the same file.
        val tmp = File(idxFile.parentFile, "${idxFile.name}.${System.nanoTime()}.tmp")
        try {
            val keep = idx.values.sortedByDescending { it.at }.take(IDX_MAX)
            if (keep.size < idx.size) {
                val kept = keep.mapTo(HashSet()) { it.url }
                idx.keys.filter { it !in kept }.forEach { idx.remove(it) }
            }
            val arr = buildJsonArray {
                keep.forEach { e ->
                    add(
                        buildJsonObject {
                            put("u", JsonPrimitive(e.url))
                            put("n", buildJsonArray { e.names.forEach { add(JsonPrimitive(it)) } })
                            put("r", JsonPrimitive(e.root))
                            put("t", JsonPrimitive(e.thumb))
                            put("y", JsonPrimitive(e.type))
                            put("yr", JsonPrimitive(e.year))
                            put("s", JsonPrimitive(e.score))
                            put("sn", JsonPrimitive(e.season))
                            put("d", JsonPrimitive(e.at))
                        },
                    )
                }
            }
            tmp.writeText(arr.toString())
            // Keep the copy of the last good file, so a damaged write never costs the whole index.
            if (idxFile.isFile) {
                try {
                    idxFile.copyTo(idxBackup, overwrite = true)
                } catch (_: Exception) {
                }
            }
            if (!tmp.renameTo(idxFile)) {
                idxFile.delete()
                if (!tmp.renameTo(idxFile)) throw IllegalStateException("rename failed")
            }
        } catch (e: Exception) {
            Log.w(TAG, "HiTV: could not save the local index (${e.javaClass.simpleName})")
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun idxSaveSoon() {
        idxDirty = true
        if (idxSaveQueued.compareAndSet(false, true)) {
            idxSaver.execute {
                try {
                    Thread.sleep(500)
                } catch (_: InterruptedException) {
                }
                idxSaveQueued.set(false)
                if (idxDirty) {
                    idxDirty = false
                    idxWrite()
                }
            }
        }
    }

    private fun idxRecord(url: String, name: String?, thumb: String?, type: Int, year: Int, score: Double, season: Int, root: String?) {
        if (url.isBlank() || !url.contains("/")) return
        idxLoad()
        val e = idx.getOrPut(url) { Idx(url, mutableListOf(), null, null, type, year, score, season, 0L) }
        if (!name.isNullOrBlank()) {
            val n = name.trim()
            if (n.length >= 2) {
                e.names.remove(n)
                e.names.add(0, n)
                while (e.names.size > 3) e.names.removeAt(e.names.size - 1)
            }
        }
        if (!thumb.isNullOrBlank()) e.thumb = thumb
        if (type != 0) e.type = type
        if (year > 0) e.year = year
        if (score > 0) e.score = score
        if (season > 0) e.season = season
        if (!root.isNullOrBlank()) e.root = root
        e.at = System.currentTimeMillis()
        idxSaveSoon()
    }

    /** Records a title page: both names, the series it belongs to, and the seasons HiTV lists under it. */
    private fun idxRecordDetail(url: String, d: JsonObject) {
        val type = d["category"]?.jsonPrimitive?.intOrNull ?: 0
        val name = d.str("name")
        val en = d.str("enName")
        val season = d["seriesNo"]?.jsonPrimitive?.intOrNull ?: 0
        val year = d.str("year")?.toIntOrNull() ?: d.str("releaseTime")?.toIntOrNull() ?: 0
        val score = d.str("score")?.toDoubleOrNull() ?: 0.0
        val thumb = d.str("coverVerticalUrl") ?: d.str("coverHorizontalUrl")
        val base = d.str("aliasName")?.takeIf { it.isNotBlank() }
            ?: en?.takeIf { it.isNotBlank() }
            ?: name.orEmpty()
        val root = norm(hv_seasonless(base)).ifBlank { null }
        idxRecord(url, name, thumb, type, year, score, season, root)
        if (!en.isNullOrBlank() && !en.equals(name, true)) idxRecord(url, en, null, type, year, score, season, null)
        (d["refList"] as? JsonArray).orEmpty().forEach { r ->
            val o = r as? JsonObject ?: return@forEach
            val a = toAnime(o) ?: return@forEach
            val t = o["category"]?.jsonPrimitive?.intOrNull ?: type
            idxRecord(a.url, a.title, a.thumbnail_url, t, 0, 0.0, 0, root)
        }
    }

    /** The series a saved title belongs to, so a season listed under an Arabic name still matches an English search. */
    private fun idxRoot(url: String): String? {
        idxLoad()
        return idx[url]?.root
    }

    /** Titles already on the device that match what was typed, plus the rest of any series that matched. */
    private fun localSearch(nq: String, tokens: List<String>): List<Meta> {
        if (nq.isEmpty()) return emptyList()
        idxLoad()
        if (idx.isEmpty()) return emptyList()
        val out = ArrayList<Meta>()
        val hits = HashSet<String>()
        val roots = HashSet<String>()
        for (e in idx.values) {
            var best = 0
            for (n in e.names) best = maxOf(best, relevance(n, nq, tokens))
            e.root?.let { best = maxOf(best, relevance(it, nq, tokens)) }
            if (best < 40) continue
            hits += e.url
            e.root?.let { roots += it }
            out += idxMeta(e)
        }
        // A season found by its own name brings the rest of its series, even when they are
        // listed under another language (Riverdale S1 is saved as «ريفرديل»).
        if (roots.isNotEmpty()) {
            for (e in idx.values) {
                val r = e.root ?: continue
                if (r !in roots || e.url in hits) continue
                out += idxMeta(e)
            }
        }
        if (out.isNotEmpty()) Log.d(TAG, "HiTV: local index gave ${out.size} of ${idx.size} saved titles for \"$nq\"")
        return out
    }

    private fun idxMeta(e: Idx): Meta {
        e.names.firstOrNull()?.let { hv_titles["${e.url}|ar"] = it }
        e.names.lastOrNull()?.let { hv_titles["${e.url}|en"] = it }
        val a = SAnime.create().apply {
            url = e.url
            title = e.names.firstOrNull() ?: e.url
            thumbnail_url = e.thumb
            if (e.season > 0) season_number = e.season.toDouble()
        }
        return Meta(a, e.type, emptyList(), emptyList(), e.year, e.score)
    }

    /** A pasted HiTV link, a "1/6502" pair or a long bare id, so it can be opened straight away. */
    private fun parseTarget(raw: String): String? {
        val s = raw.trim()
        if (s.isEmpty() || s.length > 300) return null
        Regex("^(?:hitv\\s*:)?\\s*(\\d{1,2})\\s*/\\s*(\\d{2,9})$", RegexOption.IGNORE_CASE)
            .find(s)?.let { return "${it.groupValues[1]}/${it.groupValues[2]}" }
        if (s.contains("hitv", true) || s.startsWith("http", true)) {
            Regex("(\\d{1,2})/(\\d{2,9})").find(s)?.let { return "${it.groupValues[1]}/${it.groupValues[2]}" }
            Regex("[?&](?:id|contentId|content_id)=(\\d{2,9})").find(s)?.let { return "1/${it.groupValues[1]}" }
        }
        if (s.matches(Regex("\\d{5,9}"))) return "1/$s"
        return null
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

    private fun signedHeaders(params: Map<String, Any?>, token: String?, lang: String): Headers {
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
            .add("lang", lang)
            .add("clientType", "H5")
            .add("versionCode", VERSION_CODE)
            .add("deviceid", deviceId)
            .add("adid", "")
            .add("timezone", "GMT+2")
            .add("Accept", "application/json, text/plain, */*")
            .add("User-Agent", UA)
            .apply {
                val region = preferences.getString(PREF_REGION, DEFAULT_REGION) ?: DEFAULT_REGION
                if (region.isNotEmpty() && region != "auto") add("X-Forwarded-For", region)
                if (!token.isNullOrBlank()) add("token", token)
            }
            .build()
    }

    /** One signed call. The server sometimes answers "Request parameter error." for a valid request, so that one is retried. */
    private val hv_fast by lazy { client.newBuilder().callTimeout(20, TimeUnit.SECONDS).build() }

    private val hv_prefLang: String
        get() = preferences.getString(PREF_LANG, DEFAULT_LANG) ?: DEFAULT_LANG

    private fun api(method: String, path: String, params: Map<String, Any?>, token: String?, lang: String = hv_prefLang): JsonObject {
        var last = ""
        repeat(6) {
            val headers = signedHeaders(params, token, lang)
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
            val text = hv_fast.newCall(req).execute().use { it.body.string() }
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
    private fun authed(method: String, path: String, params: Map<String, Any?>, lang: String = hv_prefLang): JsonObject {
        val res = api(method, path, params, currentToken(), lang)
        if (!isAuthFailure(res)) return res
        val pasted = preferences.getString(PREF_TOKEN, "").orEmpty().trim()
        if (pasted.isNotEmpty()) {
            throw Exception("HiTV: the pasted token was rejected or has expired. Paste a new one or clear it and use email/password.")
        }
        preferences.edit().remove(PREF_CACHED_TOKEN).apply()
        return api(method, path, params, login(), lang)
    }

    // ============================== Listings ==============================

    private fun JsonObject.str(k: String) = this[k]?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.jsonPrimitive?.contentOrNull

    private fun toAnime(o: JsonObject): SAnime? {
        val id = o.str("id") ?: return null
        val title = o.str("name") ?: return null
        val cat = o["domainType"]?.jsonPrimitive?.intOrNull ?: o["category"]?.jsonPrimitive?.intOrNull ?: 0
        val anime = SAnime.create().apply {
            url = "$cat/$id"
            this.title = title
            thumbnail_url = o.str("coverVerticalUrl") ?: o.str("coverHorizontalUrl")
        }
        idxRecord(anime.url, title, anime.thumbnail_url, cat, 0, 0.0, 0, null)
        return anime
    }

    private class Meta(val anime: SAnime, val type: Int, val tags: List<String>, val areas: List<String>, val year: Int, val score: Double)

    private fun toMeta(o: JsonObject): Meta? {
        val a = toAnime(o) ?: return null
        fun names(k: String) = (o[k] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.str("name")?.trim() }
        val type = o["domainType"]?.jsonPrimitive?.intOrNull ?: o["category"]?.jsonPrimitive?.intOrNull ?: 0
        return Meta(
            a,
            type,
            names("categoryTag"),
            names("areas"),
            o.str("releaseTime")?.toIntOrNull() ?: 0,
            o.str("score")?.toDoubleOrNull() ?: 0.0,
        )
    }

    private val hv_titles = ConcurrentHashMap<String, String>()
    private val hv_searchCache = ConcurrentHashMap<String, Pair<Long, List<Meta>>>()
    private val hv_workers = Executors.newFixedThreadPool(10) { r -> Thread(r).apply { isDaemon = true } }

    /** Runs the jobs at the same time; a job that fails gives null. */
    private fun <T> hv_par(jobs: List<() -> T>): List<T?> {
        val fs = jobs.map { j -> hv_workers.submit(Callable { try { j() } catch (e: Exception) { null } }) }
        return fs.map { f -> try { f.get(30, TimeUnit.SECONDS) } catch (e: Exception) { null } }
    }

    private fun fetch(keyword: String, size: Int, lang: String = hv_prefLang): List<Meta> {
        val key = "$lang|$size|$keyword"
        hv_searchCache[key]?.let { (t, l) -> if (System.currentTimeMillis() - t < 5 * 60 * 1000) return l }
        val res = authed(
            "POST",
            "/cms/v2/h5/search/searchWithKeyWord",
            mapOf("searchKeyWord" to keyword, "size" to size, "sort" to "", "searchType" to ""),
            lang,
        )
        val out = (res["data"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::toMeta) }
        out.forEach { hv_titles["${it.anime.url}|$lang"] = it.anime.title }
        if (out.isNotEmpty()) hv_searchCache[key] = System.currentTimeMillis() to out
        return out
    }

    private val hv_detailCache = ConcurrentHashMap<String, Pair<Long, JsonObject>>()

    private fun hv_detailOf(url: String, lang: String = hv_prefLang): JsonObject {
        val key = "$url|$lang"
        hv_detailCache[key]?.let { (t, d) -> if (System.currentTimeMillis() - t < 5 * 60 * 1000) return d }
        val (cat, id) = url.split("/").let { (it.getOrNull(0) ?: "0") to (it.getOrNull(1) ?: "") }
        val res = authed("GET", "/cms/web/movieDrama/get", mapOf("category" to cat, "id" to id), lang)
        val d = res["data"] as? JsonObject
            ?: throw Exception("HiTV: title not found (${res["msg"]?.jsonPrimitive?.contentOrNull.orEmpty()})")
        d.str("name")?.let { hv_titles["$url|$lang"] = it }
        idxRecordDetail(url, d)
        hv_detailCache[key] = System.currentTimeMillis() to d
        return d
    }

    private var poolCache: Pair<Long, List<Meta>>? = null

    /** The API has no browse-by-genre call, so a filter-only browse is built from broad searches and cached for a few minutes. */
    private fun pool(): List<Meta> {
        poolCache?.let { (t, l) -> if (System.currentTimeMillis() - t < 10 * 60 * 1000) return l }
        val seen = LinkedHashMap<String, Meta>()
        hv_par(POOL_KEYWORDS.map { k -> { fetch(k, 100) } }).forEach { l -> l?.forEach { seen.putIfAbsent(it.anime.url, it) } }
        if (seen.isEmpty()) throw Exception("HiTV: could not load titles. Check your connection and try again.")
        return seen.values.toList().also { poolCache = System.currentTimeMillis() to it }
    }

    // ============================ Smart search ============================

    private fun norm(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s.lowercase(Locale.ROOT)) {
            when (ch) {
                '\u0623', '\u0625', '\u0622', '\u0671', '\u0672', '\u0673', '\u0675' -> sb.append('\u0627')
                '\u0629' -> sb.append('\u0647')
                '\u0649', '\u0626' -> sb.append('\u064A')
                '\u0624' -> sb.append('\u0648')
                '\u06A9' -> sb.append('\u0643')
                '\u06CC' -> sb.append('\u064A')
                else -> {
                    val c = ch.code
                    val mark = c in 0x064B..0x065F || c == 0x0670 || c == 0x0640
                    if (!mark) sb.append(if (ch.isLetterOrDigit()) ch else ' ')
                }
            }
        }
        return sb.toString().trim().replace(Regex(" {2,}"), " ")
    }

    private fun lev(a: String, b: String): Int {
        if (a == b) return 0
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            for (j in 1..b.length) {
                cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            prev = cur
        }
        return prev[b.length]
    }

    /** How well a title matches what was typed: exact, prefix, contains, share of words found, then near-spellings. */
    private fun relevance(title: String, nq: String, tokens: List<String>): Int {
        val t = norm(title)
        if (t.isEmpty() || nq.isEmpty()) return 0
        val tj = t.replace(" ", "")
        val qj = nq.replace(" ", "")
        if (t == nq || tj == qj) return 100
        if (t.startsWith(nq) || tj.startsWith(qj)) return 85
        if (t.contains(nq) || tj.contains(qj)) return 70
        if (tokens.isEmpty()) return 0
        val words = t.split(" ")
        var hit = 0
        var near = 0
        for (q in tokens) {
            when {
                t.contains(q) -> hit++
                q.length >= 4 && words.any { w -> lev(w, q) <= (if (q.length >= 7) 2 else 1) } -> near++
            }
        }
        return (hit * 50 + near * 30) / tokens.size
    }

    /**
     * The server only matches loosely, so this tries the typed text, a cleaned version, the words glued or split,
     * the key words alone and shortened words, then ranks everything by how close the title is to what was typed.
     * If still nothing is close, it looks for near spellings in the cached title pool.
     */
    private fun hv_seasonless(t: String) = t
        .replace(Regex("(?i)\\b(season|s)\\s*\\d+.*$"), "")
        .replace(Regex("الموسم.*$"), "")
        .replace(Regex("\\s+\\d+$"), "")
        .trim()

    private fun smartSearch(query: String): List<Meta> {
        val raw = query.trim()
        val nq = norm(raw)
        val tokens = nq.split(" ").filter { it.isNotEmpty() }
        val sig = tokens.filter { it !in STOP_WORDS && it.length > 1 }.ifEmpty { tokens }
        val seen = LinkedHashMap<String, Meta>()
        fun add(l: List<Meta>?) = l?.forEach { seen.putIfAbsent(it.anime.url, it) }
        fun score(m: Meta) = maxOf(
            LANGS.maxOf { l -> hv_titles["${m.anime.url}|$l"]?.let { relevance(it, nq, sig) } ?: 0 },
            idxRoot(m.anime.url)?.let { relevance(it, nq, sig) } ?: 0,
        )

        // A pasted HiTV link or id opens that title straight away.
        parseTarget(raw)?.let { target ->
            val m = runCatching { toMeta(hv_detailOf(target)) }.getOrNull()
                ?: if (target.startsWith("1/")) {
                    runCatching { toMeta(hv_detailOf("0/" + target.removePrefix("1/"))) }.getOrNull()
                } else {
                    null
                }
            if (m != null) return listOf(m)
        }

        // Both languages at once, so the same words find the same titles however they are typed.
        hv_par(LANGS.map { l -> { fetch(raw, 100, l) } }).forEach(::add)

        fun good() = seen.values.count { score(it) >= 40 }
        if (good() < 5) {
            val variants = LinkedHashSet<String>()
            variants += nq
            if (tokens.size > 1) variants += tokens.joinToString("")
            if (sig.isNotEmpty() && sig != tokens) variants += sig.joinToString(" ")
            if (nq.length >= 4 && tokens.size == 1) variants += nq.dropLast(1)
            sig.sortedByDescending { it.length }.take(3).forEach { w ->
                variants += w
                if (w.length >= 6) variants += w.take(w.length - 2)
            }
            variants.remove(raw)
            val jobs = variants.filter { it.length >= 2 }.take(6).flatMap { v -> LANGS.map { l -> { fetch(v, 100, l) } } }
            hv_par(jobs).forEach(::add)
        }

        // Titles already seen on this device: HiTV's own index is missing some of them.
        add(localSearch(nq, sig))

        // A hit that belongs to a series brings its other seasons with it, because HiTV keeps
        // them in that title's related list. So searching a series name lists every season.
        val seeds = seen.values
            .filter { it.type == 1 }
            .sortedByDescending { score(it) }
            .filter { score(it) >= 40 }
            .take(3)
        if (seeds.isNotEmpty()) {
            hv_par(seeds.map { m -> { runCatching { hv_detailOf(m.anime.url) }.getOrNull() } })
            add(localSearch(nq, sig))
        }

        if (good() == 0) {
            val near = pool().filter { m ->
                val t = norm(m.anime.title).replace(" ", "")
                val q = nq.replace(" ", "")
                q.length >= 3 && (lev(t, q) * 100 / maxOf(t.length, q.length) <= 35 || relevance(m.anime.title, nq, sig) >= 30)
            }
            near.forEach { seen.putIfAbsent(it.anime.url, it) }
        }

        // Alias expansion: take the best hits, learn their names in the other language, and search those names too.
        val top = seen.values.sortedByDescending { score(it) }.filter { score(it) >= 40 }.take(3)
        if (top.isNotEmpty()) {
            val names = hv_par(
                top.flatMap { m -> LANGS.map { l -> { l to (hv_titles["${m.anime.url}|$l"] ?: hv_detailOf(m.anime.url, l).str("name").orEmpty()) } } },
            ).filterNotNull().filter { it.second.isNotBlank() }
            val asked = LinkedHashSet<Pair<String, String>>()
            names.forEach { (l, n) ->
                val base = hv_seasonless(n)
                if (base.length >= 2) LANGS.forEach { l2 -> if (norm(base) != nq || l2 != l) asked += l2 to base }
            }
            hv_par(asked.take(8).map { (l, n) -> { fetch(n, 100, l) } }).forEach(::add)
        }

        // One consistent title language: the Titles-language setting.
        val lang = hv_prefLang
        val missing = seen.values.filter { hv_titles["${it.anime.url}|$lang"] == null }
            .sortedByDescending { score(it) }.take(24)
        if (missing.isNotEmpty()) hv_par(missing.map { m -> { hv_detailOf(m.anime.url, lang) } })
        seen.values.forEach { m -> hv_titles["${m.anime.url}|$lang"]?.let { m.anime.title = it } }

        val order = seen.values.toList()
        val ranked = order.withIndex()
            .sortedWith(compareByDescending<IndexedValue<Meta>> { score(it.value) }.thenBy { it.index })
            .map { it.value }
        if (ranked.isEmpty()) {
            throw Exception(
                "مفيش نتيجة لـ «$raw» على HiTV.\n" +
                    "فهرس بحث HiTV نفسه ناقص — عناوين كاملة مش داخلة فيه أصلًا، فده مش عيب عندك.\n" +
                    "جرّب: افتح أي موسم من عندك في الهيستوري أو المكتبة وهتلاقي باقي المواسم في قسم المواسم، " +
                    "أو الزق لينك العنوان من HiTV (أو رقمه) هنا وهيظهر على طول.",
            )
        }
        return ranked
    }

    private fun search(query: String, page: Int, filters: AnimeFilterList): AnimesPage {
        val f = filters.filterIsInstance<HiFilter>()
        val active = f.any { it.isActive() }
        val items = if (query.isBlank()) pool() else smartSearch(query)
        var out = items.filter { m -> f.all { it.accepts(m) } }
        val sort = filters.filterIsInstance<SortFilter>().firstOrNull()?.state ?: 0
        out = when (sort) {
            1 -> out.sortedByDescending { it.year }
            2 -> out.sortedBy { if (it.year == 0) Int.MAX_VALUE else it.year }
            3 -> out.sortedByDescending { it.score }
            4 -> out.sortedBy { it.anime.title.lowercase() }
            else -> out
        }
        val from = (page - 1) * PAGE
        val slice = if (from >= out.size) emptyList() else out.drop(from).take(PAGE)
        if (slice.isEmpty() && page == 1 && active) throw Exception("HiTV: no titles match these filters. Try fewer filters.")
        return AnimesPage(slice.map { it.anime }, from + PAGE < out.size)
    }

    private interface HiFilter {
        fun isActive(): Boolean
        fun accepts(m: Meta): Boolean
    }

    private class TypeFilter : AnimeFilter.Select<String>("Type", arrayOf("All", "Movie", "Series")), HiFilter {
        override fun isActive() = state != 0
        override fun accepts(m: Meta) = state == 0 || (state == 1 && m.type == 0) || (state == 2 && m.type == 1)
    }

    private class GenreFilter : AnimeFilter.Select<String>("Genre", arrayOf("All") + GENRES), HiFilter {
        override fun isActive() = state != 0
        override fun accepts(m: Meta) = state == 0 || m.tags.any { it.equals(values[state], true) }
    }

    private class CountryFilter : AnimeFilter.Select<String>("Country", arrayOf("All") + COUNTRIES), HiFilter {
        override fun isActive() = state != 0
        override fun accepts(m: Meta) = state == 0 || m.areas.any { it.equals(values[state], true) }
    }

    private class YearFilter : AnimeFilter.Select<String>("Year", arrayOf("All") + YEARS), HiFilter {
        override fun isActive() = state != 0
        override fun accepts(m: Meta): Boolean {
            if (state == 0) return true
            val v = values[state]
            return if (v == "Before 2010") m.year in 1..2009 else m.year == v.toIntOrNull()
        }
    }

    private class ScoreFilter : AnimeFilter.Select<String>("Minimum score", arrayOf("Any", "5+", "6+", "7+", "8+")), HiFilter {
        override fun isActive() = state != 0
        override fun accepts(m: Meta) = state == 0 || m.score >= (state + 4).toDouble()
    }

    private class SortFilter : AnimeFilter.Select<String>("Sort by", arrayOf("Default", "Newest", "Oldest", "Highest score", "Title A-Z"))

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("Filters apply to the search results. With an empty search they browse a pool of titles."),
        TypeFilter(),
        GenreFilter(),
        CountryFilter(),
        YearFilter(),
        ScoreFilter(),
        SortFilter(),
    )

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val res = authed("GET", "/cms/h5/popular/list", mapOf("page" to page, "size" to PAGE))
        val names = (res["data"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.str("name") }
        val found = hv_par(
            names.map { n ->
                {
                    val r = authed("POST", "/cms/v2/h5/search/searchWithKeyWord", mapOf("searchKeyWord" to n, "size" to 5, "sort" to "", "searchType" to ""))
                    val items = (r["data"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::toAnime) }
                    items.firstOrNull { it.title.equals(n, true) } ?: items.firstOrNull()
                }
            },
        )
        val out = mutableListOf<SAnime>()
        found.filterNotNull().forEach { a -> if (out.none { it.url == a.url }) out += a }
        return AnimesPage(out, names.size >= PAGE)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage = AnimesPage(emptyList(), false)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val active = filters.filterIsInstance<HiFilter>().any { it.isActive() } ||
            (filters.filterIsInstance<SortFilter>().firstOrNull()?.state ?: 0) != 0
        if (query.isBlank() && !active) return getPopularAnime(page)
        return search(query.trim(), page, filters)
    }

    // ============================== Details ===============================

    private fun detail(anime: SAnime): JsonObject = hv_detailOf(anime.url)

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

    /**
     * The other seasons of the title being opened. HiTV keeps them in each title's own related
     * list (Riverdale S5 -> S1..S6, Virgin River S2 -> S1, S3..S6), so the app's season picker
     * can jump between them without searching. The list is empty for a title HiTV knows no
     * siblings for.
     */
    override suspend fun getSeasonList(anime: SAnime): List<SAnime> {
        return try {
            val d = detail(anime)
            (d["refList"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonObject)?.let(::toAnime) }
                .filter { it.url != anime.url }
                .distinctBy { it.url }
        } catch (e: Exception) {
            emptyList()
        }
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
                val abbr = o.str("languageAbbr").orEmpty().lowercase()
                val name = o.str("language").orEmpty().lowercase()
                val rank = when {
                    abbr == "ar" || abbr.startsWith("ar-") || abbr == "ara" || name.contains("arab") || name.contains("عرب") -> 0
                    abbr == "en" || abbr.startsWith("en-") || abbr == "eng" || name.contains("english") -> 1
                    else -> return@mapNotNull null
                }
                rank to Track(u, o.str("language") ?: o.str("languageAbbr") ?: "sub")
            }.sortedBy { it.first }.map { it.second }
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
private const val IDX_MAX = 5000
private const val TAG = "HiTV"
private val LANGS = listOf("ar", "en")
private val STOP_WORDS = setOf("the", "a", "an", "of", "and", "in", "on", "to", "for", "is", "my", "me")
private val POOL_KEYWORDS = listOf("a", "e", "i", "o", "u", "s", "t", "n", "love", "the")
private val GENRES = arrayOf(
    "Drama", "Romantic", "Comedy", "Action", "Thriller", "Crime", "Sci-Fi", "Fantasy", "Family", "Suspense",
    "Horror", "Adventure", "Documentary", "Biography", "History", "War", "Musical", "Anime", "Reality show",
    "Costume", "Sports", "Short film", "Bossy CEO", "Sweet Romance", "Revenge", "Rebirth",
)
private val COUNTRIES = arrayOf(
    "China", "America", "Hongkong", "U.K", "France", "Germany", "Canada", "Italy", "Belgium", "Nigeria",
    "South Africa", "Japan", "South Korea", "Spain", "Norway", "Sweden", "Australia", "India", "Thailand", "Taiwan",
)
private val YEARS = arrayOf(
    "2025", "2024", "2023", "2022", "2021", "2020", "2019", "2018", "2017", "2016", "2015", "2014", "2013", "2012", "2011", "2010", "Before 2010",
)
private const val VERSION_CODE = "32"
private const val UA = "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
private const val PREF_REGION = "region_ip"
private const val PREF_LANG = "titles_lang"
private const val DEFAULT_LANG = "ar"
private const val DEFAULT_REGION = "188.54.10.20"
private val REGION_NAMES = arrayOf("Saudi Arabia", "Indonesia", "Egypt", "Auto (my own network)")
private val REGION_VALUES = arrayOf("188.54.10.20", "114.122.10.5", "41.130.12.34", "auto")
private const val PREF_EMAIL = "email"
private const val PREF_PASSWORD = "password"
private const val PREF_TOKEN = "pasted_token"
private const val PREF_CACHED_TOKEN = "cached_token"
private const val PREF_DEVICE = "device_id"
private const val PREF_CLEAR_INDEX = "clear_local_index"
private const val PUB_B64 = "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQC7GW1zgx9/ssgCjoZhuCvISy5Ns9T2UgAzjJqS2uTGuCVtZsN3TE5wd4OIeiVG2TVDH2Gxlzrxd5jg7P6IiUKqsliSdZxx/ceqLDawKgvO8mJ+hJJsuIxSL7Bi6T0p+xH6ibw4orGfCFUJhGryE9hqp9qTRiHOMvgC2si1VqrgaQIDAQAB"
