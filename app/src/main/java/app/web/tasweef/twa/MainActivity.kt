package app.web.tasweef.twa

import android.annotation.SuppressLint
import android.app.UiModeManager
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.lifecycle.lifecycleScope
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import kotlin.concurrent.thread

/**
 * The app: tasweef.web.app in the app's own window (Android's WebView), so it opens at once, without Chrome
 * starting first and without Chrome's "running in Chrome" notice. Android's launch screen shows the mark and
 * stays until the page's own launch animation has drawn its first frame in exactly the same place.
 * The page talks to the app through window.TasweefApp (downloads on the phone, updates, Google sign-in…).
 */
class MainActivity : ComponentActivity() {
    private lateinit var web: KeepWebView
    private lateinit var root: FrameLayout
    private val taps by lazy { Taps(this) }
    @Volatile private var pageReady = false
    @Volatile private var pageDrew = false // the page itself said it is on screen
    @Volatile private var trusted = false // the main page is tasweef.web.app (the bridge answers only then)
    private var insetTop = 0
    private var insetBottom = 0
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var fullView: View? = null
    private var fullCallback: WebChromeClient.CustomViewCallback? = null

    private val pickFile = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(r.resultCode, r.data))
        fileCallback = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)
        splash.setKeepOnScreenCondition { !pageReady }
        // the page draws the same mark at the same spot underneath, so the launch screen just goes away
        splash.setOnExitAnimationListener { it.remove() }
        window.decorView.postDelayed({ pageReady = true }, 5000) // never keep it longer than this

        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT

        root = FrameLayout(this)
        web = KeepWebView(this)
        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val d = resources.displayMetrics.density
            insetTop = (bars.top / d).toInt()
            insetBottom = (bars.bottom / d).toInt()
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            WindowInsetsCompat.CONSUMED
        }
        val prefs = getSharedPreferences("app", MODE_PRIVATE)
        setBarsUi(prefs.getString("barColor", null), prefs.getBoolean("barDark", isNight()))

        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            setSupportMultipleWindows(false) // links that open a new window come through shouldOverrideUrlLoading
            allowFileAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE // the owner's computer on home Wi-Fi is http
            textZoom = 100 // same text size as the browser, whatever the phone's font-size setting
            userAgentString = "$userAgentString TasweefApp/${LauncherInfo.NATIVE_VERSION}"
        }
        // after an update, the web page's old copies in the cache are of no use: empty it once, well after opening
        val build = packageManager.getPackageInfo(packageName, 0).lastUpdateTime
        if (prefs.getLong("cacheFor", 0L) != build) {
            web.postDelayed({ if (!isDestroyed) web.clearCache(true) }, 30_000)
            prefs.edit().putLong("cacheFor", build).apply()
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true) // YouTube's player
        web.addJavascriptInterface(Bridge(), "TasweefApp")
        // swiped away from the recent apps: the sound ends with it
        PlaybackService.onAppClosed = { dropPage(); finish() }
        Updater.freshStart()
        web.webViewClient = Client()
        web.webChromeClient = Chrome()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    fullView != null -> fullCallback?.onCustomViewHidden()
                    web.canGoBack() -> web.goBack()
                    else -> moveTaskToBack(true)
                }
            }
        })

        // (a saved state Android dropped or cut restores nothing: the app then opens at its start, not on an empty window)
        if (savedInstanceState == null) web.loadUrl(startUrl(intent) ?: HOME)
        else if (web.restoreState(savedInstanceState) == null) web.loadUrl(HOME)
        // nothing on screen after this long (the first opening ever, on a connection that doesn't answer): say so
        web.postDelayed({ if (!pageDrew && !isDestroyed) showNoPage() }, 25_000)
    }

    override fun onResume() {
        super.onResume()
        lookForUpdate.run() // a newer build is offered right here, not only as a notification
        // a download that finishes while the window is open shows on the Downloads page right away
        DlStore.onChange = { js("window.__twDownloads && window.__twDownloads()") }
    }

    // also while the app stays open for long
    private val lookForUpdate = object : Runnable {
        override fun run() {
            web.removeCallbacks(this)
            Updater.checkOnResume(this@MainActivity)
            web.postDelayed(this, 30 * 60 * 1000L)
        }
    }

    override fun onPause() {
        super.onPause()
        web.removeCallbacks(lookForUpdate)
        DlStore.onChange = null
    }

    override fun onDestroy() {
        PlaybackService.onCommand = null
        PlaybackService.onAppClosed = null
        PlaybackService.stop()
        dropPage()
        taps.close()
        super.onDestroy()
    }

    // A page left alive after its window is gone goes on playing with nothing to stop it (the next window has a new
    // page, which knows nothing of it): so it is taken down with the window.
    private var pageDropped = false
    private fun dropPage() {
        if (pageDropped || !::web.isInitialized) return
        pageDropped = true
        web.removeCallbacks(lookForUpdate)
        root.removeView(web)
        web.destroy()
    }

    /** The page's audio player: what it plays now (see PlaybackService). It goes on with the screen off. */
    private fun playing(now: PlaybackService.Now) {
        web.keepPlaying = true
        if (now.playing) askToNotify()
        PlaybackService.onCommand = { cmd, arg -> js("window.__twMedia && window.__twMedia('$cmd'${if (arg != null) ",$arg" else ""})") }
        PlaybackService.update(this, now)
    }

    // the playback controls are a notification: ask once, the first time something plays
    private var askedToNotify = false
    private val askNotes = registerForActivityResult(ActivityResultContracts.RequestPermission()) { PlaybackService.refresh() }
    private fun askToNotify() {
        if (askedToNotify || Build.VERSION.SDK_INT < 33) return
        askedToNotify = true
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            askNotes.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun playerClosed() {
        web.keepPlaying = false
        PlaybackService.stop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        startUrl(intent)?.let { web.loadUrl(it) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (pageDrew) web.saveState(outState)
    }

    /** Where to open: a shared link goes to /share, a tasweef.web.app link opens itself, otherwise home. */
    private fun startUrl(i: Intent?): String? {
        if (i == null) return null
        if (i.action == Intent.ACTION_SEND) {
            val text = i.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            val title = i.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty()
            return "$ORIGIN/share?twa=${LauncherInfo.NATIVE_VERSION}&title=${Uri.encode(title)}&text=${Uri.encode(text)}"
        }
        val data = i.data ?: return null
        if (data.scheme == "https" && data.host == HOST) {
            return data.buildUpon().appendQueryParameter("twa", LauncherInfo.NATIVE_VERSION).build().toString()
        }
        return null
    }

    private fun isNight() = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
        android.content.res.Configuration.UI_MODE_NIGHT_YES

    private fun setBarsUi(color: String?, dark: Boolean) {
        val c = try { if (color != null) Color.parseColor(color) else null } catch (_: Exception) { null }
            ?: if (dark) Color.parseColor("#181818") else Color.WHITE
        root.setBackgroundColor(c)
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(c))
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }

    private fun js(code: String) = runOnUiThread { web.evaluateJavascript(code, null) }

    /* ───────── the page's window.TasweefApp ───────── */

    inner class Bridge {
        @JavascriptInterface fun version(): String = LauncherInfo.NATIVE_VERSION

        /** This install's build number. A page that finds it here leaves looking for updates to the app. */
        @JavascriptInterface fun build(): Int = Updater.installedCode(this@MainActivity).toInt()

        /** The phone's own small taps, as its settings allow: tick (one step passed), tap (a press), hold (something lifted), drop (put down). */
        @JavascriptInterface fun haptic(kind: String) {
            taps.stop()
            val c = when (kind) {
                "hold" -> HapticFeedbackConstants.LONG_PRESS
                "drop" -> if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY
                else -> HapticFeedbackConstants.VIRTUAL_KEY
            }
            runOnUiThread { web.performHapticFeedback(c) }
        }

        /** [n] places passed by something being moved: that many small ticks, [gap] ms apart, [strength] from 0 to 1. */
        @JavascriptInterface fun ticks(n: Int, strength: Float, gap: Int) = taps.ticks(n, strength, gap)

        /** The phone's text size (1 = normal): the page's "match device" text size follows it. */
        @JavascriptInterface fun fontScale(): Float = resources.configuration.fontScale

        /** The audio player's title, picture and place, each time one of them changes. */
        @JavascriptInterface fun audioState(json: String) {
            if (!trusted) return
            val now = try {
                val o = JSONObject(json)
                PlaybackService.Now(o.optString("title"), o.optString("artist"), o.optString("art"), o.optBoolean("playing"),
                    o.optLong("pos"), o.optLong("dur"), o.optDouble("rate", 1.0).toFloat())
            } catch (_: Exception) { return }
            runOnUiThread { if (!isDestroyed) playing(now) }
        }
        /** The player closed. */
        @JavascriptInterface fun audioStop() { runOnUiThread { playerClosed() } }

        /** Safe-area sizes in CSS px, for the launch animation to start exactly where Android's launch screen is. */
        @JavascriptInterface fun insets(): String = "{\"top\":$insetTop,\"bottom\":$insetBottom}"

        /** The page's launch animation has drawn its first frame: Android's launch screen can go. */
        @JavascriptInterface fun ready() { pageReady = true; pageDrew = true }

        /** Colour behind the status and navigation bars, and the theme the person chose (system | light | dark). */
        @JavascriptInterface fun setBars(color: String, dark: Boolean, theme: String) {
            if (!trusted) return
            getSharedPreferences("app", MODE_PRIVATE).edit().putString("barColor", color).putBoolean("barDark", dark).apply()
            runOnUiThread {
                setBarsUi(color, dark)
                // Android's launch screen then opens in the same theme next time
                if (Build.VERSION.SDK_INT >= 31) {
                    val mode = when (theme) { "dark" -> UiModeManager.MODE_NIGHT_YES; "light" -> UiModeManager.MODE_NIGHT_NO; else -> UiModeManager.MODE_NIGHT_AUTO }
                    try { getSystemService(UiModeManager::class.java).setApplicationNightMode(mode) } catch (_: Exception) {}
                }
            }
        }

        @JavascriptInterface fun googleSignIn() { if (trusted) runOnUiThread { signInWithGoogle() } }

        @JavascriptInterface fun checkUpdate() { if (trusted) runOnUiThread { startActivity(Intent(this@MainActivity, UpdateActivity::class.java)) } }

        @JavascriptInterface fun share(text: String) {
            if (!trusted) return
            runOnUiThread {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))
            }
        }

        /* ── the Downloads page: what was downloaded on this phone ── */

        /** Every download still on the phone, newest first (JSON). Played in the page from /__/twdl/{id}. */
        @JavascriptInterface fun downloads(): String = if (trusted) DlStore.list(this@MainActivity) else "[]"

        /** The same list without keeping the page waiting: looked up beside it, then given to its __twDlList. */
        @JavascriptInterface fun downloadsAsync() {
            if (!trusted) return
            thread(name = "downloads-list") {
                val list = DlStore.list(this@MainActivity)
                if (!isDestroyed) js("window.__twDlList && window.__twDlList(${JSONObject.quote(list)})")
            }
        }

        /** Deletes one download from the phone (the page asked the person first). */
        @JavascriptInterface fun deleteDownload(id: String): Boolean = trusted && DlStore.delete(this@MainActivity, id)

        /** Opens one download in another app the person picks (a video player, a music app…). */
        @JavascriptInterface fun openDownloadWith(id: String) {
            if (!trusted) return
            val o = DlStore.find(this@MainActivity, id) ?: return
            runOnUiThread {
                val view = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(o.optString("uri")), o.optString("mime"))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                try { startActivity(Intent.createChooser(view, null)) } catch (_: Exception) {}
            }
        }

        /** Sends one download to another app or person (WhatsApp, Telegram…). */
        @JavascriptInterface fun shareDownload(id: String) {
            if (!trusted) return
            val o = DlStore.find(this@MainActivity, id) ?: return
            runOnUiThread {
                val send = Intent(Intent.ACTION_SEND).setType(o.optString("mime")).putExtra(Intent.EXTRA_STREAM, Uri.parse(o.optString("uri")))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                try { startActivity(Intent.createChooser(send, null)) } catch (_: Exception) {}
            }
        }

        /** Opens a link in an app the person picks every time (YouTube, Brave, Chrome…). */
        @JavascriptInterface fun openWith(url: String) {
            if (!trusted) return
            val u = Uri.parse(url)
            if (u.scheme != "https" && u.scheme != "http") return
            runOnUiThread {
                val view = Intent(Intent.ACTION_VIEW, u).addCategory(Intent.CATEGORY_BROWSABLE)
                try { startActivity(Intent.createChooser(view, null)) } catch (_: Exception) {}
            }
        }

        /** Saves a file the page made (an export, a file from the owner's computer) into Downloads/Tasweef. */
        @JavascriptInterface fun saveFile(name: String, mime: String, base64: String): Boolean {
            if (!trusted) return false
            return try {
                val bytes = Base64.decode(base64, Base64.DEFAULT)
                if (Build.VERSION.SDK_INT >= 29) {
                    val v = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                        put(MediaStore.MediaColumns.MIME_TYPE, mime)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Tasweef")
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: return false
                    contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
                } else {
                    @Suppress("DEPRECATION")
                    val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Tasweef").apply { mkdirs() }
                    File(dir, name).writeBytes(bytes)
                }
                runOnUiThread { Toast.makeText(this@MainActivity, R.string.savedToDownloads, Toast.LENGTH_SHORT).show() }
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    /** Android's own "Sign in with Google" sheet; the page signs in to Firebase with the token it gets back. */
    private fun signInWithGoogle() {
        lifecycleScope.launch {
            val reply = try {
                val req = GetCredentialRequest.Builder().addCredentialOption(GetSignInWithGoogleOption.Builder(WEB_CLIENT_ID).build()).build()
                val cred = CredentialManager.create(this@MainActivity).getCredential(this@MainActivity, req).credential
                if (cred is CustomCredential && cred.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                    "${JSONObject.quote(GoogleIdTokenCredential.createFrom(cred.data).idToken)}, null"
                } else "null, 'unsupported'"
            } catch (_: GetCredentialCancellationException) {
                "null, 'cancelled'"
            } catch (e: Exception) {
                "null, ${JSONObject.quote(e.javaClass.simpleName + ": " + (e.message ?: ""))}"
            }
            js("window.__twGoogle && window.__twGoogle($reply)")
        }
    }

    /* ───────── navigation ───────── */

    private inner class Client : WebViewClient() {
        override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
            trusted = Uri.parse(url).let { it.scheme == "https" && it.host == HOST }
            playerClosed() // a new page has no player yet
        }

        override fun onPageCommitVisible(view: WebView, url: String) {
            // a page without the launch animation (an old cached copy) still lets the launch screen go
            view.postDelayed({ pageReady = true }, 1200)
        }

        // Android stops the page's process now and then (memory needed elsewhere, or a page error). Left alone, the
        // window stays empty for good, or the app closes: a new page takes its place instead.
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (view !== web) return true
            pageDrew = false // nothing of it to save
            playerClosed()
            root.removeView(view)
            view.destroy()
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastGone < 20_000) { finish(); return true } // twice in a row: closed, and opened again by hand
            lastGone = now
            recreate()
            return true
        }

        override fun onReceivedError(view: WebView, req: WebResourceRequest, err: WebResourceError) {
            if (req.isForMainFrame) showNoPage()
        }

        // a downloaded file played inside the page: /__/twdl/{id} is answered from the phone, with byte ranges so
        // the player can seek
        override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? {
            val u = req.url
            if (u.host != HOST || u.path?.startsWith("/__/twdl/") != true) return null
            return serveDownload(u.lastPathSegment.orEmpty(), req.requestHeaders["Range"] ?: req.requestHeaders["range"])
        }

        override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
            val u = req.url
            if (!req.isForMainFrame) return false
            if (u.scheme == "https" && (u.host == HOST || u.host == AUTH_HOST)) return false
            if (u.scheme == "intent") return openIntent(u.toString())
            if (u.scheme == "tasweef") return route(u)
            // everything else (YouTube, the APK page, external download sites…) opens in its own app or the browser
            try { startActivity(Intent(Intent.ACTION_VIEW, u).addCategory(Intent.CATEGORY_BROWSABLE)) } catch (_: ActivityNotFoundException) {}
            return true
        }
    }

    /** The site can't be reached and the app isn't on the phone yet: a plain page saying so, with a button to try again. */
    private fun showNoPage() {
        val dark = isNight()
        val html = """<!doctype html><html lang="ar" dir="rtl"><meta name="viewport" content="width=device-width,initial-scale=1">
            <body style="margin:0;height:100vh;display:grid;place-content:center;justify-items:center;gap:18px;padding:24px;box-sizing:border-box;text-align:center;font:17px/1.7 sans-serif;background:${if (dark) "#181818" else "#fff"};color:${if (dark) "#f1f1f1" else "#142029"}">
            <div><b style="font-size:20px">${getString(R.string.noPageTitle)}</b><br>${getString(R.string.noPageBody)}</div>
            <a href="$HOME" style="padding:10px 26px;border-radius:10px;background:#129C99;color:#fff;text-decoration:none;font-weight:600">${getString(R.string.tryAgain)}</a>"""
        web.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
        pageReady = true
    }

    private fun serveDownload(id: String, range: String?): WebResourceResponse {
        val o = DlStore.find(this, id) ?: return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), null)
        val uri = Uri.parse(o.optString("uri"))
        val mime = o.optString("mime").ifBlank { "application/octet-stream" }
        val size = DlStore.sizeOf(this, uri)
        val input = try { contentResolver.openInputStream(uri) } catch (_: Exception) { null }
            ?: return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), null)
        val m = range?.let { Regex("bytes=(\\d*)-(\\d*)").find(it) }
        if (m == null || size <= 0) {
            return WebResourceResponse(mime, null, 200, "OK", mapOf("Accept-Ranges" to "bytes", "Content-Length" to size.toString(), "Cache-Control" to "no-store"), input)
        }
        var start = m.groupValues[1].toLongOrNull() ?: 0L
        var end = m.groupValues[2].toLongOrNull() ?: (size - 1)
        if (m.groupValues[1].isEmpty()) { start = (size - end).coerceAtLeast(0); end = size - 1 } // "bytes=-500": the last bytes
        end = end.coerceAtMost(size - 1)
        // Android's WebView moves to the range's first byte in this stream itself, whatever the answer says: a stream
        // already moved there would be moved twice, and the sound would jump ahead after any seek. So it starts at
        // the file's first byte and ends where the range ends.
        val length = end - start + 1
        val body = object : java.io.FilterInputStream(input) {
            var left = end + 1
            override fun available(): Int = minOf(super.available().toLong(), left).toInt()
            override fun skip(n: Long): Long = super.skip(minOf(n, left).coerceAtLeast(0)).also { left -= it }
            override fun markSupported() = false
            override fun read(): Int = if (left <= 0) -1 else super.read().also { if (it >= 0) left-- }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (left <= 0) return -1
                val n = super.read(b, off, minOf(len.toLong(), left).toInt())
                if (n > 0) left -= n
                return n
            }
        }
        return WebResourceResponse(mime, null, 206, "Partial Content", mapOf(
            "Accept-Ranges" to "bytes", "Content-Range" to "bytes $start-$end/$size", "Content-Length" to length.toString(), "Cache-Control" to "no-store",
        ), body)
    }

    /** intent://download?…#Intent;scheme=tasweef;package=…;end from the page: handled inside the app. */
    private fun openIntent(url: String): Boolean {
        val i = try { Intent.parseUri(url, Intent.URI_INTENT_SCHEME) } catch (_: Exception) { return true }
        val data = i.data
        if (data?.scheme == "tasweef") return route(data)
        i.addCategory(Intent.CATEGORY_BROWSABLE).setComponent(null).setSelector(null)
        try { startActivity(i) } catch (_: ActivityNotFoundException) {
            i.getStringExtra("browser_fallback_url")?.let { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(it))) }
        }
        return true
    }

    private fun route(data: Uri): Boolean {
        val target = when (data.host) { "download" -> DownloadActivity::class.java; "update" -> UpdateActivity::class.java; else -> null }
        if (target != null) startActivity(Intent(Intent.ACTION_VIEW, data, this, target))
        return true
    }

    private inner class Chrome : WebChromeClient() {
        override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
            fileCallback?.onReceiveValue(null)
            fileCallback = cb
            return try { pickFile.launch(params.createIntent()); true } catch (_: Exception) { fileCallback = null; false }
        }

        // a video's full-screen button
        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            fullView = view; fullCallback = callback
            (window.decorView as ViewGroup).addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            WindowInsetsControllerCompat(window, window.decorView).apply {
                hide(WindowInsetsCompat.Type.systemBars())
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }

        override fun onHideCustomView() {
            fullView?.let { (window.decorView as ViewGroup).removeView(it) }
            fullView = null; fullCallback = null
            WindowInsetsControllerCompat(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
        }
    }

    companion object {
        private var lastGone = 0L
        const val HOST = "tasweef.web.app"
        const val AUTH_HOST = "tasweef-a6f0f.firebaseapp.com"
        const val ORIGIN = "https://$HOST"
        val HOME = "$ORIGIN/?twa=${LauncherInfo.NATIVE_VERSION}"
        /** Firebase's web OAuth client: Google gives the ID token for it, and Firebase signs in with that token. */
        const val WEB_CLIENT_ID = "45151870971-jsqo2jh8pip3fugr197v73jcl49pbpu2.apps.googleusercontent.com"
    }
}
