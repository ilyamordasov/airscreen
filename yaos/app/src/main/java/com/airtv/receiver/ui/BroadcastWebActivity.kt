package com.airtv.receiver.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.airtv.receiver.R
import com.airtv.receiver.link.MediaCandidate
import com.airtv.receiver.link.LordFilm
import com.airtv.receiver.link.KinoPub
import com.airtv.receiver.link.SharedPage
import com.airtv.receiver.link.TvCrateResolver
import com.airtv.receiver.vpn.FreeCastVpnService
import org.json.JSONTokener
import kotlin.math.roundToInt

/** Finds a public stream, with an in-app page and remote pointer as fallback. */
class BroadcastWebActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var root: FrameLayout
    private lateinit var cover: View
    private lateinit var toolbar: LinearLayout
    private lateinit var pointer: TextView
    private lateinit var pointerButton: Button
    private val main = Handler(Looper.getMainLooper())
    private var fullScreenView: View? = null
    private var fullScreenCallback: WebChromeClient.CustomViewCallback? = null
    private var previousSystemUi = 0
    private var pageUrl = ""
    private val routeChanged: () -> Unit = {
        if (tvPlayer && !isFinishing && !isDestroyed) web.reload()
    }
    private var tvPlayer = false
    private var seriesPlayer = false
    private var preparingSeries = false
    private var reportedHeight = 0
    private val retryId = java.util.UUID.randomUUID().toString()
    private val playerControls = object : Runnable {
        override fun run() {
            if (!seriesPlayer || isFinishing || isDestroyed) return
            web.evaluateJavascript(SERIES_CONTROLS.replace("RETRY_ID", retryId)) { value ->
                val height = value.toIntOrNull() ?: return@evaluateJavascript
                if (height == -3) android.util.Log.w("LordFilm", "Decode failure, retrying at 720p")
                if (height > 0 && reportedHeight != height) {
                    reportedHeight = height
                    android.util.Log.i("LordFilm", "Decoded video height: $height")
                }
            }
            main.postDelayed(this, 1_000)
        }
    }
    private var discovering = false
    private var launched = false
    private var pointerMode = false
    private var pointerX = 0f
    private var pointerY = 0f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pageUrl = intent.getStringExtra(EXTRA_URL)?.let(SharedPage::parse) ?: run { finish(); return }
        val referer = intent.getStringExtra(EXTRA_LORD_REFERER)
        seriesPlayer = referer != null && (LordFilm.isEpisode(pageUrl) || (KinoPub.accepts(referer) && KinoPub.playable(pageUrl)))
        tvPlayer = seriesPlayer || intent.getBooleanExtra(EXTRA_TV_PLAYER, false) && TvCrateResolver.tvPlayer(pageUrl) == pageUrl
        if (!tvPlayer && !intent.getBooleanExtra(EXTRA_FORCE_WEB, false) && TvCrateResolver.supports(pageUrl)) {
            startActivity(Intent(this, StreamPlaybackActivity::class.java)
                .putExtra(StreamPlaybackActivity.EXTRA_SOURCE_PAGE, pageUrl))
            finish()
            return
        }
        discovering = !tvPlayer && intent.getBooleanExtra(EXTRA_DISCOVER_MEDIA, false)
        if (discovering) {
            MediaCandidate.parse(pageUrl)?.let { openStream(it); return }
        }
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    if (!preparingSeries || isDestroyed || isFinishing) return
                    preparingSeries = false
                    view.loadUrl(pageUrl, mapOf("Referer" to requireNotNull(referer)))
                }

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                    tvPlayer && request.isForMainFrame && request.url.toString() != pageUrl

                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): android.webkit.WebResourceResponse? {
                    if (seriesPlayer && !request.isForMainFrame && request.url.host == "vuegenesisvue.com" &&
                        request.url.path == "/load-xml/") {
                        android.util.Log.i("SeriesPlayer", "Returning empty VAST playlist")
                        return android.webkit.WebResourceResponse(
                            "application/xml", "UTF-8", 200, "OK",
                            mapOf("Access-Control-Allow-Origin" to "https://${Uri.parse(pageUrl).host}",
                                "Access-Control-Allow-Credentials" to "true", "Cache-Control" to "no-store"),
                            """<VAST version="3.0"></VAST>""".byteInputStream()
                        )
                    }
                    if (discovering) MediaCandidate.parse(request.url.toString())?.let { candidate ->
                        main.post { if (!launched && discovering) openStream(candidate) }
                    }
                    return null
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                    if (fullScreenView != null) { callback.onCustomViewHidden(); return }
                    previousSystemUi = window.decorView.systemUiVisibility
                    fullScreenView = view
                    fullScreenCallback = callback
                    web.visibility = View.GONE
                    root.addView(view, FrameLayout.LayoutParams(-1, -1))
                    toolbar.bringToFront()
                    pointer.bringToFront()
                    window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                }
                override fun onHideCustomView() { hideFullScreenVideo() }
            }
        }
        root.addView(web, FrameLayout.LayoutParams(-1, -1))
        cover = View(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = if (discovering) View.VISIBLE else View.GONE
        }
        root.addView(cover, FrameLayout.LayoutParams(-1, -1))
        toolbar = LinearLayout(this).apply {
            setBackgroundResource(R.drawable.bg_floating)
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val status = TvChrome.label(this, if (discovering) "Ищем видеопоток…" else "Страница на ТВ", 19f)
        toolbar.addView(status, LinearLayout.LayoutParams(0, -2, 1f))
        val showPage = TvChrome.action(this, "Открыть страницу", primary = true).apply {
            visibility = if (discovering) View.VISIBLE else View.GONE
            setOnClickListener {
                discovering = false
                cover.visibility = View.GONE
                visibility = View.GONE
                status.text = "Страница на ТВ"
                pointerButton.visibility = View.VISIBLE
                pointerButton.requestFocus()
            }
        }
        toolbar.addView(showPage)
        pointerButton = TvChrome.action(this, "Указатель").apply {
            visibility = if (discovering) View.GONE else View.VISIBLE
            setOnClickListener { setPointerMode(!pointerMode) }
        }
        toolbar.addView(pointerButton)
        root.addView(toolbar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        pointer = TextView(this).apply {
            text = "◎"
            textSize = 34f
            setTextColor(Color.WHITE)
            setBackgroundResource(R.drawable.bg_floating)
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        root.addView(pointer, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.LEFT))
        setContentView(root)
        if (seriesPlayer) {
            // Venom reads the origin's saved quality synchronously when it builds the source.
            preparingSeries = true
            web.loadDataWithBaseURL(pageUrl, """<script>localStorage.setItem('player.quality','1080')</script>""",
                "text/html", "UTF-8", null)
        }
        else web.loadUrl(pageUrl)
        if (tvPlayer) {
            toolbar.visibility = View.GONE
            web.keepScreenOn = true
            web.requestFocus()
        } else if (discovering) {
            showPage.requestFocus()
            main.postDelayed(object : Runnable {
                override fun run() {
                    if (!discovering || launched || isDestroyed) return
                    web.evaluateJavascript(VIDEO_URL_JS) { result ->
                        val value = runCatching { JSONTokener(result).nextValue() as? String }.getOrNull()
                        value?.let(MediaCandidate::parse)?.let(::openStream)
                    }
                    main.postDelayed(this, 1_500)
                }
            }, 1_500)
            main.postDelayed({ if (discovering && !launched) status.text = "Поток не найден. Можно открыть страницу." }, 12_000)
        } else pointerButton.requestFocus()
    }

    private fun openStream(url: String) {
        if (launched || isFinishing || isDestroyed) return
        launched = true
        startActivity(Intent(this, StreamPlaybackActivity::class.java)
            .putExtra(StreamPlaybackActivity.EXTRA_MEDIA_URL, url)
            .putExtra(StreamPlaybackActivity.EXTRA_SOURCE_PAGE, pageUrl))
        finish()
    }

    private fun setPointerMode(enabled: Boolean) {
        pointerMode = enabled
        pointerButton.text = if (enabled) "Указатель: вкл. · Back — выход" else "Указатель"
        pointer.visibility = if (enabled) View.VISIBLE else View.GONE
        if (enabled) {
            pointerX = root.width / 2f
            pointerY = root.height / 2f
            movePointer(0f, 0f)
        } else pointerButton.requestFocus()
    }

    private fun movePointer(dx: Float, dy: Float) {
        pointerX = (pointerX + dx).coerceIn(0f, root.width.toFloat())
        pointerY = (pointerY + dy).coerceIn(0f, root.height.toFloat())
        pointer.x = pointerX - pointer.width / 2f
        pointer.y = pointerY - pointer.height / 2f
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (tvPlayer) {
            val command = when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ->
                    "if (v.paused) v.play(); else v.pause();"
                KeyEvent.KEYCODE_DPAD_LEFT -> if (seriesPlayer) "v.currentTime=Math.max(0,v.currentTime-10);" else return super.dispatchKeyEvent(event)
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (seriesPlayer) "v.currentTime+=10;" else return super.dispatchKeyEvent(event)
                KeyEvent.KEYCODE_MEDIA_PLAY -> "v.play();"
                KeyEvent.KEYCODE_MEDIA_PAUSE -> "v.pause();"
                else -> return super.dispatchKeyEvent(event)
            }
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                web.evaluateJavascript("""
                    (function() {
                        if (window.freecastRetry && window.freecastRetry()) return;
                        var error = document.getElementById('error');
                        var retry = document.getElementById('err-retry');
                        if (error && error.offsetHeight && retry) { retry.click(); return; }
                        var v = document.querySelector('video');
                        if (v) { $command }
                    })()
                """.trimIndent(), null)
            }
            return true
        }
        if (!pointerMode) return super.dispatchKeyEvent(event)
        val handled = event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)
        if (!handled) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN) {
            val step = dp(38).toFloat()
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> movePointer(-step, 0f)
                KeyEvent.KEYCODE_DPAD_RIGHT -> movePointer(step, 0f)
                KeyEvent.KEYCODE_DPAD_UP -> movePointer(0f, -step)
                KeyEvent.KEYCODE_DPAD_DOWN -> movePointer(0f, step)
                else -> tapPointer()
            }
        }
        return true
    }

    private fun tapPointer() {
        val target = fullScreenView ?: web
        val downTime = android.os.SystemClock.uptimeMillis()
        val targetLocation = IntArray(2).also { target.getLocationOnScreen(it) }
        val rootLocation = IntArray(2).also { root.getLocationOnScreen(it) }
        val x = pointerX + rootLocation[0] - targetLocation[0]
        val y = pointerY + rootLocation[1] - targetLocation[1]
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(downTime, android.os.SystemClock.uptimeMillis(), action, x, y, 0)
            target.dispatchTouchEvent(event)
            event.recycle()
        }
    }

    @Deprecated("Back navigation is handled by the embedded provider page.")
    override fun onBackPressed() {
        when {
            pointerMode -> setPointerMode(false)
            fullScreenView != null -> hideFullScreenVideo()
            seriesPlayer -> finish()
            ::web.isInitialized && web.canGoBack() -> web.goBack()
            else -> super.onBackPressed()
        }
    }

    override fun onStop() {
        main.removeCallbacks(playerControls)
        FreeCastVpnService.forgetRoute(routeChanged)
        if (tvPlayer) {
            web.evaluateJavascript("var videoElement = document.querySelector('video'); if (videoElement) videoElement.pause()", null)
            web.onPause()
        }
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        if (tvPlayer) {
            web.onResume()
            if (seriesPlayer) main.post(playerControls)
            FreeCastVpnService.observeRoute(routeChanged)
        }
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        if (::web.isInitialized) {
            hideFullScreenVideo()
            web.destroy()
        }
        super.onDestroy()
    }

    private fun hideFullScreenVideo() {
        val view = fullScreenView ?: return
        fullScreenView = null
        root.removeView(view)
        web.visibility = View.VISIBLE
        window.decorView.systemUiVisibility = previousSystemUi
        fullScreenCallback?.onCustomViewHidden()
        fullScreenCallback = null
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    companion object {
        const val EXTRA_LORD_REFERER = "lord_referer"
        private const val SERIES_CONTROLS = """
            (function() {
                const videos = Array.from(document.querySelectorAll('video'));
                const video = videos.find(v => v.duration > 300 && isFinite(v.duration)) || videos[0];
                const key = 'fc.retry.RETRY_ID';
                const retry = JSON.parse(sessionStorage.getItem(key) || 'null');
                const failed = videos.some(v => v.error && v.error.code === 3) ||
                    (document.body && document.body.innerText.includes('PIPELINE_ERROR_DECODE'));
                const content = video && video.duration > 300 && isFinite(video.duration);
                if (content && window.fcPosition && Math.abs(video.duration - window.fcPosition.duration) >= 5)
                    window.fcPosition = null;
                if (content && video.currentTime > 0 && !video.seeking && !failed) {
                    window.fcPosition = {time: video.currentTime, duration: video.duration};
                }
                window.freecastRetry = function() {
                    if (!failed || window.fcReloading) return false;
                    const position = content && video.currentTime > 0 ?
                        {time: video.currentTime, duration: video.duration} : window.fcPosition || retry || {};
                    position.resumed = false;
                    sessionStorage.setItem(key, JSON.stringify(position));
                    localStorage.setItem('player.quality', '720');
                    window.fcReloading = true;
                    location.reload();
                    return true;
                };
                if (failed && !retry && window.freecastRetry()) return -3;
                if (failed) {
                    if (document.body && !document.getElementById('fc-retry')) {
                        const hint = document.createElement('div');
                        hint.id = 'fc-retry';
                        hint.textContent = 'OK — повторить в 720p';
                        hint.style.cssText = 'position:fixed;bottom:12%;left:30%;width:40%;text-align:center;background:#171721;color:white;padding:12px;z-index:2147483647;font-size:20px';
                        document.body.appendChild(hint);
                    }
                    return 0;
                }
                const hint = document.getElementById('fc-retry');
                if (hint) hint.remove();
                if (retry && retry.time && !retry.resumed && content && video.readyState >= 2 &&
                    Math.abs(video.duration - retry.duration) < 5 && !video.seeking) {
                    video.currentTime = Math.max(0, retry.time - 3);
                    retry.resumed = true;
                    sessionStorage.setItem(key, JSON.stringify(retry));
                    video.play().catch(function(){});
                }
                if (video && !window.freecastStarted) {
                    window.freecastStarted = true;
                    video.play().catch(function(){});
                }
                const skip = Array.from(document.querySelectorAll('button,[role=button],.vast-skip-button,.videoAdUiSkipButton')).find(function(b) {
                    const text = (b.innerText || b.getAttribute('aria-label') || '').trim().toLowerCase();
                    return ['пропустить рекламу','пропустить','skip ad','skip ads'].includes(text) &&
                        !b.disabled && b.getAttribute('aria-disabled') !== 'true' && !b.closest('a') &&
                        b.offsetWidth && b.offsetHeight && getComputedStyle(b).visibility === 'visible';
                });
                if (skip) skip.click();
                return video ? video.videoHeight : 0;
            })();
        """
        const val EXTRA_URL = "broadcast_url"
        const val EXTRA_DISCOVER_MEDIA = "discover_media"
        const val EXTRA_TV_PLAYER = "tvcrate_player"
        /** Explicit user fallback must not route straight back into the native resolver. */
        const val EXTRA_FORCE_WEB = "force_web_page"
        private const val VIDEO_URL_JS = """(function(){for(const v of document.querySelectorAll('video,source')){const u=v.currentSrc||v.src;if(u&&u.startsWith('https://'))return u}return ''})()"""
    }
}
