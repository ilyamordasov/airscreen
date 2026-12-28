package com.airtv.receiver.link

import org.junit.Assert.*
import org.junit.Test

class LordFilmTest {
    @Test fun shortSearchRanksTitleMatchesAndRejectsExternalLinks() {
        val card = """<a class="fs-result" href="https://show.lordfilm4.my/"><img src="/uploads/a.webp">
            <div class="fs-result__title">Dexter</div></a>"""
        val result = LordFilm.parseSuggestions(card.replace("Dexter", "Other").replace("show.", "other.") +
            card + card + card.replace("show.lordfilm4.my", "another.test"), "dex")
        assertEquals(listOf("Dexter", "Other"), result.shows.map { it.title })
        assertFalse(result.hasNext)
    }

    @Test fun catalogueIncludesSeriesOnlyAndResolvesCover() {
        val card = """<div class="item"><div class="item__img"><img src="/uploads/a.webp"></div>
            <a class="item__title" href="https://show.lordfilm4.my/">Title</a>
            <div class="item__label">10 серий, 1 сезон</div><div class="item__rates-item" data-text="KP">8</div></div>"""
        val page = LordFilm.parsePage(card + card + card.replace("show.lordfilm4.my", "other.test") +
            card.replace("show.", "film.").replace("сезон", "HD") + """<a href="/page/2/">2</a>""", 1)
        val show = page.shows.single()
        assertTrue(page.hasNext)
        assertEquals("https://lordfilm4.my/uploads/a.webp", show.cover)
        assertEquals("KP 8", show.ratings)
        assertEquals(show, LordFilm.decode(show.encode()))
        assertTrue(LordFilm.parsePage("""<a onclick="javascript:list_submit(3); return(false)">3</a>""", 2).hasNext)
    }

    @Test fun seasonNumbersComeFromThePlayerAndMayHaveGaps() {
        val seasons = LordFilm.parseSeasons("""
            seasons: [{"season":9,"episodes":[{"episode":"3"},{"episode":"1"}]},{"season":2,"blocked":true,"episodes":[{"episode":"1"}]},{"season":1,"episodes":[{"episode":"4"}]}]
        """)
        assertEquals(listOf(1, 9), seasons.keys.toList())
        assertEquals(listOf(1, 3), seasons[9])
        val player = LordFilm.Player("https://api.luxembd.ws/embed/kp/123", seasons)
        assertTrue(LordFilm.isEpisode(player.episode(9, 3)))
        assertFalse(LordFilm.isEpisode("https://example.com/embed/kp/123?season=9&episode=3"))
        assertThrows(IllegalArgumentException::class.java) { player.episode(9, 2) }
    }
}
