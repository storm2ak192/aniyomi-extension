package eu.kanade.tachiyomi.animeextension.ar.mycima

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MyCimaParsingTest {

    private val listHtml = """
        <html><body>
        <div class="Wecima-Card">
          <a class="Wecima-Card__link" href="https://wecima.tips/watch/omega-2026-movie" title="مشاهدة فيلم Omega 2026 مترجم">
            <div class="Wecima-Card__poster">
              <span class="Wecima-Card__quality">WEB-DL</span>
              <span class="Wecima-Card__img" style="--image:url(https://wecima.tips/upload/posters/71733.webp);"></span>
            </div>
          </a>
        </div>
        <div class="Wecima-Card">
          <a class="Wecima-Card__link" href="https://wecima.tips/watch/byt-baba-s02-e18" title="مسلسل بيت بابا الموسم الثاني حلقة 18"></a>
        </div>
        </body></html>
    """.trimIndent()

    private val watchHtml = """
        <html><head>
        <meta name="description" content="مشاهدة فيلم Omega 2026 مترجم اون لاين">
        <meta property="og:image" content="https://wecima.tips/upload/posts/omega.jpg">
        </head><body>
        <h1>مشاهدة فيلم Omega 2026 مترجم</h1>
        <ul class="WatchServersList">
          <li class="selected"><btn class="hoverable activable" data-url="LGG7weNI58mMUHE90iF/5S9Klh3ERr1Mwm1R5u2RTii0wC6BQU772nsrtbQE3K066axx4hHNuFjMgrCfEuc=">Server 1</btn></li>
          <li><btn class="hoverable activable" data-url="6StxXbXi99jp+2O2zbjGfoqtG+BmhE6gigCJWoK4fdciKJAzCQAtk5Fr0FUMlrYijCGsEGW4iS5Tyw2lDe0=">Server 2</btn></li>
        </ul>
        <div class="Download--Wecima--Single"><ul class="List--Download--Wecima--Single">
          <li class="download-card"><span class="quality">1080p WEB-DL</span><btn class="download-item openLinkDown" data-url="LGG7weNI58mMUHE90iF/5S9Klh3ERr1Mwm1R5u2RTii0wC6BQU772nsrtbQE3K066axx4hHNuFjMgrCfEuc="></btn></li>
        </ul></div>
        </body></html>
    """.trimIndent()

    private val seriesHtml = """
        <html><body>
        <a href="https://wecima.tips/watch/byt-baba-s02-e18">الحلقة 18</a>
        <a href="https://wecima.tips/watch/byt-baba-s02-e17">الحلقة 17</a>
        <a href="https://wecima.tips/watch/byt-baba-s01-e01">الحلقة 1</a>
        <a href="https://wecima.tips/watch/other-show-s01-e05">حلقة تانية</a>
        <a href="https://wecima.tips/watch/omega-2026-movie">فيلم</a>
        </body></html>
    """.trimIndent()

    @Test
    fun linksDecryptWithTheSitesOwnKey() {
        val payload = "LGG7weNI58mMUHE90iF/5S9Klh3ERr1Mwm1R5u2RTii0wC6BQU772nsrtbQE3K066axx4hHNuFjMgrCfEuc="
        assertEquals("https://lplaygo.com/e/wvix247ab1o0", MyCimaParsing.decryptLink(payload, MyCimaParsing.LINK_KEY))
        assertEquals(null, MyCimaParsing.decryptLink("not-base64", MyCimaParsing.LINK_KEY))
    }

    @Test
    fun cardsCarryTitleAndPoster() {
        val cards = MyCimaParsing.cards(listHtml, "https://wecima.tips")
        assertEquals(2, cards.size)
        assertEquals("مشاهدة فيلم Omega 2026 مترجم", cards[0].title)
        assertEquals("https://wecima.tips/upload/posters/71733.webp", cards[0].poster)
        assertEquals("https://wecima.tips/watch/byt-baba-s02-e18", cards[1].url)
    }

    @Test
    fun detailsComeFromTheHead() {
        val detail = MyCimaParsing.details(watchHtml)
        assertEquals("مشاهدة فيلم Omega 2026 مترجم", detail.title)
        assertEquals("https://wecima.tips/upload/posts/omega.jpg", detail.poster)
    }

    @Test
    fun serversAreDecryptedPlayerLinks() {
        val servers = MyCimaParsing.servers(watchHtml, "https://wecima.tips/watch/omega-2026-movie", MyCimaParsing.LINK_KEY)
        assertEquals(2, servers.size)
        assertEquals("Server 1", servers[0].name)
        assertEquals("https://lplaygo.com/e/wvix247ab1o0", servers[0].url)
    }

    @Test
    fun downloadCardsCarryTheirQuality() {
        val downloads = MyCimaParsing.downloads(watchHtml, "https://wecima.tips/watch/omega-2026-movie", MyCimaParsing.LINK_KEY)
        assertEquals(1, downloads.size)
        assertEquals("1080p WEB-DL", downloads[0].first)
        assertEquals("https://lplaygo.com/e/wvix247ab1o0", downloads[0].second)
    }

    @Test
    fun episodesStayWithinTheSameSeries() {
        val episodes = MyCimaParsing.episodes(seriesHtml, "https://wecima.tips/watch/byt-baba-s02-e18", "https://wecima.tips/watch/byt-baba-s02-e18")
        assertEquals(3, episodes.size)
        assertEquals(listOf(1, 17, 18), episodes.map { it.number })
        assertEquals(1, episodes[0].season)
        assertTrue(episodes.all { it.url.contains("byt-baba") })
    }

    @Test
    fun slugsIdentifySeriesAndEpisodes() {
        assertEquals("byt-baba", MyCimaParsing.seriesSlug("https://wecima.tips/watch/byt-baba-s02-e18"))
        assertEquals("omega-2026-movie", MyCimaParsing.seriesSlug("https://wecima.tips/watch/omega-2026-movie"))
        assertTrue(MyCimaParsing.isEpisode("https://wecima.tips/watch/byt-baba-s02-e18"))
        assertEquals(false, MyCimaParsing.isEpisode("https://wecima.tips/watch/omega-2026-movie"))
    }

    /** The mixdrop player as the site serves it: the address only exists inside the packed script. */
    private val packedPlayer = """<html><body><script>eval(function(p,a,c,k,e,d){e=function(c){return c};if(!''.replace(/^/,String)){while(c--){d[c]=k[c]||c}k=[function(e){return d[e]}];e=function(){return'\\w+'};c=1};while(c--){if(k[c]){p=p.replace(new RegExp('\\b'+e(c)+'\\b','g'),k[c])}}return p}('0.25="//2.6.5/24/4.23";0.22=" ";0.21="//2.6.5/20/4.3?19=18&17=16&15=14";0.13="12.3";0.11="2";0.10="";0.9=1;0.8="";0.7="";',10,26,'MDCore||92xseh0ry|mp4|ell906mluqx813m|net|mxcontent|referrer|adTagUrl|chromeInject|remotesub|vserver|19ebf71eb1fa996d2593923cb37d9688|vfile|1797979891|_t|1797995364|e|5XfBYf3SwYzsN3IHvp7Z5Q|s|v2|wurl|furl|jpg|thumbs|poster'.split('|'),0,{}))</script></body></html>"""

    @Test
    fun packedPlayersGiveUpTheirAddress() {
        assertEquals(
            "https://92xseh0ry.mxcontent.net/v2/ell906mluqx813m.mp4?s=5XfBYf3SwYzsN3IHvp7Z5Q&e=1797995364&_t=1797979891",
            MyCimaParsing.mediaUrl(packedPlayer),
        )
    }

    @Test
    fun protocolRelativeAddressesBecomeHttps() {
        val html = """<video><source src="//cdn.example.com/movie/720.mp4?t=1"></video>"""
        assertEquals("https://cdn.example.com/movie/720.mp4?t=1", MyCimaParsing.mediaUrl(html))
    }


    @Test
    fun searchMatchingIgnoresArabicSpellingVariants() {
        val card = MyCimaParsing.Card("مشاهدة مسلسل أحمد المثال", "https://wecima.tips/watch/ahmed", null)
        assertTrue(MyCimaParsing.matches(card, "احمد"))
        assertTrue(MyCimaParsing.matches(card, "أحمد"))
        assertTrue(MyCimaParsing.matches(card, "المثال"))
        assertTrue(!MyCimaParsing.matches(card, "بيت بابا"))
    }

    @Test
    fun searchMatchingFallsBackToTheSlug() {
        val card = MyCimaParsing.Card("مشاهدة فيلم مترجم", "https://wecima.tips/watch/omega-2026-movie", null)
        assertTrue(MyCimaParsing.matches(card, "omega"))
        assertTrue(MyCimaParsing.matches(card, "Omega 2026"))
        assertTrue(!MyCimaParsing.matches(card, "godzilla"))
    }

}
