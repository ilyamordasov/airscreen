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
    data class Still(val seconds: Int, val poster: String, val sheet: String)
    data class Player(val embed: String, val seasons: Map<Int, List<Int>>,
                      val stills: Map<Pair<Int, Int>, Still> = emptyMap(), val description: String = "") {
        fun episode(season: Int, number: Int): String {
            require(number in seasons.getValue(season))
            return "$embed?season=$season&episode=$number"
        }
    }

    fun decode(value: String): Series? = runCatching {
        val fields = JSONArray(value)
        Series(fields.getString(0), fields.getString(1), fields.getString(2), fields.getString(3), fields.getString(4))
            .takeIf { pagePattern.matches(it.url) || KinoPub.accepts(it.url) }
    }.getOrNull()

    fun isEpisode(url: String): Boolean = embedPattern.matches(url.substringBefore('?')) &&
        url.substringAfter('?', "").matches(Regex("""season=\d+&episode=\d+"""))

    @Volatile private var guestHash: String? = null
    private fun guest(html: String) = Regex("""var dle_login_hash\s*=\s*'([^']+)'""").find(html)?.groupValues?.get(1)

    private fun suggestions(query: String): Page {
        val hash = guestHash ?: guest(fetch(Request.Builder().url(HOME)).toString(Charsets.UTF_8))
            ?: throw IOException("Missing search session")
        val response = fetch(Request.Builder().url("${HOME}engine/ajax/controller.php?mod=search")
            .header("Referer", HOME)
            .post(FormBody.Builder().add("query", query).add("user_hash", hash).build()))
        val html = response.toString(Charsets.UTF_8)
        if (html.contains("сессия истекла")) {
            guestHash = null
            throw IOException("Search session expired")
        }
        return parseSuggestions(html, query)
    }

    fun parseSuggestions(html: String, query: String): Page {
        val results = Jsoup.parse(html, HOME).select("a.fs-result").mapNotNull { item ->
            val url = item.absUrl("href")
            val title = item.selectFirst(".fs-result__title")?.text() ?: return@mapNotNull null
            if (!pagePattern.matches(url)) return@mapNotNull null
            Series(url, title, item.selectFirst("img")?.absUrl("src").orEmpty(),
                item.select(".fs-result__meta").text(), "")
        }.distinctBy { it.url }.sortedByDescending { it.title.contains(query, ignoreCase = true) }
        return Page(results, false)
    }

    fun catalogue(query: String, page: Int): Page {
        require(page > 0)
        if (query.length == 3) return suggestions(query)
        val request = Request.Builder().url(if (page == 1 || query.isNotEmpty()) HOME else "${HOME}page/$page/")
        if (query.isNotEmpty()) request.post(FormBody.Builder().add("do", "search")
            .add("subaction", "search").add("story", query).add("search_start", page.toString()).build())
        val html = fetch(request).toString(Charsets.UTF_8)
        guest(html)?.let { guestHash = it }
        return parsePage(html, page)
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
        val page = Jsoup.parse(html, show.url)
        val description = page.selectFirst(".page__text .full-text > p, .page__text .full-text > div")
            ?.text().orEmpty().ifBlank { page.selectFirst("meta[property=og:description]")?.attr("content").orEmpty() }
            .trim().split(Regex("""(?<=[.!?])\s+"""), limit = 3).take(2).joinToString(" ")
        val embed = page.select("iframe[data-src]")
            .map { it.absUrl("data-src") }.firstOrNull(embedPattern::matches)
            ?: throw IOException("Missing series player")
        val response = fetch(Request.Builder().url(embed).header("Referer", show.url))
        return parsePlayer(embed, response.toString(Charsets.UTF_8)).copy(description = description)
    }

    fun parsePlayer(embed: String, html: String): Player {
        val firstSheet = Regex("""firstNum:\s*(\d+)""").find(html)?.groupValues?.get(1) ?: "0"
        val stills = mutableMapOf<Pair<Int, Int>, Still>()
        val array = JSONArray(seasonsLine.find(html)?.groupValues?.get(1) ?: throw IOException("No playlist"))
        val result = sortedMapOf<Int, List<Int>>()
        for (index in 0 until array.length()) {
            val item = array.getJSONObject(index)
            val season = item.optInt("season", -1)
            if (season < 0 || item.optBoolean("blocked")) continue
            val entries = item.optJSONArray("episodes") ?: continue
            val episodes = (0 until entries.length()).mapNotNull {
                val entry = entries.optJSONObject(it) ?: return@mapNotNull null
                val number = entry.optString("episode").toIntOrNull()?.takeIf { n -> n >= 0 }
                    ?: return@mapNotNull null
                val src = entry.optJSONObject("preview")?.optString("src").orEmpty()
                val poster = entry.optString("poster").takeIf { it.startsWith("https://img.imgilall.me/movies/video/") }
                stills[season to number] = Still(entry.optInt("duration"), poster.orEmpty(),
                    src.replace("\${spriteNum}", firstSheet))
                number
            }.distinct().sorted()
            if (episodes.isNotEmpty()) result[season] = episodes
        }
        if (result.isEmpty()) throw IOException("No available episodes")
        return Player(embed, result, stills)
    }

    fun frame(url: String): ByteArray {
        require(url.startsWith("https://img.imgilall.me/movies/video/") ||
            Regex("""^https://[a-z0-9-]+\.interkh\.com/thumb/""").containsMatchIn(url))
        return fetch(Request.Builder().url(url).header("Referer", "https://api.luxembd.ws/"))
    }

    fun cover(url: String): ByteArray {
        val secure = url.replaceFirst("http://st.kp.yandex.net/", "https://st.kp.yandex.net/")
        require(secure.startsWith(KinoPub.HOME + "images/") || secure.startsWith(HOME + "uploads/") || secure.startsWith("https://st.kp.yandex.net/images/film_iphone/"))
        return fetch(Request.Builder().url(secure))
    }

    fun fetch(builder: Request.Builder): ByteArray {
        val request = builder.header("User-Agent", "Mozilla/5.0").build()
        return client.newCall(request).execute().use { response ->
            if (response.isRedirect && request.url.host == "st.kp.yandex.net") {
                val target = response.header("Location").orEmpty()
                if (target.startsWith("https://avatars.mds.yandex.net/get-kinopoisk-image/")) {
                    response.close()
                    return fetch(Request.Builder().url(target))
                }
            }
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("Empty response")
            if (body.source().request(4_194_305L)) throw IOException("Response too large")
            body.bytes()
        }
    }
}
