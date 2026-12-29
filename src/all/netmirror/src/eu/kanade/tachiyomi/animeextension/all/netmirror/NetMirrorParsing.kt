package eu.kanade.tachiyomi.animeextension.all.netmirror

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Pure parsing helpers (no Android classes) so they can be unit tested on the JVM.
 *
 * NetMirror serves its catalogue as JSON: `search.php`, `post.php` (one title, its seasons and
 * the episodes of the newest season), `episodes.php` (another season) and `playlist.php` (the
 * stream qualities and the subtitle tracks of one episode).
 */
internal object NetMirrorParsing {

    data class Item(val id: String, val title: String)

    data class Season(val id: String, val number: Int)

    data class Episode(val id: String, val name: String, val season: String?, val number: Float)

    data class Post(
        val title: String?,
        val description: String?,
        val genre: String?,
        val year: String?,
        val seasons: List<Season>,
        val episodes: List<Episode>,
    )

    data class SourceItem(val label: String, val url: String)

    data class Subtitle(val url: String, val label: String)

    data class Playlist(val sources: List<SourceItem>, val subtitles: List<Subtitle>)

    private val json = Json { isLenient = true; ignoreUnknownKeys = true }

    private fun parse(raw: String): JsonElement? = runCatching { json.parseToJsonElement(raw) }.getOrNull()

    private fun JsonElement?.str(key: String): String? =
        (this as? JsonObject)?.get(key)?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() && it != "null" }

    fun searchResults(raw: String): List<Item> {
        val root = parse(raw) ?: return emptyList()
        val array = (root as? JsonObject)?.get("searchResult") as? JsonArray ?: return emptyList()
        return array.mapNotNull { item ->
            val id = item.str("id") ?: return@mapNotNull null
            val title = item.str("t") ?: return@mapNotNull null
            Item(id, title)
        }
    }

    fun post(raw: String): Post {
        val root = parse(raw) as? JsonObject ?: return Post(null, null, null, null, emptyList(), emptyList())
        val seasons = (root["season"] as? JsonArray).orEmpty().mapNotNull { s ->
            val id = s.str("id") ?: return@mapNotNull null
            val number = s.str("s")?.toIntOrNull() ?: 0
            Season(id, number)
        }
        val episodes = episodes(raw)
        return Post(
            title = root.str("title"),
            description = root.str("desc"),
            genre = root.str("genre"),
            year = root.str("year"),
            seasons = seasons,
            episodes = episodes,
        )
    }

    fun episodes(raw: String): List<Episode> {
        val root = parse(raw) as? JsonObject ?: return emptyList()
        val array = root["episodes"] as? JsonArray ?: return emptyList()
        return array.mapNotNull { e ->
            if (e !is JsonObject) return@mapNotNull null
            val id = e.str("id") ?: return@mapNotNull null
            val season = e.str("s")
            val number = e.str("ep")?.toFloatOrNull() ?: 0f
            val title = e.str("t") ?: return@mapNotNull null
            Episode(id, title, season, number)
        }
    }

    /** The player url and the signed token that /play.php hands out before a playlist is readable. */
    fun playInfo(raw: String): Pair<String, String>? {
        val root = parse(raw) as? JsonObject ?: return null
        val url = root.str("u") ?: return null
        val token = root.str("h") ?: return null
        return url to token
    }

    fun playlist(raw: String): Playlist {
        val root = parse(raw) ?: return Playlist(emptyList(), emptyList())
        val entries: List<JsonElement> = when (root) {
            is JsonArray -> root.toList()
            is JsonObject -> listOf(root)
            else -> emptyList()
        }
        val sources = mutableListOf<SourceItem>()
        val subtitles = mutableListOf<Subtitle>()
        for (entry in entries) {
            val obj = entry as? JsonObject ?: continue
            for (s in (obj["sources"] as? JsonArray).orEmpty()) {
                val url = s.str("file") ?: continue
                sources += SourceItem(s.str("label") ?: "", url)
            }
            for (t in (obj["tracks"] as? JsonArray).orEmpty()) {
                val kind = t.str("kind")?.lowercase()
                if (kind != null && kind != "captions" && kind != "subtitles") continue
                val url = t.str("file") ?: continue
                subtitles += Subtitle(url, t.str("label") ?: "Subtitle")
            }
        }
        return Playlist(sources.distinctBy { it.url }, subtitles.distinctBy { it.url })
    }

    /** Variant playlist urls inside an HLS master playlist, best first. */
    fun variants(master: String): List<String> = master.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .filter { it.contains(".m3u8") }
        .toList()

    /** Poster ids on the home page; titles are fetched separately. */
    fun homeIds(html: String): List<String> = Regex("""data-post="(\d+)"""").findAll(html).map { it.groupValues[1] }.distinct().toList()

    fun qualityHeight(label: String): Int? = Regex("""(\d{3,4})p""").find(label)?.groupValues?.get(1)?.toIntOrNull()
        ?: when {
            label.contains("full", true) -> 1080
            else -> null
        }
}

// no-op comment: exercises the push-triggered build path (fetch-depth fix)
