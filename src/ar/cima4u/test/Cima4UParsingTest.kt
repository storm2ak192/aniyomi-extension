package eu.kanade.tachiyomi.animeextension.ar.cima4u

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Cima4UParsingTest {

    private val listHtml = """
        <html><body>
        <article class="item"><div class="poster">
          <img src="https://image.tmdb.org/t/p/w185/av.jpg" alt="أفنجرز: ظهور دكتور دووم">
          <a href="/movie/1003596/أفنجرز-ظهور-دكتور-دووم"><div class="see play3"></div></a>
        </div><div class="data"><h3><a href="/movie/1003596/أفنجرز-ظهور-دكتور-دووم">أفنجرز: ظهور دكتور دووم</a></h3></div></article>
        <article class="item"><div class="poster">
          <img src="https://image.tmdb.org/t/p/w185/dex.jpg" alt="دكستر: القيامة">
        </div><div class="data"><h3><a href="/tv/259909/دكستر-القيامة">دكستر: القيامة</a></h3></div></article>
        </body></html>
    """.trimIndent()

    private val movieHtml = """
        <html><head>
        <meta name="description" content="2h 45m | أبطال محبوبون من ثلاثة أكوان">
        <meta property="og:image" content="https://image.tmdb.org/t/p/w500/av.jpg">
        </head><body><h1>أفنجرز: ظهور دكتور دووم - 2026</h1>
        <iframe id="player" data-src="https://movies2watchtv.live/embed/movie/1003596"></iframe>
        <div data-src="https://vidvault.to/movie/1003596"></div>
        <div data-src="/subtitles.php?id=1003596"></div>
        <div data-src="https://www.youtube.com/embed/Wb8Tq_HD4E8"></div>
        </body></html>
    """.trimIndent()

    private val seriesHtml = """
        <html><body>
        <a href="/episodes/259909-0-1/دكستر-القيامة-season-0-episode-1">موسم 0</a>
        <a href="/episodes/259909-1-1/دكستر-القيامة-season-1-episode-1">موسم 1</a>
        <a href="/episodes/259909-2-1/دكستر-القيامة-season-2-episode-1">موسم 2</a>
        </body></html>
    """.trimIndent()

    private val seasonHtml = """
        <html><body>
        <a href="/episodes/259909-1-1/دكستر-القيامة-season-1-episode-1">الحلقة 1</a>
        <a href="/episodes/259909-1-2/دكستر-القيامة-season-1-episode-2">الحلقة 2</a>
        <a href="/episodes/259909-1-10/دكستر-القيامة-season-1-episode-10">الحلقة 10</a>
        </body></html>
    """.trimIndent()

    private val embedHtml = """
        <html><body><script>
        const embedData = {"tmdb":"1003596","type":"movie","season":null,"episode":null,"embedUrls":{"vidsrc":"https:\/\/vidsrc.sh\/embed\/movie\/1003596","vidlink":"https:\/\/vidlink.pro\/movie\/1003596","videasy":"https:\/\/player.videasy.to\/movie\/1003596"}};
        </script></body></html>
    """.trimIndent()

    private val subtitlesHtml = """
        <html><body>
        <a href="/subtitles.php?download=1&amp;id=1003596&amp;sub_id=1599%2Favengers-ar.srt">العربية</a>
        <a href="/subtitles.php?download=1&amp;id=1003596&amp;sub_id=1600%2Favengers-en.srt">English</a>
        <a href="/subtitles.php?download=1&amp;id=1003596&amp;sub_id=1800%2Favengers-ar-ar.srt">العربية</a>
        </body></html>
    """.trimIndent()

    @Test
    fun cardsCarryTitleUrlAndPoster() {
        val cards = Cima4UParsing.cards(listHtml, "https://cima4u.org")
        assertEquals(2, cards.size)
        assertEquals("أفنجرز: ظهور دكتور دووم", cards[0].title)
        assertEquals("https://cima4u.org/movie/1003596/أفنجرز-ظهور-دكتور-دووم", cards[0].url)
        assertEquals("https://image.tmdb.org/t/p/w185/av.jpg", cards[0].poster)
        assertTrue(Cima4UParsing.isSeries(cards[1].url))
    }

    @Test
    fun detailsDropTheYearSuffix() {
        val detail = Cima4UParsing.details(movieHtml)
        assertEquals("أفنجرز: ظهور دكتور دووم", detail.title)
        assertEquals("2h 45m | أبطال محبوبون من ثلاثة أكوان", detail.description)
        assertEquals("https://image.tmdb.org/t/p/w500/av.jpg", detail.poster)
    }

    @Test
    fun serversSkipTrailerAndSubtitlesPage() {
        val servers = Cima4UParsing.servers(movieHtml, "https://cima4u.org/movie/1003596/x")
        assertEquals(listOf("https://movies2watchtv.live/embed/movie/1003596", "https://vidvault.to/movie/1003596"), servers.map { it.url })
    }

    @Test
    fun theWrapperPlayerYieldsItsProviders() {
        val providers = Cima4UParsing.providers(embedHtml, "https://movies2watchtv.live/embed/movie/1003596")
        assertEquals(3, providers.size)
        assertEquals("vidsrc", providers[0].name)
        assertEquals("https://vidsrc.sh/embed/movie/1003596", providers[0].url)
        assertEquals("https://player.videasy.to/movie/1003596", providers[2].url)
    }

    @Test
    fun seasonsAndEpisodesComeFromThePath() {
        val seasons = Cima4UParsing.seasons(seriesHtml, "https://cima4u.org/tv/259909/x")
        assertEquals(listOf(0, 1, 2), seasons.map { it.number })

        val episodes = Cima4UParsing.episodes(seasonHtml, "https://cima4u.org/episodes/259909-1-1/x")
        assertEquals(listOf(1, 2, 10), episodes.map { it.number })
        assertEquals(1, episodes[0].season)
        assertEquals("الحلقة 1", episodes[0].name)
    }

    @Test
    fun onlyArabicSubtitlesAreKept() {
        val subtitles = Cima4UParsing.subtitles(subtitlesHtml, "https://cima4u.org/subtitles.php?id=1003596")
        assertEquals(2, subtitles.size)
        assertTrue(subtitles.all { it.first.contains("العربية") })
        assertTrue(subtitles[1].second.contains("ar-ar.srt"))
    }

    @Test
    fun idsAndHostsAreReadFromUrls() {
        assertEquals("1003596", Cima4UParsing.idOf("https://movies2watchtv.live/embed/movie/1003596"))
        assertEquals("259909", Cima4UParsing.idOf("https://vidvault.to/tv/259909/1/1"))
        assertNull(Cima4UParsing.idOf("https://vidvault.to/"))
    }
}
