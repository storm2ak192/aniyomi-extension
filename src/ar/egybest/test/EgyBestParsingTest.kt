package eu.kanade.tachiyomi.animeextension.ar.egybest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EgyBestParsingTest {

    private val listHtml =
        """<div><article class="media-card"><a class="media-card__link" aria-label="مشاهدة برشامة 2026"
             href="https://egbest.net/film-borsha-2026/#watch"><span class="media-card__poster">
             <img alt="برشامة 2026" src="https://egbest.net/wp-content/uploads/2026/03/poster.jpg"/></span></a></article>
             <article class="media-card"><a class="media-card__link" aria-label="مشاهدة The Dark Knight Rises (2012)"
             href="https://egbest.net/film-the-dark-knight-rises-2012/#watch"><span class="media-card__poster">
             <img alt="The Dark Knight Rises" src="https://egbest.net/wp-content/uploads/2012/07/tdkr.jpg"/></span></a></article></div>"""

    private val seasonHtml =
        """<section id="watch" class="watch-experience" data-post-id="78784" data-media-type="tv">
             <div class="watch-episodes"><a class="watch-episode" href="https://egbest.net/s1-ep1/#watch">1 الحلقة 1</a>
             <a class="watch-episode" href="https://egbest.net/s1-ep2/#watch">2 الحلقة 2</a>
             <a class="watch-episode is-active" href="https://egbest.net/s1-ep3/#watch">3 الحلقة 3</a></div>
             <nav class="seasons"><a href="https://egbest.net/s1/">الموسم 1 الحالي</a>
             <a href="https://egbest.net/s2/">الموسم 2</a>
             <a href="https://egbest.net/s3/">الموسم 3</a></nav>
             <div class="watch-rail"><a class="watch-server is-active" data-server-index="0"
               data-embed-url="https://uqload.is/embed-2pojspv2r1h0.html" data-external-url="https://uqload.is/2pojspv2r1h0.html"
               href="https://egbest.net/film-x/?eg_server=0#watch"><span class="watch-server__name">Uqload</span></a>
             <a class="watch-server" data-server-index="1" data-embed-url="https://voe.sx/e/pg677h5buiyr"
               data-external-url="https://voe.sx/e/pg677h5buiyr" href="https://egbest.net/film-x/?eg_server=1#watch">
               <span class="watch-server__name">Voe</span></a></div></section>"""

    private val movieHtml =
        """<html><head><meta property="og:image" content="https://egbest.net/wp-content/uploads/2026/03/poster.jpg">
             <meta name="description" content="في قالب كوميدي ساخر"></head><body>
             <h1>فيلم برشامة 2026</h1><div class="single-story">في قالب كوميدي ساخر داخل ماراثون الثانوية.</div>
             <a href="/genre/كوميدي/">كوميدي</a><a href="/genre/عائلي/">عائلي</a></body></html>"""

    private val embedHtml =
        """<html><body><div id="player"></div><script>var sources=[{"file":"https://cdn.example.com/hls/master.m3u8"}];</script></body></html>"""

    private val wrappedEmbedHtml =
        """<html><body><iframe src="/embed/inner.html"></iframe></body></html>"""

    private val innerHtml =
        """<html><body><script>jwplayer("x").setup({file:"https:\/\/cdn.example.com\/v\/movie.mp4"});</script></body></html>"""

    private val master =
        """#EXTM3U
#EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=854x480
480/index.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1280x720
720/index.m3u8"""

    @Test
    fun cardsCarryTitleUrlAndPoster() {
        val cards = EgyBestParsing.cards(listHtml, "https://egbest.net/")
        assertEquals(2, cards.size)
        assertEquals("برشامة 2026", cards[0].title)
        assertEquals("https://egbest.net/film-borsha-2026/", cards[0].url)
        assertEquals("https://egbest.net/wp-content/uploads/2026/03/poster.jpg", cards[0].poster)
        assertEquals("The Dark Knight Rises (2012)", cards[1].title)
    }

    @Test
    fun seasonPageYieldsEpisodesInOrder() {
        val episodes = EgyBestParsing.episodes(seasonHtml, "https://egbest.net/s1/")
        assertEquals(3, episodes.size)
        assertEquals(listOf(1f, 2f, 3f), episodes.map { it.number })
        assertEquals("https://egbest.net/s1-ep2/", episodes[1].url)
    }

    @Test
    fun siblingSeasonsExcludeTheCurrentOne() {
        val seasons = EgyBestParsing.seasons(seasonHtml, "https://egbest.net/s1/", "https://egbest.net/s1/")
        assertEquals(listOf(2, 3), seasons.map { it.number })
        assertEquals("https://egbest.net/s2", seasons[0].url)
        assertEquals(1, EgyBestParsing.currentSeasonNumber(seasonHtml, "https://egbest.net/s1/"))
    }

    @Test
    fun moviePageHasNoEpisodes() {
        assertTrue(EgyBestParsing.episodes(movieHtml, "https://egbest.net/").isEmpty())
        assertEquals(1, EgyBestParsing.currentSeasonNumber(movieHtml, "https://egbest.net/"))
    }

    @Test
    fun serversComeFromTheWatchRail() {
        val servers = EgyBestParsing.servers(seasonHtml, "https://egbest.net/s1/")
        assertEquals(2, servers.size)
        assertEquals("Uqload", servers[0].name)
        assertEquals("https://uqload.is/embed-2pojspv2r1h0.html", servers[0].link)
        assertEquals("Voe", servers[1].name)
    }

    @Test
    fun detailsCarryTitleDescriptionGenresAndPoster() {
        val detail = EgyBestParsing.details(movieHtml, "https://egbest.net/film/")
        assertEquals("فيلم برشامة 2026", detail.title)
        assertEquals("في قالب كوميدي ساخر داخل ماراثون الثانوية.", detail.description)
        assertEquals("كوميدي, عائلي", detail.genre)
        assertEquals("https://egbest.net/wp-content/uploads/2026/03/poster.jpg", detail.poster)
    }

    @Test
    fun embedPagesYieldTheirMediaUrl() {
        assertEquals("https://cdn.example.com/hls/master.m3u8", EgyBestParsing.mediaUrl(embedHtml))
        assertEquals("/embed/inner.html", EgyBestParsing.iframeSrc(wrappedEmbedHtml))
        assertEquals("https://cdn.example.com/v/movie.mp4", EgyBestParsing.mediaUrl(innerHtml))
        assertNull(EgyBestParsing.mediaUrl("<html>nothing here</html>"))
    }

    // A packed script the way the site's players ship one: the address only exists after unpacking.
    private val packedPlayer =
        """<html><body><script>eval(function(p,a,c,k,e,d){e=function(c){return c};if(!''.replace(/^/,String)){while(c--){d[c]=k[c]||c}k=[function(e){return d[e]}];e=function(){return'\\w+'};c=1};while(c--){if(k[c]){p=p.replace(new RegExp('\\b'+e(c)+'\\b','g'),k[c])}}return p}('0="1";2.3("4").5="6"',62,7,'url|https://cdn.example.com/a/master.m3u8|document|getElementById|v|src|'.split('|'),0,{}))</script></body></html>"""

    @Test
    fun packedScriptUnpacksToItsAddress() {
        val unpacked = EgyBestParsing.unpackPacker(packedPlayer)
        assertTrue(unpacked, unpacked.contains("https://cdn.example.com/a/master.m3u8"))
        assertEquals("https://cdn.example.com/a/master.m3u8", EgyBestParsing.directMedia(unpacked))
        assertEquals("", EgyBestParsing.unpackPacker("<script>var a = 1;</script>"))
    }

    @Test
    fun escapedAddressesAreReadFromJsonPayloads() {
        val json = """<script>var player = {"file":"https:\/\/cdn.example.com\/v\/movie.mp4?token=1\u0026exp=2"};</script>"""
        assertEquals("https://cdn.example.com/v/movie.mp4?token=1&exp=2", EgyBestParsing.directMedia(json))
    }

    @Test
    fun masterPlaylistSplitsIntoQualities() {
        val variants = EgyBestParsing.variants(master, "https://cdn.example.com/hls/master.m3u8")
        assertEquals(listOf(720, 480), variants.map { it.second })
        assertEquals("https://cdn.example.com/hls/720/index.m3u8", variants[0].first)
    }
}
