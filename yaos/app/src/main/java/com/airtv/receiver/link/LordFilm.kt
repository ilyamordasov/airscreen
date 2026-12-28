package com.airtv.receiver.link

import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.json.JSONArray
import org.jsoup.Jsoup
import java.io.IOException
import java.util.concurrent.TimeUnit

internal object LordFilm {
    const val HOME = "https://lordfilm4.my/"
    private val pagePattern = Regex("""https://[a-z0-9-]+\.lordfilm4\.my/""")
    private val embedPattern = Regex("""https://api\.luxembd\.ws/embed/kp/[0-9]+""")
    private val seasonsLine = Regex("""(?m)^\s*seasons:\s*(\[.*])""")
    private val client = OkHttpClient.Builder().protocols(listOf(Protocol.HTTP_1_1))
        .callTimeout(18, TimeUnit.SECONDS).followRedirects(false).build()

    data class Series(val url: String, val title: String, val cover: String, val label: String, val ratings: String) {
        fun encode(): String = JSONArray(listOf(url, title, cover, label, ratings)).toString()
    }

    data class Page(val shows: List<Series>, val hasNext: Boolean)
    data class Player(val embed: String, val seasons: Map<Int, List<Int>>) {
        fun episode(season: Int, number: Int): String {
            require(number in seasons.getValue(season))
            return "$embed?season=$season&episode=$number"
        }
    }

    fun decode(value: String): Series? = runCatching {
        val fields = JSONArray(value)
        Series(fields.getString(0), fields.getString(1), fields.getString(2), fields.getString(3), fields.getString(4))
            .takeIf { pagePattern.matches(it.url) }
    }.getOrNull()

    fun isEpisode(url: String): Boolean = embedPattern.matches(url.substringBefore('?')) &&
        url.substringAfter('?', "").matches(Regex("""season=\d+&episode=\d+"""))

    fun catalogue(query: String, page: Int): Page {
        require(page > 0)
        val request = Request.Builder().url(if (page == 1 || query.isNotEmpty()) HOME else "${HOME}page/$page/")
        if (query.isNotEmpty()) request.post(FormBody.Builder().add("do", "search")
            .add("subaction", "search").add("story", query).add("search_start", page.toString()).build())
        return parsePage(fetch(request).toString(Charsets.UTF_8), page)
    }

    fun parsePage(html: String, page: Int): Page {
        val doc = Jsoup.parse(html, HOME)
        val shows = doc.select(".item").mapNotNull { card ->
            val title = card.selectFirst("a.item__title") ?: return@mapNotNull null
            val url = title.absUrl("href")
            val label = card.selectFirst(".item__label")?.text().orEmpty()
            if (!pagePattern.matches(url) || !label.contains("сезон", true)) return@mapNotNull null
            val cover = card.selectFirst(".item__img img")?.absUrl("src").orEmpty()
            val ratings = card.select(".item__rates-item").joinToString("   ") {
                it.attr("data-text") + " " + it.text()
            }
            Series(url, title.text(), cover, label, ratings)
        }.distinctBy { it.url }
        val next = page + 1
        return Page(shows, doc.select("a").any {
            it.absUrl("href") == "${HOME}page/$next/" || it.attr("onclick").contains("list_submit($next)")
        })
    }

    fun player(show: Series): Player {
        require(pagePattern.matches(show.url))
        val html = fetch(Request.Builder().url(show.url)).toString(Charsets.UTF_8)
        val embed = Jsoup.parse(html, show.url).select("iframe[data-src]")
            .map { it.absUrl("data-src") }.firstOrNull(embedPattern::matches)
            ?: throw IOException("Missing series player")
        val response = fetch(Request.Builder().url(embed).header("Referer", show.url))
        return Player(embed, parseSeasons(response.toString(Charsets.UTF_8)))
    }

    fun parseSeasons(html: String): Map<Int, List<Int>> {
        val array = JSONArray(seasonsLine.find(html)?.groupValues?.get(1) ?: throw IOException("No playlist"))
        val result = sortedMapOf<Int, List<Int>>()
        for (index in 0 until array.length()) {
            val item = array.getJSONObject(index)
            val season = item.optInt("season", -1)
            if (season < 0 || item.optBoolean("blocked")) continue
            val entries = item.optJSONArray("episodes") ?: continue
            val episodes = (0 until entries.length()).mapNotNull {
                entries.optJSONObject(it)?.optString("episode")?.toIntOrNull()?.takeIf { n -> n >= 0 }
            }.distinct().sorted()
            if (episodes.isNotEmpty()) result[season] = episodes
        }
        if (result.isEmpty()) throw IOException("No available episodes")
        return result
    }

    fun cover(url: String): ByteArray {
        require(url.startsWith(HOME + "uploads/"))
        return fetch(Request.Builder().url(url))
    }

    private fun fetch(builder: Request.Builder): ByteArray {
        val request = builder.header("User-Agent", "Mozilla/5.0").build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("Empty response")
            if (body.source().request(4_194_305L)) throw IOException("Response too large")
            body.bytes()
        }
    }
}
