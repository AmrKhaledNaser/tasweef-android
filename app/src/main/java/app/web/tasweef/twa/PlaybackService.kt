package app.web.tasweef.twa

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import android.widget.RemoteViews
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * The audio player's controls on the phone: a notification, also on the lock screen (previous, back 15,
 * play/pause, forward 15, next). It is an ordinary notification on purpose: one tied to the media session is moved
 * out of the list into the system's media player, which some phones don't show at all. The session still takes the
 * headset buttons. The service keeps the app running while the sound plays with the screen off. The page says what
 * plays (TasweefApp.audioState); the buttons are sent back to it (window.__twMedia).
 * Calls and other apps taking the sound are handled by the WebView itself, so no audio focus is asked for here.
 */
class PlaybackService : Service() {
    /** What the page's player holds now. Positions in milliseconds. */
    data class Now(val title: String, val artist: String, val art: String, val playing: Boolean, val pos: Long, val dur: Long, val rate: Float)

    private var session: MediaSession? = null
    private var wake: PowerManager.WakeLock? = null
    private var art: Bitmap? = null
    private var artFrom = ""
    private var shownMeta = ""
    private var shownNote = ""

    // headphones pulled out: pause, as every music app does
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { send("pause") }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        channel(this)
        session = MediaSession(this, "tasweef").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = send("play")
                override fun onPause() = send("pause")
                override fun onSkipToNext() = send("next")
                override fun onSkipToPrevious() = send("prev")
                override fun onFastForward() = send("fwd")
                override fun onRewind() = send("back")
                override fun onSeekTo(pos: Long) = send("seek", pos)
                override fun onStop() = close()
                override fun onCustomAction(action: String, extras: android.os.Bundle?) = send(action)
            }, Handler(Looper.getMainLooper()))
            isActive = true
        }
        ContextCompat.registerReceiver(this, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // a service started this way has to show its notification at once, even if the player has just closed
        try {
            ServiceCompat.startForeground(
                this, NOTE_ID, note(current),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0,
            )
        } catch (_: Exception) { if (instance !== this) { stopSelf(); return START_NOT_STICKY } }
        instance = this
        when (intent?.action) {
            null -> current?.let { show(it) } ?: finish()
            ACTION_STOP -> close()
            else -> intent?.action?.let { send(it) }
        }
        return START_NOT_STICKY
    }

    private fun send(cmd: String, arg: Long? = null) { onCommand?.invoke(cmd, arg) }
    private fun close() { send("stop"); current = null; finish() }

    fun show(now: Now) {
        val s = session ?: return
        loadArt(now.art)
        val meta = "${now.title}|${now.artist}|${now.dur}|${art != null}|$artFrom"
        if (meta != shownMeta) {
            shownMeta = meta
            s.setMetadata(MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, now.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, now.artist)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, now.dur)
                .apply { art?.let { putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) } }
                .build())
        }
        s.setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_SEEK_TO or
                PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND or PlaybackState.ACTION_STOP)
            .addCustomAction("back", getString(R.string.playBack), R.drawable.ic_play_back)
            .addCustomAction("fwd", getString(R.string.playFwd), R.drawable.ic_play_fwd)
            .setState(if (now.playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, now.pos,
                if (now.playing) now.rate else 0f, SystemClock.elapsedRealtime())
            .build())
        hold(now.playing)
        val key = "$meta|${now.playing}"
        if (key != shownNote) {
            shownNote = key
            getSystemService(NotificationManager::class.java).notify(NOTE_ID, note(now))
        }
    }

    // the processor stays awake only while something is actually playing
    @SuppressLint("WakelockTimeout")
    private fun hold(playing: Boolean) {
        val w = wake ?: (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tasweef:playback").apply { setReferenceCounted(false) }.also { wake = it }
        if (playing) w.acquire() else if (w.isHeld) w.release()
    }

    private fun loadArt(url: String) {
        if (url == artFrom) return
        artFrom = url
        art = null
        if (url.isEmpty()) return
        thread(name = "playback-art") {
            val bitmap = try {
                val bytes = when {
                    url.startsWith("data:") -> Base64.decode(url.substringAfter(','), Base64.DEFAULT)
                    url.startsWith("https://") -> (URL(url).openConnection() as HttpURLConnection).run {
                        connectTimeout = 8000; readTimeout = 8000
                        inputStream.use { it.readBytes() }
                    }
                    else -> null
                }
                bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }?.let { b ->
                    val most = maxOf(b.width, b.height)
                    if (most <= 640) b else Bitmap.createScaledBitmap(b, b.width * 640 / most, b.height * 640 / most, true)
                }
            } catch (_: Exception) { null }
            if (bitmap != null) Handler(Looper.getMainLooper()).post {
                if (url == artFrom && instance === this) { art = bitmap; current?.let { show(it) } }
            }
        }
    }

    private fun press(cmd: String, code: Int): PendingIntent = PendingIntent.getService(this, code,
        Intent(this, PlaybackService::class.java).setAction(cmd), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    // the notification's own layout: a phone shows an ordinary notification's buttons only once it is opened
    private fun view(now: Now?, big: Boolean) = RemoteViews(packageName, if (big) R.layout.note_big else R.layout.note_small).apply {
        setTextViewText(R.id.nb_title, now?.title?.ifEmpty { null } ?: getString(R.string.appName))
        setTextViewText(R.id.nb_artist, now?.artist.orEmpty())
        fun on(id: Int, icon: Int, label: Int, cmd: String, code: Int) {
            setImageViewResource(id, icon)
            setContentDescription(id, getString(label))
            setOnClickPendingIntent(id, press(cmd, code))
        }
        on(R.id.nb_back, R.drawable.ic_play_back, R.string.playBack, "back", 2)
        if (now?.playing == true) on(R.id.nb_play, R.drawable.ic_play_pause, R.string.playPause, "pause", 3)
        else on(R.id.nb_play, R.drawable.ic_play_play, R.string.playResume, "play", 4)
        on(R.id.nb_fwd, R.drawable.ic_play_fwd, R.string.playFwd, "fwd", 5)
        if (big) {
            on(R.id.nb_prev, R.drawable.ic_play_prev, R.string.playPrev, "prev", 1)
            on(R.id.nb_next, R.drawable.ic_play_next, R.string.playNext, "next", 6)
        }
    }

    private fun note(now: Now?): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 9, Intent(this, PlaybackService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        @Suppress("DEPRECATION")
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        val playing = now?.playing == true
        return b.setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(now?.title?.ifEmpty { null } ?: getString(R.string.appName))
            .setContentText(now?.artist.orEmpty())
            .setLargeIcon(art)
            .setContentIntent(open)
            .setDeleteIntent(stop)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setOngoing(playing)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setStyle(Notification.DecoratedCustomViewStyle())
            .setCustomContentView(view(now, false))
            .setCustomBigContentView(view(now, true))
            // without this Android 12 and later may hold the notification back for 10 seconds
            .apply { if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE) }
            .build()
    }

    private fun finish() {
        if (instance === this) instance = null
        hold(false)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // the app swiped away from the recent apps (not one of its small popups): close its page, and the sound with it
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (rootIntent?.component?.className?.endsWith("MainActivity") == false) return
        onAppClosed?.invoke()
        current = null
        finish()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        try { unregisterReceiver(noisy) } catch (_: Exception) { }
        try { if (wake?.isHeld == true) wake?.release() } catch (_: Exception) { }
        session?.release(); session = null
        super.onDestroy()
    }

    companion object {
        private const val NOTE_ID = 4310 // (the update notice is 4301: they must not replace each other)
        private const val CHANNEL = "controls"
        private const val ACTION_STOP = "stop"

        /** The window that plays: "play", "pause", "prev", "next", "back", "fwd", "seek" (ms) or "stop". */
        @Volatile var onCommand: ((String, Long?) -> Unit)? = null
        /** Set by the window: the app was closed from the recent apps. */
        @Volatile var onAppClosed: (() -> Unit)? = null
        private var current: Now? = null
        private var instance: PlaybackService? = null

        /** Main thread only. The service is started by the first thing that plays, while the app is on screen. */
        fun update(c: Context, now: Now) {
            current = now
            val s = instance
            if (s != null) s.show(now)
            else if (now.playing) try { ContextCompat.startForegroundService(c, Intent(c, PlaybackService::class.java)) }
            catch (_: Exception) { /* not allowed to start now: it still plays while the screen is on */ }
        }

        /** Main thread only: posts it again (notifications were just allowed). */
        fun refresh() { instance?.let { s -> s.shownNote = ""; current?.let { s.show(it) } } }

        /** Main thread only. */
        fun stop() { current = null; instance?.finish() }

        private fun channel(ctx: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            val nm = ctx.getSystemService(NotificationManager::class.java)
            // shown with the other notifications and on the lock screen (a "silent" one is hidden there by some
            // phones), but it makes no sound and no vibration
            nm.createNotificationChannel(NotificationChannel(CHANNEL, ctx.getString(R.string.chPlayback), NotificationManager.IMPORTANCE_DEFAULT).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            })
            try { nm.deleteNotificationChannel("playback") } catch (_: Exception) { /* the old, silent one */ }
        }
    }
}
