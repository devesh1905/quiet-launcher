package app.quiet.launcher.feature.volume

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.Surface
import android.view.WindowManager
import app.quiet.launcher.feature.lock.charge.springStep
import kotlin.math.roundToInt

/**
 * The overlay window that shows [MeniscusView] and turns IVolumeController calls into it.
 *
 * Android keeps doing the volume work (which stream the keys move, calls, Bluetooth absolute volume,
 * the safe-volume limit); this only draws. The window is as small as the tube, never takes focus, and
 * is untouchable while hidden, so a game or video underneath keeps every touch.
 */
internal class VolumePanel(private val ctx: Context, private val onAllowLoud: () -> Unit) : VolumeController.Sink, MeniscusView.Listener {

    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val am = ctx.getSystemService(AudioManager::class.java)
    private val sm = ctx.getSystemService(SensorManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val d = ctx.resources.displayMetrics.density

    private var view: MeniscusView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var stream = AudioManager.STREAM_MUSIC
    private var userStream = false // the user picked the stream on the panel: keys still move Android's choice
    private var touching = false
    private var shown = false
    private val vis = floatArrayOf(0f, 0f)
    private var visTarget = 0f
    private var slideX = 0f; private var slideY = 0f

    private val hide = Runnable { setShown(false) }

    // ------------------------------------------------------------------ IVolumeController

    override fun volumeChanged(stream: Int, flags: Int) {
        val show = flags and VolumeController.FLAG_SHOW_UI != 0
        if (!show && !shown) return
        if (!userStream || show) { this.stream = displayStream(stream); userStream = false }
        refresh(haptic = true)
        if (show) setShown(true)
        bumpHide()
    }

    override fun masterMuteChanged(flags: Int) {
        refresh(haptic = false)
        if (flags and VolumeController.FLAG_SHOW_UI != 0) { setShown(true); bumpHide() }
    }

    override fun dismiss() = setShown(false)

    override fun loudWarning(flags: Int) {
        ensureView().loud = true
        stream = AudioManager.STREAM_MUSIC
        refresh(haptic = false)
        setShown(true)
        bumpHide(6000)
    }

    override fun csdWarning(warning: Int, durationMs: Int) = loudWarning(0)

    // ------------------------------------------------------------------ view callbacks

    override fun onDragValue(value: Int) {
        runCatching { am.setStreamVolume(stream, value, 0) }.onFailure { Log.w(TAG, "set volume", it) }
        bumpHide()
    }

    override fun onDragEnd() { refresh(haptic = false); bumpHide() }

    override fun onIconTap() {
        val order = buildList {
            if (am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_IN_COMMUNICATION) add(AudioManager.STREAM_VOICE_CALL)
            add(AudioManager.STREAM_MUSIC); add(AudioManager.STREAM_RING); add(AudioManager.STREAM_ALARM)
        }
        stream = order[(order.indexOf(stream) + 1) % order.size]
        userStream = true
        refresh(haptic = false)
        bumpHide()
    }

    /** On the ring stream: Ring → Vibrate → Silent. Silent needs Do Not Disturb access; it falls back to Vibrate. */
    override fun onIconLongPress() {
        if (stream != AudioManager.STREAM_RING) { stream = AudioManager.STREAM_RING; userStream = true; refresh(false); bumpHide(); return }
        val next = when (am.ringerMode) {
            AudioManager.RINGER_MODE_NORMAL -> AudioManager.RINGER_MODE_VIBRATE
            AudioManager.RINGER_MODE_VIBRATE -> AudioManager.RINGER_MODE_SILENT
            else -> AudioManager.RINGER_MODE_NORMAL
        }
        runCatching { am.ringerMode = next }.onFailure {
            if (next == AudioManager.RINGER_MODE_SILENT) runCatching { am.ringerMode = AudioManager.RINGER_MODE_NORMAL }
        }
        main.postDelayed({ refresh(false) }, 120)
        bumpHide()
    }

    override fun onAllowLoud() {
        view?.loud = false
        onAllowLoud.invoke()
        bumpHide()
    }

    override fun onOutside() { if (!touching) setShown(false) }

    override fun onTouching(touching: Boolean) {
        this.touching = touching
        if (touching) main.removeCallbacks(hide) else bumpHide()
    }

    // ------------------------------------------------------------------ state

    private fun displayStream(s: Int): Int = when (s) {
        AudioManager.STREAM_VOICE_CALL, 6 /* BLUETOOTH_SCO */ -> AudioManager.STREAM_VOICE_CALL
        AudioManager.STREAM_RING, AudioManager.STREAM_NOTIFICATION, AudioManager.STREAM_SYSTEM -> AudioManager.STREAM_RING
        AudioManager.STREAM_ALARM -> AudioManager.STREAM_ALARM
        else -> AudioManager.STREAM_MUSIC
    }

    private fun refresh(haptic: Boolean) {
        val v = ensureView()
        val min = if (Build.VERSION.SDK_INT >= 28) am.getStreamMinVolume(stream) else 0
        val max = am.getStreamMaxVolume(stream)
        val now = am.getStreamVolume(stream)
        val muted = am.isStreamMute(stream)
        when (stream) {
            AudioManager.STREAM_VOICE_CALL -> v.setStream(MeniscusView.Glyph.CALL, "Call", Color.rgb(0x9C, 0xF0, 0xC8), Color.rgb(0x13, 0x6B, 0x4A))
            AudioManager.STREAM_RING -> {
                val g = when (am.ringerMode) {
                    AudioManager.RINGER_MODE_VIBRATE -> MeniscusView.Glyph.VIBRATE
                    AudioManager.RINGER_MODE_SILENT -> MeniscusView.Glyph.SILENT
                    else -> MeniscusView.Glyph.RING
                }
                v.setStream(g, "Ring", Color.rgb(0xFF, 0xD0, 0x9A), Color.rgb(0x9A, 0x4A, 0x16))
            }
            AudioManager.STREAM_ALARM -> v.setStream(MeniscusView.Glyph.ALARM, "Alarm", Color.rgb(0xFF, 0xB0, 0xC4), Color.rgb(0x8E, 0x24, 0x48))
            else -> v.setStream(if (muted || now == 0) MeniscusView.Glyph.MEDIA_MUTED else MeniscusView.Glyph.MEDIA, "Media",
                Color.rgb(0x9C, 0xD4, 0xFF), Color.rgb(0x14, 0x48, 0x92))
        }
        v.setVolume(if (muted) min else now, min, max, haptic)
    }

    private fun bumpHide(ms: Long = HIDE_MS) {
        main.removeCallbacks(hide)
        if (!touching) main.postDelayed(hide, ms)
    }

    // ------------------------------------------------------------------ window

    private fun ensureView(): MeniscusView {
        view?.let { return it }
        val v = MeniscusView(ctx, this)
        val p = WindowManager.LayoutParams(
            v.wantW, v.wantH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            title = "Quiet volume"
            if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            windowAnimations = 0
        }
        v.alpha = 0f
        wm.addView(v, p)
        view = v; lp = p
        return v
    }

    /** Next to the volume keys, which sit on the right edge in portrait (upper third). The tube stays upright. */
    private fun place() {
        val v = view ?: return
        val p = lp ?: return
        val rot = rotation()
        val bounds = if (Build.VERSION.SDK_INT >= 30) wm.currentWindowMetrics.bounds else null
        val sw = bounds?.width() ?: ctx.resources.displayMetrics.widthPixels
        val sh = bounds?.height() ?: ctx.resources.displayMetrics.heightPixels
        val edge = (4 * d).roundToInt()
        val slide = 36 * d
        when (rot) {
            Surface.ROTATION_90 -> { // keys on the top edge, left part
                p.gravity = Gravity.TOP or Gravity.LEFT; p.x = (sw * 0.16f).roundToInt(); p.y = edge
                v.numberLeft = false; slideX = 0f; slideY = -slide
            }
            Surface.ROTATION_270 -> { // keys on the bottom edge, right part
                p.gravity = Gravity.BOTTOM or Gravity.RIGHT; p.x = (sw * 0.16f).roundToInt(); p.y = edge
                v.numberLeft = true; slideX = 0f; slideY = slide
            }
            Surface.ROTATION_180 -> { // keys on the left edge, lower part
                p.gravity = Gravity.BOTTOM or Gravity.LEFT; p.x = edge; p.y = (sh * 0.2f).roundToInt()
                v.numberLeft = false; slideX = -slide; slideY = 0f
            }
            else -> {
                p.gravity = Gravity.TOP or Gravity.RIGHT; p.x = edge; p.y = (sh * 0.17f).roundToInt()
                v.numberLeft = true; slideX = slide; slideY = 0f
            }
        }
    }

    /** A service context has no display; the window manager's default display is the phone's screen. */
    @Suppress("DEPRECATION")
    private fun rotation(): Int = runCatching { wm.defaultDisplay.rotation }.getOrDefault(Surface.ROTATION_0)

    private fun setShown(on: Boolean) {
        val v = view ?: if (on) ensureView() else return
        val p = lp ?: return
        if (on && !shown) {
            place()
            p.flags = p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            runCatching { wm.updateViewLayout(v, p) }
            v.start()
            startTilt()
        }
        if (!on && shown) { main.removeCallbacks(hide); v.loud = false; userStream = false }
        shown = on
        visTarget = if (on) 1f else 0f
        animateVis()
    }

    private var visRunning = false
    private var visLast = 0L
    private val visFrame = object : Choreographer.FrameCallback {
        override fun doFrame(now: Long) {
            val v = view ?: run { visRunning = false; return }
            val dt = if (visLast == 0L) 1f / 60f else ((now - visLast) / 1e9f).coerceIn(1f / 240f, 1f / 30f)
            visLast = now
            springStep(vis, visTarget, if (visTarget > 0f) 320f else 220f, if (visTarget > 0f) 0.62f else 1f, dt)
            val k = vis[0].coerceIn(0f, 1.1f)
            v.alpha = k.coerceAtMost(1f)
            v.translationX = slideX * (1f - k)
            v.translationY = slideY * (1f - k)
            if (visTarget == 0f && vis[0] < 0.01f && kotlin.math.abs(vis[1]) < 0.05f) {
                vis[0] = 0f; vis[1] = 0f; v.alpha = 0f
                v.stop(); stopTilt()
                lp?.let { p -> p.flags = p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE; runCatching { wm.updateViewLayout(v, p) } }
                visRunning = false
                return
            }
            if (visTarget == 1f && kotlin.math.abs(vis[0] - 1f) < 0.002f && kotlin.math.abs(vis[1]) < 0.01f) {
                vis[0] = 1f; vis[1] = 0f; v.alpha = 1f; v.translationX = 0f; v.translationY = 0f
                visRunning = false
                return
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun animateVis() {
        if (visRunning) return
        visRunning = true; visLast = 0L
        Choreographer.getInstance().postFrameCallback(visFrame)
    }

    // ------------------------------------------------------------------ tilt (only while visible)

    private val accel = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private var tiltOn = false
    private val tiltListener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val v = view ?: return
            val ax = e.values[0]; val ay = e.values[1]
            val rot = rotation()
            // Specific force -> screen-space gravity (y down).
            val (sx, sy) = when (rot) {
                Surface.ROTATION_90 -> -ay to ax
                Surface.ROTATION_180 -> -ax to -ay
                Surface.ROTATION_270 -> ay to -ax
                else -> ax to ay
            }
            v.gravityX += (-sx - v.gravityX) * 0.25f
            v.gravityY += (sy - v.gravityY) * 0.25f
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private fun startTilt() {
        if (tiltOn || accel == null) return
        tiltOn = sm.registerListener(tiltListener, accel, SensorManager.SENSOR_DELAY_GAME, main)
    }

    private fun stopTilt() {
        if (!tiltOn) return
        sm.unregisterListener(tiltListener); tiltOn = false
    }

    fun release() {
        main.removeCallbacksAndMessages(null)
        stopTilt()
        view?.let { it.stop(); runCatching { wm.removeViewImmediate(it) } }
        view = null; lp = null; shown = false
    }

    /** Debug: show the panel as if a volume key was pressed. */
    fun test() = volumeChanged(AudioManager.STREAM_MUSIC, VolumeController.FLAG_SHOW_UI)

    companion object {
        private const val TAG = "QuietVolume"
        private const val HIDE_MS = 2000L
    }
}
