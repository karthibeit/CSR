package com.myl

import android.app.Activity
import android.app.Dialog
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean

// Browser-view stream capture for MyList, for pasted links that
// are neither direct files nor a host with an extractor: pages
// like the vcdnlare player (verified 2026-11-29) sit behind a
// Cloudflare check and build their stream with JavaScript, so a
// plain fetch only sees the check page. This opens the page in
// a visible browser view (the session dialog pattern from
// MylGf), lets the check solve itself and the page's own player
// load, and captures the playlist or file address the player
// requests. The captured address is emitted together with the
// browser session's cookies and the page as referer. Note: the
// check tends to refuse VPN addresses, so this route may need
// the TV's VPN off (the same limit as the 4KHUB plugin).
object MylPlay {

    data class Capture(
        val url: String,
        val isHls: Boolean,
        val cookie: String,
        val isDash: Boolean = false
    )

    // One JavaScript probe of the loaded page: where it is,
    // what it calls itself, whether a video element exists yet
    // and what text it shows. This is what the diag lines report
    // when a page will not hand over a stream.
    private data class Probe(
        val url: String,
        val title: String,
        val hasVideo: Boolean,
        val videoSrc: String,
        val readyState: String,
        val text: String
    )

    private val sessionMutex = Mutex()
    private val sessionCancelled = AtomicBoolean(false)

    private var sessionDialog: Dialog? = null
    private var sessionWebView: WebView? = null
    private var sessionStatus: TextView? = null

    @Volatile
    private var capturedHls: String? = null

    @Volatile
    private var capturedFile: String? = null

    @Volatile
    private var capturedDash: String? = null

    @Volatile
    private var pageSettledAt = 0L

    @Volatile
    private var probeRaw: String? = null

    @Volatile
    private var lastPageError: String? = null

    private fun hostOf(url: String): String =
        runCatching { URI(url).host }.getOrNull() ?: url

    private fun currentActivity(): Activity? {
        return try {
            val thread = Class.forName("android.app.ActivityThread")
                .getMethod("currentActivityThread").invoke(null)
                ?: return null
            val field = thread.javaClass.getDeclaredField("mActivities")
            field.isAccessible = true
            val activities = field.get(thread) as? Map<*, *> ?: return null
            for (record in activities.values) {
                if (record == null) continue
                val pausedField = record.javaClass
                    .getDeclaredField("paused")
                pausedField.isAccessible = true
                if (pausedField.getBoolean(record)) continue
                val activityField =
                    record.javaClass.getDeclaredField("activity")
                activityField.isAccessible = true
                (activityField.get(record) as? Activity)?.let { return it }
            }
            null
        } catch (e: Exception) {
            null
        }
    }

    private fun cookiesFor(url: String): String =
        try {
            CookieManager.getInstance().getCookie(url) ?: ""
        } catch (e: Exception) {
            ""
        }

    private fun noteRequest(url: String?) {
        if (url == null) return
        val low = url.lowercase()
        val path = low.substringBefore('?')
        if (path.endsWith(".m3u8") || low.contains(".m3u8?")) {
            if (capturedHls == null) capturedHls = url
        } else if (path.endsWith(".mpd") || low.contains(".mpd?")) {
            if (capturedDash == null) capturedDash = url
        } else if (path.endsWith(".mp4") || path.endsWith(".mkv")) {
            if (capturedFile == null) capturedFile = url
        }
    }

    private val PROBE_JS = """
        (function(){try{
        var v=document.querySelector('video');
        var tx='';
        try{tx=(document.body&&document.body.innerText||'')
            .replace(/\s+/g,' ').slice(0,90)}catch(e){}
        var f=[location.href,document.title||'',v?'1':'0',
            v?(v.currentSrc||v.src||''):'',
            v?(''+v.readyState):'',tx];
        return f.map(function(x){
            return encodeURIComponent(x)}).join('|');
        }catch(e){return ''}})()
    """.trimIndent()

    private val PLAY_JS = """
        (function(){try{
        var v=document.querySelector('video');
        if(v){var p=v.play();
            if(p&&p.catch){p.catch(function(){})}}
        var sels=['.jw-icon-display','.vjs-big-play-button',
            '.play_button','.play-button','#play',
            '[class*="big-play"]'];
        for(var i=0;i<sels.length;i++){
            var b=document.querySelector(sels[i]);
            if(b){b.click();break}}
        return 'ok'}catch(e){return 'err'}})()
    """.trimIndent()

