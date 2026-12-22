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
}
