package eu.kanade.tachiyomi.animeextension.ar.mycima

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure parsing helpers for MyCima / Wecima (no Android types), so the JVM tests can run them.
 *
 * The site is a Cloudflare-guarded Arabic catalogue: cards are `.Wecima-Card`, a title lives at
 * `/watch/<slug>`, an episode at `/watch/<slug>-sNN-eNN`, search is `/?s=<query>`, and the players
 * of a page are `btn[data-url]` entries inside `ul.WatchServersList`. Each `data-url` is an
 * AES-256-GCM payload (base64, first 12 bytes are the IV) that decrypts to the player address.
 */
internal object MyCimaParsing {

    /** The AES-256 key the site's own player uses to open its `data-url` links. */
    val LINK_KEY = byteArrayOf(
        140.toByte(), 211.toByte(), 7, 37, 211.toByte(), 51, 114, 108,
        222.toByte(), 75, 61, 88, 9, 35, 153.toByte(), 20,
        75, 91, 35, 35, 197.toByte(), 52, 84, 45,
        38, 62, 178.toByte(), 132.toByte(), 66, 179.toByte(), 254.toByte(), 181.toByte(),
    )

    data class Card(val title: String, val url: String, val poster: String?)

    data class Detail(val title: String, val description: String?, val poster: String?)

    data class Server(val name: String, val url: String)

    data class Episode(val name: String, val url: String, val season: Int, val number: Int)

