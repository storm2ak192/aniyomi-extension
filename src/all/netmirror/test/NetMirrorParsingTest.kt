package eu.kanade.tachiyomi.animeextension.all.netmirror

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetMirrorParsingTest {

    private val searchJson =
        """{"head":"Movies & TV","type":0,"searchResult":[{"id":"70143836","t":"Breaking Bad"},
           {"id":"82048542","t":"Untold Raygun: Breaking Badly"}]}"""

    private val postJson =
        """{"status":"y","title":"Breaking Bad","year":"2008","genre":"TV Dramas, Crime TV Shows",
           "desc":"A terminally ill chemistry teacher teams with a former student.",
           "season":[{"s":"1","id":"70105286","ep":"7"},{"s":"5","id":"70236411","ep":"16"}],
           "episodes":[{"complate":"0","id":"70236412","t":"Live Free Or Die","s":"S5","ep":"1","time":"43m"},
           {"complate":"0","id":"70236413","t":"Madrigal","s":"S5","ep":"2","time":"47m"}]}"""

    private val movieJson =
        """{"status":"y","title":"The Dark Knight","year":"2008","genre":"Action",
           "desc":"Batman faces the Joker.","episodes":[null],"season":null}"""

    private val episodesJson =
        """{"episodes":[{"id":"70105300","t":"Pilot","s":"S1","ep":"1"},
           {"id":"70105301","t":"Cat's in the Bag...","s":"S1","ep":"2"}],"nextPageShow":0}"""

    private val playlistJson =
        """[{"title":"1","image":"https://imgcdn.kim/poster/1920/70236412.jpg",
           "sources":[{"file":"/hls/70236412.m3u8?in=x","label":"Full HD","type":"application/vnd.apple.mpegurl"},
                      {"file":"/hls/70236412.m3u8?q=720p&in=x","label":"Mid HD","type":"application/vnd.apple.mpegurl"},
                      {"file":"/hls/70236412.m3u8?q=480p&in=x","label":"Low HD","type":"application/vnd.apple.mpegurl"}],
           "tracks":[{"kind":"captions","file":"https://sub.example.com/ar.vtt","label":"Arabic"},
                     {"kind":"captions","file":"https://sub.example.com/en.vtt","label":"English"},
                     {"kind":"thumbnails","file":"thumbs:x.vtt","label":""}]}]"""

    private val homeHtml =
        """<html><body><div id="top10"><article data-post="70143836"><img alt=""></article>
           <article data-post="81234567"></article></div></body></html>"""

    @Test
    fun searchResultsCarryIdsAndTitles() {
        val items = NetMirrorParsing.searchResults(searchJson)
        assertEquals(2, items.size)
        assertEquals("70143836", items[0].id)
        assertEquals("Breaking Bad", items[0].title)
    }

    @Test
    fun postCarriesTitleSeasonsAndEpisodes() {
        val post = NetMirrorParsing.post(postJson)
        assertEquals("Breaking Bad", post.title)
        assertEquals("2008", post.year)
        assertEquals(listOf(1, 5), post.seasons.map { it.number })
        assertEquals(listOf("70105286", "70236411"), post.seasons.map { it.id })
        assertEquals(2, post.episodes.size)
        assertEquals(1f, post.episodes[0].number)
        assertEquals("S5", post.episodes[0].season)
    }

    @Test
    fun moviePostHasNoSeasonsOrEpisodes() {
        val post = NetMirrorParsing.post(movieJson)
        assertEquals("The Dark Knight", post.title)
        assertTrue(post.seasons.isEmpty())
        assertTrue(post.episodes.isEmpty())
    }

    @Test
    fun seasonEpisodesAreRead() {
        val episodes = NetMirrorParsing.episodes(episodesJson)
        assertEquals(2, episodes.size)
        assertEquals("Pilot", episodes[0].name)
        assertEquals(2f, episodes[1].number)
    }

    @Test
    fun playlistSplitsSourcesAndCaptionTracks() {
        val playlist = NetMirrorParsing.playlist(playlistJson)
        assertEquals(3, playlist.sources.size)
        assertEquals("Full HD", playlist.sources[0].label)
        assertEquals("/hls/70236412.m3u8?in=x", playlist.sources[0].url)
        assertEquals(listOf("Arabic", "English"), playlist.subtitles.map { it.label })
        assertEquals("https://sub.example.com/ar.vtt", playlist.subtitles[0].url)
    }

    @Test
    fun homeIdsAreUnique() {
        assertEquals(listOf("70143836", "81234567"), NetMirrorParsing.homeIds(homeHtml))
    }

    @Test
    fun qualityHeightsComeFromLabels() {
        assertEquals(1080, NetMirrorParsing.qualityHeight("Full HD"))
        assertEquals(720, NetMirrorParsing.qualityHeight("720p"))
        assertEquals(null, NetMirrorParsing.qualityHeight("Mid HD"))
    }
}
