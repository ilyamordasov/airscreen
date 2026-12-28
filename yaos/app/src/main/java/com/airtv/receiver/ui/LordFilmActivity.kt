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
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.airtv.receiver.R
import com.airtv.receiver.link.KinoPub
import com.airtv.receiver.link.LordFilm
import com.airtv.receiver.link.LordFilm.Series
import java.util.concurrent.Executors

class LordFilmActivity : Activity() {
    private val catalog = Executors.newFixedThreadPool(2)
    private val images = Executors.newFixedThreadPool(4)
    private val covers = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    companion object { const val KINO = "kinopub" }
    private val kino by lazy { intent.getBooleanExtra(KINO, false) }
    private val providerTitle get() = if (kino) R.string.kino_title else R.string.lord_title
    private var films = false
    private val saved by lazy { getSharedPreferences(if (kino) KINO else "lordfilm", MODE_PRIVATE) }
    private val favorites = linkedMapOf<String, Series>()
    private lateinit var input: EditText
    private lateinit var searchButton: ImageButton
    private lateinit var grid: RecyclerView
    private lateinit var library: View
    private val shows = mutableListOf<Series>()
    private val seen = hashSetOf<String>()
    private val tiles = Tiles()
    private var selected: Series? = null
    private var query = ""
    private var page = 1
    private var more = true
    private var loading = false
    private var failed = false
    @Volatile private var generation = 0
    private var detailsGeneration = 0
    private var fromStars = false
    private val columns get() = if (resources.configuration.screenWidthDp >= 880) 5 else 4
    private val delayedSearch = Runnable { reset() }
    private var stars = emptyList<Series>()
    private val prefix get() = if (stars.isEmpty()) 1 else stars.size + 2
    private fun dp(value: Int) = TvChrome.dp(this, value)
    private fun label(text: String, size: Float, muted: Boolean = false) = TvChrome.label(this, text, size, muted)
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun button(text: String, action: () -> Unit) = TvChrome.action(this, text).apply {
        setOnClickListener { action() }
    }
    private fun section(text: String) = label(text, 20f).apply {
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(7), dp(6), 0, dp(6))
    }
    private fun rounded(color: Int, radius: Int = 12) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }
    private fun screen() = column().apply {
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xff211c36.toInt(), 0xff100f19.toInt(), 0xff0a0b10.toInt()))
        setPadding(dp(32), dp(16), dp(32), 0)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        saved.getStringSet("favorites", emptySet()).orEmpty().mapNotNull(LordFilm::decode)
            .sortedBy { it.title }.forEach { favorites[it.url] = it }
        input = EditText(this).apply {
            id = View.generateViewId()
            setSingleLine()
            hint = getString(if (kino) R.string.kino_search else R.string.lord_search)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setTextColor(getColor(R.color.foreground))
            setHintTextColor(getColor(R.color.muted))
            textSize = 17f
            setPadding(dp(20), 0, dp(16), 0)
            val shape = rounded(0x20ffffff, 22)
            background = shape
            setOnFocusChangeListener { _, active -> shape.setStroke(dp(2), if (active) Color.WHITE else Color.TRANSPARENT) }
            doAfterTextChanged {
                val term = it.toString().trim().takeIf { text -> text.length >= 3 }.orEmpty()
                removeCallbacks(delayedSearch)
                if (term != query) {
                    query = term
                    generation++
                    postDelayed(delayedSearch, if (term.isEmpty()) 0L else 320L)
                } else if (pending) postDelayed(delayedSearch, 320)
                else return@doAfterTextChanged
                pending = true
            }
            setOnEditorActionListener { _, _, _ ->
                getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(windowToken, 0)
                removeCallbacks(delayedSearch)
                if (pending) reset() else focusFirst()
                true
            }
        }
        grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(context, columns).apply {
                spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                    override fun getSpanSize(position: Int) = if (tiles.getItemViewType(position) == 0) 1 else columns
                }
            }
            itemAnimator = null
            adapter = tiles
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(view: RecyclerView, dx: Int, dy: Int) = checkMore()
            })
        }
        library = screen().apply {
            addView(row().apply {
                addView(button("‹") { finish() }.apply { textSize = 25f; setPadding(0,0,0,0) }, LinearLayout.LayoutParams(dp(48), dp(46)))
                addView(label(getString(providerTitle), 30f).apply { setPadding(dp(14),0,0,0) },
                    LinearLayout.LayoutParams(0,-2,1f))
                fun control(width: Int = -2) = LinearLayout.LayoutParams(width, dp(46)).apply {
                    marginStart = dp(12)
                }
                if (kino) {
                    addView(button(getString(R.string.kino_series)) { category(false) }, control())
                    addView(button(getString(R.string.kino_films)) { category(true) }, control())
                }
                searchButton = ImageButton(context).apply {
                    setImageResource(R.drawable.ic_catalog_search)
                    imageTintList = getColorStateList(R.color.button_text)
                    setBackgroundResource(R.drawable.bg_button)
                    contentDescription = getString(R.string.catalog_search)
                    setOnClickListener {
                        input.visibility = View.VISIBLE
                        input.requestFocus()
                        visibility = View.GONE
                        input.post {
                            if (input.hasFocus()) getSystemService(InputMethodManager::class.java)
                                .showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
                        }
                    }
                }
                addView(searchButton, control(dp(46)))
                input.visibility = View.GONE
                addView(input, control(dp(if (kino) 218 else 280)))
                addView(button(getString(R.string.lord_clear)) { input.setText(""); input.requestFocus() }
                    .apply { visibility = View.GONE; input.doAfterTextChanged { visibility = if (it.isNullOrEmpty()) View.GONE else View.VISIBLE } },
                    control())
            })
            addView(grid, LinearLayout.LayoutParams(-1,0,1f).apply { topMargin = dp(8) })
        }
        setContentView(library)
        reset()
    }

    private var pending = false
    private fun focusFirst() {
        grid.post { grid.findViewHolderForAdapterPosition(1)?.itemView?.requestFocus() }
    }

    private fun focusSearch() = if (input.visibility == View.VISIBLE) input.requestFocus() else searchButton.requestFocus()

    private fun closeSearch() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken, 0)
        input.setText("")
        searchButton.visibility = View.VISIBLE
        input.visibility = View.GONE
    }

    private fun category(movies: Boolean) {
        films = movies
        closeSearch()
        input.removeCallbacks(delayedSearch)
        generation++
        reset()
    }

    private fun reset() {
        stars = if (query.isEmpty()) favorites.values.toList() else emptyList()
        pending = false
        page = 1
        more = true
        failed = false
        loading = false
        shows.clear()
        seen.clear()
        tiles.refresh()
        grid.scrollToPosition(0)
        if (stars.isNotEmpty() && !searchButton.hasFocus() && !input.hasFocus()) focusFirst()
        load()
    }

    private fun checkMore() {
        if (!pending && more && !loading && !failed &&
            (grid.layoutManager as GridLayoutManager).findLastVisibleItemPosition() >= tiles.itemCount - columns * 2)
            grid.post { load() }
    }

    private fun load() {
        if (pending || loading || !more || isDestroyed) return
        loading = true
        if (failed) {
            failed = false
            tiles.notifyItemChanged(tiles.itemCount - 1)
        }
        val term = query
        val number = page
        val movies = films
        request(false, { if (kino) KinoPub.catalogue(term, number, movies) else LordFilm.catalogue(term, number) }) { result ->
            loading = false
            val start = prefix + shows.size
            failed = result == null
            if (result == null) {
                tiles.notifyItemChanged(start)
                return@request
            }
            val added = result.shows.filter { seen.add(it.url) }
            shows.addAll(added)
            more = result.hasNext && (added.isNotEmpty() || result.shows.isEmpty())
            page++
            tiles.notifyItemRemoved(start)
            tiles.notifyItemRangeInserted(start, added.size + if (more || shows.isEmpty()) 1 else 0)
            if (number == 1 && !searchButton.hasFocus() && !input.hasFocus() && selected == null && !grid.hasFocus()) focusFirst()
            grid.post { checkMore() }
        }
    }

    private inner class Holder(view: View) : RecyclerView.ViewHolder(view)
    private inner class Tiles : RecyclerView.Adapter<Holder>() {
        @SuppressLint("NotifyDataSetChanged")
        fun refresh() = notifyDataSetChanged()
        override fun getItemCount() = prefix + shows.size + if (more || shows.isEmpty()) 1 else 0
        override fun getItemViewType(position: Int) = when (position) {
            0, prefix - 1 -> 1
            prefix + shows.size -> if (failed) 3 else 2
            else -> 0
        }
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) = Holder(when (type) {
            0 -> Tile()
            3 -> button(getString(R.string.lord_retry)) { load() }
            else -> section("")
        })
        override fun onBindViewHolder(holder: Holder, position: Int) {
            when (val view = holder.itemView) {
                is Tile -> view.bind(position < prefix, if (position < prefix) stars[position-1] else shows[position-prefix], position)
                is TextView -> view.setText(when {
                    position == 0 && stars.isNotEmpty() -> R.string.lord_favorites
                    position == prefix - 1 -> when {
                        query.isNotEmpty() -> R.string.lord_results
                        !kino -> R.string.lord_all
                        films -> R.string.kino_films
                        else -> R.string.kino_series
                    }
                    failed -> R.string.lord_retry
                    more -> R.string.lord_wait
                    else -> if (kino) R.string.kino_empty else R.string.lord_empty
                })
            }
        }
    }

    private inner class Tile : LinearLayout(this@LordFilmActivity) {
        val image = posterView()
        val title = label("", 16f).apply { typeface = Typeface.DEFAULT_BOLD; isSingleLine = true; ellipsize = TextUtils.TruncateAt.END }
        val meta = label("", 13f, true).apply { isSingleLine = true }
        val badge = label("", 12f).apply {
            background = rounded(0xdd161522.toInt(), 6)
            setPadding(dp(6),dp(3),dp(6),dp(3))
        }
        init {
            orientation = VERTICAL
            isFocusable = true
            if (android.os.Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
            setPadding(dp(8),dp(6),dp(8),dp(12))
            val height = ((resources.displayMetrics.widthPixels - dp(64)) / columns - dp(16)) * 3 / 2
            addView(FrameLayout(context).apply {
                clipChildren = false
                addView(image, FrameLayout.LayoutParams(-1,-1))
                addView(badge, FrameLayout.LayoutParams(-2,-2).apply { topMargin = dp(9); marginStart = dp(9) })
            }, LinearLayout.LayoutParams(-1,height))
            addView(title, LinearLayout.LayoutParams(-1,-2).apply { topMargin = dp(7) })
            addView(meta)
            setOnFocusChangeListener { _, active ->
                getChildAt(0).foreground = focusRing(active)
                title.setTextColor(if (active) getColor(R.color.accent) else Color.WHITE)
            }
        }
        fun bind(star: Boolean, show: Series, position: Int) {
            setOnKeyListener { _, key, event ->
                key == KeyEvent.KEYCODE_DPAD_UP && event.action == KeyEvent.ACTION_DOWN &&
                    position <= columns && (star || stars.isEmpty()) && focusSearch()
            }
            poster(show, image)
            title.text = show.title
            meta.text = show.label
            badge.text = show.ratings
            badge.visibility = if (show.ratings.isBlank()) GONE else VISIBLE
            setOnClickListener { if (!pending) { fromStars = star; details(show) } }
        }
    }


    private fun <T> request(detail: Boolean, fetch: () -> T, display: (T?) -> Unit) {
        val token = if (detail) ++detailsGeneration else generation
        catalog.execute {
            val result = runCatching(fetch).onFailure { Log.w("LordFilm", "Request failed (${it.javaClass.simpleName})") }
            runOnUiThread {
                if (token == (if (detail) detailsGeneration else generation) && !isDestroyed && !isFinishing) display(result.getOrNull())
            }
        }
    }

    private fun posterView() = ImageView(this).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = rounded(getColor(R.color.card))
        outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dp(13).toFloat())
            }
        }
        clipToOutline = true
    }

    private fun poster(show: Series, target: ImageView = posterView()): ImageView {
        target.contentDescription = show.title
        target.setImageDrawable(null)
        target.tag = show.cover
        val url = show.cover
        if (url.isBlank()) return target
        covers.get(url)?.let { target.setImageBitmap(it); return target }
        val token = generation
        images.execute {
            if (token != generation) return@execute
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
            runOnUiThread { if (token == generation && !isDestroyed && target.tag == url) target.setImageBitmap(bitmap) }
        }
        return target
    }

    private fun focusRing(active: Boolean) = if (active) rounded(Color.TRANSPARENT, 13).apply {
        setStroke(dp(3), Color.WHITE)
    } else null

    @Volatile private var stripGeneration = 0

    private fun loadStill(target: ImageView, still: LordFilm.Still, token: Int) {
        if (still.poster.isBlank() && still.sheet.isBlank()) return
        val key = "episode:${still.poster}|${still.sheet}"
        covers.get(key)?.let { target.setImageBitmap(it); return }
        images.execute {
            if (token != stripGeneration) return@execute
            val bitmap = sequenceOf(still.poster, still.sheet).filter { it.isNotBlank() }.firstNotNullOfOrNull { url ->
                runCatching {
                    val bytes = LordFilm.frame(url)
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                    require(opts.outWidth in 1..4096 && opts.outHeight in 1..4096)
                    opts.inJustDecodeBounds = false
                    if (url == still.sheet) {
                        // The desktop sheet has ten columns and ten rows of five-second frames.
                        val width = opts.outWidth / 10
                        val height = opts.outHeight / 10
                        val index = (still.seconds / 15).coerceIn(0, 68)
                        val x = index % 10 * width
                        val y = index / 10 * height
                        @Suppress("DEPRECATION")
                        val decoder = android.graphics.BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
                        try {
                            decoder?.decodeRegion(android.graphics.Rect(x, y, x + width, y + height), opts)
                        } finally { decoder?.recycle() }
                    } else {
                        while (opts.outWidth / opts.inSampleSize > 640) opts.inSampleSize *= 2
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                    }
                }.getOrNull()
            }
            if (bitmap == null) {
                Log.w("LordFilm", "Episode still unavailable")
                return@execute
            }
            covers.put(key, bitmap)
            runOnUiThread { if (token == stripGeneration && !isDestroyed) target.setImageBitmap(bitmap) }
        }
    }

    private fun episodeTile(number: Int, still: LordFilm.Still?, active: View, action: () -> Unit): View {
        val image = posterView()
        val frame = FrameLayout(this).apply {
            addView(image, FrameLayout.LayoutParams(-1,-1))
            if (still != null && still.seconds > 0) {
                addView(label(getString(R.string.lord_minutes, (still.seconds + 30) / 60), 14f).apply {
                    background = rounded(0xaa000000.toInt(), 5)
                    setPadding(dp(6),dp(2),dp(6),dp(2))
                }, FrameLayout.LayoutParams(-2,-2,Gravity.BOTTOM or Gravity.END).apply {
                    marginEnd = dp(8)
                    bottomMargin = dp(8)
                })
            }
        }
        val width = ((resources.displayMetrics.widthPixels - dp(64)) / 5.12f).toInt().coerceAtLeast(dp(148))
        return column().apply {
            id = View.generateViewId()
            isFocusable = true
            nextFocusUpId = active.id
            if (android.os.Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
            setPadding(dp(5),dp(5),dp(5),0)
            addView(frame, LinearLayout.LayoutParams(width - dp(10),(width - dp(10))*9/16))
            addView(row().apply {
                addView(View(context).apply { background = rounded(0xffff6826.toInt(), 5) },
                    LinearLayout.LayoutParams(dp(9),dp(9)).apply { marginEnd = dp(6) })
                addView(label(getString(R.string.lord_episode, number),16f).apply { typeface = Typeface.DEFAULT_BOLD })
            }, LinearLayout.LayoutParams(-1,-2).apply { topMargin = dp(9) })
            setOnFocusChangeListener { _, focused ->
                frame.foreground = focusRing(focused)
                if (focused) active.nextFocusDownId = id
            }
            setOnClickListener { action() }
            if (still != null) tag = { loadStill(image, still, stripGeneration) }
        }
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
        val status = section(getString(R.string.lord_wait))
        info.addView(status)
        val description = label("", 15f, true).apply {
            maxLines = if (resources.configuration.screenHeightDp < 450) 2 else 3
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(9), dp(36), 0)
            visibility = View.GONE
        }
        val pageView = screen().apply {
            background = GradientDrawable(GradientDrawable.Orientation.TR_BL,
                intArrayOf(0xff352a20.toInt(), 0xff100f0e.toInt(), Color.BLACK))
            addView(row().apply {
                addView(button("‹   " + getString(providerTitle)) { backToFeed() })
                addView(View(context), LinearLayout.LayoutParams(0,1,1f))
                addView(favorite)
            })
            val summary = listOf(show.label, show.ratings).filter { it.isNotBlank() }.joinToString("    ")
            addView(row().apply {
                val height = (resources.configuration.screenHeightDp / 4).coerceIn(80,148)
                addView(poster(show), LinearLayout.LayoutParams(dp(height*2/3),dp(height)).apply { marginEnd = dp(20) })
                addView(column().apply {
                    addView(label(show.title, 31f).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
                    if (summary.isNotBlank()) addView(label(summary, 16f, true).apply { setPadding(0,dp(7),0,0) })
                    addView(description)
                })
            }, LinearLayout.LayoutParams(-1,0,1f))
            addView(info, LinearLayout.LayoutParams(-1,-2).apply { bottomMargin = dp(24) })
        }
        setContentView(pageView)
        favorite.requestFocus()
        request(true, { if (kino) KinoPub.player(show) else LordFilm.player(show) }) { player ->
            if (player == null) {
                status.setText(if (kino) R.string.kino_error else R.string.lord_unavailable)
                info.addView(button(getString(R.string.lord_retry)) { details(show) })
                info.addView(button(getString(R.string.lord_site)) { open(show.url) })
                return@request
            }
            info.removeView(status)
            if (player.description.isNotBlank()) {
                description.text = player.description
                description.visibility = View.VISIBLE
            }
            if (kino && player.seasons.isEmpty()) {
                val play = button(getString(R.string.kino_play)) { open(player.embed, show.url) }
                info.addView(play, LinearLayout.LayoutParams(-2,-2))
                play.requestFocus()
                return@request
            }
            val seasons = row()
            val episodes = row()
            val seasonStrip = HorizontalScrollView(this).apply { isFocusable = false; isHorizontalScrollBarEnabled = false; addView(seasons) }
            val episodeStrip = HorizontalScrollView(this).apply { isFocusable = false; isHorizontalScrollBarEnabled = false; addView(episodes) }
            info.addView(row().apply {
                addView(section(getString(R.string.lord_season)), LinearLayout.LayoutParams(-2,-2).apply { marginEnd = dp(18) })
                addView(seasonStrip)
            })
            info.addView(episodeStrip, LinearLayout.LayoutParams(-1,-2).apply { topMargin = dp(14) })
            fun visibleStills() {
                if (isDestroyed || selected != show) return
                val left = episodeStrip.scrollX
                for (i in 0 until episodes.childCount) {
                    val tile = episodes.getChildAt(i)
                    if (tile.left > left + episodeStrip.width + tile.width) break
                    if (tile.right < left - tile.width) continue
                    (tile.tag as? Function0<*>)?.invoke()
                    tile.tag = null
                }
            }
            episodeStrip.setOnScrollChangeListener { _,_,_,_,_ -> visibleStills() }
            val last = saved.getString(show.url, "").orEmpty().split("/")
            val current = last.first().toIntOrNull()?.takeIf { it in player.seasons } ?: player.seasons.keys.first()
            fun choose(season: Int) {
                stripGeneration++
                episodes.removeAllViews()
                episodeStrip.scrollTo(0, 0)
                val active = seasons.getChildAt(player.seasons.keys.indexOf(season))
                favorite.nextFocusDownId = active.id
                for (i in 0 until seasons.childCount) {
                    val item = seasons.getChildAt(i) as TextView
                    item.isSelected = item == active
                    item.background = rounded(if (item.isSelected) 0x33ffffff else Color.TRANSPARENT, 9)
                    item.setTextColor(if (item.isSelected) Color.WHITE else Color.LTGRAY)
                }
                val numbers = player.seasons.getValue(season)
                val previous = last.getOrNull(1)?.toIntOrNull()?.takeIf { season == current && it in numbers }
                numbers.forEach { number ->
                    episodes.addView(episodeTile(number, player.stills[season to number], active) {
                        saved.edit().putString(show.url, "$season/$number").apply()
                        open(player.episode(season, number), show.url)
                    })
                }
                val target = episodes.getChildAt(numbers.indexOf(previous).coerceAtLeast(0))
                target.requestFocus()
                episodeStrip.post {
                    if (target.parent == episodes) {
                        episodeStrip.scrollTo(target.left, 0)
                        visibleStills()
                    }
                }
            }
            player.seasons.keys.forEach { season ->
                seasons.addView(button(season.toString()) { choose(season) }.apply {
                    id = View.generateViewId()
                    setPadding(0,0,0,0)
                    nextFocusUpId = favorite.id
                    setOnFocusChangeListener { _, focused -> foreground = focusRing(focused) }
                }, LinearLayout.LayoutParams(dp(46),dp(46)).apply { marginEnd = dp(6) })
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
        stripGeneration++
        detailsGeneration++
        val nextStars = if (query.isEmpty()) favorites.values.toList() else emptyList()
        if (nextStars != stars) {
            stars = nextStars
            tiles.refresh()
        }
        setContentView(library)
        val index = if (fromStars && previous in stars) stars.indexOf(previous) + 1
            else prefix + shows.indexOf(previous).coerceAtLeast(0)
        if (grid.findViewHolderForAdapterPosition(index) == null) grid.scrollToPosition(index)
        grid.post { grid.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus() }
        checkMore()
    }

    @Deprecated("Return to the series catalogue before exiting")
    override fun onBackPressed() {
        when {
            selected != null -> backToFeed()
            input.visibility == View.VISIBLE -> { closeSearch(); focusSearch() }
            grid.canScrollVertically(-1) -> { grid.scrollToPosition(0); focusSearch() }
            else -> super.onBackPressed()
        }
    }

    override fun onDestroy() {
        generation++
        stripGeneration++
        detailsGeneration++
        input.removeCallbacks(delayedSearch)
        catalog.shutdownNow()
        images.shutdownNow()
        super.onDestroy()
    }
}
