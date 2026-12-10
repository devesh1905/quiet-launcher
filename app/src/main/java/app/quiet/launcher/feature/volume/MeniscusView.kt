package app.quiet.launcher.feature.volume

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.view.Choreographer
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import app.quiet.launcher.feature.lock.charge.SpringSurface
import app.quiet.launcher.feature.lock.charge.springStep
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * Meniscus: a glass tube of water at the screen edge whose level is the volume.
 *
 * Physics, all stepped per frame (no allocation in the loop):
 *  - the level rides a spring with a little overshoot ([springStep], Flood's spring);
 *  - the surface is Flood's [SpringSurface]: a row of coupled columns, so a step change sloshes,
 *    reflects off the glass and settles; the mean is pinned, the water never gains volume from a wave;
 *  - the surface stays level with the world: [gravity] (screen-space, from the accelerometer) tilts it;
 *  - rising volume releases bubbles that wobble up and pop at the surface, kicking it;
 *  - the meniscus: water climbs the glass a few dp at each wall.
 *
 * Drawn on a hardware canvas: glass, water body with depth and cylinder shading, the bright underside of
 * the surface, graduations, the number riding the waterline, and a stream glyph under the tube.
 */
@SuppressLint("ViewConstructor")
internal class MeniscusView(context: Context, private val listener: Listener) : View(context) {

    interface Listener {
        fun onDragValue(value: Int)
        fun onDragEnd()
        fun onIconTap()
        fun onIconLongPress()
        fun onAllowLoud()
        fun onOutside()
        fun onTouching(touching: Boolean)
    }

    enum class Glyph { MEDIA, MEDIA_MUTED, RING, VIBRATE, SILENT, ALARM, CALL }

    private val d = resources.displayMetrics.density

    // ---- layout (px)
    private val pad = 14 * d
    private val tubeW = 34 * d
    private val tubeH = 200 * d
    private val wall = 2.2f * d
    private val numberZone = 62 * d
    private val iconSize = 30 * d
    private val gapIcon = 12 * d
    val wantW = (pad * 2 + numberZone + tubeW).roundToInt()
    val wantH = (pad * 2 + tubeH + gapIcon + iconSize).roundToInt()

    /** The number and label sit on this side of the tube (the side facing into the screen). */
    var numberLeft = true
        set(v) { field = v; invalidate() }

    private val tube = RectF()
    private val inner = RectF()
    private val icon = RectF()

    // ---- state from the panel
    var min = 0; private set
    var max = 15; private set
    var value = 0; private set
    var glyph = Glyph.MEDIA; private set
    var label = "Media"; private set
    var loud = false
        set(v) { field = v; invalidate() }
    private var top = Color.rgb(0x8F, 0xCB, 0xFF)
    private var deep = Color.rgb(0x16, 0x4A, 0x94)

    // ---- physics
    private val level = floatArrayOf(0f, 0f) // fill height px, velocity
    private var levelReady = false
    private val surf = SpringSurface(20).apply { k = 60f; spread = 2600f; damp = 2.2f }
    private var tilt = 0f
    private var time = 0f
    private val bubbleX = FloatArray(MAX_BUBBLES); private val bubbleY = FloatArray(MAX_BUBBLES)
    private val bubbleR = FloatArray(MAX_BUBBLES); private val bubbleP = FloatArray(MAX_BUBBLES)
    private val bubbleV = FloatArray(MAX_BUBBLES)
    private val rnd = Random(7)

    /** Screen-space gravity direction, set by the panel while the sensor runs. */
    var gravityX = 0f
    var gravityY = 9.8f

    // ---- paints
    private val pShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(110, 0, 0, 0); setShadowLayer(16 * d, 0f, 5 * d, Color.argb(120, 0, 0, 0)) }
    private val pGlass = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(70, 12, 16, 22) }
    private val pGlassTint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(26, 255, 255, 255) }
    private val pRim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.1f * d; color = Color.argb(90, 255, 255, 255) }
    private val pSpec = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pWater = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pCyl = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pUnder = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.4f * d; color = Color.argb(200, 255, 255, 255); strokeCap = Paint.Cap.ROUND }
    private val pBubble = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 0.9f * d; color = Color.argb(150, 255, 255, 255) }
    private val pBubbleHi = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(170, 255, 255, 255) }
    private val pTick = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1f * d; color = Color.argb(80, 255, 255, 255) }
    private val pNum = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 30 * d; typeface = Typeface.create("serif", Typeface.NORMAL)
        setShadowLayer(8 * d, 0f, 1 * d, Color.argb(150, 0, 0, 0))
    }
    private val pLabel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 255, 255, 255); textSize = 12 * d; typeface = Typeface.create("serif", Typeface.ITALIC)
        setShadowLayer(6 * d, 0f, 1 * d, Color.argb(150, 0, 0, 0))
    }
    private val pLoud = Paint(pLabel).apply { color = Color.rgb(0xFF, 0xC2, 0x6B) }
    private val pIconBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(90, 12, 16, 22) }
    private val pIcon = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.6f * d; color = Color.WHITE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val pIconFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

    private val water = Path()
    private val under = Path()
    private val line = Path()
    private val tubePath = Path()
    private val iconPath = Path()
    private val ys = FloatArray(SURF_SAMPLES)

    private var running = false
    private var lastNanos = 0L
    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(now: Long) {
            if (!running) return
            val dt = if (lastNanos == 0L) 1f / 60f else ((now - lastNanos) / 1e9f).coerceIn(1f / 240f, 1f / 30f)
            lastNanos = now
            step(dt)
            invalidate()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    init {
        setLayerType(LAYER_TYPE_HARDWARE, null)
        isHapticFeedbackEnabled = true
    }

    fun start() {
        if (running) return
        running = true; lastNanos = 0L
        Choreographer.getInstance().postFrameCallback(frame)
    }

    fun stop() {
        running = false
        Choreographer.getInstance().removeFrameCallback(frame)
    }

    fun setStream(glyph: Glyph, label: String, topColor: Int, deepColor: Int) {
        val colourChanged = topColor != top || deepColor != deep
        this.glyph = glyph; this.label = label; top = topColor; deep = deepColor
        if (colourChanged) { buildShaders(); slosh(0.8f) }
        invalidate()
    }

    /** New volume. [fromUser] = dragged here (no extra haptic, the drag already ticked). */
    fun setVolume(v: Int, min: Int, max: Int, haptic: Boolean) {
        val old = value
        this.min = min; this.max = max.coerceAtLeast(min + 1); value = v.coerceIn(this.min, this.max)
        if (!levelReady && inner.height() > 0f) { level[0] = targetLevel(); level[1] = 0f; levelReady = true }
        if (old != value) {
            val up = value > old
            slosh(if (up) 1f else 0.7f)
            if (up) repeat(2 + rnd.nextInt(3)) { spawnBubble() }
            if (haptic) tick(value == this.min || value == this.max)
        }
        invalidate()
    }

    fun tick(edge: Boolean) {
        val c = if (edge && Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.CLOCK_TICK
        performHapticFeedback(c)
    }

    private fun targetLevel(): Float = inner.height() * (value - min) / (max - min).toFloat()

    // ------------------------------------------------------------------ layout

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) = setMeasuredDimension(wantW, wantH)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        layoutParts()
    }

    private fun layoutParts() {
        val x0 = if (numberLeft) pad + numberZone else pad
        tube.set(x0, pad, x0 + tubeW, pad + tubeH)
        inner.set(tube.left + wall, tube.top + wall, tube.right - wall, tube.bottom - wall)
        val cx = tube.centerX()
        icon.set(cx - iconSize / 2, tube.bottom + gapIcon, cx + iconSize / 2, tube.bottom + gapIcon + iconSize)
        tubePath.reset(); tubePath.addRoundRect(inner, inner.width() / 2, inner.width() / 2, Path.Direction.CW)
        pSpec.shader = LinearGradient(0f, tube.top, 0f, tube.bottom,
            intArrayOf(Color.argb(150, 255, 255, 255), Color.argb(40, 255, 255, 255), Color.argb(0, 255, 255, 255)),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        buildShaders()
        if (!levelReady) { level[0] = targetLevel(); levelReady = true }
    }

    private fun buildShaders() {
        if (inner.height() <= 0f) return
        pWater.shader = LinearGradient(0f, inner.top, 0f, inner.bottom, top, deep, Shader.TileMode.CLAMP)
        // A cylinder: darker at both walls, a soft light band left of centre.
        pCyl.shader = LinearGradient(inner.left, 0f, inner.right, 0f,
            intArrayOf(Color.argb(120, 0, 0, 0), Color.argb(0, 0, 0, 0), Color.argb(60, 255, 255, 255), Color.argb(0, 0, 0, 0), Color.argb(140, 0, 0, 0)),
            floatArrayOf(0f, 0.18f, 0.34f, 0.62f, 1f), Shader.TileMode.CLAMP)
        pUnder.shader = null
        pUnder.color = Color.argb(70, 255, 255, 255)
    }

    // ------------------------------------------------------------------ physics

    private fun slosh(amount: Float) {
        // An antisymmetric push (sides opposite) is the tube's first slosh mode; random side per step.
        val s = if (rnd.nextBoolean()) 1f else -1f
        val a = amount * 22 * d
        for (i in 0 until surf.n) {
            val u = i / (surf.n - 1f) - 0.5f
            surf.v[i] += s * a * u * 2f + a * 0.35f * (if (abs(u) < 0.2f) 1f else -0.4f)
        }
    }

    private fun spawnBubble() {
        for (i in 0 until MAX_BUBBLES) if (bubbleR[i] <= 0f) {
            bubbleR[i] = (1.3f + rnd.nextFloat() * 2.2f) * d
            bubbleX[i] = inner.left + bubbleR[i] + 2 * d + rnd.nextFloat() * (inner.width() - bubbleR[i] * 2 - 4 * d)
            bubbleY[i] = inner.bottom - bubbleR[i] - rnd.nextFloat() * 18 * d
            bubbleP[i] = rnd.nextFloat() * 6.28f
            bubbleV[i] = (38f + rnd.nextFloat() * 30f) * d
            return
        }
    }

    private fun step(dt: Float) {
        time += dt
        springStep(level, targetLevel(), 190f, 0.42f, dt)
        // Water stays level: slope = gx/gy in screen space, softened, limited, faded when the phone is flat.
        val gy = gravityY
        val target = if (abs(gy) > 2.5f) (gravityX / gy).coerceIn(-0.7f, 0.7f) else 0f
        tilt += (target - tilt) * (1f - exp(-dt * 6f))
        surf.setTilt(tilt, inner.width())
        val sub = 3
        repeat(sub) { surf.step(dt / sub) }
        val surfaceY = inner.bottom - level[0]
        for (i in 0 until MAX_BUBBLES) if (bubbleR[i] > 0f) {
            bubbleY[i] -= bubbleV[i] * dt
            bubbleP[i] += dt * 9f
            val u = ((bubbleX[i] - inner.left) / inner.width()).coerceIn(0f, 1f)
            if (bubbleY[i] - bubbleR[i] < surfaceY - surf.at(u)) {
                surf.kick(u, 10 * d * bubbleR[i] / d, 1.4f)
                bubbleR[i] = 0f
            }
        }
    }

    // ------------------------------------------------------------------ draw

    override fun onDraw(canvas: Canvas) {
        if (inner.height() <= 0f) return
        val r = tube.width() / 2
        canvas.drawRoundRect(tube, r, r, pShadow)
        canvas.drawRoundRect(tube, r, r, pGlass)
        canvas.drawRoundRect(tube, r, r, pGlassTint)

        // ---- water, clipped to the inside of the glass
        val baseY = inner.bottom - level[0].coerceIn(-2 * d, inner.height() + 2 * d)
        val n = SURF_SAMPLES
        val menH = 3.2f * d
        for (i in 0 until n) {
            val u = i / (n - 1f)
            val men = menH * (exp(-u / 0.11f) + exp(-(1f - u) / 0.11f))
            val amb = sin(time * 2.1f + u * 5f) * 0.35f * d
            ys[i] = baseY - surf.at(u) - men - amb
        }
        water.rewind(); line.rewind(); under.rewind()
        water.moveTo(inner.left, inner.bottom + 2 * d)
        for (i in 0 until n) {
            val x = inner.left + inner.width() * i / (n - 1f)
            water.lineTo(x, ys[i])
            if (i == 0) line.moveTo(x, ys[i]) else line.lineTo(x, ys[i])
        }
        water.lineTo(inner.right, inner.bottom + 2 * d)
        water.close()
        // the bright underside: a thin band under the surface (light caught by the surface from below)
        for (i in 0 until n) { val x = inner.left + inner.width() * i / (n - 1f); if (i == 0) under.moveTo(x, ys[i]) else under.lineTo(x, ys[i]) }
        for (i in n - 1 downTo 0) { val x = inner.left + inner.width() * i / (n - 1f); under.lineTo(x, ys[i] + 4.5f * d) }
        under.close()

        canvas.save()
        canvas.clipPath(tubePath)
        if (value > min || level[0] > 1f) {
            canvas.drawPath(water, pWater)
            canvas.drawPath(water, pCyl)
            canvas.drawPath(under, pUnder)
            for (i in 0 until MAX_BUBBLES) if (bubbleR[i] > 0f) {
                val bx = bubbleX[i] + sin(bubbleP[i]) * 1.2f * d
                canvas.drawCircle(bx, bubbleY[i], bubbleR[i], pBubble)
                canvas.drawCircle(bx - bubbleR[i] * 0.35f, bubbleY[i] - bubbleR[i] * 0.35f, bubbleR[i] * 0.28f, pBubbleHi)
            }
            canvas.drawPath(line, pLine)
        }
        canvas.restore()

        // ---- glass on top: rim, left specular strip, right edge light, graduations
        canvas.drawRoundRect(tube, r, r, pRim)
        val sx = tube.left + 5.5f * d
        canvas.drawRoundRect(sx, tube.top + 9 * d, sx + 3.6f * d, tube.bottom - 34 * d, 2 * d, 2 * d, pSpec)
        canvas.drawLine(tube.right - 4 * d, tube.top + 20 * d, tube.right - 4 * d, tube.bottom - 20 * d, pTick.apply { alpha = 40 })
        pTick.alpha = 80
        val steps = (max - min).coerceAtMost(30)
        if (steps > 0) for (i in 1 until steps) {
            val y = inner.bottom - inner.height() * i / steps
            val len = if (i % 5 == 0) 7 * d else 4 * d
            if (numberLeft) canvas.drawLine(tube.left - len - 2 * d, y, tube.left - 2 * d, y, pTick)
            else canvas.drawLine(tube.right + 2 * d, y, tube.right + len + 2 * d, y, pTick)
        }

        // ---- the number rides the waterline
        val ny = (baseY + pNum.textSize * 0.34f).coerceIn(tube.top + pNum.textSize * 0.8f, tube.bottom - 18 * d)
        val text = if (glyph == Glyph.VIBRATE) "Vibrate" else if (glyph == Glyph.SILENT) "Silent" else value.toString()
        val numPaint = if (text.length > 3) pLabel else pNum
        pNum.textAlign = if (numberLeft) Paint.Align.RIGHT else Paint.Align.LEFT
        pLabel.textAlign = pNum.textAlign; pLoud.textAlign = pNum.textAlign
        val tx = if (numberLeft) tube.left - 12 * d else tube.right + 12 * d
        canvas.drawText(text, tx, ny, numPaint)
        if (loud) {
            canvas.drawText("Loud", tx, ny + 18 * d, pLoud)
            canvas.drawText("tap to allow", tx, ny + 33 * d, pLoud)
        } else canvas.drawText(label, tx, ny + 17 * d, pLabel)

        drawIcon(canvas)
    }

    private fun drawIcon(c: Canvas) {
        c.drawOval(icon, pIconBg)
        c.drawOval(icon, pRim)
        val cx = icon.centerX(); val cy = icon.centerY(); val s = iconSize * 0.26f
        val p = iconPath; p.rewind()
        when (glyph) {
            Glyph.MEDIA, Glyph.MEDIA_MUTED -> {
                p.moveTo(cx - s, cy - s * 0.45f); p.lineTo(cx - s * 0.45f, cy - s * 0.45f); p.lineTo(cx + s * 0.1f, cy - s)
                p.lineTo(cx + s * 0.1f, cy + s); p.lineTo(cx - s * 0.45f, cy + s * 0.45f); p.lineTo(cx - s, cy + s * 0.45f); p.close()
                c.drawPath(p, pIconFill)
                if (glyph == Glyph.MEDIA) {
                    c.drawArc(cx - s * 0.5f, cy - s * 0.6f, cx + s * 0.75f, cy + s * 0.6f, -50f, 100f, false, pIcon)
                    c.drawArc(cx - s * 0.6f, cy - s * 1.05f, cx + s * 1.2f, cy + s * 1.05f, -50f, 100f, false, pIcon)
                } else {
                    c.drawLine(cx + s * 0.45f, cy - s * 0.45f, cx + s * 1.1f, cy + s * 0.45f, pIcon)
                    c.drawLine(cx + s * 1.1f, cy - s * 0.45f, cx + s * 0.45f, cy + s * 0.45f, pIcon)
                }
            }
            Glyph.RING, Glyph.SILENT -> {
                p.moveTo(cx - s, cy + s * 0.6f); p.quadTo(cx - s * 0.75f, cy + s * 0.3f, cx - s * 0.75f, cy - s * 0.1f)
                p.quadTo(cx - s * 0.7f, cy - s, cx, cy - s); p.quadTo(cx + s * 0.7f, cy - s, cx + s * 0.75f, cy - s * 0.1f)
                p.quadTo(cx + s * 0.75f, cy + s * 0.3f, cx + s, cy + s * 0.6f); p.close()
                c.drawPath(p, pIcon)
                c.drawCircle(cx, cy + s * 0.95f, s * 0.2f, pIconFill)
                if (glyph == Glyph.SILENT) c.drawLine(cx - s * 1.1f, cy - s * 1.1f, cx + s * 1.1f, cy + s * 1.1f, pIcon)
            }
            Glyph.VIBRATE -> {
                c.drawRoundRect(cx - s * 0.45f, cy - s * 0.85f, cx + s * 0.45f, cy + s * 0.85f, s * 0.2f, s * 0.2f, pIcon)
                c.drawLine(cx - s * 0.85f, cy - s * 0.45f, cx - s * 0.85f, cy + s * 0.45f, pIcon)
                c.drawLine(cx + s * 0.85f, cy - s * 0.45f, cx + s * 0.85f, cy + s * 0.45f, pIcon)
            }
            Glyph.ALARM -> {
                c.drawCircle(cx, cy + s * 0.1f, s * 0.85f, pIcon)
                c.drawLine(cx, cy + s * 0.1f, cx, cy - s * 0.4f, pIcon)
                c.drawLine(cx, cy + s * 0.1f, cx + s * 0.35f, cy + s * 0.3f, pIcon)
                c.drawLine(cx - s * 0.9f, cy - s * 0.75f, cx - s * 0.55f, cy - s * 1.05f, pIcon)
                c.drawLine(cx + s * 0.9f, cy - s * 0.75f, cx + s * 0.55f, cy - s * 1.05f, pIcon)
            }
            Glyph.CALL -> {
                p.moveTo(cx - s * 0.9f, cy - s * 0.7f); p.quadTo(cx - s * 0.9f, cy + s * 0.9f, cx + s * 0.7f, cy + s * 0.9f)
                c.drawPath(p, pIcon.apply { strokeWidth = 3.2f * d })
                pIcon.strokeWidth = 1.6f * d
            }
        }
    }

    // ------------------------------------------------------------------ touch

    private var dragging = false
    private var downX = 0f; private var downY = 0f
    private var downOnIcon = false
    private var longFired = false
    private val longPress = Runnable { if (downOnIcon) { longFired = true; performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); listener.onIconLongPress() } }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_OUTSIDE -> { listener.onOutside(); return false }
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; longFired = false
                downOnIcon = icon.contains(e.x, e.y) || (e.y > tube.bottom && abs(e.x - icon.centerX()) < iconSize)
                listener.onTouching(true)
                if (downOnIcon) { postDelayed(longPress, 450); return true }
                if (loud && !tube.contains(e.x, e.y)) { listener.onAllowLoud(); return true }
                dragging = true
                dragTo(e.y)
                return true
            }
            MotionEvent.ACTION_MOVE -> if (dragging) dragTo(e.y)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                if (downOnIcon && !longFired && e.actionMasked == MotionEvent.ACTION_UP && abs(e.y - downY) < 12 * d) {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); listener.onIconTap()
                }
                if (dragging) { slosh(0.9f); listener.onDragEnd() }
                dragging = false; downOnIcon = false
                listener.onTouching(false)
            }
        }
        return true
    }

    private fun dragTo(y: Float) {
        val f = ((inner.bottom - y) / inner.height()).coerceIn(0f, 1f)
        val v = (min + f * (max - min)).roundToInt()
        if (v != value) {
            setVolume(v, min, max, haptic = false)
            tick(v == min || v == max)
            listener.onDragValue(v)
        }
    }

    companion object {
        private const val MAX_BUBBLES = 14
        private const val SURF_SAMPLES = 28
    }
}
