package eu.kanade.tachiyomi.animeextension.ar.arabseed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArabSeedParsingTest {

    // Shape of a list page: one anchor per title carrying the title attribute and the poster.
    private val listHtml =
        """<ul><li><a class="movie__block" href="https://myseed.sbs/film-the-dark-knight-2008/"
             title="فيلم The Dark Knight 2008"><div class="post__image">
             <img data-src="https://myseed.sbs/wp-content/uploads/2026/01/poster1.jpg" src="data:image/gif"></div>
             </a></li>
             <li><a class="movie__block" href="https://myseed.sbs/series-x-s1/" title="مسلسل X الموسم الاول">
             <div class="post__image"><img src="https://myseed.sbs/wp-content/uploads/2026/01/poster2.jpg"></div>
             </a></li></ul>"""

    // Shape of a season page: one list item per episode with its number block.
    private val seasonHtml =
        """<ul><li class="box__xs__2"><a href="https://myseed.sbs/series-x-s1-eps1/">
             <div class="epi__num">مسلسل X الموسم الاول – الحلقة 1</div></a></li>
             <li class="box__xs__2"><a href="https://myseed.sbs/series-x-s1-eps2/">
             <div class="epi__num">مسلسل X الموسم الاول – الحلقة 2</div></a></li>
             <li class="box__xs__2"><a href="https://myseed.sbs/series-x-s1-eps3/">
             <div class="epi__num">مسلسل X الموسم الاول – الحلقة 3</div></a></li></ul>"""

    // Shape of a watch page: the quality tabs and the server list of one quality.
    private val watchHtml =
        """<ul class="qualities"><li data-quality="480" data-title="480p">480</li>
             <li data-quality="720" data-title="720p">720</li></ul>
             <ul class="servers__list"><li data-post="377646" data-server="0" data-qu="480"
             data-link="/vids.php?t=abc123" data-server-name="سيرفر ماي سيد المباشر" data-direct-arabseed="1">سيرفر</li>
             <li data-post="377646" data-server="1" data-qu="480"
             data-link="https://upstream.to/embed-zzlhu17nu14s.html" data-server-name="سيرفر 1">سيرفر 1</li></ul>"""

    private val tokenHtml =
        """<!doctype html><html><body><iframe src="https://d.myseed.tv/player-gateway.php?src=myseed&amp;t=abc"></iframe></body></html>"""

    private val gatewayHtml =
        """<HTML><HEAD><script>var ads='https://bvtpk.com/tag.min.js';</script></HEAD><BODY>
           <video><source src="https://cdnps10.cdn.makeup/d/oiqpe/video.mp4" type="video/mp4"></video></BODY></HTML>"""

    private val master =
        """#EXTM3U
#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
360/index.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=2400000,RESOLUTION=1280x720
720/index.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080
https://cdn.example.com/1080/index.m3u8"""

    @Test
    fun listCardsCarryTitleUrlAndPoster() {
        val cards = ArabSeedParsing.cards(listHtml, "https://myseed.sbs/")
        assertEquals(2, cards.size)
        assertEquals("فيلم The Dark Knight 2008", cards[0].title)
        assertEquals("https://myseed.sbs/film-the-dark-knight-2008/", cards[0].url)
        assertEquals("https://myseed.sbs/wp-content/uploads/2026/01/poster1.jpg", cards[0].poster)
        assertEquals("https://myseed.sbs/wp-content/uploads/2026/01/poster2.jpg", cards[1].poster)
    }

    @Test
    fun seasonPageYieldsEveryEpisodeInOrder() {
        val episodes = ArabSeedParsing.episodes(seasonHtml, "https://myseed.sbs/")
        assertEquals(3, episodes.size)
        assertEquals(listOf(1f, 2f, 3f), episodes.map { it.number })
        assertEquals("https://myseed.sbs/series-x-s1-eps2/", episodes[1].url)
    }

    @Test
    fun moviePageHasNoEpisodes() {
        assertTrue(ArabSeedParsing.episodes("<html><body><h1>فيلم</h1></body></html>", "https://myseed.sbs/").isEmpty())
    }

    @Test
    fun qualitiesAndServersAreRead() {
        assertEquals(listOf("480", "720"), ArabSeedParsing.qualities(watchHtml))
        val servers = ArabSeedParsing.servers(watchHtml, "https://myseed.sbs")
        assertEquals(2, servers.size)
        assertEquals("سيرفر ماي سيد المباشر", servers[0].name)
        assertEquals("https://myseed.sbs/vids.php?t=abc123", servers[0].link)
        assertTrue(servers[0].direct)
        assertEquals("https://upstream.to/embed-zzlhu17nu14s.html", servers[1].link)
        assertEquals("480", servers[1].quality)
        assertTrue(!servers[1].direct)
    }

    @Test
    fun playerChainYieldsDirectFile() {
        assertEquals("https://d.myseed.tv/player-gateway.php?src=myseed&t=abc", ArabSeedParsing.iframeSrc(tokenHtml))
        assertEquals("https://cdnps10.cdn.makeup/d/oiqpe/video.mp4", ArabSeedParsing.mediaUrl(gatewayHtml))
        assertNull(ArabSeedParsing.mediaUrl("<html><body>no player</body></html>"))
    }

    @Test
    fun masterPlaylistSplitsIntoQualities() {
        val variants = ArabSeedParsing.variants(master, "https://cdn.example.com/master.m3u8")
        assertEquals(listOf(1080, 720, 360), variants.map { it.second })
        assertEquals("https://cdn.example.com/1080/index.m3u8", variants[0].first)
        assertEquals("https://cdn.example.com/720/index.m3u8", variants[1].first)
        assertEquals("https://cdn.example.com/360/index.m3u8", variants[2].first)
    }

    @Test
    fun mediaPlaylistIsNotSplit() {
        val media = "#EXTM3U\n#EXTINF:6.0,\nseg1.ts\n#EXTINF:6.0,\nseg2.ts"
        assertTrue(ArabSeedParsing.variants(media, "https://cdn.example.com/index.m3u8").isEmpty())
    }

    @Test
    fun relativePathsResolveAgainstThePlaylist() {
        assertEquals(
            "https://cdn.example.com/a/b/720/index.m3u8",
            ArabSeedParsing.absolute("720/index.m3u8", "https://cdn.example.com/a/b/master.m3u8"),
        )
        assertEquals(
            "https://cdn.example.com/x/index.m3u8",
            ArabSeedParsing.absolute("/x/index.m3u8", "https://cdn.example.com/a/b/master.m3u8"),
        )
    }
}
