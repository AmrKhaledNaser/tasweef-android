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
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Shows the update offer, downloads the new APK inside the app (no browser) and opens Android's installer.
 * Reached from the update notification, or from the web app's settings (tasweef://update).
 * Only what changed since the installed build is downloaded, when the release has it (ApkPatch).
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
            val i = Updater.fetch(this)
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
        put("text", getString(R.string.updateOffer, Updater.mb(i.toDownload)))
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
        if (total > 0) put("size", getString(R.string.updateSize, if (total < 10 * 1048576L) "%.1f".format(Locale.US, got / 1048576.0) else (got / 1048576).toString(), Updater.mb(total)))
        put("no", button(R.string.cancel, "close"))
    }

    /** The small update when there is one for this build; the whole APK when there isn't, or it doesn't work out. */
    private fun download() {
        val i = info ?: return close()
        progress(0, i.toDownload)
        thread {
            val dir = File(cacheDir, "updates").apply { mkdirs() }
            val apk = File(dir, "tasweef.apk").apply { delete() }
            try {
                val part = i.part
                val patch = File(dir, "update.patch")
                val built = part != null && try {
                    get(part.url, part.size, patch) && ApkPatch.apply(File(applicationInfo.sourceDir), patch, apk)
                } catch (_: Exception) {
                    false
                } finally {
                    patch.delete()
                }
                if (cancelled) return@thread
                if (!built) {
                    apk.delete()
                    if (!get(i.url, i.size, apk)) return@thread
                }
                runOnUiThread { sheet.postDelayed({ if (!closing) install(apk) }, 450) } // the bar is seen reaching its end
            } catch (_: Exception) {
                apk.delete()
                runOnUiThread { if (!closing) message(R.string.updateFailed) }
            }
        }
    }

    /** Downloads one file, showing how far it has got. False: cancelled. */
    private fun get(url: String, size: Long, to: File): Boolean {
        val c = (URL(url).openConnection() as HttpURLConnection).apply { connectTimeout = 15000; readTimeout = 30000; instanceFollowRedirects = true }
        val total = c.contentLengthLong.takeIf { it > 0 } ?: size
        var got = 0L
        var painted = 0L
        c.inputStream.use { input ->
            to.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    if (cancelled) return false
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
        val all = maxOf(got, 1L)
        runOnUiThread { if (!closing) progress(all, all) }
        return true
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
