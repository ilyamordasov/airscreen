package com.airtv.receiver.ui

import android.app.Activity
import android.content.Intent
import com.airtv.receiver.link.AceAccess
import com.airtv.receiver.link.TvCrateResolver
import android.os.Bundle
import android.net.VpnService
import android.os.SystemClock
import com.airtv.receiver.link.AceDirectoryCache
import com.airtv.receiver.vpn.FreeCastVpnService
import com.airtv.receiver.vpn.VpnProfileStore
import java.io.File
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.airtv.receiver.BuildConfig
import com.airtv.receiver.R
import com.airtv.receiver.link.AceCatalogue
import com.airtv.receiver.link.AcePlaybackSession
import com.airtv.receiver.link.AceSource
import com.airtv.receiver.link.AceStreamEngine
import com.airtv.receiver.link.AceStreamProbe
import org.json.JSONObject
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

/** The programme guide and the independent P2P discovery sources have separate screens. */
class P2pBroadcastsActivity : Activity() {
    private data class CheckedStream(val session: AcePlaybackSession, val metrics: AceStreamProbe.Result)

    private lateinit var carousel: TvPosterCarousel<AceSource>
    private lateinit var engineStatus: TextView
    private lateinit var directoryStatus: TextView
    private lateinit var retry: Button
    private lateinit var inspect: Button
    private val workers = Executors.newFixedThreadPool(2)
    private val probeWorker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val checkedCards = mutableMapOf<AceSource, String>()
    private lateinit var accessStatus: TextView
    private lateinit var alternative: Button
    private val access = mutableMapOf<AceSource, AceAccess>()
    private var scanning = false
    private var opening = false
    private var playing: AceSource? = null
    private var generation = 0
    private var directory = emptyList<AceCatalogue.DirectoryEntry>()
    private var search = emptyList<AceCatalogue.SearchEntry>()
    private var pending = 0
    private var reloadAfterHandover = false
    private val routeChanged: () -> Unit = {
        if (visible && !checking && !isFinishing && !isDestroyed) {
            if (pending == 0) load() else reloadAfterHandover = true
        }
    }
    private var engineReady = false
    private var checking = false
    private var measurement: java.util.concurrent.Future<*>? = null
    private var measurementId = 0
    private var visible = false
    private var prepared: Pair<AceSource, AcePlaybackSession>? = null
    private val expirePrepared = Runnable { releasePrepared(); scanNext() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        retry = TvChrome.action(this, getString(R.string.p2p_retry_search)).apply {
            id = View.generateViewId()
            setOnClickListener { load() }
        }
        inspect = TvChrome.action(this, getString(R.string.p2p_check_stream)).apply {
            id = View.generateViewId()
            isEnabled = false
            setOnClickListener { carousel.selectedKey?.let(::checkStream) }
        }
        alternative = TvChrome.action(this, getString(R.string.broadcast_tvcrate)).apply {
            id = View.generateViewId()
            setOnClickListener {
                startActivity(Intent(this@P2pBroadcastsActivity, StreamPlaybackActivity::class.java)
                    .putExtra(StreamPlaybackActivity.EXTRA_SOURCE_PAGE, TvCrateResolver.MATCH_PREMIER_URL))
            }
        }
        val actions = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(alternative, LinearLayout.LayoutParams(-2, -2).apply {
                marginEnd = TvChrome.dp(this@P2pBroadcastsActivity, 8)
            })
            addView(retry)
            addView(inspect, LinearLayout.LayoutParams(-2, -2).apply {
                marginStart = TvChrome.dp(this@P2pBroadcastsActivity, 8)
            })
        }
        val metrics = resources.displayMetrics
        val scale = minOf(metrics.widthPixels / 960f, metrics.heightPixels / 540f)
        carousel = TvPosterCarousel(this, scale, TvChrome.dp(this, 4), showDots = false, focusUpId = inspect.id) {
            if (!checking && !opening) {
                opening = true
                val session = prepared?.takeIf { (source, _) -> source == it }?.second
                if (session == null) releasePrepared() else {
                    prepared = null
                    main.removeCallbacks(expirePrepared)
                }
                val source = it
                // Finish closing the current probe before starting another engine session.
                probeWorker.execute {
                    runOnUiThread {
                        opening = false
                        if (visible && !isFinishing && !isDestroyed) {
                            playing = source
                            startActivityForResult(AcePlaybackActivity.intent(this, source, session), PLAY_REQUEST)
                        } else session?.stopInBackground()
                    }
                }
            }
        }
        carousel.onSelectionChanged = {
            retry.nextFocusDownId = it
            inspect.nextFocusDownId = it
        }
        engineStatus = TvChrome.label(this, "", 16f, muted = true)
        directoryStatus = TvChrome.label(this, "", 16f, muted = true)
        accessStatus = TvChrome.label(this, "", 15f, muted = true)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(engineStatus)
            addView(directoryStatus, LinearLayout.LayoutParams(-1, -2).apply { topMargin = TvChrome.dp(this@P2pBroadcastsActivity, 6) })
            addView(accessStatus)
            addView(carousel, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        setContentView(TvChrome.page(this, TvChrome.Section.BROADCASTS,
            getString(R.string.p2p_title), null, content, titleActions = actions))
        retry.requestFocus()
    }

