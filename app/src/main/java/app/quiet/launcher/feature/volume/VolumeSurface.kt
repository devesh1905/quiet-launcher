package app.quiet.launcher.feature.volume

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.media.AudioManager
import android.os.Build
import android.view.Choreographer
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import app.quiet.launcher.feature.lock.charge.springStep
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** One stream's tube: its water, where it sits, and the stream's current numbers. */
internal class StreamTube(val stream: Int) {
    val sim = TubeSim()
    val rect = RectF()
    var min = 0; var max = 15; var value = 0
    var muted = false
    var emph = 0f
}

/**
 * Meniscus: everything inside the volume window, drawn on one hardware canvas.
 *
 * Compact (a key press): ⋯ above one tube, the bell (ring / vibrate / silent) and moon (Do Not Disturb)
 * below, as HyperOS lays them out. Expanded (⋯): a smoked-glass slab with every stream's tube side by
 * side, and two rows like HyperOS's: bell + "slide to set timer", moon + "slide to set timer", where the
 * timer is a spirit level: the bubble's place along the vial is the duration.
 *
 * Streams are told apart the way glassware is: an etched mark on each tube, a fixed order, and (only
 * side by side) the faint natural cast of different liquids. No numbers: the water is the reading.
 */
@SuppressLint("ViewConstructor")
internal class VolumeSurface(context: Context, private val host: Host) : View(context) {

    interface Host {
        fun setVolume(stream: Int, value: Int)
        fun setMute(stream: Int, mute: Boolean)
        fun setRinger(mode: Int)
        fun toggleDnd()
        fun silentFor(minutes: Int)
        fun dndFor(minutes: Int)
        fun endSilent()
        fun endDnd()
        fun expand()
        fun allowLoud()
        fun openSettings()
        fun touching(on: Boolean)
        fun outside()
    }

    private val dp = resources.displayMetrics.density
    private val renderer = TubeRenderer(dp)
    private val etch = Etch(dp)
    private val button = GlassButton(dp)
    private val silentLevel = TimerWater(dp, etch)
    private val dndLevel = TimerWater(dp, etch)

    // ---- state the panel sets
    val tubes = LinkedHashMap<Int, StreamTube>()
    var active = AudioManager.STREAM_MUSIC
        private set
    var expanded = false; private set
    var ringer = AudioManager.RINGER_MODE_NORMAL
    var dnd = false
    var silentEnd = 0L
    var dndEnd = 0L
    var gravityX = 0f
    var gravityY = 9.8f
    var timeFormat: (Long) -> String = { it.toString() }
    /**
     * In a call while media also plays: the compact panel shows the call and media sliders side by side
     * (as HyperOS does), so either can be set without opening the full panel.
     */
    var dual = false
        set(v) { if (field != v) { field = v; requestLayout(); layoutParts(); invalidate() } }

    // ---- layout
    private val pad = 14 * dp
    private val dotsR = 14 * dp
    private val btnR = 23 * dp
    // Same footprint as HyperOS's own panel (measured on the Poco F6): a 60 x 178 dp slider with ⋯ in
    // its top, then 60 x 40 dp pill buttons, 10 dp apart. [controlSize]: the Control Centre's volume
    // bar instead (also measured): 74 x 163 dp with 24 dp corners, the buttons as wide.
    var controlSize = false
        set(v) { if (field != v) { field = v; requestLayout(); layoutParts(); invalidate() } }
    private val cTubeW: Float get() = if (controlSize) 74 * dp else 60 * dp
    private val cTubeH: Float get() = if (controlSize) 163 * dp else 178 * dp
    /** Slider corner radius: a pill, or the Control Centre's rounded rectangle. */
    private fun tubeCorner(w: Float): Float = if (controlSize) min(24 * dp, w / 2) else w / 2
    private val cBtnH = 40 * dp
    private val cGap = 10 * dp
    private val dots = RectF(); private val bell = RectF(); private val moon = RectF()
    private val card = RectF(); private val gear = RectF()
    private val silentRow = RectF(); private val dndRow = RectF()
    private var screenW = 1080
    private var screenH = 2400
    /** Tube height in the expanded slab: as tall as HyperOS's, shorter when the screen is (landscape). */
    private val eTubeH: Float get() = min(232 * dp, max(120 * dp, screenH - 32 * dp - 224 * dp))
    private val cardH: Float get() = eTubeH + 200 * dp
    var loud = false