    private fun parseProbe(raw: String?): Probe? {
        if (raw.isNullOrBlank()) return null
        val unq = raw.trim().removeSurrounding("\"")
        if (unq.isBlank() || unq == "null") return null
        val parts = unq.split("|")
        if (parts.size < 6) return null
        fun dec(s: String): String =
            try {
                java.net.URLDecoder.decode(s, "UTF-8")
            } catch (e: Exception) {
                s
            }
        return Probe(
            dec(parts[0]), dec(parts[1]), parts[2] == "1",
            dec(parts[3]), parts[4], dec(parts[5])
        )
    }

    // Open the page in the session browser view and capture the
    // stream its player requests. Null on timeout or cancel;
    // stage notes are appended to diag.
    suspend fun capture(
        pageUrl: String,
        diag: MutableList<String>,
        timeoutMs: Long = 100_000L
    ): Capture? = sessionMutex.withLock {
        if (!ensureSession()) {
            diag.add("play: no activity for the browser view")
            return null
        }
        val wv = sessionWebView ?: return null
        sessionCancelled.set(false)
        capturedHls = null
        capturedFile = null
        capturedDash = null
        pageSettledAt = 0L
        probeRaw = null
        lastPageError = null
        setStatus("Opening the page — checks on it solve themselves…")
        withContext(Dispatchers.Main) {
            runCatching { wv.loadUrl(pageUrl) }
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        var taps = 0
        var lastTap = 0L
        var plays = 0
        var lastPlay = 0L
        var lastProbeAt = 0L
        var lastProbeSig = ""
        var lastErr = ""
        while (System.currentTimeMillis() < deadline) {
            if (sessionCancelled.get()) {
                diag.add("play: cancelled")
                return null
            }
            delay(1000)
            capturedHls?.let { hls ->
                diag.add("play: captured playlist from " + hostOf(hls))
                return Capture(
                    hls, true,
                    cookiesFor(hls).ifBlank { cookiesFor(pageUrl) }
                )
            }
            capturedDash?.let { dash ->
                diag.add("play: captured DASH from " + hostOf(dash))
                return Capture(
                    dash, false,
                    cookiesFor(dash).ifBlank { cookiesFor(pageUrl) },
                    isDash = true
                )
            }
            lastPageError?.let { err ->
                if (err != lastErr) {
                    lastErr = err
                    diag.add("play: page error — $err")
                }
            }
            val now = System.currentTimeMillis()
            if (now - lastProbeAt > 5000) {
                lastProbeAt = now
                withContext(Dispatchers.Main) {
                    runCatching {
                        wv.evaluateJavascript(PROBE_JS) { value ->
                            probeRaw = value
                        }
                    }
                }
            }
            val probe = parseProbe(probeRaw)
            if (probe != null) {
                val sig = probe.url + "|" + probe.title + "|" +
                    probe.hasVideo + "|" + probe.videoSrc + "|" +
                    probe.text
                if (sig != lastProbeSig) {
                    lastProbeSig = sig
                    diag.add(
                        "play: probe — at " + hostOf(probe.url) +
                            ", title \"" + probe.title.take(40) +
                            "\", video " +
                            (if (probe.hasVideo) {
                                "yes (state " + probe.readyState + ")"
                            } else {
                                "none yet"
                            }) +
                            (if (probe.text.isNotBlank()) {
                                ", page says: " + probe.text
                            } else {
                                ""
                            })
                    )
                    setStatus(
                        "Page: " +
                            (probe.title.ifBlank { hostOf(probe.url) }) +
                            " — " +
                            (if (probe.hasVideo) {
                                "player found, waiting for its stream…"
                            } else {
                                "no player yet, still waiting…"
                            })
                    )
                }
                if (probe.hasVideo &&
                    now - lastPlay > 12000 && plays < 5
                ) {
                    // A player is on the page but has not asked
                    // for a stream: press play from inside the
                    // page, which reaches buttons a tap cannot.
                    lastPlay = now
                    plays++
                    withContext(Dispatchers.Main) {
                        runCatching {
                            wv.evaluateJavascript(PLAY_JS, null)
                        }
                    }
                    diag.add("play: pressed play in the page ($plays)")
                }
            }
            val settled = pageSettledAt
            if (settled > 0L &&
                System.currentTimeMillis() - settled > 6000 &&
                System.currentTimeMillis() - lastTap > 15000 &&
                taps < 3
            ) {
                // Some players wait for a tap before they fetch
                // the stream; tap the middle of the view.
                lastTap = System.currentTimeMillis()
                taps++
                withContext(Dispatchers.Main) {
                    runCatching { tapCenter(wv) }
                }
                setStatus(
                    "Page loaded — tapped the player to start it " +
                        "(tap $taps). Waiting for the stream…"
                )
                diag.add("play: auto-tap $taps")
            }
        }
        capturedFile?.let { file ->
            diag.add("play: captured file from " + hostOf(file))
            return Capture(
                file, false,
                cookiesFor(file).ifBlank { cookiesFor(pageUrl) }
            )
        }
        diag.add(
            "play: no stream captured — the page check may have " +
                "failed (VPN addresses are often refused)"
        )
        null
    }

    private fun tapCenter(wv: WebView) {
        if (wv.width <= 0 || wv.height <= 0) return
        val x = wv.width / 2f
        val y = wv.height / 2f
        val downTime = android.os.SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(
            downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0
        )
        down.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN)
        wv.dispatchTouchEvent(down)
        val up = MotionEvent.obtain(
            downTime, downTime + 90, MotionEvent.ACTION_UP, x, y, 0
        )
        up.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN)
        wv.postDelayed({
            wv.dispatchTouchEvent(up)
            up.recycle()
        }, 90)
        down.recycle()
    }

    // Build (once) the shared session dialog + WebView.
    private suspend fun ensureSession(): Boolean {
        if (sessionWebView != null && sessionDialog?.isShowing == true) {
            return true
        }
        val activity = currentActivity() ?: return false
        return try {
            withContext(Dispatchers.Main) {
                fun dp(v: Int): Int =
                    (v * activity.resources.displayMetrics.density).toInt()
                val container = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(20), dp(16), dp(20), dp(16))
                }
                val title = TextView(activity).apply {
                    text = "MyList — stream page"
                    textSize = 17f
                }
                val wv = WebView(activity).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    settings.mixedContentMode =
                        WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    // Page checks keep their pass cookies on
                    // their own domains; without third-party
                    // cookies the check can never complete.
                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance()
                        .setAcceptThirdPartyCookies(this, true)
                    setDownloadListener { url, _, _, _, _ ->
                        noteRequest(url)
                    }
                    isFocusable = true
                    isFocusableInTouchMode = true
                }
                var cursorX = -1f
                var cursorY = -1f
                val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG)
                val pointer = object : View(activity) {
                    override fun onDraw(canvas: Canvas) {
                        super.onDraw(canvas)
                        if (cursorX < 0f || cursorY < 0f) return
                        cursorPaint.style = Paint.Style.STROKE
                        cursorPaint.strokeWidth = dp(3).toFloat()
                        cursorPaint.color = Color.WHITE
                        canvas.drawCircle(
                            cursorX, cursorY, dp(14).toFloat(),
                            cursorPaint
                        )
                        cursorPaint.style = Paint.Style.FILL
                        cursorPaint.color = Color.rgb(255, 87, 34)
                        canvas.drawCircle(
                            cursorX, cursorY, dp(4).toFloat(),
                            cursorPaint
                        )
                    }
                }
                pointer.isClickable = false
                pointer.isFocusable = false
                val stage = FrameLayout(activity)
                stage.addView(
                    wv,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )
                stage.addView(
                    pointer,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )
                fun tapPointer() {
                    if (cursorX < 0f) return
                    val downTime = android.os.SystemClock.uptimeMillis()
                    val down = MotionEvent.obtain(
                        downTime, downTime, MotionEvent.ACTION_DOWN,
                        cursorX, cursorY, 0
                    )
                    down.setSource(
                        android.view.InputDevice.SOURCE_TOUCHSCREEN
                    )
                    wv.dispatchTouchEvent(down)
                    val up = MotionEvent.obtain(
                        downTime, downTime + 90, MotionEvent.ACTION_UP,
                        cursorX, cursorY, 0
                    )
                    up.setSource(
                        android.view.InputDevice.SOURCE_TOUCHSCREEN
                    )
                    wv.postDelayed({
                        wv.dispatchTouchEvent(up)
                        up.recycle()
                    }, 90)
                    down.recycle()
                }
                val status = TextView(activity).apply {
                    text = "Opening the page… If a Play button " +
                        "appears and nothing starts, tap it: TV " +
                        "remote arrows move the pointer, OK taps."
                    setPadding(0, dp(12), 0, 0)
                }
                container.addView(title)
                container.addView(
                    stage,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, dp(430)
                    )
                )
                container.addView(status)
                val d = Dialog(activity)
                d.setContentView(container)
                d.setCancelable(true)
                d.setOnCancelListener { sessionCancelled.set(true) }
                d.setOnKeyListener { _, keyCode, event ->
                    val isMove = keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                        keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
                        keyCode == KeyEvent.KEYCODE_DPAD_UP ||
                        keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                    val isTap = keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                        keyCode == KeyEvent.KEYCODE_ENTER ||
                        keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
                    if (!isMove && !isTap) {
                        return@setOnKeyListener false
                    }
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        if (cursorX < 0f && wv.width > 0) {
                            cursorX = wv.width * 0.5f
                            cursorY = wv.height * 0.5f
                        }
                        if (isMove && cursorX >= 0f) {
                            val step = dp(14) +
                                dp(8) * minOf(event.repeatCount, 5)
                            when (keyCode) {
                                KeyEvent.KEYCODE_DPAD_LEFT ->
                                    cursorX = (cursorX - step)
                                        .coerceAtLeast(0f)
                                KeyEvent.KEYCODE_DPAD_RIGHT ->
                                    cursorX = (cursorX + step)
                                        .coerceAtMost(wv.width.toFloat())
                                KeyEvent.KEYCODE_DPAD_UP ->
                                    cursorY = (cursorY - step)
                                        .coerceAtLeast(0f)
                                KeyEvent.KEYCODE_DPAD_DOWN ->
                                    cursorY = (cursorY + step)
                                        .coerceAtMost(wv.height.toFloat())
                            }
                            pointer.invalidate()
                        }
                        if (isTap && event.repeatCount == 0) {
                            tapPointer()
                        }
                    }
                    true
                }
                wv.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        noteRequest(request?.url?.toString())
                        return null
                    }

                    override fun onPageFinished(
                        view: WebView?,
                        u: String?
                    ) {
                        pageSettledAt = System.currentTimeMillis()
                        if (status.text.startsWith("Opening")) {
                            status.text = "Page loaded — waiting " +
                                "for its player to fetch the " +
                                "stream…"
                        }
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        if (request?.isForMainFrame == true) {
                            lastPageError =
                                (error?.description?.toString()
                                    ?: "load error") +
                                    " at " +
                                    hostOf(request.url?.toString() ?: "")
                        }
                    }

                    override fun onReceivedHttpError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?
                    ) {
                        if (request?.isForMainFrame == true) {
                            lastPageError =
                                "HTTP " +
                                    (errorResponse?.statusCode
                                        ?: "?") +
                                    " at " +
                                    hostOf(request.url?.toString() ?: "")
                        }
                    }
                }
                d.show()
                wv.requestFocus()
                wv.post {
                    if (cursorX < 0f && wv.width > 0) {
                        cursorX = wv.width * 0.5f
                        cursorY = wv.height * 0.5f
                        pointer.invalidate()
                    }
                }
                d.window?.setLayout(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                sessionDialog = d
                sessionWebView = wv
                sessionStatus = status
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun setStatus(text: String) {
        val status = sessionStatus ?: return
        CoroutineScope(Dispatchers.Main).launch {
            runCatching { status.text = text }
        }
    }

    suspend fun endSession() {
        withContext(Dispatchers.Main) {
            runCatching { sessionDialog?.dismiss() }
            runCatching { sessionWebView?.destroy() }
        }
        sessionDialog = null
        sessionWebView = null
        sessionStatus = null
    }
}
