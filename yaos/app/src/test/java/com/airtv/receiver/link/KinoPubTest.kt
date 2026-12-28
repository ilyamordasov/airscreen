package com.airtv.receiver.link

import org.junit.Assert.*
import org.junit.Test

class KinoPubTest {
    @Test fun catalogueIncludesMoviesAndSeriesButNotExternalLinks() {
        val movie = """<div class="item-poster"><div class="item__img"><img src="/images/a.jpg"></div>
            <a class="item__title" href="/film/-1610/">Film</a><span class="item__label-rate">8</span></div>"""
        val result = KinoPub.parsePage("""<div id="dle-content">""" + movie + movie +
            movie.replace("/film/", "/series/show") + movie.replace("/film/", "https://other.test/film/") +
            """</div><div class="pagination__pages"><a href="/film/page/2/">2</a></div>""", 1)
        assertTrue(result.hasNext)
        assertEquals(2, result.shows.size)
        assertEquals("https://kinopub.my/images/a.jpg", result.shows.first().cover)
        result.shows.forEach { assertEquals(it, LordFilm.decode(it.encode())) }
    }

    @Test fun onlyKnownMovieAndEpisodeUrlsUsePlayerControls() {
        val url = "https://api.embf.net/embed/kp/123"
        assertTrue(KinoPub.playable(url))
        assertTrue(KinoPub.playable("$url?season=1&episode=2"))
        assertFalse(KinoPub.playable("$url?redirect=external"))
        assertFalse(KinoPub.playable(url.replace("embf.net", "other.test")))
    }
}