    fun compactSize(): Pair<Int, Int> =
        if (dualNow()) Pair((2 * pad + 2 * cTubeW + cGap).roundToInt(), (pad * 2 + cTubeH + cGap + cBtnH).roundToInt())
        else Pair((2 * pad + cTubeW).roundToInt(), (pad * 2 + cTubeH + 2 * (cGap + cBtnH)).roundToInt())

    /** The two sliders a call shows: call first, media beside it. */
    private fun dualPair(): List<StreamTube>? {
        if (!dual) return null
        val call = tubes[AudioManager.STREAM_VOICE_CALL] ?: return null
        val media = tubes[AudioManager.STREAM_MUSIC] ?: return null
        return listOf(call, media)
    }
    private fun dualNow() = dualPair() != null
    private fun cardW(): Float = min(344 * dp, screenW - 24 * dp)
    fun expandedSize(): Pair<Int, Int> = Pair((cardW() + 24 * dp).roundToInt(), (24 * dp + cardH).roundToInt())

    fun setScreenSize(w: Int, h: Int) { if (w != screenW || h != screenH) { screenW = w; screenH = h; requestLayout() } }

    fun setExpanded(on: Boolean) {
        expanded = on
        exp[0] = if (on && !reduceMotion) 0f else 1f; exp[1] = 0f
        kick()
        requestLayout(); layoutParts(); invalidate()
    }