    /** AES-256-GCM, the way the site's own `decryptLink` does it. */
    fun decryptLink(payload: String, key: ByteArray): String? = runCatching {
        val raw = decodeBase64(payload)
        if (raw.size <= 12) return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, raw, 0, 12))
        String(cipher.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
    }.getOrNull()

    fun cards(html: String, baseUrl: String): List<Card> {
        val document = Jsoup.parse(html, baseUrl)
        return document.select("a.Wecima-Card__link[href]").mapNotNull { link ->
            val href = link.absUrl("href").ifBlank { link.attr("href") }
            if (!href.contains("/watch/")) return@mapNotNull null
            val box = link.closest(".Wecima-Card") ?: link
            val title = link.attr("title").trim()
                .ifBlank { box.selectFirst(".Wecima-Card__title")?.text()?.trim().orEmpty() }
                .ifBlank { link.text().trim() }
            if (title.isBlank()) return@mapNotNull null
            val style = box.selectFirst(".Wecima-Card__img")?.attr("style").orEmpty()
            val poster = POSTER.find(style)?.groupValues?.get(1)?.takeIf { it.startsWith("http") }
                ?: box.selectFirst("img")?.attr("src")?.takeIf { it.startsWith("http") }
            Card(title, href, poster)
        }.distinctBy { it.url }
    }

    fun details(html: String): Detail {
        val document = Jsoup.parse(html)
        val title = document.selectFirst("h1")?.text()?.trim().orEmpty()
        val description = document.selectFirst("meta[name=description]")?.attr("content")?.trim()
            ?.takeIf { it.isNotEmpty() }
        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
            ?.takeIf { it.startsWith("http") }
        return Detail(title, description, poster)
    }

    /** The players of a page, with the address each one decrypts to. */
    fun servers(html: String, baseUrl: String, key: ByteArray): List<Server> {
        val document = Jsoup.parse(html, baseUrl)
        val buttons = document.select("ul.WatchServersList [data-url], .WatchServersList [data-url]")
            .ifEmpty { document.select("[data-url]") }
        return buttons.mapNotNull { button ->
            val payload = button.attr("data-url").trim()
            if (payload.isBlank() || payload.startsWith("http")) return@mapNotNull null
            val link = decryptLink(payload, key)?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val name = button.text().trim().ifBlank { "Server" }
            Server(name, link)
        }.distinctBy { it.url }
    }

    /** The download qualities a page lists, as `quality -> address`. */
    fun downloads(html: String, baseUrl: String, key: ByteArray): List<Pair<String, String>> {
        val document = Jsoup.parse(html, baseUrl)
        return document.select(".Download--Wecima--Single [data-url], .download-card [data-url]").mapNotNull { card ->
            val payload = card.attr("data-url").trim()
            if (payload.isBlank() || payload.startsWith("http")) return@mapNotNull null
            val link = decryptLink(payload, key)?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val quality = card.closest(".download-card")?.selectFirst(".quality")?.text()?.trim().orEmpty()
            (quality.ifBlank { "تحميل" }) to link
        }.distinctBy { it.second }
    }

    /** Episodes of the series a page belongs to, as the page lists them. */
    fun episodes(html: String, baseUrl: String, pageUrl: String): List<Episode> {
        val document = Jsoup.parse(html, baseUrl)
        val slug = seriesSlug(pageUrl) ?: return emptyList()
        return document.select("a[href]").mapNotNull { a ->
            val href = a.absUrl("href").ifBlank { a.attr("href") }.substringBefore('?')
            if (!href.contains("/watch/")) return@mapNotNull null
            if (seriesSlug(href) != slug) return@mapNotNull null
            val match = EPISODE.find(href) ?: return@mapNotNull null
            val season = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
            val number = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
            Episode(a.text().trim().ifBlank { "الحلقة $number" }, href, season, number)
        }.distinctBy { it.url }.sortedWith(compareBy({ it.season }, { it.number }))
    }

    fun isEpisode(url: String): Boolean = EPISODE.containsMatchIn(url)

    /** `https://host/watch/byt-baba-s02-e18` -> `byt-baba` */
    fun seriesSlug(url: String): String? {
        val path = url.substringAfter("/watch/", "").substringBefore('/').substringBefore('?')
        if (path.isBlank()) return null
        val match = EPISODE.find(path)
        return if (match == null) path else path.substring(0, match.range.first)
    }

    fun absolute(path: String, base: String): String = when {
        path.startsWith("http") -> path
        path.startsWith("//") -> "https:$path"
        path.startsWith("/") -> (ORIGIN.find(base)?.groupValues?.get(1).orEmpty()) + path
        else -> base.trimEnd('/') + "/" + path
    }

    /** A stable id for a page, used to keep one entry per title. */
    fun idOf(url: String): String? = url.substringAfter("/watch/", "").substringBefore('/').takeIf { it.isNotBlank() }

    fun md5(text: String): String = MessageDigest.getInstance("MD5").digest(text.toByteArray())
        .joinToString("") { "%02x".format(it) }

    /** A plain base64 decoder, so this file needs nothing from Android. */
    private fun decodeBase64(text: String): ByteArray {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val clean = text.filter { alphabet.indexOf(it) >= 0 || it == '=' }
        val out = java.io.ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (ch in clean) {
            if (ch == '=') break
            val value = alphabet.indexOf(ch)
            if (value < 0) continue
            buffer = (buffer shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buffer shr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }


    /**
     * The address a player page states, whatever way it hides it.
     *
     * Mixdrop-style hosts pack their script with Dean Edwards' packer, so the address only appears
     * after [unpackPacker]; doodstream-style hosts write it plainly; some write it protocol-relative.
     */
    fun mediaUrl(html: String): String? {
        val unescaped = html.replace("\\/", "/").replace("\\u0026", "&")
        MEDIA.find(unescaped)?.value?.let { return absolute(it) }
        MEDIA.find(unpackPacker(unescaped))?.value?.let { return absolute(it) }
        return null
    }

    /** doodstream and its clones answer `/pass_md5/<path>` with the base of a signed address. */
    fun passMd5(html: String): String? = PASS_MD5.find(html)?.value

    /** Dean Edwards' `eval(function(p,a,c,k,e,d){...})` block, restored to plain script. */
    fun unpackPacker(source: String): String {
        val match = PACKED.find(source) ?: return source
        val payload = match.groupValues[1]
        val base = match.groupValues[2].toIntOrNull() ?: return source
        val count = match.groupValues[3].toIntOrNull() ?: return source
        val words = match.groupValues[4].split('|')
        var text = payload
        for (index in 0 until count) {
            val word = words.getOrNull(index) ?: continue
            if (word.isEmpty()) continue
            text = text.replace(Regex("\\b" + Regex.escape(baseString(index, base)) + "\\b")) { word }
        }
        return text
    }

    private fun baseString(value: Int, base: Int): String {
        if (value == 0) return "0"
        val digits = "0123456789abcdefghijklmnopqrstuvwxyz"
        var number = value
        val out = StringBuilder()
        while (number > 0) {
            out.insert(0, digits[number % base])
            number /= base
        }
        return out.toString()
    }

    private fun absolute(url: String): String = if (url.startsWith("//")) "https:$url" else url

    private val EPISODE = Regex("""-s(\d+)-e(\d+)""")
    private val POSTER = Regex("""--image:\s*url\(([^)]+)\)""")
    private val ORIGIN = Regex("""^(https?://[^/]+)""")
    private val MEDIA = Regex("""(?:https?:)?//[^\s"'<>\\]+\.(?:m3u8|mp4)[^\s"'<>\\]*""")
    private val PASS_MD5 = Regex("""/pass_md5/[^\s"'<>]+""")
    private val PACKED = Regex(
        """eval\(function\(p,a,c,k,e,d\)\{.*?\}\('(.*?)',(\d+),(\d+),'(.*?)'\.split\('\|'\)""",
        RegexOption.DOT_MATCHES_ALL,
    )
}
package eu.kanade.tachiyomi.animeextension.ar.mycima

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure parsing helpers for MyCima / Wecima (no Android types), so the JVM tests can run them.
 *
 * The site is a Cloudflare-guarded Arabic catalogue: cards are `.Wecima-Card`, a title lives at
 * `/watch/<slug>`, an episode at `/watch/<slug>-sNN-eNN`, search is `/?s=<query>`, and the players
 * of a page are `btn[data-url]` entries inside `ul.WatchServersList`. Each `data-url` is an
 * AES-256-GCM payload (base64, first 12 bytes are the IV) that decrypts to the player address.
 */
internal object MyCimaParsing {

    /** The AES-256 key the site's own player uses to open its `data-url` links. */
    val LINK_KEY = byteArrayOf(
        140.toByte(), 211.toByte(), 7, 37, 211.toByte(), 51, 114, 108,
        222.toByte(), 75, 61, 88, 9, 35, 153.toByte(), 20,
        75, 91, 35, 35, 197.toByte(), 52, 84, 45,
        38, 62, 178.toByte(), 132.toByte(), 66, 179.toByte(), 254.toByte(), 181.toByte(),
    )

    data class Card(val title: String, val url: String, val poster: String?)

    data class Detail(val title: String, val description: String?, val poster: String?)

    data class Server(val name: String, val url: String)

    data class Episode(val name: String, val url: String, val season: Int, val number: Int)

    /** AES-256-GCM, the way the site's own `decryptLink` does it. */
    fun decryptLink(payload: String, key: ByteArray): String? = runCatching {
        val raw = decodeBase64(payload)
        if (raw.size <= 12) return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, raw, 0, 12))
        String(cipher.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
    }.getOrNull()

    fun cards(html: String, baseUrl: String): List<Card> {
        val document = Jsoup.parse(html, baseUrl)
        return document.select("a.Wecima-Card__link[href]").mapNotNull { link ->
            val href = link.absUrl("href").ifBlank { link.attr("href") }
            if (!href.contains("/watch/")) return@mapNotNull null
            val box = link.closest(".Wecima-Card") ?: link
            val title = link.attr("title").trim()
                .ifBlank { box.selectFirst(".Wecima-Card__title")?.text()?.trim().orEmpty() }
                .ifBlank { link.text().trim() }
            if (title.isBlank()) return@mapNotNull null
            val style = box.selectFirst(".Wecima-Card__img")?.attr("style").orEmpty()
            val poster = POSTER.find(style)?.groupValues?.get(1)?.takeIf { it.startsWith("http") }
                ?: box.selectFirst("img")?.attr("src")?.takeIf { it.startsWith("http") }
            Card(title, href, poster)
        }.distinctBy { it.url }
    }

    fun details(html: String): Detail {
        val document = Jsoup.parse(html)
        val title = document.selectFirst("h1")?.text()?.trim().orEmpty()
        val description = document.selectFirst("meta[name=description]")?.attr("content")?.trim()
            ?.takeIf { it.isNotEmpty() }
        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
            ?.takeIf { it.startsWith("http") }
        return Detail(title, description, poster)
    }

    /** The players of a page, with the address each one decrypts to. */
    fun servers(html: String, baseUrl: String, key: ByteArray): List<Server> {
        val document = Jsoup.parse(html, baseUrl)
        val buttons = document.select("ul.WatchServersList [data-url], .WatchServersList [data-url]")
            .ifEmpty { document.select("[data-url]") }
        return buttons.mapNotNull { button ->
            val payload = button.attr("data-url").trim()
            if (payload.isBlank() || payload.startsWith("http")) return@mapNotNull null
            val link = decryptLink(payload, key)?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val name = button.text().trim().ifBlank { "Server" }
            Server(name, link)
        }.distinctBy { it.url }
    }

    /** The download qualities a page lists, as `quality -> address`. */
    fun downloads(html: String, baseUrl: String, key: ByteArray): List<Pair<String, String>> {
        val document = Jsoup.parse(html, baseUrl)
        return document.select(".Download--Wecima--Single [data-url], .download-card [data-url]").mapNotNull { card ->
            val payload = card.attr("data-url").trim()
            if (payload.isBlank() || payload.startsWith("http")) return@mapNotNull null
            val link = decryptLink(payload, key)?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val quality = card.closest(".download-card")?.selectFirst(".quality")?.text()?.trim().orEmpty()
            (quality.ifBlank { "تحميل" }) to link
        }.distinctBy { it.second }
    }

    /** Episodes of the series a page belongs to, as the page lists them. */
    fun episodes(html: String, baseUrl: String, pageUrl: String): List<Episode> {
        val document = Jsoup.parse(html, baseUrl)
        val slug = seriesSlug(pageUrl) ?: return emptyList()
        return document.select("a[href]").mapNotNull { a ->
            val href = a.absUrl("href").ifBlank { a.attr("href") }.substringBefore('?')
            if (!href.contains("/watch/")) return@mapNotNull null
            if (seriesSlug(href) != slug) return@mapNotNull null
            val match = EPISODE.find(href) ?: return@mapNotNull null
            val season = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
            val number = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
            Episode(a.text().trim().ifBlank { "الحلقة $number" }, href, season, number)
        }.distinctBy { it.url }.sortedWith(compareBy({ it.season }, { it.number }))
    }

    fun isEpisode(url: String): Boolean = EPISODE.containsMatchIn(url)

    /** `https://host/watch/byt-baba-s02-e18` -> `byt-baba` */
    fun seriesSlug(url: String): String? {
        val path = url.substringAfter("/watch/", "").substringBefore('/').substringBefore('?')
        if (path.isBlank()) return null
        val match = EPISODE.find(path)
        return if (match == null) path else path.substring(0, match.range.first)
    }

    fun absolute(path: String, base: String): String = when {
        path.startsWith("http") -> path
        path.startsWith("//") -> "https:$path"
        path.startsWith("/") -> (ORIGIN.find(base)?.groupValues?.get(1).orEmpty()) + path
        else -> base.trimEnd('/') + "/" + path
    }

    /** A stable id for a page, used to keep one entry per title. */
    fun idOf(url: String): String? = url.substringAfter("/watch/", "").substringBefore('/').takeIf { it.isNotBlank() }

    fun md5(text: String): String = MessageDigest.getInstance("MD5").digest(text.toByteArray())
        .joinToString("") { "%02x".format(it) }

    /** A plain base64 decoder, so this file needs nothing from Android. */
    private fun decodeBase64(text: String): ByteArray {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val clean = text.filter { alphabet.indexOf(it) >= 0 || it == '=' }
        val out = java.io.ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (ch in clean) {
            if (ch == '=') break
            val value = alphabet.indexOf(ch)
            if (value < 0) continue
            buffer = (buffer shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buffer shr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }

    private val EPISODE = Regex("""-s(\d+)-e(\d+)""")
    private val POSTER = Regex("""--image:\s*url\(([^)]+)\)""")
    private val ORIGIN = Regex("""^(https?://[^/]+)""")
}
