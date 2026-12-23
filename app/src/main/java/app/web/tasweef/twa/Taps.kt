package app.web.tasweef.twa

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * The small ticks felt while a video is moved along the strip: one for each place it passes. Android's ready-made
 * haptics are long, and each one cuts the one before it, so passing ten places quickly was felt as two or three.
 * These are a few milliseconds each and wait for one another, on a thread of their own; when the hand is quicker
 * than can be felt, the last few are dropped rather than coming late.
 * Tied to the phone's touch-feedback setting, like any other haptic.
 */
@SuppressLint("MissingPermission")
internal class Taps(ctx: Context) {
    private val vib: Vibrator? =
        if (Build.VERSION.SDK_INT >= 31) (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        else @Suppress("DEPRECATION") (ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)
    private val thread = HandlerThread("taps").apply { start() }
    private val h = Handler(thread.looper)
    private var left = 0
    private var going = false
    private var strength = 0.5f
    private var gap = 24L
    private var made: Pair<Float, VibrationEffect?>? = null

    private val step = object : Runnable {
        override fun run() {
            if (left <= 0) { going = false; return }
            left--
            play()
            h.postDelayed(this, gap)
        }
    }

    fun ticks(n: Int, strength: Float, gapMs: Int) {
        h.post {
            this.strength = strength.coerceIn(0.05f, 1f)
            gap = gapMs.coerceIn(12, 100).toLong()
            left = minOf(left + n, MAX_WAITING)
            if (!going) { going = true; step.run() }
        }
    }

    /** Something else is about to be felt (the video put down): nothing left over plays into it. */
    fun stop() { h.post { left = 0 } }
    fun close() { thread.quitSafely() }

    private fun play() {
        val v = vib ?: return
        try {
            if (Build.VERSION.SDK_INT < 26) { @Suppress("DEPRECATION") v.vibrate(8); return }
            val e = made?.takeIf { it.first == strength }?.second ?: effect(v).also { made = strength to it } ?: return
            if (Build.VERSION.SDK_INT >= 33) v.vibrate(e, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH))
            else @Suppress("DEPRECATION") v.vibrate(e, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).build())
        } catch (_: Exception) { /* no vibrator, or not now */ }
    }

    private fun effect(v: Vibrator): VibrationEffect? = when {
        Build.VERSION.SDK_INT < 26 -> null
        Build.VERSION.SDK_INT >= 30 && v.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_TICK) ->
            VibrationEffect.startComposition().addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, strength).compose()
        v.hasAmplitudeControl() -> VibrationEffect.createOneShot(10, (strength * 160).toInt().coerceIn(1, 255))
        Build.VERSION.SDK_INT >= 29 -> VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
        else -> VibrationEffect.createOneShot(8, VibrationEffect.DEFAULT_AMPLITUDE)
    }

    private companion object { const val MAX_WAITING = 5 }
}
