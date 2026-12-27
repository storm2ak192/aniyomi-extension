package eu.kanade.tachiyomi.animeextension.ar.egydead

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EgyDeadParsingTest {

    private val base = "https://tv10.egydead.live"

    // Copied from the site's home page (tv10.egydead.live), trimmed to two entries.
    private val listHtml = """
        <div class="pin-posts-list"><div class="container"><ul>
        <li class="movieItem">
          <a href="https://tv10.egydead.live/episode/black-clover-s02e13/" title="انمي Black Clover الموسم الثاني الحلقة 13 مترجمة">
            <img src="https://tv10.egydead.live/wp-content/uploads/2026/10/Black-Clover-S02E-225x280.jpg">
            <h1 class="BottomTitle">انمي Black Clover الموسم الثاني الحلقة 13 مترجمة</h1>
            <span class="cat_name">مسلسلات انمي</span>
            <span class="number_episode"><b>حلقه</b><em>13</em></span>
          </a>
        </li>
        <li class="movieItem">
          <a href="https://tv10.egydead.live/dune-3-2026-1080p-hdcam/" title="مشاهدة فيلم Dune Part 3 2026 مترجم">
            <img src="https://tv10.egydead.live/wp-content/uploads/2026/12/Dune-Part-Three-2026-225x280.jpg">
            <h1 class="BottomTitle">مشاهدة فيلم Dune Part 3 2026 مترجم</h1>
            <span class="cat_name">افلام اجنبي</span>
          </a>
        </li>
        </ul></div></div>
        <div class="pagination"><ul class='page-numbers'>
          <li><span aria-current="page" class="page-numbers current">1</span></li>
          <li><a class="page-numbers" href="https://tv10.egydead.live/h2/?page=2/">2</a></li>
          <li><a class="next page-numbers" href="https://tv10.egydead.live/h2/?page=2/">التالى &raquo;</a></li>
        </ul></div>
    """.trimIndent()

    private val lastPageHtml = """
        <ul><li class="movieItem"><a href="https://tv10.egydead.live/x/" title="t">
        <h1 class="BottomTitle">t</h1></a></li></ul>
        <div class="pagination"><ul class='page-numbers'>
          <li><span aria-current="page" class="page-numbers current">3</span></li>
        </ul></div>
    """.trimIndent()

    // A movie title page: infoBox + LeftBox, as the site prints them.
    private val movieHtml = """
        <div class="single-header"><div class="singleCover" style="background-image: url(https://tv10.egydead.live/wp-content/uploads/2024/07/hp.jpg);"></div>
        <div class="container"><div class="right">
          <div class="single-thumbnail"><img src="https://tv10.egydead.live/wp-content/uploads/2024/07/فيلم-Harry-Potter-1-2001-مترجم.jpg" alt="x"></div>
          <div class="infoBox">
            <div class="singleTitle"><span><em>مشاهدة فيلم Harry Potter 1 and the Sorcerer&#8217;s Stone 2001 مترجم</em></span></div>
            <div class="singleStory">مشاهدة و تحميل فيلم هاري بوتر 1 مترجم كامل اونلاين</div>
            <div class="extra-content"><span>القصه</span><p>تدور أحداث الفلم في إطار خيالي</p></div>
          </div></div>
          <div class="left"><div class="LeftBox"><ul>
            <li><span>القسم : </span><a href="https://tv10.egydead.live/category/english-movies/">افلام اجنبي</a></li>
            <li><span>النوع : </span><a href="https://tv10.egydead.live/type/family/">عائلي</a><a href="https://tv10.egydead.live/type/fantasy/">فانتازيا</a></li>
            <li><span>البلد : </span><a href="https://tv10.egydead.live/country/united-states/">أمريكا</a></li>
            <li><span>السنه : </span><a href="https://tv10.egydead.live/year/2001/">2001</a></li>
          </ul></div></div>
        </div></div>
    """.trimIndent()

    private val seriesHtml = """
        <div class="seasons-list"><div class="container"><ul>
          <li class="movieItem"><a href="https://tv10.egydead.live/season/from-s04/" title="مسلسل From الموسم الرابع مترجم كامل">
            <h1 class="BottomTitle">مسلسل From الموسم الرابع مترجم كامل</h1></a></li>
          <li class="movieItem"><a href="https://tv10.egydead.live/season/from-s02/" title="مسلسل From الموسم الثاني مترجم كامل">
            <h1 class="BottomTitle">مسلسل From الموسم الثاني مترجم كامل</h1></a></li>
          <li class="movieItem"><a href="https://tv10.egydead.live/season/from-s01/" title="مسلسل From الموسم الاول مترجم كامل">
            <h1 class="BottomTitle">مسلسل From الموسم الاول مترجم كامل</h1></a></li>
        </ul></div></div>
    """.trimIndent()

    private val seasonHtml = """
        <div class="episodes-list"><div class="container"><h1 class="TitleMaster"><span><em>حلقات الموسم</em></span></h1>
          <div class="EpsList">
            <li><a href="https://tv10.egydead.live/episode/the-are-murders-s02e05/" title="مسلسل The Are Murders الموسم الثاني الحلقة 5 مترجمة">حلقه 5</a></li>
            <li><a href="https://tv10.egydead.live/episode/%d9%85%d8%b3%d9%84%d8%b3%d9%84-x/" title="مسلسل The Are Murders الموسم الثاني الحلقة 6 مترجمة">حلقه 6</a></li>
          </div>
        </div></div>
    """.trimIndent()

    private val watchHtml = """
        <div class="container"><div class="mob-servers">
          <span><i class="fa fa-bars"></i><em>قائمه السيرفرات</em></span>
          <ul>
            <li data-link="https://1tyr6sld1.sbs/iframe/FPXRTnCKDkX5W"><span><p>MegaMax</p></span></li>
          </ul>
        </div></div>
    """.trimIndent()

    private val megamaxHtml = """
        <html><body><div id="app"></div>
        <script data-page="app" type="application/json">{"component":"files\/mirror\/video","props":{"video":{"hashId":"FPXRTnCKDkX5W"}},"url":"\/iframe\/FPXRTnCKDkX5W","version":"c99ad0795d9e94500d233719eaba3064","sharedProps":["errors"]}</script>
        </body></html>
    """.trimIndent()

    private val streamsJson = """
        {"component":"files/mirror/video","props":{"errors":{},"streams":{"status":"success","data":[
        {"hashId":"MhYMFNTx3fkwO","label":"960p (source)","resolution":"1920x960","mirrors":[
          {"driver":"streamruby","link":"https:\/\/stmruby.com\/embed-no073a7duses.html"},
          {"driver":"uqload","link":"\/\/uqload.vc\/embed-auiyaa9s2nvo.html"}]},
        {"hashId":"nIj58E9VPD6j4","label":"720p","resolution":"1280x720","mirrors":[
          {"driver":"mixdrop","link":"\/\/mixdrop.ag\/e\/dkk84xj7s3rekz"}]},
        {"hashId":"7i1B3KF7ABZbr","label":"480p","resolution":"854x480","mirrors":[
          {"driver":"doodstream","link":"\/\/doodstream.com\/e\/5bejnphox5mt"}]}
        ]}}}
    """.trimIndent()

    // A packed host page, the shape uqload and streamruby use.
    private val packedHtml = """
        <html><body><script>eval(function(p,a,c,k,e,d){while(c--)if(k[c])p=p.replace(new RegExp('\\b'+c.toString(a)+'\\b','g'),k[c]);return p}('4("3").2({1:[{0:"4://5/7/8.m3u8?t=9"}]})',10,10,'file|sources|setup|player|https|strm15.uqload.vc|hls2|master|auiyaa9s2nvo|abc'.split('|'),0,{}))</script></body></html>
    """.trimIndent()

    @Test
    fun listCarriesTitlesThumbnailsAndPaths() {
        val items = EgyDeadParsing.parseList(listHtml, base)
        assertEquals(2, items.size)
        assertEquals("/episode/black-clover-s02e13/", items[0].url)
        assertEquals("انمي Black Clover الموسم الثاني الحلقة 13 مترجمة", items[0].title)
        assertTrue(items[0].thumbnail!!.endsWith("Black-Clover-S02E-225x280.jpg"))
        assertEquals("/dune-3-2026-1080p-hdcam/", items[1].url)
        assertNotNull(items[1].thumbnail)
    }

    @Test
    fun pagerTellsWhenAnotherPageExists() {
        assertTrue(EgyDeadParsing.hasNextPage(listHtml, 1, base))
        assertFalse(EgyDeadParsing.hasNextPage(lastPageHtml, 3, base))
    }

    @Test
    fun detailsComeFromTheInfoBoxAndLeftBox() {
        val details = EgyDeadParsing.parseDetails(movieHtml, base, isMovie = true)
        assertTrue(details.title!!.contains("Harry Potter 1"))
        assertTrue(details.thumbnail!!.startsWith("https://"))
        assertTrue(details.description!!.contains("هاري بوتر"))
        assertEquals("افلام اجنبي, عائلي, فانتازيا", details.genre)
        assertEquals("أمريكا", details.author)
        assertEquals("2001", details.year)
        assertFalse(details.ongoing)
    }

    @Test
    fun seasonsAreOrderedAndCarryTheirNumber() {
        val seasons = EgyDeadParsing.parseSeasons(seriesHtml, base)
        assertEquals(listOf(1, 2, 4), seasons.map { it.season })
        assertEquals("/season/from-s01/", seasons[0].url)
        assertEquals(4, EgyDeadParsing.seasonNumber("https://x/season/from-s04/"))
        assertEquals(2, EgyDeadParsing.seasonNumber("https://x/episode/foo-s02e05/"))
    }

    @Test
    fun episodesCarrySeasonAndNumber() {
        val episodes = EgyDeadParsing.parseEpisodes(seasonHtml, base, season = 2)
        assertEquals(2, episodes.size)
        assertEquals(5, episodes[0].number)
        assertEquals(2, episodes[0].season)
        assertEquals("مسلسل The Are Murders الموسم الثاني الحلقة 5 مترجمة", episodes[0].name)
    }

    @Test
    fun serversAreReadFromTheWatchPage() {
        val servers = EgyDeadParsing.parseServers(watchHtml, base)
        assertEquals(1, servers.size)
        assertEquals("https://1tyr6sld1.sbs/iframe/FPXRTnCKDkX5W", servers[0].url)
        assertEquals("MegaMax", servers[0].label)
    }

    @Test
    fun megamaxPageCarriesComponentAndVersion() {
        val page = EgyDeadParsing.parseMegamaxPage(megamaxHtml)
        assertNotNull(page)
        assertEquals("files/mirror/video", page!!.component)
        assertEquals("c99ad0795d9e94500d233719eaba3064", page.version)
    }

    @Test
    fun streamsGiveQualitiesWithMirrorsBestFirst() {
        val qualities = EgyDeadParsing.parseStreams(streamsJson)
        assertEquals(listOf(960, 720, 480), qualities.map { it.height })
        assertEquals("960p (source)", qualities[0].label)
        assertEquals(2, qualities[0].mirrors.size)
        assertEquals("streamruby", qualities[0].mirrors[0].driver)
        assertEquals("https://stmruby.com/embed-no073a7duses.html", qualities[0].mirrors[0].link)
        assertEquals("https://uqload.vc/embed-auiyaa9s2nvo.html", qualities[0].mirrors[1].link)
    }

    @Test
    fun packedHostPageYieldsItsStream() {
        val url = EgyDeadParsing.findStreamUrl(packedHtml)
        assertEquals("https://strm15.uqload.vc/master/auiyaa9s2nvo.m3u8?t=abc", url)
    }

    @Test
    fun plainHostPageYieldsItsStream() {
        val html = """<script>var v={"hls":"https:\/\/cdn.example.net\/a\/master.m3u8?t=1"};</script>"""
        assertEquals("https://cdn.example.net/a/master.m3u8?t=1", EgyDeadParsing.findStreamUrl(html))
    }

    @Test
    fun challengePagesAreRecognised() {
        assertTrue(EgyDeadParsing.isChallengePage("<html><title>Just a moment...</title></html>"))
        assertFalse(EgyDeadParsing.isChallengePage("<html><body>ok</body></html>"))
        assertFalse(EgyDeadParsing.isChallengePage(null))
    }

    @Test
    fun pathOfKeepsThePathOnly() {
        assertEquals("/episode/x/", EgyDeadParsing.pathOf("https://tv10.egydead.live/episode/x/"))
        assertEquals("/episode/x/", EgyDeadParsing.pathOf("/episode/x/"))
        assertEquals("/", EgyDeadParsing.pathOf("https://tv10.egydead.live/"))
    }
}
