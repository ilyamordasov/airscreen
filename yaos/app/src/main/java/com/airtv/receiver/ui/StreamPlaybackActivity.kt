package com.airtv.receiver.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.VpnService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import com.airtv.receiver.link.ProgrammeGuideClient.Channel
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.airtv.receiver.R
import com.airtv.receiver.link.MediaCandidate
import com.airtv.receiver.link.SharedPage
import com.airtv.receiver.link.TvCrateHttpException
import com.airtv.receiver.link.TvCrateResolver
import com.airtv.receiver.link.TvCrateStream
import com.airtv.receiver.vpn.FreeCastVpnService
import com.airtv.receiver.vpn.VpnProfileStore
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** TV-owned HLS/MP4 playback; TVCrate page links are resolved on the TV before playback. */
@OptIn(UnstableApi::class)
class StreamPlaybackActivity : Activity() {
    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var status: TextView
    private lateinit var retry: Button
    private lateinit var openPage: Button
    private val main = Handler(Looper.getMainLooper())
    private val resolverExecutor = Executors.newSingleThreadExecutor()
    private var resolveJob: Future<*>? = null
    private var generation = 0
    private var active = false
    private var directMediaUrl: String? = null
    private var sourcePage: String? = null
    private var tvCratePage: String? = null
    private var currentStream: TvCrateStream? = null
    private lateinit var outputs: List<LiveVideoOutput>
    private var outputIndex = 0
    private val softwareQuality = SoftwareVideoQuality()
    private val output get() = outputs[outputIndex]
    private val lastOutput get() = outputIndex == outputs.lastIndex
    private var frameTimeout: Runnable? = null
    private var pictureSample: Runnable? = null
    private var resumePosition = 0L
    private var resumePlayback = true
    private var automaticRecoveryUsed = false
    private var vpnPermissionRequested = false
    private var vpnPermissionPending = false
    private var revealKeyCode = KeyEvent.KEYCODE_UNKNOWN
    private val routeChanged: () -> Unit = {
        if (active && tvCratePage != null && !isFinishing && !isDestroyed) {
            automaticRecoveryUsed = false
            resolveTvCrate(fresh = true, silent = player?.isPlaying == true)
        }
    }
    private val refreshStream = Runnable {
        if (active && tvCratePage != null) resolveTvCrate(fresh = true, silent = true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        directMediaUrl = intent.getStringExtra(EXTRA_MEDIA_URL)?.let(MediaCandidate::parse)
        sourcePage = intent.getStringExtra(EXTRA_SOURCE_PAGE)?.let(SharedPage::parse)
        tvCratePage = sourcePage?.takeIf(TvCrateResolver::supports)
        if (directMediaUrl == null && tvCratePage == null) { finish(); return }
        enterFullscreen()

        val channel = tvCratePage?.substringBefore('?')?.trimEnd('/')
        val okko = channel == Channel.OKKO_FOOTBALL.page || channel == Channel.OKKO_PRIME.page
        outputs = LiveVideoOutput.order(tvCratePage != null, android.os.Process.is64Bit(), okko)
        playerView = createPlayerView()
        status = TvChrome.label(this, "Подключаемся к видеопотоку…", 20f).apply {
            val inset = TvChrome.dp(this@StreamPlaybackActivity, 16)
            setPadding(inset, inset, inset, inset)
            setBackgroundResource(R.drawable.bg_floating)
        }
        retry = TvChrome.action(this, "Повторить", primary = true).apply {
            visibility = View.GONE
            isFocusableInTouchMode = true
            setOnClickListener {
                automaticRecoveryUsed = false
                vpnPermissionRequested = false
                resumePlayback = true
                player?.playWhenReady = true
                if (tvCratePage != null) resolveTvCrate(fresh = true)
                else directMediaUrl?.let { play(it) }
            }
        }
        openPage = TvChrome.action(this, "Открыть страницу").apply {
            visibility = View.GONE
            setOnClickListener {
                sourcePage?.let { page ->
                    startActivity(Intent(this@StreamPlaybackActivity, BroadcastWebActivity::class.java)
                        .putExtra(BroadcastWebActivity.EXTRA_URL, page)
                        .putExtra(BroadcastWebActivity.EXTRA_FORCE_WEB, true))
                    finish()
                }
            }
        }
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(retry)
            if (sourcePage != null && sourcePage != directMediaUrl) {
                addView(openPage, LinearLayout.LayoutParams(-2, -2).apply {
                    marginStart = TvChrome.dp(this@StreamPlaybackActivity, 12)
                })
            }
        }
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(status)
            addView(actions, LinearLayout.LayoutParams(-2, -2).apply {
                topMargin = TvChrome.dp(this@StreamPlaybackActivity, 10)
            })
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(playerView, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            val inset = TvChrome.dp(this@StreamPlaybackActivity, 32)
            addView(controls, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
                topMargin = inset
                marginStart = inset
                marginEnd = inset
            })
        })
    }

    private fun createPlayerView(parent: FrameLayout? = null): PlayerView {
        val view = when (output) {
            LiveVideoOutput.SURFACE -> PlayerView(this)
            LiveVideoOutput.TEXTURE, LiveVideoOutput.HARDWARE_TEXTURE -> layoutInflater.inflate(R.layout.player_compatibility, parent, false) as PlayerView
            LiveVideoOutput.FFMPEG -> layoutInflater.inflate(R.layout.player_software, parent, false) as PlayerView
        }
        return view.apply {
            // The parent is already black. A stale Media3 shutter must not cover the live surface.
            if (tvCratePage != null) setShutterBackgroundColor(Color.TRANSPARENT)
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            controllerShowTimeoutMs = 3_000
            controllerAutoShow = false
            controllerHideOnTouch = true
            // Immediate hiding keeps Back and the three-second timeout deterministic on a TV remote.
            setControllerAnimationEnabled(false)
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            isFocusable = true
            isFocusableInTouchMode = true
            hideController()
        }
    }

    private fun switchOutput(stream: TvCrateStream) {
        val parent = playerView.parent as FrameLayout
        player?.let { resumePlayback = it.playWhenReady }
        releasePlayer()
        playerView.onPause()
        parent.removeView(playerView)
        outputIndex = (outputIndex + 1) % outputs.size
        playerView = createPlayerView(parent)
        parent.addView(playerView, 0, FrameLayout.LayoutParams(-1, -1))
        playerView.onResume()
        play(stream.mediaUrl, stream)
    }

    private fun openSitePlayer(stream: TvCrateStream) {
        val url = TvCrateResolver.tvPlayer(stream.playerUrl)
        if (url == null) {
            releasePlayer()
            showError(getString(R.string.stream_no_frame))
            return
        }
        main.removeCallbacks(refreshStream)
        releasePlayer()
        startActivity(Intent(this, BroadcastWebActivity::class.java)
            .putExtra(BroadcastWebActivity.EXTRA_URL, url)
            .putExtra(BroadcastWebActivity.EXTRA_TV_PLAYER, true))
        finish()
    }

    private fun samplePicture(consume: (IntArray) -> Unit) {
        val bitmap = Bitmap.createBitmap(16, 9, Bitmap.Config.ARGB_8888)
        fun complete(success: Boolean) {
            if (success) {
                val pixels = IntArray(16 * 9)
                bitmap.getPixels(pixels, 0, 16, 0, 0, 16, 9)
                consume(pixels)
            }
            bitmap.recycle()
        }
        try {
            when (val surface = playerView.videoSurfaceView) {
                is SurfaceView -> PixelCopy.request(surface, bitmap, { complete(it == PixelCopy.SUCCESS) }, main)
                is TextureView -> complete(surface.isAvailable && surface.getBitmap(bitmap) != null)
                else -> complete(false)
            }
        } catch (error: RuntimeException) {
            Log.w(TAG, "Video sample unavailable (${error.javaClass.simpleName})")
            complete(false)
        }
    }

    override fun onStart() {
        super.onStart()
        if (!::playerView.isInitialized) return
        active = true
        playerView.onResume()
        automaticRecoveryUsed = false
        if (tvCratePage != null) {
            FreeCastVpnService.observeRoute(routeChanged)
            resolveTvCrate(fresh = false)
        } else directMediaUrl?.let { play(it) }
    }

    override fun onResume() {
        super.onResume()
        if (!isFinishing) enterFullscreen()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) revealKeyCode = KeyEvent.KEYCODE_UNKNOWN
        if (hasFocus && !isFinishing) enterFullscreen()
    }

    private fun enterFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun resolveTvCrate(fresh: Boolean, silent: Boolean = false) {
        val page = tvCratePage ?: return
        if (!active || isFinishing || isDestroyed) return
        val requestGeneration = ++generation
        resolveJob?.cancel(true)
        main.removeCallbacks(refreshStream)
        val profile = VpnProfileStore.load(this)
        if (profile?.isPlaceholder == true) {
            if (!silent) showError(getString(R.string.vpn_subscription_no_servers))
            return
        }
        val useVpn = profile != null
        if (useVpn && !ensureVpnStarted(silent)) return
        if (!silent) {
            showLoading(if (useVpn && FreeCastVpnService.connectionState != FreeCastVpnService.State.CONNECTED) {
                "Подключаем VPN…"
            } else {
                "Получаем адрес трансляции TVCrate…"
            })
        }
        resolveJob = resolverExecutor.submit {
            val result = runCatching {
                if (useVpn) {
                    awaitVpn()
                    if (!silent) main.post {
                        if (active && !isFinishing && !isDestroyed && requestGeneration == generation) {
                            showLoading("Получаем адрес трансляции TVCrate…")
                        }
                    }
                }
                TvCrateResolver().resolve(page, fresh)
            }
            main.post {
                if (!active || isFinishing || isDestroyed || requestGeneration != generation) return@post
                resolveJob = null
                result.onSuccess { stream ->
                    play(stream.mediaUrl, stream)
                    scheduleRefresh(stream.expiresAtEpochSeconds)
                }.onFailure { error ->
                    val http = (error as? TvCrateHttpException)?.statusCode
                    Log.w(TAG, "TVCrate lookup failed (${error.javaClass.simpleName}, HTTP=$http, refresh=$silent)")
                    // A proactive refresh failure must not interrupt a still-valid running stream.
                    if (!silent || player == null || player?.playerError != null) {
                        showError(when (error) {
                            is VpnConnectionException -> "Не удалось подключить VPN. Повторите попытку или проверьте профиль в разделе VPN."
                            is TvCrateHttpException -> error.message.orEmpty()
                            is SocketTimeoutException, is UnknownHostException -> "Сервер TVCrate не ответил. Повторите попытку."
                            else -> "Не удалось получить трансляцию TVCrate. Повторите попытку или откройте страницу."
                        })
                    }
                }
            }
        }
    }

    private fun ensureVpnStarted(silent: Boolean): Boolean {
        val permission = VpnService.prepare(this)
        if (permission == null) {
            FreeCastVpnService.connect(this)
            return true
        }
        if (silent || vpnPermissionPending) return false
        if (vpnPermissionRequested) {
            showError("Для TVCrate разрешите подключение VPN. Нажмите «Повторить».")
            return false
        }
        vpnPermissionRequested = true
        vpnPermissionPending = true
        showLoading("Подтвердите подключение VPN…")
        try {
            startActivityForResult(permission, VPN_PERMISSION_REQUEST)
        } catch (_: ActivityNotFoundException) {
            vpnPermissionPending = false
            showError("Android не открыл запрос на подключение VPN. Проверьте настройки VPN.")
        }
        return false
    }

    @Deprecated("Android VPN consent uses startActivityForResult")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != VPN_PERMISSION_REQUEST) return
        vpnPermissionPending = false
        if (active) resolveTvCrate(fresh = false)
    }

    private fun awaitVpn() {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        val waiting = setOf(FreeCastVpnService.State.CONNECTING, FreeCastVpnService.State.STOPPING)
        while (FreeCastVpnService.connectionState in waiting &&
            SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(100)
        }
        if (FreeCastVpnService.connectionState != FreeCastVpnService.State.CONNECTED) throw VpnConnectionException()
    }

    private class VpnConnectionException : Exception()

    private fun play(url: String, stream: TvCrateStream? = null) {
        if (!active || isFinishing || isDestroyed) return
        player?.let { resumePlayback = it.playWhenReady }
        releasePlayer()
        currentStream = stream
        Log.i(TAG, "Starting video (output=$output)")
        showLoading(when (output) {
            LiveVideoOutput.FFMPEG -> getString(R.string.stream_software)
            LiveVideoOutput.TEXTURE -> getString(R.string.stream_compatibility)
            LiveVideoOutput.SURFACE, LiveVideoOutput.HARDWARE_TEXTURE -> "Подключаемся к видеопотоку…"
        })
        val http = DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(15_000)
        if (stream != null) {
            http.setUserAgent(TvCrateResolver.USER_AGENT)
                .setDefaultRequestProperties(stream.requestHeaders)
        }
        val factory = if (output == LiveVideoOutput.FFMPEG) SoftwareVideoRenderers(this) else DefaultRenderersFactory(this)
        val renderers = factory.setEnableDecoderFallback(true)
        if (output == LiveVideoOutput.TEXTURE) {
            renderers.setMediaCodecSelector { mime, secure, tunneling ->
                val codecs = MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling)
                if (MimeTypes.isVideo(mime)) codecs.sortedByDescending { it.softwareOnly } else codecs
            }
        }
        val next = ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(http))
            .build()
        if (stream != null) {
            // TV firmware can report a 720p UI even when the video layer supports Full HD.
            next.trackSelectionParameters = next.trackSelectionParameters.buildUpon()
                .clearViewportSizeConstraints().setMaxVideoSize(1920, 1080).build()
        }
        if (output == LiveVideoOutput.FFMPEG) {
            fun applyQuality() {
                val height = softwareQuality.height
                next.trackSelectionParameters = next.trackSelectionParameters.buildUpon()
                    .setMaxVideoSize(height * 16 / 9, height).build()
            }
            applyQuality()
            next.addAnalyticsListener(object : AnalyticsListener {
                override fun onDroppedVideoFrames(
                    eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long,
                ) {
                    if (player !== next || !next.isPlaying) return
                    if (softwareQuality.dropped(droppedFrames, elapsedMs)) {
                        Log.i(TAG, "Reducing software video limit to ${softwareQuality.height}p")
                        applyQuality()
                    }
                }
            })
        }
        player = next
        playerView.player = next
        playerView.useController = true
        val start = LiveVideoStart(lastOutput)
        if (stream != null) {
            pictureSample = Runnable {
                if (player === next && active && next.isPlaying) {
                    samplePicture { pixels ->
                        if (player === next && next.isPlaying) start.sample(pixels)
                    }
                }
            }
            frameTimeout = Runnable {
                if (player !== next || !active || isFinishing || isDestroyed) return@Runnable
                val action = start.timeout(next.isPlaying)
                val selected = next.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
                clearFrameTimeout()
                Log.i(TAG, "Video startup (video=$selected, action=$action)")
                when (action) {
                    LiveVideoStart.Action.NONE -> Unit
                    LiveVideoStart.Action.SWITCH_OUTPUT -> switchOutput(stream)
                    LiveVideoStart.Action.SITE_PLAYER -> openSitePlayer(stream)
                }
            }
        }
        next.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (player !== next || !active) return
                pictureSample?.let { sample ->
                    main.removeCallbacks(sample)
                    if (isPlaying) {
                        for (delay in 2_000L..6_000L step 2_000L) main.postDelayed(sample, delay)
                    }
                }
                frameTimeout?.let {
                    main.removeCallbacks(it)
                    if (isPlaying) main.postDelayed(it, 8_000)
                }
            }

            override fun onRenderedFirstFrame() {
                if (player !== next || !active) return
                start.rendered()
                Log.i(TAG, "First frame (output=$output, height=${next.videoSize.height})")
                status.visibility = View.GONE
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (player === next) updateKeepScreenOn()
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (player === next) updateKeepScreenOn()
            }

            override fun onPlayerError(error: PlaybackException) {
                if (player !== next || !active || isFinishing || isDestroyed) return
                Log.w(TAG, "Playback failed (${error.errorCodeName})")
                updateKeepScreenOn()
                clearFrameTimeout()
                if (stream != null && error.errorCode in
                    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED..PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED) {
                    if (lastOutput) openSitePlayer(stream) else switchOutput(stream)
                } else if (tvCratePage != null && !automaticRecoveryUsed && isExpiredResponse(error)) {
                    // One automatic recovery per playback attempt, so unavailable sources cannot loop.
                    automaticRecoveryUsed = true
                    resolveTvCrate(fresh = true)
                } else {
                    showError("Поток недоступен на ТВ (${error.errorCodeName}).")
                }
            }
        })
        val media = MediaItem.Builder().setUri(url).apply {
            if (stream != null || url.substringBefore('?').endsWith(".m3u8", true)) {
                setMimeType(MimeTypes.APPLICATION_M3U8)
            }
        }.build()
        if (stream != null) {
            // Derive tracks from media segments even if the playlist has incomplete codec metadata.
            next.setMediaSource(HlsMediaSource.Factory(http).setAllowChunklessPreparation(false)
                .createMediaSource(media))
        } else next.setMediaItem(media)
        if (stream == null && resumePosition > 0L) next.seekTo(resumePosition)
        next.prepare()
        next.playWhenReady = resumePlayback
        updateKeepScreenOn()
        playerView.hideController()
        playerView.requestFocus()
    }

    private fun scheduleRefresh(expiresAtEpochSeconds: Long?) {
        main.removeCallbacks(refreshStream)
        val expires = expiresAtEpochSeconds ?: return
        val secondsRemaining = expires - System.currentTimeMillis() / 1_000
        // An already-expiring response falls back to bounded HTTP-error recovery, not a hot timer loop.
        if (secondsRemaining <= 60) return
        val delayMillis = (secondsRemaining - 60).coerceIn(30L, 6L * 60 * 60) * 1_000
        main.postDelayed(refreshStream, delayMillis)
    }

    private fun showLoading(message: String) {
        status.text = message
        status.visibility = View.VISIBLE
        retry.visibility = View.GONE
        openPage.visibility = View.GONE
    }

    private fun showError(message: String) {
        main.removeCallbacks(refreshStream)
        playerView.hideController()
        status.text = message
        status.visibility = View.VISIBLE
        retry.visibility = View.VISIBLE
        if (sourcePage != null && sourcePage != directMediaUrl) openPage.visibility = View.VISIBLE
        retry.requestFocus()
    }

    private fun isExpiredResponse(error: PlaybackException): Boolean =
        generateSequence(error as Throwable) { it.cause }.take(8)
            .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
            .any { it.responseCode == 403 || it.responseCode == 410 }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Let Activity deliver Back to onBackPressed, rather than to a focused player control.
        if (event.keyCode == KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(event)
        if (!::playerView.isInitialized) return super.dispatchKeyEvent(event)
        if (revealKeyCode != KeyEvent.KEYCODE_UNKNOWN && event.keyCode == revealKeyCode) {
            if (event.action == KeyEvent.ACTION_UP) revealKeyCode = KeyEvent.KEYCODE_UNKNOWN
            return true
        }
        if (retry.visibility == View.VISIBLE || openPage.visibility == View.VISIBLE) {
            return super.dispatchKeyEvent(event)
        }
        if (player == null) return super.dispatchKeyEvent(event)
        if ((event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) &&
            event.action == KeyEvent.ACTION_DOWN &&
            !playerView.isControllerFullyVisible) {
            currentStream?.let {
                revealKeyCode = event.keyCode
                if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) openSitePlayer(it) else switchOutput(it)
                return true
            }
        }
        val select = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER
        if (select && event.action == KeyEvent.ACTION_DOWN && !playerView.isControllerFullyVisible) {
            // First OK reveals controls; consume its key-up too, so it cannot also pause the video.
            revealKeyCode = event.keyCode
            playerView.showController()
            return true
        }
        // Media keys and subsequent OK presses retain Media3's normal remote behaviour.
        return playerView.dispatchKeyEvent(event) || super.dispatchKeyEvent(event)
    }

    @Deprecated("Back hides playback controls before leaving this screen.")
    override fun onBackPressed() {
        if (::playerView.isInitialized && playerView.isControllerFullyVisible) {
            playerView.hideController()
            playerView.requestFocus()
        } else {
            super.onBackPressed()
        }
    }

    private fun updateKeepScreenOn() {
        if (!::playerView.isInitialized) return
        val current = player
        playerView.keepScreenOn = active && current != null && current.playWhenReady &&
            current.playerError == null &&
            (current.playbackState == Player.STATE_READY || current.playbackState == Player.STATE_BUFFERING)
    }

    override fun onStop() {
        FreeCastVpnService.forgetRoute(routeChanged)
        active = false
        revealKeyCode = KeyEvent.KEYCODE_UNKNOWN
        ++generation
        resolveJob?.cancel(true)
        resolveJob = null
        main.removeCallbacks(refreshStream)
        player?.let {
            resumePlayback = it.playWhenReady
            resumePosition = it.currentPosition
        }
        releasePlayer()
        if (::playerView.isInitialized) playerView.onPause()
        super.onStop()
    }

    override fun onDestroy() {
        active = false
        ++generation
        resolveJob?.cancel(true)
        resolverExecutor.shutdownNow()
        main.removeCallbacksAndMessages(null)
        releasePlayer()
        super.onDestroy()
    }

    private fun clearFrameTimeout() {
        frameTimeout?.let { main.removeCallbacks(it) }
        frameTimeout = null
        pictureSample?.let { main.removeCallbacks(it) }
        pictureSample = null
    }

    private fun releasePlayer() {
        clearFrameTimeout()
        currentStream = null
        val previous = player
        player = null
        if (::playerView.isInitialized) {
            // Media3 would otherwise reveal its controller indefinitely without a player.
            playerView.useController = false
            playerView.player = null
            playerView.keepScreenOn = false
        }
        previous?.release()
    }

    companion object {
        private const val TAG = "StreamPlaybackActivity"
        private const val VPN_PERMISSION_REQUEST = 815
        const val EXTRA_MEDIA_URL = "com.airtv.receiver.MEDIA_URL"
        const val EXTRA_SOURCE_PAGE = "com.airtv.receiver.SOURCE_PAGE"
    }
}
