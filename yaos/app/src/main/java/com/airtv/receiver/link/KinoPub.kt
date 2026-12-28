package com.airtv.receiver.link

import okhttp3.FormBody
import okhttp3.Request
import org.jsoup.Jsoup
import java.io.IOException

internal object KinoPub {
    const val HOME = "https://kinopub.my/"
    private val titleUrl = Regex("""https://kinopub\.my/(film|series)/[a-zA-Z0-9_-]*-[0-9]+/""")
    private val embed = Regex("""https://api\.embf\.net/embed/kp/[0-9]+""")
    fun accepts(url: String) = titleUrl.matches(url)
    fun playable(url: String) = embed.matches(url.substringBefore('?')) &&
        ('?' !in url || url.substringAfter('?').matches(Regex("""season=\d+&episode=\d+""")))

    fun catalogue(query: String, page: Int, films: Boolean): LordFilm.Page {
        val category = if (films) "film" else "series"
        val path = if (page == 1) "$category/" else "$category/page/$page/"
        val request = Request.Builder().url(HOME + if (query.isBlank()) path else "in/")
        if (query.isNotBlank()) request.post(FormBody.Builder().add("do", "search")
            .add("subaction", "search").add("story", query).add("search_start", page.toString()).build())
        return parsePage(LordFilm.fetch(request).toString(Charsets.UTF_8), page)
    }

    fun parsePage(html: String, page: Int): LordFilm.Page {
        val doc = Jsoup.parse(html, HOME)
        val items = doc.select("#dle-content .item-poster").mapNotNull { item ->
            val link = item.selectFirst("a.item__title") ?: return@mapNotNull null
            val url = link.absUrl("href")
            if (!accepts(url)) return@mapNotNull null
            val cover = item.selectFirst(".item__img img")?.absUrl("src").orEmpty()
            val meta = item.select(".item__meta-item").text()
            val ratings = item.select(".item__label-rate, .poster-uhd-short").text()
            LordFilm.Series(url, link.text(), cover, meta, ratings)
        }.distinctBy { it.url }
        val next = page + 1
        return LordFilm.Page(items, doc.select(".pagination__pages a, a[onclick]").any {
            it.absUrl("href").endsWith("/page/$next/") || it.attr("onclick").contains("list_submit($next)")
        })
    }

    fun player(show: LordFilm.Series): LordFilm.Player {
        require(accepts(show.url))
        val html = LordFilm.fetch(Request.Builder().url(show.url)).toString(Charsets.UTF_8)
        val doc = Jsoup.parse(html, show.url)
        val description = doc.select(".page__text.full-text").text().split(Regex("""(?<=[.!?])\s+"""), limit = 3)
            .take(2).joinToString(" ")
        val source = doc.select(".page__player iframe").flatMap { listOf(it.absUrl("src"), it.absUrl("data-src")) }
            .map { it.substringBefore('?') }.firstOrNull(embed::matches) ?: throw IOException("Missing KinoPub player")
        if (show.url.startsWith(HOME + "film/")) return LordFilm.Player(source, emptyMap(), description = description)
        val response = LordFilm.fetch(Request.Builder().url(source).header("Referer", show.url))
        return LordFilm.parsePlayer(source, response.toString(Charsets.UTF_8)).copy(description = description)
    }
}
