package app.web.tasweef.twa

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PackageInfoCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Self-update: every release carries a small version.json next to the APKs. Once a day the app reads the
 * latest one; when it has a higher build number, a notification offers the update, and [UpdateActivity]
 * downloads and installs it without going through the browser.
 */
object Updater {
    const val INFO_URL = "https://github.com/AmrKhaledNaser/tasweef-android/releases/latest/download/version.json"
    private const val CH = "updates"
    private const val NOTE_ID = 4301

    /** [part]: what changed since the build on this phone, when the release has it (see ApkPatch). */
    data class Info(val code: Long, val name: String, val url: String, val size: Long, val part: Part? = null) {
        val toDownload get() = part?.size ?: size
    }
    data class Part(val url: String, val size: Long)

    fun installedCode(ctx: Context): Long =
        PackageInfoCompat.getLongVersionCode(ctx.packageManager.getPackageInfo(ctx.packageName, 0))

    /** Reads version.json; null when offline or malformed. Runs on the calling thread. */
    fun fetch(ctx: Context): Info? = try {
        val c = (URL(INFO_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10000; readTimeout = 10000; instanceFollowRedirects = true
            setRequestProperty("Cache-Control", "no-cache")
        }
        val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        val is64 = Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()
        Info(
            code = j.getLong("code"),
            name = j.optString("name", ""),
            url = if (is64) j.getString("url") else j.optString("url32", j.getString("url")),
            size = if (is64) j.optLong("size") else j.optLong("size32", j.optLong("size")),
            part = j.optJSONObject(if (is64) "from" else "from32")?.optJSONObject(installedCode(ctx).toString())
                ?.let { Part(it.getString("url"), it.getLong("size")) },
        )
    } catch (_: Exception) {
        null
    }

    private var lookedThisRun = false
    private var looking = false

    /** A new window (the app opened, though its process may have stayed): the next look is at once. */
    fun freshStart() { lookedThisRun = false }

    /**
     * Called whenever the app comes to the front (and every half hour while it stays there): checks on every fresh
     * start, then at most every minute, and when a newer build exists offers it right inside the app (at most once
     * a day per build, so "later" isn't nagged), besides the notification.
     */
    fun checkOnResume(activity: android.app.Activity) {
        val prefs = activity.getSharedPreferences("updater", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (looking || (lookedThisRun && now - prefs.getLong("resumeCheckedAt", 0) < 60 * 1000L)) return
        looking = true
        thread(name = "update-check-ui") {
            Thread.sleep(2500) // the app opens first
            val info = fetch(activity)
            activity.runOnUiThread {
                looking = false
                if (info == null) return@runOnUiThread // offline: asked again next time
                lookedThisRun = true
                prefs.edit().putLong("resumeCheckedAt", now).putLong("checkedAt", now).apply()
                if (info.code <= installedCode(activity)) return@runOnUiThread
                if (prefs.getLong("offered", 0) == info.code && now - prefs.getLong("offeredAt", 0) < 24 * 3600 * 1000L) return@runOnUiThread
                if (activity.isFinishing || activity.isDestroyed || !activity.hasWindowFocus()) { // left meanwhile: next time
                    prefs.edit().putLong("resumeCheckedAt", 0).apply()
                    return@runOnUiThread
                }
                prefs.edit().putLong("offered", info.code).putLong("offeredAt", now).apply()
                activity.startActivity(Intent(activity, UpdateActivity::class.java))
            }
        }
    }

    /** Called when the app's process starts: checks at most every 6 hours and notifies once per new build. */
    fun checkInBackground(ctx: Context) {
        val prefs = ctx.getSharedPreferences("updater", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("checkedAt", 0) < 6 * 3600 * 1000L) return
        thread(name = "update-check") {
            val info = fetch(ctx) ?: return@thread
            prefs.edit().putLong("checkedAt", now).apply()
            if (info.code <= installedCode(ctx)) return@thread
            if (prefs.getLong("notified", 0) == info.code) return@thread
            prefs.edit().putLong("notified", info.code).apply()
            notify(ctx, info)
        }
    }

    private fun notify(ctx: Context, info: Info) {
        if (Build.VERSION.SDK_INT >= 26) {
            ctx.getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(CH, ctx.getString(R.string.chUpdates), NotificationManager.IMPORTANCE_DEFAULT))
        }
        val open = PendingIntent.getActivity(
            ctx, 1, Intent(ctx, UpdateActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(ctx, CH)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ContextCompat.getColor(ctx, R.color.accent))
            .setContentTitle(ctx.getString(R.string.updateReady))
            .setContentText(ctx.getString(R.string.updateTap, mb(info.toDownload)))
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        try {
            NotificationManagerCompat.from(ctx).notify(NOTE_ID, n)
        } catch (_: SecurityException) { /* notifications off: the update is still offered from the app's settings */ }
    }

    /** "56", "3.3", "0.1": small ones with a decimal. */
    fun mb(bytes: Long): String {
        val m = bytes / 1048576.0
        return when {
            bytes <= 0 -> "؟"
            m < 9.95 -> "%.1f".format(Locale.US, maxOf(m, 0.1))
            else -> Math.round(m).toString()
        }
    }
}