    // ---- motion
    private val exp = floatArrayOf(1f, 0f)
    private var time = 0f
    private var running = false
    private var live = false
    private var last = 0L
    private var quietFor = 0f
    /** System "Remove animations" (Reduce motion): levels jump, water stays still. */
    private var reduceMotion = false
    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(now: Long) {
            if (!running) return
            val dt = if (last == 0L) 1f / 60f else ((now - last) / 1e9f).coerceIn(1f / 240f, 1f / 30f)
            last = now
            step(dt)
            invalidate()
            // Battery: once everything has settled and nobody is touching, stop drawing frames until
            // something changes (a key press, a drag, a timer tick).
            quietFor = if (settled()) quietFor + dt else 0f
            if (quietFor > 0.5f) { running = false; return }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun settled(): Boolean {
        if (dragTube != null || dragPill != 0 || pressed != 0) return false
        if (abs(exp[0] - 1f) > 0.002f || abs(exp[1]) > 0.01f) return false
        if (silentLevel.moving || dndLevel.moving) return false
        for (t in tubes.values) if (t.sim.busy(0.25f * dp)) return false
        return true
    }

    /** Draw frames while the panel is on screen; [kick] restarts them after a quiet spell. */
    fun start() {
        live = true
        reduceMotion = !android.animation.ValueAnimator.areAnimatorsEnabled()
        kick()
    }
    fun stop() { live = false; running = false; Choreographer.getInstance().removeFrameCallback(frame) }
    private fun kick() {
        quietFor = 0f
        if (live && !running) { running = true; last = 0L; Choreographer.getInstance().postFrameCallback(frame) }
    }

    /** Ringer, DND or timer state changed: draw it. */
    fun redraw() { kick(); invalidate() }

    /** Which streams have tubes, in their fixed order. Existing water is kept. */
    fun setStreams(order: List<Int>) {
        if (tubes.keys.toList() == order) return
        val old = HashMap(tubes)
        tubes.clear()
        order.forEach { tubes[it] = old[it] ?: StreamTube(it) }
        if (expanded) requestLayout()
        layoutParts()
    }

    fun showStream(stream: Int) {
        if (active == stream) return
        kick()
        active = stream
        if (!expanded) layoutParts()
    }

    /** A stream's numbers changed (key press, drag, or another app). */
    fun update(stream: Int, value: Int, min: Int, max: Int, muted: Boolean, fromKey: Boolean) {
        val t = tubes[stream] ?: return
        val old = t.value
        t.min = min; t.max = max(max, min + 1); t.value = value.coerceIn(t.min, t.max); t.muted = muted
        applyTarget(t, snap = reduceMotion)
        if (old != t.value) {
            if (!reduceMotion) t.sim.splash(if (fromKey) 0.8f else 0.5f, t.value > old)
            kick()
            if (fromKey) tick(t.value == t.min || t.value == t.max)
        }
        invalidate()
    }

    private fun applyTarget(t: StreamTube, snap: Boolean) {
        val f = if (t.muted) 0f else (t.value - t.min) / (t.max - t.min).toFloat()
        t.sim.setTarget(f * t.sim.h, snap)
    }

    private fun tick(edge: Boolean) {
        performHapticFeedback(if (edge && Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.CLOCK_TICK)
    }

    // ------------------------------------------------------------------ layout

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val (w, h) = if (expanded) expandedSize() else compactSize()
        setMeasuredDimension(w, h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = layoutParts()

    private fun visibleTubes(): List<StreamTube> = if (expanded) tubes.values.toList() else dualPair() ?: listOfNotNull(tubes[active])

    private fun layoutParts() {
        val pair = dualPair()
        if (!expanded && pair != null) {
            // call | media side by side; ⋯ in the top of the one the keys move; bell | moon in one row below
            var x = pad
            val y = pad
            pair.forEach { setTube(it, x, y, cTubeW, cTubeH); x += cTubeW + cGap }
            val keyed = pair.firstOrNull { it.stream == active } ?: pair[0]
            val kx = keyed.rect.centerX()
            dots.set(kx - dotsR, y + 6 * dp, kx + dotsR, y + 6 * dp + 2 * dotsR)
            val by = y + cTubeH + cGap
            bell.set(pad, by, pad + cTubeW, by + cBtnH)
            moon.set(pad + cTubeW + cGap, by, pad + 2 * cTubeW + cGap, by + cBtnH)
            return
        }
        if (!expanded) {
            val cx = width / 2f
            var y = pad
            tubes[active]?.let { setTube(it, cx - cTubeW / 2, y, cTubeW, cTubeH) }
            // ⋯ sits inside the top of the glass, like HyperOS
            dots.set(cx - dotsR, y + 6 * dp, cx + dotsR, y + 6 * dp + 2 * dotsR)
            y += cTubeH + cGap
            bell.set(cx - cTubeW / 2, y, cx + cTubeW / 2, y + cBtnH); y += cBtnH + cGap
            moon.set(cx - cTubeW / 2, y, cx + cTubeW / 2, y + cBtnH)
            return
        }
        val cw = cardW()
        card.set(12 * dp, 12 * dp, 12 * dp + cw, 12 * dp + cardH)
        val ip = 18 * dp
        gear.set(card.right - ip - 26 * dp, card.top + 10 * dp, card.right - ip, card.top + 36 * dp)
        val list = tubes.values.toList()
        val n = list.size.coerceAtLeast(1)
        val gap = 12 * dp
        val tw = min(54 * dp, (cw - 2 * ip - (n - 1) * gap) / n)
        val total = n * tw + (n - 1) * gap
        var x = card.centerX() - total / 2
        val ty = card.top + ip + 30 * dp
        val th = eTubeH
        list.forEach { setTube(it, x, ty, tw, th); x += tw + gap }
        var ry = ty + th + 18 * dp
        val br = 26 * dp
        bell.set(card.left + ip, ry, card.left + ip + 2 * br, ry + 2 * br)
        silentRow.set(bell.right + 12 * dp, ry, card.right - ip, ry + 52 * dp)
        ry += 52 * dp + 12 * dp
        moon.set(card.left + ip, ry, card.left + ip + 2 * br, ry + 2 * br)
        dndRow.set(moon.right + 12 * dp, ry, card.right - ip, ry + 52 * dp)
    }

    private fun setTube(t: StreamTube, x: Float, y: Float, w: Float, h: Float) {
        t.rect.set(x, y, x + w, y + h)
        val inW = w - 2 * renderer.wall; val inH = h - 2 * renderer.wall
        val resized = abs(t.sim.w - inW) > 0.5f || abs(t.sim.h - inH) > 0.5f
        t.sim.w = inW; t.sim.h = inH; t.sim.dp = dp
        applyTarget(t, snap = resized)
    }

    // ------------------------------------------------------------------ physics

    private fun step(dt: Float) {
        time += dt
        springStep(exp, 1f, 320f, 0.95f, dt)
        val slope = if (abs(gravityY) > 2.5f) (gravityX / gravityY).coerceIn(-0.7f, 0.7f) else 0f
        for (t in tubes.values) {
            t.emph += ((if (t.stream == active) 1f else 0f) - t.emph) * min(1f, dt * 8f)
            t.sim.step(dt, slope)
        }
        if (dragPill != 1) silentLevel.target = restT(silentEnd)
        if (dragPill != 2) dndLevel.target = restT(dndEnd)
        silentLevel.step(dt, reduceMotion); dndLevel.step(dt, reduceMotion)
    }

    /** Where the water rests for a running timer: the time left, on the stops' scale (stop i at (i+1)/n). */
    private fun restT(end: Long): Float {
        if (end <= 0L) return 0f
        val left = (end - System.currentTimeMillis()) / 60_000f
        val s = SoundTimers.STOPS_MIN; val n = s.size.toFloat()
        if (left <= s[0]) return (left / s[0]).coerceIn(0f, 1f) / n
        for (i in 1 until s.size) if (left <= s[i]) return (i + (left - s[i - 1]) / (s[i] - s[i - 1])) / n
        return 1f
    }


    // ------------------------------------------------------------------ draw

    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cardRim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f * dp; color = Color.argb(34, 255, 255, 255) }
    private val cardShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(60, 0, 0, 0); setShadowLayer(14 * dp, 0f, 4 * dp, Color.argb(70, 0, 0, 0)) }
    private val smallShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(40, 0, 0, 0); setShadowLayer(10 * dp, 0f, 4 * dp, Color.argb(90, 0, 0, 0)) }
    private val dotsPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(80, 22, 24, 26) }
    private val loudText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(230, 255, 255, 255); textSize = 17 * dp; textAlign = Paint.Align.CENTER; typeface = android.graphics.Typeface.DEFAULT_BOLD }
    private val dotsRim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f * dp; color = Color.argb(70, 255, 255, 255) }

    override fun onDraw(c: Canvas) {
        val k = exp[0].coerceIn(0f, 1.05f)
        if (expanded) {
            c.save()
            // grows out from the side the compact panel sat on; the offscreen fade layer only while it does
            val fading = k < 0.995f
            if (fading) {
                c.scale(0.94f + 0.06f * k, 0.94f + 0.06f * k, card.right, card.top + card.height() * 0.3f)
                c.saveLayerAlpha(0f, 0f, width.toFloat(), height.toFloat(), (k * 255).toInt().coerceIn(0, 255))
            } else c.save()
            drawCard(c)
            for (t in tubes.values) drawTube(c, t, tinted = true)
            drawButtons(c)
            drawLevels(c)
            etch.draw(c, Glyph.GEAR, gear.centerX(), gear.centerY(), gear.width() * 0.8f, alpha = 0.75f)
            c.restore(); c.restore()
            return
        }
        val pair = dualPair()
        if (pair != null) pair.forEach { drawTube(c, it, tinted = false) }
        else tubes[active]?.let { drawTube(c, it, tinted = false) }
        if (loud) {
            c.drawCircle(dots.centerX(), dots.centerY(), dotsR, dotsPaint)
            c.drawCircle(dots.centerX(), dots.centerY(), dotsR - 0.5f * dp, dotsRim)
            c.drawText("!", dots.centerX(), dots.centerY() + loudText.textSize * 0.36f, loudText)
        } else etch.draw(c, Glyph.DOTS, dots.centerX(), dots.centerY(), dotsR * 1.25f, alpha = 0.85f)
        drawButtons(c)
    }

    private var cardShaderH = -1f
    private fun drawCard(c: Canvas) {
        val r = 30 * dp
        c.drawRoundRect(card, r, r, cardShadow)
        if (cardShaderH != card.height()) {
            cardShaderH = card.height()
            // a flat pane of smoked glass, a touch lighter at the top (the keyboard's language)
            cardPaint.shader = LinearGradient(0f, card.top, 0f, card.bottom, Color.argb(240, 30, 32, 35), Color.argb(246, 20, 22, 24), Shader.TileMode.CLAMP)
        }
        c.drawRoundRect(card, r, r, cardPaint)
        c.drawRoundRect(card, r, r, cardRim)
    }

    private fun drawTube(c: Canvas, t: StreamTube, tinted: Boolean) {
        val tint = if (tinted) tintFor(t.stream) else CLEAR
        renderer.draw(c, t.rect, t.sim, tint, if (expanded || dual) t.emph else 0f, tubeCorner(t.rect.width()))
        val g = glyphFor(t)
        val s = t.rect.width() * 0.42f
        val gy = t.rect.bottom - t.rect.width() * 0.62f
        // under the frosted water the icon reads dark, as on HyperOS's white fill
        val covered = renderer.surfaceY(t.rect, t.sim) < gy - s * 0.15f
        etch.draw(c, g, t.rect.centerX(), gy, s, dark = covered, alpha = 0.9f)
        // Expanded: a small lit dot under the tube the volume keys move
        if (expanded && t.emph > 0.02f) {
            activeDot.alpha = (220 * t.emph).toInt()
            c.drawCircle(t.rect.centerX(), t.rect.bottom + 8 * dp, 2.6f * dp, activeDot)
        }
    }
    private val activeDot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

    private fun drawButtons(c: Canvas) {
        val ringGlyph = when (ringer) { AudioManager.RINGER_MODE_VIBRATE -> Glyph.VIBRATE; AudioManager.RINGER_MODE_SILENT -> Glyph.SILENT; else -> Glyph.BELL }
        button.draw(c, bell, if (ringer != AudioManager.RINGER_MODE_NORMAL) 1f else 0f, if (pressed == 1) 1f else 0f, etch, ringGlyph)
        button.draw(c, moon, if (dnd) 1f else 0f, if (pressed == 2) 1f else 0f, etch, Glyph.MOON)
    }

    private fun drawLevels(c: Canvas) {
        drawPill(c, 1, silentLevel, silentRow, silentEnd, "Silent")
        drawPill(c, 2, dndLevel, dndRow, dndEnd, "Do not disturb")
    }

    private fun drawPill(c: Canvas, which: Int, p: TimerWater, r: RectF, end: Long, name: String) {
        val n = SoundTimers.STOPS_MIN.size
        when {
            dragPill == which -> {
                val stop = stopFor(rawPill)
                when {
                    stop != null -> p.draw(c, r, n, SoundTimers.label(stop), "until " + timeFormat(System.currentTimeMillis() + stop * 60_000L))
                    end > 0L -> p.draw(c, r, n, "Off", "let go to end")
                    else -> p.draw(c, r, n, name, "Slide to set a timer")
                }
            }
            end > 0L -> p.draw(c, r, n, name, "until " + timeFormat(end))
            else -> p.draw(c, r, n, name, "Slide to set a timer")
        }
    }

    /** The stop nearest [t] (stops at 1/n … n/n), or null short of half way to the first. */
    private fun stopFor(t: Float): Int? {
        val n = SoundTimers.STOPS_MIN.size
        val i = (t * n).roundToInt()
        return if (i <= 0) null else SoundTimers.STOPS_MIN[(i - 1).coerceAtMost(n - 1)]
    }

    private fun glyphFor(t: StreamTube): Glyph = when (t.stream) {
        AudioManager.STREAM_MUSIC -> if (t.muted || t.value == t.min) Glyph.MEDIA_MUTED else Glyph.MEDIA
        AudioManager.STREAM_RING -> Glyph.RING
        AudioManager.STREAM_NOTIFICATION -> Glyph.NOTIFICATION
        AudioManager.STREAM_ALARM -> Glyph.ALARM
        AudioManager.STREAM_VOICE_CALL -> Glyph.CALL
        STREAM_ASSISTANT -> Glyph.ASSISTANT
        else -> Glyph.MEDIA
    }

    private fun tintFor(s: Int): FloatArray = when (s) {
        AudioManager.STREAM_RING -> TEA
        AudioManager.STREAM_NOTIFICATION -> SEA_GLASS
        AudioManager.STREAM_ALARM -> SMOKE
        STREAM_ASSISTANT -> COOL
        else -> CLEAR
    }

    // ------------------------------------------------------------------ touch

    private var dragTube: StreamTube? = null
    private var dragPill = 0
    private var pressed = 0 // 1 bell, 2 moon, 3 dots, 4 gear
    private var downX = 0f; private var downY = 0f
    private var lastTickStep = Int.MIN_VALUE
    private var overState = 0
    private var dragStartedInTube = false // 0 none, 1 vibrate/mute, 2 silent

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_OUTSIDE -> { host.outside(); return false }
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; host.touching(true); kick()
                pressed = when {
                    hit(bell, e) -> 1
                    hit(moon, e) -> 2
                    !expanded && hit(dots, e, 6 * dp) -> 3
                    expanded && hit(gear, e, 10 * dp) -> 4
                    else -> 0
                }
                if (pressed == 0 && expanded) {
                    dragPill = when { silentRow.contains(e.x, e.y) -> 1; dndRow.contains(e.x, e.y) -> 2; else -> 0 }
                    if (dragPill != 0) {
                        val r = if (dragPill == 1) silentRow else dndRow
                        val p = if (dragPill == 1) silentLevel else dndLevel
                        // like HyperOS: the water comes to the finger and follows it
                        p.dragging = true
                        lastStop = stopFor(p.t)
                        pillTo(e.x)
                    }
                }
                if (pressed == 0 && dragPill == 0) {
                    dragTube = visibleTubes().firstOrNull { e.x >= it.rect.left - 10 * dp && e.x <= it.rect.right + 10 * dp && e.y >= it.rect.top - 16 * dp && e.y <= it.rect.bottom + 70 * dp }
                    dragTube?.let { dragStartedInTube = it.rect.contains(e.x, e.y); lastTickStep = Int.MIN_VALUE; overState = 0; tubeTo(it, e.y) }
                }
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                kick()
                dragTube?.let { tubeTo(it, e.y) }
                if (dragPill != 0) pillTo(e.x)
                // a drag that starts on ⋯ moves the water instead
                if (pressed == 3 && abs(e.y - downY) > 16 * dp) {
                    pressed = 0
                    tubes[active]?.let { dragTube = it; dragStartedInTube = true; lastTickStep = Int.MIN_VALUE; overState = 0; tubeTo(it, e.y) }
                }
                if (pressed != 0 && hypot(e.x - downX, e.y - downY) > 16 * dp) pressed = 0
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val up = e.actionMasked == MotionEvent.ACTION_UP
                if (up) when (pressed) {
                    1 -> { tick(false); if (silentEnd > 0L) host.endSilent() else host.setRinger(nextRinger()) }
                    2 -> { tick(false); if (dndEnd > 0L) host.endDnd() else host.toggleDnd() }
                    3 -> { tick(false); if (loud) host.allowLoud() else host.expand() }
                    4 -> { tick(false); host.openSettings() }
                }
                if (dragPill != 0) {
                    val p = if (dragPill == 1) silentLevel else dndLevel
                    val running = (if (dragPill == 1) silentEnd else dndEnd) > 0L
                    val tapped = hypot(e.x - downX, e.y - downY) < 10 * dp
                    val stop = stopFor(rawPill)
                    p.dragging = false
                    when {
                        !up || tapped -> Unit // a tap changes nothing; the water goes back to the time left
                        stop != null -> {
                            p.target = (SoundTimers.STOPS_MIN.indexOf(stop) + 1) / SoundTimers.STOPS_MIN.size.toFloat()
                            if (dragPill == 1) host.silentFor(stop) else host.dndFor(stop); tick(true)
                        }
                        running -> { tick(false); if (dragPill == 1) host.endSilent() else host.endDnd() }
                    }
                }
                dragTube?.let { it.sim.splash(0.6f, false) }
                dragTube = null; dragPill = 0; pressed = 0
                host.touching(false)
                kick(); invalidate()
            }
        }
        return true
    }

    private fun hit(r: RectF, e: MotionEvent, slop: Float = 4 * dp) =
        e.x >= r.left - slop && e.x <= r.right + slop && e.y >= r.top - slop && e.y <= r.bottom + slop

    private fun nextRinger() = when (ringer) {
        AudioManager.RINGER_MODE_NORMAL -> AudioManager.RINGER_MODE_VIBRATE
        AudioManager.RINGER_MODE_VIBRATE -> AudioManager.RINGER_MODE_SILENT
        else -> AudioManager.RINGER_MODE_NORMAL
    }

    /**
     * Drag on a tube sets that stream. Keep pulling past empty: on ring a tick sets vibrate, further a
     * second tick sets silent; on media past empty mutes. Dragging back up restores sound.
     */
    private fun tubeTo(t: StreamTube, y: Float) {
        val innerTop = t.rect.top + renderer.wall
        val innerBottom = t.rect.bottom - renderer.wall
        val f = ((innerBottom - y) / (innerBottom - innerTop)).coerceIn(0f, 1f)
        val v = (t.min + f * (t.max - t.min)).roundToInt()
        val over = y - innerBottom
        val ringLike = t.stream == AudioManager.STREAM_RING
        // Only media mutes, and only on a deliberate pull well past empty from a drag that began on the
        // tube. The ring tube never changes the ringer mode itself (empty is vibrate, as on stock Android);
        // silent is the bell button's job.
        val newOver = if (!ringLike && t.stream == AudioManager.STREAM_MUSIC && dragStartedInTube && v == t.min && over > 44 * dp) 1 else 0
        if (newOver != overState) {
            overState = newOver
            tick(true)
            if (newOver == 1) host.setMute(t.stream, true)
        }
        if (v != t.value || (v > t.min && (t.muted || (ringLike && ringer != AudioManager.RINGER_MODE_NORMAL)))) {
            if (v > t.min && t.muted) host.setMute(t.stream, false)
            if (v > t.min && ringLike && ringer == AudioManager.RINGER_MODE_VIBRATE && t.value == t.min) host.setRinger(AudioManager.RINGER_MODE_NORMAL)
            if (v != t.value) {
                val up = v > t.value
                t.value = v; t.muted = false
                applyTarget(t, snap = false)
                host.setVolume(t.stream, v)
            }
            // a tick every fifteenth of the range, not every one of HyperOS's 150 steps
            val per = max(1, (t.max - t.min) / 15)
            val s = (v - t.min) / per
            if (s != lastTickStep) { if (lastTickStep != Int.MIN_VALUE) tick(v == t.min || v == t.max); lastTickStep = s }
        }
    }

    private var rawPill = 0f
    private var lastStop: Int? = null

    /** The water follows the finger, pulled a little toward the nearest stop; a tick at each stop. */
    private fun pillTo(x: Float) {
        val r = if (dragPill == 1) silentRow else dndRow
        val p = if (dragPill == 1) silentLevel else dndLevel
        val n = SoundTimers.STOPS_MIN.size
        rawPill = p.fractionAt(r, x)
        val snap = (rawPill * n).roundToInt() / n.toFloat()
        p.target = rawPill + (snap - rawPill) * 0.4f
        val s = stopFor(rawPill)
        if (s != lastStop) { performHapticFeedback(if (s == null) HapticFeedbackConstants.CLOCK_TICK else HapticFeedbackConstants.CONTEXT_CLICK); lastStop = s }
    }

    // ------------------------------------------------------------------ TalkBack
    // The panel is drawn by hand, so it describes itself: each tube is a slider, the bell, moon, ⋯ and
    // settings are buttons, and each timer offers its four durations as actions (no dragging needed).

    private val a11y = object : android.view.accessibility.AccessibilityNodeProvider() {
        private val loc = IntArray(2)

        private fun ids(): List<Int> = buildList {
            visibleTubes().forEach { add(TUBE + it.stream) }
            add(A_BELL); add(A_MOON)
            if (expanded) { add(A_GEAR); add(A_SILENT); add(A_DND) } else add(A_DOTS)
        }

        private fun rectOf(id: Int): RectF? = when {
            id >= TUBE -> tubes[id - TUBE]?.rect
            id == A_BELL -> bell; id == A_MOON -> moon; id == A_DOTS -> dots; id == A_GEAR -> gear
            id == A_SILENT -> silentRow; id == A_DND -> dndRow
            else -> null
        }

        private fun streamName(s: Int) = when (s) {
            AudioManager.STREAM_MUSIC -> "Media"; AudioManager.STREAM_RING -> "Ring"; AudioManager.STREAM_NOTIFICATION -> "Notifications"
            AudioManager.STREAM_ALARM -> "Alarm"; AudioManager.STREAM_VOICE_CALL -> "Call"; STREAM_ASSISTANT -> "Google voice"; else -> "Volume"
        }

        override fun createAccessibilityNodeInfo(id: Int): android.view.accessibility.AccessibilityNodeInfo? {
            val A = android.view.accessibility.AccessibilityNodeInfo::class.java
            if (id == android.view.accessibility.AccessibilityNodeProvider.HOST_VIEW_ID) {
                val n = android.view.accessibility.AccessibilityNodeInfo.obtain(this@VolumeSurface)
                onInitializeAccessibilityNodeInfo(n)
                n.contentDescription = "Volume panel"
                ids().forEach { n.addChild(this@VolumeSurface, it) }
                return n
            }
            val r = rectOf(id) ?: return null
            val n = android.view.accessibility.AccessibilityNodeInfo.obtain(this@VolumeSurface, id)
            n.setParent(this@VolumeSurface)
            n.packageName = context.packageName
            val b = android.graphics.Rect(r.left.toInt(), r.top.toInt(), r.right.toInt(), r.bottom.toInt())
            @Suppress("DEPRECATION") n.setBoundsInParent(b)
            getLocationOnScreen(loc); b.offset(loc[0], loc[1]); n.setBoundsInScreen(b)
            n.isVisibleToUser = true; n.isEnabled = true; n.isFocusable = true
            when {
                id >= TUBE -> {
                    val t = tubes[id - TUBE] ?: return null
                    n.className = "android.widget.SeekBar"
                    val pct = ((t.value - t.min) * 100f / (t.max - t.min)).roundToInt()
                    n.contentDescription = streamName(t.stream) + " volume"
                    if (Build.VERSION.SDK_INT >= 30) n.stateDescription = if (t.muted) "Muted" else "$pct percent"
                    n.rangeInfo = android.view.accessibility.AccessibilityNodeInfo.RangeInfo.obtain(
                        android.view.accessibility.AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, t.min.toFloat(), t.max.toFloat(), t.value.toFloat())
                    n.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
                    n.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
                    n.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
                }
                id == A_SILENT || id == A_DND -> {
                    val running = (if (id == A_SILENT) silentEnd else dndEnd) > 0L
                    val what = if (id == A_SILENT) "Silent" else "Do not disturb"
                    n.className = "android.widget.Button"
                    n.contentDescription = if (running) "$what until " + timeFormat(if (id == A_SILENT) silentEnd else dndEnd) else "$what timer"
                    SoundTimers.STOPS_MIN.forEachIndexed { i, m ->
                        n.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction(ACT_STOP + i, "$what for " + SoundTimers.label(m)))
                    }
                    if (running) n.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction(
                        android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, "End $what"))
                }
                else -> {
                    n.className = "android.widget.Button"
                    n.contentDescription = when (id) {
                        A_BELL -> "Ringer"; A_MOON -> "Do not disturb"; A_DOTS -> if (loud) "Allow louder volume" else "More volume controls"
                        else -> "Sound settings"
                    }
                    if (Build.VERSION.SDK_INT >= 30) n.stateDescription = when (id) {
                        A_BELL -> when (ringer) { AudioManager.RINGER_MODE_VIBRATE -> "Vibrate"; AudioManager.RINGER_MODE_SILENT -> "Silent"; else -> "Ring" }
                        A_MOON -> if (dnd) "On" else "Off"
                        else -> null
                    }
                    n.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
                }
            }
            return n
        }

        override fun performAction(id: Int, action: Int, args: android.os.Bundle?): Boolean {
            if (id == android.view.accessibility.AccessibilityNodeProvider.HOST_VIEW_ID) return performAccessibilityAction(action, args)
            host.touching(false)
            val done = when {
                id >= TUBE -> {
                    val t = tubes[id - TUBE] ?: return false
                    val step = max(1, (t.max - t.min) / 15)
                    val v = when (action) {
                        android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> t.value + step
                        android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> t.value - step
                        android.R.id.accessibilityActionSetProgress -> args?.getFloat(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE)?.roundToInt() ?: return false
                        else -> return false
                    }.coerceIn(t.min, t.max)
                    if (t.muted && v > t.min) host.setMute(t.stream, false)
                    host.setVolume(t.stream, v); update(t.stream, v, t.min, t.max, false, false); true
                }
                (id == A_SILENT || id == A_DND) && action >= ACT_STOP && action < ACT_STOP + SoundTimers.STOPS_MIN.size -> {
                    val m = SoundTimers.STOPS_MIN[action - ACT_STOP]
                    if (id == A_SILENT) host.silentFor(m) else host.dndFor(m); true
                }
                action != android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK -> false
                id == A_SILENT -> { host.endSilent(); true }
                id == A_DND -> { host.endDnd(); true }
                id == A_BELL -> { if (silentEnd > 0L) host.endSilent() else host.setRinger(nextRinger()); true }
                id == A_MOON -> { if (dndEnd > 0L) host.endDnd() else host.toggleDnd(); true }
                id == A_DOTS -> { if (loud) host.allowLoud() else host.expand(); true }
                id == A_GEAR -> { host.openSettings(); true }
                else -> false
            }
            if (done) { sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED); redraw() }
            return done
        }
    }

    override fun getAccessibilityNodeProvider(): android.view.accessibility.AccessibilityNodeProvider = a11y

    companion object {
        const val STREAM_ASSISTANT = 11
        private const val TUBE = 1000
        private const val A_BELL = 1; private const val A_MOON = 2; private const val A_DOTS = 3
        private const val A_GEAR = 4; private const val A_SILENT = 5; private const val A_DND = 6
        private const val ACT_STOP = 0x7f0a0100
        private val CLEAR = floatArrayOf(0.93f, 0.97f, 1.0f)
        private val TEA = floatArrayOf(1.0f, 0.90f, 0.74f)
        private val SEA_GLASS = floatArrayOf(0.84f, 0.98f, 0.90f)
        private val SMOKE = floatArrayOf(0.80f, 0.80f, 0.82f)
        private val COOL = floatArrayOf(0.88f, 0.92f, 1.0f)
    }
}
