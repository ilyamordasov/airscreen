package com.airtv.receiver.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.text.TextUtils
import android.util.Log
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import com.airtv.receiver.R
import com.airtv.receiver.link.LordFilm
import com.airtv.receiver.link.LordFilm.Series
import java.util.concurrent.Executors

class LordFilmActivity : Activity() {
    private val catalog = Executors.newFixedThreadPool(2)
    private val images = Executors.newFixedThreadPool(4)
    private val covers = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val saved by lazy { getSharedPreferences("lordfilm", MODE_PRIVATE) }
    private val favorites = linkedMapOf<String, Series>()
    private lateinit var input: EditText
    private lateinit var feed: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var library: View
    private var selected: Series? = null
    private var cachedPage: LordFilm.Page? = null
    private var fromFavorites = false
    private var query = ""
    private var page = 1
    private var generation = 0
    @Volatile private var imageGeneration = 0
    private val columns get() = if (resources.configuration.screenWidthDp >= 880) 5 else 4

    private fun dp(value: Int) = TvChrome.dp(this, value)
    private fun label(text: String, size: Float, muted: Boolean = false) = TvChrome.label(this, text, size, muted)
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun button(text: String, action: () -> Unit) = TvChrome.action(this, text).apply {
        setOnClickListener { action() }
    }
    private fun section(text: String) = label(text, 20f).apply { setPadding(dp(6), dp(6), 0, dp(6)) }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        saved.getStringSet("favorites", emptySet()).orEmpty().mapNotNull(LordFilm::decode)
            .sortedBy { it.title }.forEach { favorites[it.url] = it }
        input = EditText(this).apply {
            id = View.generateViewId()
            setSingleLine()
            hint = getString(R.string.lord_search)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setTextColor(getColor(R.color.foreground))
            setHintTextColor(getColor(R.color.muted))
            textSize = 17f
            setOnEditorActionListener { _, _, _ -> search(); true }
        }
        val controls = row().apply {
            addView(input, LinearLayout.LayoutParams(dp(225), dp(48)))
            addView(button(getString(R.string.lord_find)) { search() })
            addView(button(getString(R.string.lord_all)) { input.setText(""); search() })
        }
        feed = column()
        scroll = ScrollView(this).apply { addView(feed); isFocusable = false }
        library = TvChrome.page(this, null, getString(R.string.lord_title), null, scroll, controls)
        setContentView(library)
        load(1)
    }

    private fun search() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken, 0)
        query = input.text.toString().trim()
        load(1)
    }

    private fun <T> request(fetch: () -> T, display: (T?) -> Unit) {
        val token = ++generation
        catalog.execute {
            val result = runCatching(fetch).onFailure { Log.w("LordFilm", "Request failed (${it.javaClass.simpleName})") }
            runOnUiThread {
                if (token == generation && !isDestroyed && !isFinishing) display(result.getOrNull())
            }
        }
    }

    private fun load(number: Int, restore: Series? = null) {
        if (restore == null) cachedPage = null
        page = number
        val term = query
        imageGeneration++
        scroll.scrollTo(0, 0)
        feed.removeAllViews()
        if (favorites.isNotEmpty()) {
            feed.addView(section(getString(R.string.lord_favorites)))
            val strip = row()
            favorites.values.forEach { show ->
                strip.addView(button("★  " + show.title) { fromFavorites = true; details(show) }.apply {
                    tag = "star:" + show.url
                    nextFocusUpId = input.id
                    maxWidth = dp(280)
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                })
            }
            feed.addView(HorizontalScrollView(this).apply { isFocusable = false; addView(strip) })
        }
        val heading = row()
        heading.addView(section(getString(if (term.isEmpty()) R.string.lord_all else R.string.lord_results)),
            LinearLayout.LayoutParams(0, -2, 1f))
        if (page > 1) heading.addView(button(getString(R.string.lord_prev)) { load(number - 1) })
        heading.addView(label(getString(R.string.lord_page, page), 15f, true))
        feed.addView(heading)
        val message = label(getString(R.string.lord_wait), 17f, true)
        feed.addView(message)
        fun display(result: LordFilm.Page?) {
            cachedPage = result
            if (result == null) {
                message.setText(R.string.lord_failed)
                feed.addView(button(getString(R.string.lord_retry)) { load(number) })
                return
            }
            if (result.shows.isEmpty()) message.setText(R.string.lord_empty) else feed.removeView(message)
            if (result.hasNext) heading.addView(button(getString(R.string.lord_next)) { load(number + 1) })
            result.shows.chunked(columns).forEach { group ->
                val line = row()
                repeat(columns) { i ->
                    val tile = group.getOrNull(i)?.let(::card) ?: View(this)
                    line.addView(tile, LinearLayout.LayoutParams(0, -2, 1f))
                }
                feed.addView(line)
            }
            if (result.hasNext) feed.addView(button(getString(R.string.lord_next)) { load(number + 1) })
            val firstFavorite = if (term.isEmpty() && number == 1) favorites.keys.firstOrNull() else null
            val target = restore?.let {
                if (fromFavorites) feed.findViewWithTag<View>("star:" + it.url) else feed.findViewWithTag<View>(it.url)
            } ?: firstFavorite?.let { feed.findViewWithTag<View>("star:" + it) }
                ?: result.shows.firstOrNull()?.let { feed.findViewWithTag<View>(it.url) }
            if (!input.hasFocus() && selected == null) target?.requestFocus()
        }
        val cached = cachedPage
        if (cached != null) display(cached) else request({ LordFilm.catalogue(term, number) }, ::display)
    }

    private fun card(show: Series): View {
        val tile = column()
        val inset = dp(6)
        tile.tag = show.url
        tile.setPadding(inset, inset, inset, inset)
        tile.isFocusable = true
        tile.setOnClickListener { fromFavorites = false; details(show) }
        val image = poster(show)
        val height = ((resources.displayMetrics.widthPixels - dp(86)) / columns - 2 * inset) * 3 / 2
        tile.addView(image, LinearLayout.LayoutParams(-1, height))
        tile.addView(label(show.title, 16f).apply {
            setLines(2)
            ellipsize = TextUtils.TruncateAt.END
        })
        tile.addView(label(show.label, 13f, true).apply { isSingleLine = true })
        tile.addView(label(show.ratings, 13f).apply { setTextColor(getColor(R.color.accent)); isSingleLine = true })
        tile.onFocusChangeListener = View.OnFocusChangeListener { view, focused ->
            view.background = if (focused) TvGlassDrawable(resources.displayMetrics.density, focused = true) else null
        }
        return tile
    }

    private fun poster(show: Series): ImageView {
        val target = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(getColor(R.color.card))
            contentDescription = show.title
        }
        val url = show.cover
        if (url.isBlank()) return target
        covers.get(url)?.let { target.setImageBitmap(it); return target }
        val token = imageGeneration
        images.execute {
            if (token != imageGeneration) return@execute
            val bitmap = runCatching {
                val data = LordFilm.cover(url)
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true; inSampleSize = 1 }
                BitmapFactory.decodeByteArray(data, 0, data.size, options)
                while (options.outWidth / options.inSampleSize > 640 || options.outHeight / options.inSampleSize > 960) {
                    options.inSampleSize *= 2
                }
                options.inJustDecodeBounds = false
                BitmapFactory.decodeByteArray(data, 0, data.size, options)
            }.getOrNull() ?: return@execute
            covers.put(url, bitmap)
            runOnUiThread { if (token == imageGeneration && !isDestroyed) target.setImageBitmap(bitmap) }
        }
        return target
    }

    private fun details(show: Series) {
        selected = show
        val favorite = TvChrome.action(this, "").apply { id = View.generateViewId() }
        fun updateStar() = favorite.setText(if (show.url in favorites) R.string.lord_remove else R.string.lord_save)
        updateStar()
        favorite.setOnClickListener {
            if (favorites.remove(show.url) == null) favorites[show.url] = show
            saved.edit().putStringSet("favorites", favorites.values.map { it.encode() }.toSet()).apply()
            updateStar()
        }
        val info = column()
        val body = row()
        body.addView(poster(show), LinearLayout.LayoutParams(dp(170), dp(255)).apply { marginEnd = dp(24) })
        body.addView(info, LinearLayout.LayoutParams(0, -1, 1f))
        info.addView(label(show.label + "   " + show.ratings, 17f, true))
        val status = section(getString(R.string.lord_wait))
        info.addView(status)
        val pageView = TvChrome.page(this, null, show.title, null, body, favorite, ::backToFeed)
        setContentView(pageView)
        favorite.requestFocus()
        request({ LordFilm.player(show) }) { player ->
            if (player == null) {
                status.setText(R.string.lord_unavailable)
                info.addView(button(getString(R.string.lord_retry)) { details(show) })
                info.addView(button(getString(R.string.lord_site)) { open(show.url) })
                return@request
            }
            info.removeView(status)
            val seasons = row()
            val episodes = row()
            val seasonStrip = HorizontalScrollView(this).apply { isFocusable = false; addView(seasons) }
            val episodeStrip = HorizontalScrollView(this).apply { isFocusable = false; addView(episodes) }
            info.addView(seasonStrip, LinearLayout.LayoutParams(-1, dp(64)))
            info.addView(episodeStrip, LinearLayout.LayoutParams(-1, dp(64)))
            val last = saved.getString(show.url, "").orEmpty().split("/")
            val current = last.first().toIntOrNull()?.takeIf { it in player.seasons } ?: player.seasons.keys.first()
            fun choose(season: Int) {
                episodes.removeAllViews()
                episodeStrip.scrollTo(0, 0)
                val activeSeason = seasons.getChildAt(player.seasons.keys.indexOf(season))
                favorite.nextFocusDownId = activeSeason.id
                for (i in 0 until seasons.childCount) {
                    val item = seasons.getChildAt(i)
                    item.setBackgroundResource(if (item == activeSeason) R.drawable.bg_button_primary else R.drawable.bg_button)
                }
                val numbers = player.seasons.getValue(season)
                val previous = last.getOrNull(1)?.toIntOrNull()?.takeIf { season == current && it in numbers }
                numbers.forEach { number ->
                    episodes.addView(button(getString(R.string.lord_episode, number)) {
                        saved.edit().putString(show.url, "$season/$number").apply()
                        open(player.episode(season, number), show.url)
                    }.apply { nextFocusUpId = activeSeason.id })
                }
                episodes.getChildAt(numbers.indexOf(previous).coerceAtLeast(0)).requestFocus()
            }
            player.seasons.keys.forEach { season ->
                seasons.addView(button(getString(R.string.lord_season, season)) { choose(season) }.apply {
                    id = View.generateViewId()
                    nextFocusUpId = favorite.id
                })
            }
            choose(current)
            seasonStrip.post { seasonStrip.scrollTo(seasons.getChildAt(player.seasons.keys.indexOf(current)).left, 0) }
        }
    }

    private fun open(url: String, referer: String? = null) {
        startActivity(Intent(this, BroadcastWebActivity::class.java)
            .putExtra(BroadcastWebActivity.EXTRA_URL, url)
            .putExtra(BroadcastWebActivity.EXTRA_FORCE_WEB, true)
            .putExtra(BroadcastWebActivity.EXTRA_LORD_REFERER, referer))
    }

    private fun backToFeed() {
        val previous = selected
        selected = null
        generation++
        setContentView(library)
        load(page, previous)
    }

    @Deprecated("Return to the series catalogue before exiting")
    override fun onBackPressed() {
        if (selected != null) backToFeed() else super.onBackPressed()
    }

    override fun onDestroy() {
        generation++
        imageGeneration++
        catalog.shutdownNow()
        images.shutdownNow()
        super.onDestroy()
    }
}
