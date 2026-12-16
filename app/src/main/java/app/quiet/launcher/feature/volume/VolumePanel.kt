package app.quiet.launcher.feature.volume

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.format.DateFormat
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.Surface
import android.view.ViewGroup
import android.view.WindowManager
import androidx.core.content.ContextCompat
import app.quiet.launcher.feature.lock.charge.springStep
import java.util.Date
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The overlay window that shows [VolumeSurface] and turns IVolumeController calls into it.
 *
 * Android keeps doing the volume work (which stream the keys move, calls, Bluetooth absolute volume,
 * the safe-volume limit); this draws and reports back whether it is on screen, because AudioService
 * only lets a key press change the volume while the panel says it is visible. The window never takes
 * focus and is untouchable while hidden, so a game or video underneath keeps every touch.
 */
internal class VolumePanel(
    private val ctx: Context,
    private val onAllowLoud: () -> Unit,
    private val onVisible: (Boolean) -> Unit,
) : VolumeController.Sink, VolumeSurface.Host {

    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val am = ctx.getSystemService(AudioManager::class.java)
    private val nm = ctx.getSystemService(NotificationManager::class.java)
    private val sm = ctx.getSystemService(SensorManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val d = ctx.resources.displayMetrics.density

    private var view: VolumeSurface? = null
    private var lp: WindowManager.LayoutParams? = null
    private var stream = AudioManager.STREAM_MUSIC
    private var touching = false
    private var shown = false
    private val vis = floatArrayOf(0f, 0f)
    private var visTarget = 0f
    private var slideX = 0f; private var slideY = 0f

    private val hide = Runnable { setShown(false) }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { if (shown) refresh(fromKey = false) }
    }
    private var receiverOn = false

    // ------------------------------------------------------------------ IVolumeController

    override fun volumeChanged(stream: Int, flags: Int) {
        val show = flags and VolumeController.FLAG_SHOW_UI != 0
        if (!show && !shown) return
        if (show) this.stream = displayStream(stream)
        refresh(fromKey = true)
        if (show) setShown(true)
        bumpHide()
    }

    override fun masterMuteChanged(flags: Int) {
        refresh(fromKey = false)
        if (flags and VolumeController.FLAG_SHOW_UI != 0) { setShown(true); bumpHide() }
    }

    override fun dismiss() = setShown(false)

    override fun loudWarning(flags: Int) {
        ensureView().loud = true
        stream = AudioManager.STREAM_MUSIC
        refresh(fromKey = false)
        setShown(true)
        bumpHide(6000)
    }

    override fun csdWarning(warning: Int, durationMs: Int) = loudWarning(0)

    // ------------------------------------------------------------------ surface callbacks

    override fun setVolume(stream: Int, value: Int) {
        runCatching { am.setStreamVolume(stream, value, 0) }.onFailure { Log.w(TAG, "set volume $stream", it) }
        if (view?.expanded == true) view?.showStream(stream)
        this.stream = stream
        bumpHide()
    }

    override fun setMute(stream: Int, mute: Boolean) {
        runCatching { am.adjustStreamVolume(stream, if (mute) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0) }
        later()
    }

    override fun setRinger(mode: Int) {
        if (mode == AudioManager.RINGER_MODE_SILENT && !SoundTimers.canControl(ctx)) { askDndAccess(); return }
        SoundTimers.setRinger(ctx, mode)
        later()
    }

    override fun toggleDnd() {
        if (!SoundTimers.canControl(ctx)) { askDndAccess(); return }
        SoundTimers.setDnd(ctx, !SoundTimers.dndOn(ctx))
        later()
    }

    override fun silentFor(minutes: Int) {
        if (!SoundTimers.canControl(ctx)) { askDndAccess(); return }
        SoundTimers.silentFor(ctx, minutes); later()
    }

    override fun dndFor(minutes: Int) {
        if (!SoundTimers.canControl(ctx)) { askDndAccess(); return }
        SoundTimers.dndFor(ctx, minutes); later()
    }

    override fun endSilent() { SoundTimers.endSilent(ctx); later() }
    override fun endDnd() { SoundTimers.endDnd(ctx); later() }

    override fun expand() {
        val v = view ?: return
        v.setExpanded(true)
        refresh(fromKey = false)
        place()
        lp?.let { runCatching { wm.updateViewLayout(v, it) } }
        bumpHide()
    }

    override fun openSettings() {
        setShown(false)
        runCatching { ctx.startActivity(Intent(Settings.ACTION_SOUND_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    override fun allowLoud() {
        view?.loud = false
        onAllowLoud.invoke()
        bumpHide()
    }

    override fun touching(on: Boolean) {
        touching = on
        if (on) main.removeCallbacks(hide) else bumpHide()
    }

    override fun outside() { if (!touching) setShown(false) }

    private fun askDndAccess() {
        setShown(false)
        runCatching { ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    private fun later() {
        main.postDelayed({ refresh(fromKey = false) }, 120)
        bumpHide()
    }

    // ------------------------------------------------------------------ state

    private fun displayStream(s: Int): Int = when (s) {
        AudioManager.STREAM_VOICE_CALL, 6 /* BLUETOOTH_SCO */ -> AudioManager.STREAM_VOICE_CALL
        AudioManager.STREAM_RING, AudioManager.STREAM_SYSTEM -> AudioManager.STREAM_RING
        AudioManager.STREAM_NOTIFICATION -> AudioManager.STREAM_NOTIFICATION
        AudioManager.STREAM_ALARM -> AudioManager.STREAM_ALARM
        VolumeSurface.STREAM_ASSISTANT -> VolumeSurface.STREAM_ASSISTANT
        else -> AudioManager.STREAM_MUSIC
    }

    private var fakeCall = false
    private fun inCall() = fakeCall || am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_IN_COMMUNICATION

    private fun order(): List<Int> = buildList {
        if (inCall() || stream == AudioManager.STREAM_VOICE_CALL) add(AudioManager.STREAM_VOICE_CALL)
        add(AudioManager.STREAM_MUSIC); add(AudioManager.STREAM_RING); add(AudioManager.STREAM_NOTIFICATION)
        add(AudioManager.STREAM_ALARM)
        // Google's voice (Gemini Live, Assistant) only while it is the stream the keys are moving.
        if (stream == VolumeSurface.STREAM_ASSISTANT && readable(VolumeSurface.STREAM_ASSISTANT)) add(VolumeSurface.STREAM_ASSISTANT)
    }

    private var assistantOk: Boolean? = null
    private fun readable(s: Int): Boolean = assistantOk ?: runCatching { am.getStreamMaxVolume(s) > 0 }.getOrDefault(false).also { assistantOk = it }

    private fun refresh(fromKey: Boolean) {
        val v = ensureView()
        v.ringer = am.ringerMode
        v.dnd = SoundTimers.dndOn(ctx)
        v.silentEnd = SoundTimers.silentUntil(ctx)
        v.dndEnd = SoundTimers.dndUntil(ctx)
        val streams = order()
        if (stream !in streams) stream = AudioManager.STREAM_MUSIC
        v.setStreams(streams)
        v.showStream(stream)
        // Settings › Water volume panel › Size: Meniscus's own slider or the Control Centre's
        v.controlSize = VolumePanelService.prefs(ctx).getBoolean("controlSize", false)
        // in a call with media playing too, the call and media sliders show side by side
        v.dual = inCall() && (fakeCall || runCatching { am.isMusicActive }.getOrDefault(false))
        for (s in streams) runCatching {
            val min = if (Build.VERSION.SDK_INT >= 28) am.getStreamMinVolume(s) else 0
            val max = am.getStreamMaxVolume(s)
            val now = am.getStreamVolume(s)
            // Do Not Disturb mutes ring and notifications behind the scenes; the tubes keep showing the
            // volume that comes back afterwards (the moon shows DND). Only a real media mute empties a tube.
            val muted = s == AudioManager.STREAM_MUSIC && am.isStreamMute(s)
            v.update(s, now, min, max, muted, fromKey && s == stream)
        }
        v.redraw()
    }

    private fun bumpHide(ms: Long = if (view?.expanded == true) 4000L else HIDE_MS) {
        main.removeCallbacks(hide)
        if (!touching) main.postDelayed(hide, ms)
    }

    // ------------------------------------------------------------------ window

    private fun ensureView(): VolumeSurface {
        view?.let { return it }
        val v = VolumeSurface(ctx, this)
        v.timeFormat = { t -> DateFormat.getTimeFormat(ctx).format(Date(t)) }
        val p = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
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

    /**
     * Next to the volume keys in portrait (right edge, upper third). In landscape (games, video) on the
     * right edge, centred top to bottom, where a thumb already is. Sliders stay upright.
     */
    private fun place() {
        val v = view ?: return
        val p = lp ?: return
        val rot = rotation()
        val bounds = if (Build.VERSION.SDK_INT >= 30) wm.currentWindowMetrics.bounds else null
        val sw = bounds?.width() ?: ctx.resources.displayMetrics.widthPixels
        val sh = bounds?.height() ?: ctx.resources.displayMetrics.heightPixels
        v.setScreenSize(sw, sh)
        val edge = (4 * d).roundToInt()
        val slide = 36 * d
        val big = v.expanded
        when (rot) {
            Surface.ROTATION_90, Surface.ROTATION_270 -> {
                p.gravity = Gravity.CENTER_VERTICAL or Gravity.RIGHT
                p.x = edge + landscapeInset(rot); p.y = 0; slideX = slide; slideY = 0f
            }
            Surface.ROTATION_180 -> { p.gravity = Gravity.BOTTOM or Gravity.LEFT; p.x = edge; p.y = (sh * 0.2f).roundToInt(); slideX = -slide; slideY = 0f }
            else -> { p.gravity = Gravity.TOP or Gravity.RIGHT; p.x = edge; p.y = (sh * if (big) 0.15f else 0.17f).roundToInt(); slideX = slide; slideY = 0f }
        }
    }

    /** Keeps the panel clear of a camera cutout on the right edge (the phone turned one way round). */
    private fun landscapeInset(rot: Int): Int = runCatching {
        if (Build.VERSION.SDK_INT < 30) 0
        else wm.currentWindowMetrics.windowInsets.getInsets(android.view.WindowInsets.Type.displayCutout()).right
    }.getOrDefault(0)

    /** A service context has no display; the window manager's default display is the phone's screen. */
    @Suppress("DEPRECATION")
    private fun rotation(): Int = runCatching { wm.defaultDisplay.rotation }.getOrDefault(Surface.ROTATION_0)

    private fun setShown(on: Boolean) {
        val v = view ?: if (on) ensureView() else return
        val p = lp ?: return
        if (on && !shown) {
            if (v.expanded) v.setExpanded(false)
            place()
            p.flags = p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            runCatching { wm.updateViewLayout(v, p) }
            v.start()
            startTilt()
            startReceiver()
            runCatching { onVisible(true) }
        }
        if (!on && shown) {
            main.removeCallbacks(hide); v.loud = false
            runCatching { onVisible(false) }
        }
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
            // No overshoot: the panel arrives and settles, it doesn't bounce (the water does the moving).
            if (!android.animation.ValueAnimator.areAnimatorsEnabled()) { vis[0] = visTarget; vis[1] = 0f }
            else springStep(vis, visTarget, if (visTarget > 0f) 340f else 240f, if (visTarget > 0f) 0.92f else 1f, dt)
            val k = vis[0].coerceIn(0f, 1.1f)
            v.alpha = k.coerceAtMost(1f)
            v.translationX = slideX * (1f - k)
            v.translationY = slideY * (1f - k)
            if (visTarget == 0f && vis[0] < 0.01f && abs(vis[1]) < 0.05f) {
                vis[0] = 0f; vis[1] = 0f; v.alpha = 0f
                v.stop(); stopTilt(); stopReceiver()
                if (v.expanded) v.setExpanded(false)
                lp?.let { p -> p.flags = p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE; runCatching { wm.updateViewLayout(v, p) } }
                visRunning = false
                return
            }
            if (visTarget == 1f && abs(vis[0] - 1f) < 0.002f && abs(vis[1]) < 0.01f) {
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

    private fun startReceiver() {
        if (receiverOn) return
        val f = IntentFilter().apply {
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
            addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
        }
        runCatching { ContextCompat.registerReceiver(ctx, stateReceiver, f, ContextCompat.RECEIVER_EXPORTED); receiverOn = true }
    }

    private fun stopReceiver() {
        if (!receiverOn) return
        runCatching { ctx.unregisterReceiver(stateReceiver) }; receiverOn = false
    }

    // ------------------------------------------------------------------ tilt (only while visible)

    private val accel = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private var tiltOn = false
    private val tiltListener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val v = view ?: return
            val ax = e.values[0]; val ay = e.values[1]
            val (sx, sy) = when (rotation()) {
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
        stopTilt(); stopReceiver()
        if (shown) runCatching { onVisible(false) }
        view?.let { it.stop(); runCatching { wm.removeViewImmediate(it) } }
        view = null; lp = null; shown = false
    }

    /** Debug: show the panel as if a volume key was pressed; [expanded] opens the full panel. */
    fun test(expanded: Boolean = false) {
        volumeChanged(AudioManager.STREAM_MUSIC, VolumeController.FLAG_SHOW_UI)
        if (expanded) main.postDelayed({ expand() }, 300)
    }

    /** Debug: the call + media pair, as in a call with music playing (no real call needed). */
    fun testDual() {
        fakeCall = true
        volumeChanged(AudioManager.STREAM_VOICE_CALL, VolumeController.FLAG_SHOW_UI)
        main.postDelayed({ fakeCall = false }, 6000)
    }

    companion object {
        private const val TAG = "QuietVolume"
        private const val HIDE_MS = 2000L
    }
}