    @Deprecated("Playback results use startActivityForResult")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PLAY_REQUEST) return
        val source = playing ?: return
        playing = null
        when (resultCode) {
            AcePlaybackActivity.RESULT_PREMIUM -> access[source] = AceAccess.PREMIUM
            AcePlaybackActivity.RESULT_UNAVAILABLE -> access[source] = AceAccess.UNAVAILABLE
            else -> return
        }
        if (visible) showSources()
    }

    override fun onStart() {
        super.onStart()
        visible = true
        FreeCastVpnService.observeRoute(routeChanged)
        if (!engineReady && pending == 0) load() else if (engineReady) showSources()
    }

    override fun onStop() {
        FreeCastVpnService.forgetRoute(routeChanged)
        visible = false
        if (checking) {
            measurementId++
            measurement?.cancel(true)
            checking = false
            inspect.setText(R.string.p2p_check_stream)
        }
        releasePrepared()
        super.onStop()
    }

    override fun onDestroy() {
        workers.shutdownNow()
        probeWorker.shutdownNow()
        super.onDestroy()
    }

    private fun checkStream(source: AceSource) {
        if (checking || opening) return
        checking = true
        releasePrepared()
        inspect.setText(R.string.p2p_check_in_progress)
        carousel.setDescription(source, getString(R.string.p2p_check_in_progress))
        val request = ++measurementId
        measurement = probeWorker.submit {
            val port = runCatching { AceStreamEngine.port(this) }
            val result = port.mapCatching {
                val session = AcePlaybackSession.open(it, source, timeout = 12_000)
                try {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    CheckedStream(session, AceStreamProbe.measure(this, session))
                } catch (error: Exception) {
                    session.stopInBackground()
                    throw error
                }
            }
            if (Thread.currentThread().isInterrupted || result.exceptionOrNull() is InterruptedException) {
                result.getOrNull()?.session?.stopInBackground()
                return@submit
            }
            val description = result.fold({ describeProbe(it.metrics) }) {
                Log.w(TAG, "Stream check failed (${it.javaClass.simpleName})")
                val engineLost = it is ConnectException || port.getOrNull()?.let { p ->
                    !AceStreamEngine.isReady(p)
                } == true
                getString(when {
                    it is AcePlaybackSession.PremiumRequired -> R.string.p2p_check_premium
                    engineLost || port.isFailure -> R.string.p2p_check_engine_unavailable
                    else -> R.string.p2p_check_no_video
                })
            }
            runOnUiThread {
                if (measurementId != request) {
                    result.getOrNull()?.session?.stopInBackground()
                    return@runOnUiThread
                }
                result.getOrNull()?.session?.let { session ->
                    if (visible && !isFinishing && !isDestroyed) {
                        prepared = source to session
                        main.postDelayed(expirePrepared, 25_000)
                    } else session.stopInBackground()
                }
                if (isFinishing || isDestroyed) return@runOnUiThread
                checking = false
                checkedCards[source] = description
                access[source] = when {
                    result.isSuccess -> AceAccess.ACCEPTED
                    result.exceptionOrNull() is AcePlaybackSession.PremiumRequired -> AceAccess.PREMIUM
                    result.exceptionOrNull() is AcePlaybackSession.ContentUnavailable -> AceAccess.UNAVAILABLE
                    else -> AceAccess.UNKNOWN
                }
                showSources()
                inspect.setText(R.string.p2p_check_stream)
            }
        }
    }

    private fun releasePrepared() {
        main.removeCallbacks(expirePrepared)
        prepared?.second?.let { session -> probeWorker.execute { runCatching { session.stop() } } }
        prepared = null
    }

    private fun describeProbe(result: AceStreamProbe.Result): String {
        val quality = listOfNotNull(
            result.video.height?.let { getString(R.string.p2p_check_resolution, it) },
            result.video.bitrate?.let { getString(R.string.p2p_check_bitrate, it / 1_000_000.0) },
        ).joinToString(" · ").ifEmpty { getString(R.string.p2p_check_unknown_quality) }
        val network = listOfNotNull(
            result.stats?.downloadKilobytesPerSecond?.let { getString(R.string.p2p_check_download, it) },
            result.stats?.peers?.let { getString(R.string.p2p_check_peers, it) },
        ).joinToString(" · ").ifEmpty { getString(R.string.p2p_check_unknown_speed) }
        return "$quality\n$network"
    }

    private fun load() {
        if (pending != 0 || checking || opening) return
        engineReady = false
        releasePrepared()
        generation++
        access.clear()
        accessStatus.text = ""
        search = emptyList()
        directory = emptyList()
        checkedCards.clear()
        carousel.replace(emptyList())
        inspect.isEnabled = false
        pending = 1
        retry.setText(R.string.p2p_search_in_progress)
        engineStatus.setText(R.string.p2p_engine_loading)
        directoryStatus.setText(R.string.p2p_directory_loading)
        val profile = VpnProfileStore.load(this)
        if (profile == null) {
            discover()
            return
        }
        if (profile.isPlaceholder || VpnService.prepare(this) != null) {
            vpnUnavailable()
            return
        }
        FreeCastVpnService.connect(this)
        workers.execute {
            val deadline = SystemClock.elapsedRealtime() + 15_000
            while (!Thread.currentThread().isInterrupted && FreeCastVpnService.connectionState in listOf(FreeCastVpnService.State.CONNECTING,
                    FreeCastVpnService.State.STOPPING) && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(100)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (FreeCastVpnService.connectionState == FreeCastVpnService.State.CONNECTED) discover()
                else vpnUnavailable()
            }
        }
    }

    private fun vpnUnavailable() {
        engineStatus.setText(R.string.p2p_vpn_required)
        directoryStatus.text = ""
        complete()
    }

    private fun discover() {
        pending = 2
        workers.execute {
            val cache = AceDirectoryCache(File(cacheDir, "ace-directory.html"))
            var http = 0
            val result = runCatching {
                val connection = (URL(DIRECTORY).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 12_000
                    readTimeout = 15_000
                }
                val html = try {
                    http = connection.responseCode
                    AceCatalogue.read(connection)
                } finally {
                    connection.disconnect()
                }
                AceCatalogue.directory(html).also { entries ->
                    if (entries.isNotEmpty()) runCatching { cache.save(html) }
                        .onFailure { Log.w(TAG, "Directory cache failed (${it.javaClass.simpleName})") }
                }
            }
            val saved = if (result.isFailure) runCatching { cache.recent() }.getOrDefault(emptyList()) else emptyList()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess {
                    directory = it
                    directoryStatus.text = if (it.isEmpty()) getString(R.string.p2p_directory_empty)
                        else getString(R.string.p2p_directory_count, it.size)
                }.onFailure {
                    Log.w(TAG, "Directory request failed (HTTP=$http, ${it.javaClass.simpleName})")
                    directory = saved
                    val reason = when {
                        http >= 400 -> "HTTP $http"
                        it is UnknownHostException -> "DNS"
                        it is SSLException -> "TLS"
                        it is SocketTimeoutException -> getString(R.string.p2p_timeout)
                        else -> it.javaClass.simpleName
                    }
                    directoryStatus.text = getString(if (saved.isEmpty()) R.string.p2p_directory_unavailable
                        else R.string.p2p_directory_saved, reason)
                }
                complete()
            }
        }
        workers.execute {
            val result = runCatching { AceStreamEngine.port(this) }
            if (result.isFailure) {
                Log.w(TAG, "Engine unavailable (embedded=${BuildConfig.EMBEDDED_ACE}, error=${result.exceptionOrNull()?.javaClass?.simpleName})")
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    engineStatus.setText(if (BuildConfig.EMBEDDED_ACE) R.string.p2p_engine_unavailable
                        else R.string.p2p_external_engine_unavailable)
                    complete()
                }
                return@execute
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                engineReady = true
                engineStatus.setText(R.string.p2p_engine_searching)
                showSources()
            }
            val results = listOf("Матч Премьер", "Спартак").map { query ->
                runCatching {
                    val encoded = URLEncoder.encode(query, Charsets.UTF_8.name())
                    val connection = AceStreamEngine.connection(result.getOrThrow(), "/search?query=$encoded&page_size=20").apply {
                        connectTimeout = 2_000
                        readTimeout = 9_000
                    }
                    AceCatalogue.search(JSONObject(AceCatalogue.read(connection)))
                }.onFailure { Log.w(TAG, "Ace Search request failed (${it.javaClass.simpleName})") }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val successful = results.mapNotNull { it.getOrNull() }
                if (successful.isNotEmpty()) search = successful.flatten().distinctBy { it.source }.take(12)
                engineStatus.text = when {
                    successful.isEmpty() -> getString(R.string.p2p_search_unavailable)
                    search.isEmpty() -> getString(R.string.p2p_search_empty)
                    else -> getString(R.string.p2p_search_count, search.size)
                }
                complete()
            }
        }
    }

    private fun complete() {
        pending--
        if (pending == 0) {
            retry.setText(R.string.p2p_retry_search)
            if (reloadAfterHandover && visible && !checking) {
                reloadAfterHandover = false
                load()
                return
            }
        }
        if (engineReady) showSources()
    }

    private fun showSources() {
        val posters = search.map {
            poster(it.source, it.title.ifBlank { getString(R.string.p2p_stream) }, getString(R.string.p2p_search_source))
        } + directory.mapIndexed { index, entry ->
            val label = when (entry.report) {
                AceCatalogue.Report.WORKING -> R.string.p2p_directory_working
                AceCatalogue.Report.BROKEN -> R.string.p2p_directory_broken
                AceCatalogue.Report.UNKNOWN -> R.string.p2p_directory_unverified
            }
            poster(entry.source, getString(R.string.broadcast_p2p_variant, index + 1), getString(label))
        }
        val visibleCards = posters.filter { access[it.key] in listOf(AceAccess.ACCEPTED, AceAccess.UNKNOWN) }
            .sortedBy { access[it.key] != AceAccess.ACCEPTED }
        carousel.replace(visibleCards)
        inspect.isEnabled = visibleCards.isNotEmpty()
        val hidden = access.values.count { it == AceAccess.PREMIUM }
        val unavailable = access.values.count { it == AceAccess.UNAVAILABLE }
        val total = posters.distinctBy { it.key }.size
        accessStatus.text = when {
            total == 0 -> ""
            access.size < total -> getString(R.string.p2p_filter_progress, access.size, total, hidden)
            hidden == total -> getString(R.string.p2p_filter_all)
            else -> getString(R.string.p2p_filter_done, hidden, unavailable)
        }
        if (pending == 0 && visibleCards.isEmpty() && access.size == total && visible) alternative.requestFocus()
        scanNext()
    }

    private fun scanNext() {
        if (!visible || !engineReady || scanning || checking || opening || prepared != null ||
            isFinishing || isDestroyed) return
        val source = (directory.map { it.source } + search.map { it.source }).firstOrNull { it !in access } ?: return
        val request = generation
        scanning = true
        probeWorker.execute {
            var accepted: AcePlaybackSession? = null
            val result = runCatching {
                val port = AceStreamEngine.port(this)
                AceAccess.check {
                    accepted = AcePlaybackSession.open(port, source, timeout = 5_000)
                }
            }.getOrElse {
                Log.w(TAG, "Access probe failed (${it.javaClass.simpleName})")
                AceAccess.UNKNOWN
            }
            runOnUiThread {
                scanning = false
                accepted?.let { session ->
                    if (visible && !opening && !checking && request == generation && !isFinishing && !isDestroyed) {
                        prepared = source to session
                        main.postDelayed(expirePrepared, 25_000)
                    } else session.stopInBackground()
                }
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (request == generation) {
                    access[source] = result
                    Log.i(TAG, "Access check: $result")
                }
                if (visible && engineReady) showSources()
            }
        }
    }

    private fun poster(source: AceSource, title: String, description: String) = TvPosterCarousel.Poster(
        source, title, checkedCards[source] ?: "$description\n${getString(
            if (access[source] == AceAccess.ACCEPTED) R.string.p2p_manifest_ok else R.string.p2p_access_unknown)}",
        R.drawable.catalog_live, tint = TvGlassDrawable.BLUE, actionSymbol = "▶",
    )

    private companion object {
        const val PLAY_REQUEST = 406
        const val TAG = "P2pCatalogue"
        const val DIRECTORY = "https://acestreamid.com/channel/match-premyer"
    }
}
