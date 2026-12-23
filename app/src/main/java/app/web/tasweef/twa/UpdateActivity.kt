package app.web.tasweef.twa

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Shows the update offer, downloads the new APK inside the app (no browser) and opens Android's installer.
 * Reached from the update notification, or from the web app's settings (tasweef://update).
 * What is seen is one popup, assets/update.html, in the app's own look; this class tells it what to show.
 */
class UpdateActivity : Activity() {
    private var info: Updater.Info? = null
    private lateinit var sheet: WebView
    private var pageReady = false
    private var last: JSONObject? = null
    private var waitingForPermission = false
    private var closing = false
    @Volatile private var cancelled = false

    private val dark get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        sheet = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            settings.javaScriptEnabled = true
            settings.textZoom = 100
            isVerticalScrollBarEnabled = false
            addJavascriptInterface(Taps(), "UpdateUi")
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    pageReady = true
                    push(JSONObject().put("dark", dark))
                    last?.let { push(it) }
                }
            }
        }
        setContentView(sheet)
        sheet.loadUrl("file:///android_asset/update.html")
        show("check", R.string.updateChecking) { put("pct", -1).put("no", button(R.string.cancel, "close")) }
        thread {
            val i = Updater.fetch()
            runOnUiThread {
                if (closing || isFinishing) return@runOnUiThread
                when {
                    i == null -> message(R.string.updateFailedCheck)
                    i.code <= Updater.installedCode(this) -> message(R.string.updateNone)
                    else -> { info = i; offer(i) }
                }
            }
        }
    }

    override fun onDestroy() {
        cancelled = true
        sheet.destroy()
        super.onDestroy()
    }

    /* ───────── the popup ───────── */

    private fun push(o: JSONObject) {
        if (pageReady && !isDestroyed) sheet.evaluateJavascript("ui($o)", null)
    }

    private fun button(text: Int, tap: String) = JSONArray().put(getString(text)).put(tap)

    private fun show(step: String, title: Int, more: JSONObject.() -> Unit) {
        val o = JSONObject().put("step", step).put("title", getString(title))
        o.more()
        last = o
        push(o)
    }

    private fun message(text: Int) = show("message", text) { put("yes", button(R.string.ok, "close")) }

    private fun offer(i: Updater.Info) = show("offer", R.string.updateReady) {
        put("text", getString(R.string.updateOffer, Updater.mb(i.size)))
        put("yes", button(R.string.updateNow, "start")).put("no", button(R.string.later, "close"))
    }

    inner class Taps {
        @JavascriptInterface fun tap(name: String) = runOnUiThread {
            if (closing) return@runOnUiThread
            when (name) {
                "start" -> start()
                "allow" -> {
                    waitingForPermission = true
                    startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                }
                else -> close()
            }
        }
    }

    private fun close() {
        if (closing) return
        closing = true
        cancelled = true
        push(JSONObject().put("close", true))
        sheet.postDelayed({ finish() }, if (pageReady) 260L else 0L)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = close()

    /* ───────── permission, download, install ───────── */

    private fun start() {
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            show("allow", R.string.updateAllowTitle) {
                put("text", getString(R.string.updateAllow))
                put("yes", button(R.string.updateAllowBtn, "allow")).put("no", button(R.string.later, "close"))
            }
            return
        }
        download()
    }

    override fun onResume() {
        super.onResume()
        if (waitingForPermission) {
            waitingForPermission = false
            if (Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls()) download()
            else message(R.string.updateNoPermission)
        }
    }

    private fun progress(got: Long, total: Long) = show("download", R.string.updateDownloading) {
        put("pct", if (total > 0) (got * 100 / total).toInt().coerceIn(0, 100) else -1)
        if (total > 0) put("size", getString(R.string.updateSize, (got / 1048576).toInt(), ((total + 524288) / 1048576).toInt()))
        put("no", button(R.string.cancel, "close"))
    }

    private fun download() {
        val i = info ?: return close()
        progress(0, i.size)
        thread {
            val file = File(cacheDir, "updates/tasweef.apk").apply { parentFile?.mkdirs(); delete() }
            try {
                val c = (URL(i.url).openConnection() as HttpURLConnection).apply { connectTimeout = 15000; readTimeout = 30000; instanceFollowRedirects = true }
                val total = c.contentLengthLong.takeIf { it > 0 } ?: i.size
                var got = 0L
                var painted = 0L
                c.inputStream.use { input ->
                    file.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (cancelled) return@thread
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            got += n
                            val now = SystemClock.elapsedRealtime()
                            if (now - painted > 150) {
                                painted = now
                                val g = got
                                runOnUiThread { if (!closing) progress(g, total) }
                            }
                        }
                    }
                }
                runOnUiThread {
                    if (closing) return@runOnUiThread
                    progress(got, maxOf(got, 1L))
                    sheet.postDelayed({ if (!closing) install(file) }, 450) // the bar is seen reaching its end
                }
            } catch (_: Exception) {
                file.delete()
                runOnUiThread { if (!closing) message(R.string.updateFailed) }
            }
        }
    }

    private fun install(file: File) {
        val uri = FileProvider.getUriForFile(this, getString(R.string.providerAuthority), file)
        startActivity(
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        closing = true
        finish()
    }
}
