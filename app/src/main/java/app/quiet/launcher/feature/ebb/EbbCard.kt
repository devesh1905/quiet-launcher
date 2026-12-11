package app.quiet.launcher.feature.ebb

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import app.quiet.launcher.container
import app.quiet.launcher.designsystem.Feel
import app.quiet.launcher.designsystem.Haptics
import app.quiet.launcher.feature.lock.charge.springStep
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The card after a screenshot: smoked glass at the top of the screen, a small thumbnail, "Leaving in
 * 45 min", and four glass pills. A band of water along its bottom drains over 6 s as the countdown;
 * when it is empty the default applies. A pill fills with water when tapped; Keep makes the card rise
 * away, a delay makes it sink and fade. Swipe up: the default. The frame loop runs only while something
 * moves; with reduced motion there are plain fades and a thin progress line instead of water.
 */
@SuppressLint("ViewConstructor")
internal class EbbCard(ctx: Context, private val host: Host, private val topInset: Int) : View(ctx) {

    interface Host {
        /** A pill, the countdown or a swipe chose; called once. */
        fun onChoice(choice: EbbChoice)
        /** The card has left the screen; the window can go. */
        fun onGone()
    }

    private val dp = ctx.resources.displayMetrics.density
    private val sp = ctx.resources.displayMetrics.scaledDensity
    private val reduced: Boolean = !ValueAnimator.areAnimatorsEnabled() ||
        runCatching { ctx.container.settings.settings.value.reducedMotion }.getOrDefault(false)

    // ---------------------------------------------------------------- geometry (px)
    private val margin = 14 * dp          // room for the shadow around the card
    private val cardW = 300 * dp
    private val pad = 14 * dp
    private val thumbW = 46 * dp; private val thumbH = 76 * dp
    private val pillH = 34 * dp; private val pillGap = 8 * dp
    private val cardH = pad + thumbH + 12 * dp + pillH + pad
    private val radius = 24 * dp
    private val band = 38 * dp            // the water's full height, from the card's bottom
    private val restTop get() = topInset + 6 * dp

    val wantW: Int get() = (cardW + 2 * margin).roundToInt()
    val wantH: Int get() = (restTop + cardH + margin).roundToInt()

    // ---------------------------------------------------------------- content
    private var thumb: Bitmap? = null
    private var more = 0
    private var default = EbbChoice.MIN45
    private var line = ""

    fun bind(bitmap: Bitmap?, extra: Int, def: EbbChoice) {
        if (bitmap != null) thumb = bitmap
        more = extra; default = def
        if (chosen == null) line = leavingText(def)
        // a newer screenshot: the countdown starts again, the water refills
        if (!leaving) { remaining = COUNTDOWN_MS; slosh = max(slosh, 3f * dp); startSlowTick() }
        contentDescription = "Screenshot. $line. Choose 45 minutes, 2 hours, 7 days or keep."
        kick()
        invalidate()
    }

    private fun leavingText(c: EbbChoice) = if (c.keeps) "Staying unless you choose" else "Leaving in ${c.pill}"

    // ---------------------------------------------------------------- state
    private val vis = floatArrayOf(0f, 0f)       // 0 = above the screen, 1 = in place
    private var fade = 0f                         // reduced motion and the sinking exit
    private var remaining = COUNTDOWN_MS
    private var level = 1f                        // shown water level, eases toward remaining
    private var phase = 0f
    private var slosh = 2f * dp
    private val fill = FloatArray(4)
    private var tapped = -1
    private var chosen: EbbChoice? = null
    var leaving = false; private set
    private var gone = false
    private var rise = false
    private var sink = 0f
    private val drag = floatArrayOf(0f, 0f)
    private var touching = false
    private var dragging = false
    private var downX = 0f; private var downY = 0f
    private var pressed = -1
    private var lastDragY = 0f; private var lastDragT = 0L; private var dragVel = 0f
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop

    // ---------------------------------------------------------------- paints
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(70, 0, 0, 0); setShadowLayer(18 * dp, 0f, 6 * dp, Color.argb(120, 0, 0, 0)) }
    private val body = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f * dp }
    private val hi = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.2f * dp; strokeCap = Paint.Cap.ROUND }
    private val water = Paint(Paint.ANTI_ALIAS_FLAG)
    private val front = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.6f * dp; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val progress = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1.5f * dp; strokeCap = Paint.Cap.ROUND; color = Color.argb(150, 255, 255, 255) }
    private val pillBody = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pillRim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f * dp }
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val thumbRim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f * dp; color = Color.argb(60, 255, 255, 255) }
    private val thumbEmpty = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(30, 255, 255, 255) }
    private val title = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 20f * sp; color = Color.argb(242, 255, 255, 255)
        typeface = fraunces(ctx); setShadowLayer(4 * dp, 0f, 1 * dp, Color.argb(110, 0, 0, 0))
    }
    private val badge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 12f * sp; color = Color.argb(200, 255, 255, 255); typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val badgeRim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f * dp; color = Color.argb(80, 255, 255, 255) }
    private val pillText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 13.5f * sp; textAlign = Paint.Align.CENTER; color = Color.argb(238, 255, 255, 255)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); setShadowLayer(3 * dp, 0f, 1 * dp, Color.argb(110, 0, 0, 0))
    }
    private val card = RectF(); private val tr = RectF(); private val pr = RectF(); private val tmp = RectF()
    private val clip = Path(); private val wave = Path(); private val edge = Path()
    private val src = Rect()

    init {
        isClickable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    // ---------------------------------------------------------------- lifecycle

    /** Comes down from the top edge (HyperOS's own thumbnail is at the bottom left). */
    fun enter() {
        vis[0] = 0f; vis[1] = 0f; fade = 0f
        startSlowTick()
        kick()
    }

    /** Reduced motion: the countdown moves on in half-second steps, without a frame loop. */
    private val slowTick = object : Runnable {
        override fun run() {
            if (leaving || chosen != null) return
            if (!touching) remaining -= SLOW_STEP_MS
            if (remaining <= 0) { remaining = 0; choose(default, -1); return }
            invalidate()
            postDelayed(this, SLOW_STEP_MS)
        }
    }

    private fun startSlowTick() {
        if (!reduced) return
        removeCallbacks(slowTick)
        postDelayed(slowTick, SLOW_STEP_MS)
    }

    private fun choose(c: EbbChoice, viaPill: Int) {
        if (chosen != null) return
        chosen = c
        line = if (c.keeps) "Kept" else "Leaving in ${c.pill}"
        tapped = viaPill
        host.onChoice(c)
        if (viaPill < 0 || reduced) startLeaving(c) else postDelayed({ startLeaving(c) }, 240)
        kick(); invalidate()
    }

    private fun startLeaving(c: EbbChoice) {
        if (leaving) return
        leaving = true
        rise = c.keeps || dragging || drag[0] < -4 * dp
        kick()
    }

    // ---------------------------------------------------------------- frame loop

    private var running = false
    private var last = 0L
    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(now: Long) {
            val dt = if (last == 0L) 1f / 60f else ((now - last) / 1e9f).coerceIn(1f / 240f, 1f / 30f)
            last = now
            val moving = step(dt)
            invalidate()
            if (moving && isAttachedToWindow) Choreographer.getInstance().postFrameCallback(this)
            else { running = false; last = 0L }
        }
    }

    private fun kick() {
        if (running || !isAttachedToWindow) return
        running = true; last = 0L
        Choreographer.getInstance().postFrameCallback(frame)
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); kick() }
    override fun onDetachedFromWindow() {
        Choreographer.getInstance().removeFrameCallback(frame); running = false
        removeCallbacks(slowTick)
        super.onDetachedFromWindow()
    }

    /** Advances everything; true while anything still moves (or the countdown runs). */
    private fun step(dt: Float): Boolean {
        var moving = false
        val ms = (dt * 1000).toLong()
        // arriving
        if (reduced) {
            if (!leaving) { fade = min(1f, fade + dt / 0.2f); vis[0] = 1f; if (fade < 1f) moving = true }
        } else if (!leaving) {
            springStep(vis, 1f, 300f, 0.9f, dt)
            fade = vis[0].coerceIn(0f, 1f)
            if (abs(vis[0] - 1f) > 0.002f || abs(vis[1]) > 0.01f) moving = true else { vis[0] = 1f; vis[1] = 0f; fade = 1f }
        }
        // the countdown: paused while a finger is on the card
        if (!reduced && !leaving && chosen == null && !touching && fade > 0.5f) {
            remaining -= ms
            if (remaining <= 0) { remaining = 0; choose(default, -1) }
            moving = true
        }
        // water
        if (!reduced) {
            val target = remaining / COUNTDOWN_MS.toFloat()
            level += (target - level) * (1f - exp(-dt * 10f))
            phase += dt * 3.2f
            slosh = (slosh - (slosh - 1.6f * dp) * (1f - exp(-dt * 2.5f))).coerceAtLeast(0f)
            for (i in 0..3) {
                val t = if (i == tapped) 1f else 0f
                fill[i] += (t - fill[i]) * (1f - exp(-dt * 14f))
                if (abs(fill[i] - t) > 0.004f) moving = true
            }
        } else for (i in 0..3) fill[i] = if (i == tapped) 1f else 0f
        // the finger
        if (!dragging && !leaving) {
            if (reduced) { drag[0] = 0f; drag[1] = 0f }
            else {
                springStep(drag, 0f, 420f, 1f, dt)
                if (abs(drag[0]) > 0.3f || abs(drag[1]) > 1f) moving = true else { drag[0] = 0f; drag[1] = 0f }
            }
        }
        // leaving
        if (leaving) {
            moving = true
            if (reduced) {
                fade -= dt / 0.2f
            } else if (rise) {
                vis[1] = min(vis[1], 0f) - dt * 9f   // gathers speed upward
                vis[0] += vis[1] * dt
                fade = (vis[0] + 0.3f).coerceIn(0f, 1f)
            } else {
                sink = min(1f, sink + dt / 0.45f)
                fade = 1f - sink
            }
            if (fade <= 0f || vis[0] < -0.3f) {
                fade = 0f
                if (!gone) { gone = true; post { host.onGone() } }
                return false
            }
        }
        return moving
    }

    // ---------------------------------------------------------------- drawing

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) = setMeasuredDimension(wantW, wantH)

    override fun onDraw(c: Canvas) {
        val offAbove = restTop + cardH + margin
        val dy = -offAbove * (1f - vis[0]) + (if (dragging || drag[0] != 0f) drag[0] else 0f) + sink * 10 * dp
        alpha = fade.coerceIn(0f, 1f)
        card.set(margin, restTop + dy, margin + cardW, restTop + dy + cardH)

        // smoked glass
        c.drawRoundRect(card, radius, radius, shadow)
        body.shader = LinearGradient(0f, card.top, 0f, card.bottom, Color.argb(170, 34, 38, 42), Color.argb(200, 12, 14, 17), Shader.TileMode.CLAMP)
        c.drawRoundRect(card, radius, radius, body)

        // the draining water, inside the glass along its bottom
        clip.reset(); clip.addRoundRect(card, radius, radius, Path.Direction.CW)
        if (!reduced && level > 0.003f) {
            c.save(); c.clipPath(clip)
            drawWater(c, card.left, card.right, card.bottom, band * level, slosh, 1f)
            c.restore()
        }

        rim.color = Color.argb(60, 255, 255, 255)
        tmp.set(card.left + 0.5f * dp, card.top + 0.5f * dp, card.right - 0.5f * dp, card.bottom - 0.5f * dp)
        c.drawRoundRect(tmp, radius, radius, rim)
        hi.color = Color.argb(70, 255, 255, 255)
        c.drawLine(card.left + radius, card.top + 1.4f * dp, card.right - radius, card.top + 1.4f * dp, hi)

        // thumbnail
        tr.set(card.left + pad, card.top + pad, card.left + pad + thumbW, card.top + pad + thumbH)
        val tRad = 9 * dp
        val b = thumb
        if (b != null && !b.isRecycled) {
            centerCrop(b.width, b.height, tr.width() / tr.height())
            c.save()
            wave.reset(); wave.addRoundRect(tr, tRad, tRad, Path.Direction.CW); c.clipPath(wave)
            c.drawBitmap(b, src, tr, bmpPaint)
            c.restore()
        } else c.drawRoundRect(tr, tRad, tRad, thumbEmpty)
        c.drawRoundRect(tr, tRad, tRad, thumbRim)

        // the line, and how many more
        val tx = tr.right + 14 * dp
        val ty = tr.centerY() + title.textSize * 0.32f
        val avail = card.right - pad - tx - (if (more > 0) 36 * dp else 0f)
        val shown = ellipsize(line, title, avail)
        c.drawText(shown, tx, ty, title)
        if (more > 0) {
            val s = "+$more"
            val bx = tx + title.measureText(shown) + 10 * dp
            val bw = badge.measureText(s) + 12 * dp
            tmp.set(bx, ty - 15 * dp, bx + bw, ty + 3 * dp)
            c.drawRoundRect(tmp, 9 * dp, 9 * dp, badgeRim)
            c.drawText(s, bx + 6 * dp, ty - 2 * dp, badge)
        }

        // pills
        val top = tr.bottom + 12 * dp
        val pw = (cardW - 2 * pad - 3 * pillGap) / 4f
        EbbChoice.entries.forEachIndexed { i, ch ->
            pr.set(card.left + pad + i * (pw + pillGap), top, card.left + pad + i * (pw + pillGap) + pw, top + pillH)
            drawPill(c, pr, ch, i)
        }

        // reduced motion: a still, thin line for the time left
        if (reduced && chosen == null) {
            val f = remaining / COUNTDOWN_MS.toFloat()
            val y = card.bottom - 6 * dp
            val x0 = card.left + radius
            c.drawLine(x0, y, x0 + (card.width() - 2 * radius) * f, y, progress)
        }
    }

    private fun drawPill(c: Canvas, r: RectF, ch: EbbChoice, i: Int) {
        val rr = r.height() / 2
        val p = if (i == pressed) 0.03f else 0f
        tmp.set(r.left + r.width() * p, r.top + r.height() * p, r.right - r.width() * p, r.bottom - r.height() * p)
        pillBody.shader = LinearGradient(0f, tmp.top, 0f, tmp.bottom, Color.argb(80, 46, 50, 54), Color.argb(120, 14, 16, 18), Shader.TileMode.CLAMP)
        c.drawRoundRect(tmp, rr, rr, pillBody)
        if (fill[i] > 0.01f) {
            c.save()
            edge.reset(); edge.addRoundRect(tmp, rr, rr, Path.Direction.CW); c.clipPath(edge)
            drawWater(c, tmp.left, tmp.right, tmp.bottom, tmp.height() * min(1.08f, fill[i] * 1.08f), 1.2f * dp * (1f - fill[i]) + 0.4f * dp, 1.15f)
            c.restore()
        }
        pillRim.color = Color.argb(if (ch == default) 130 else 60, 255, 255, 255)
        c.drawRoundRect(tmp, rr, rr, pillRim)
        c.drawText(ch.pill, tmp.centerX(), tmp.centerY() + pillText.textSize * 0.35f, pillText)
    }

    /** TimerWater's water, lying down: translucent light grey with a bright wobbling front at [height]. */
    private fun drawWater(c: Canvas, left: Float, right: Float, bottom: Float, height: Float, amp: Float, bright: Float) {
        val y0 = bottom - height
        val n = 24
        wave.reset(); edge.reset()
        wave.moveTo(left - 2 * dp, bottom + 2 * dp)
        for (i in 0..n) {
            val u = i / n.toFloat()
            val x = left + (right - left) * u
            val y = y0 + sin(u * 3f * PI.toFloat() + phase) * amp + sin(u * 6.2f * PI.toFloat() - phase * 1.3f) * amp * 0.35f
            wave.lineTo(x, y)
            if (i == 0) edge.moveTo(x, y) else edge.lineTo(x, y)
        }
        wave.lineTo(right + 2 * dp, bottom + 2 * dp); wave.close()
        water.shader = LinearGradient(0f, y0, 0f, bottom,
            Color.argb((110 * bright).toInt().coerceAtMost(255), 214, 224, 230), Color.argb((72 * bright).toInt().coerceAtMost(255), 160, 174, 182), Shader.TileMode.CLAMP)
        c.drawPath(wave, water)
        front.color = Color.argb(200, 255, 255, 255)
        c.drawPath(edge, front)
    }

    private fun centerCrop(w: Int, h: Int, aspect: Float) {
        if (w <= 0 || h <= 0) { src.set(0, 0, 1, 1); return }
        if (w / h.toFloat() > aspect) { val cw = (h * aspect).toInt(); val x = (w - cw) / 2; src.set(x, 0, x + cw, h) }
        else { val ch = (w / aspect).toInt(); val y = ((h - ch) / 2).coerceAtLeast(0); src.set(0, y, w, y + ch) }
    }

    private fun ellipsize(s: String, p: Paint, w: Float): String {
        if (p.measureText(s) <= w) return s
        var e = s
        while (e.isNotEmpty() && p.measureText("$e…") > w) e = e.dropLast(1)
        return "$e…"
    }

    // ---------------------------------------------------------------- touch

    private fun pillAt(x: Float, y: Float): Int {
        val top = card.top + pad + thumbH + 12 * dp
        if (y < top - 4 * dp || y > top + pillH + 4 * dp) return -1
        val pw = (cardW - 2 * pad - 3 * pillGap) / 4f
        for (i in 0..3) {
            val l = card.left + pad + i * (pw + pillGap)
            if (x >= l - pillGap / 2 && x <= l + pw + pillGap / 2) return i
        }
        return -1
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (leaving || chosen != null) return true
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!card.contains(e.x, e.y)) return false
                touching = true; dragging = false
                downX = e.x; downY = e.y; lastDragY = e.y; lastDragT = e.eventTime; dragVel = 0f
                pressed = pillAt(e.x, e.y)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = e.y - downY
                if (!dragging && (abs(dy) > slop || abs(e.x - downX) > slop)) { dragging = abs(dy) > slop; if (dragging) pressed = -1 }
                if (dragging) {
                    drag[0] = if (dy < 0) dy else dy * 0.25f
                    drag[1] = 0f
                    val dt = (e.eventTime - lastDragT).coerceAtLeast(1)
                    dragVel = (e.y - lastDragY) / dt * 1000f
                    lastDragY = e.y; lastDragT = e.eventTime
                    slosh = max(slosh, min(5f * dp, abs(dragVel) / 400f * dp))
                    invalidate()
                }
            }
            MotionEvent.ACTION_UP -> {
                touching = false
                if (dragging) {
                    if (drag[0] < -36 * dp || dragVel < -900f) {
                        // swipe up: the default, and the card goes the way it was thrown
                        rise = true
                        vis[0] = 1f + drag[0] / (restTop + cardH + margin); vis[1] = min(dragVel, -600f) / (restTop + cardH + margin)
                        drag[0] = 0f
                        dragging = false
                        choose(default, -1)
                        leaving = true; rise = true
                    } else dragging = false
                } else {
                    val p = pillAt(e.x, e.y)
                    if (pressed >= 0 && p == pressed) {
                        Haptics.get(context).play(Feel.Tick)
                        choose(EbbChoice.entries[p], p)
                    }
                }
                pressed = -1
                kick(); invalidate()
            }
            MotionEvent.ACTION_CANCEL -> { touching = false; dragging = false; pressed = -1; kick(); invalidate() }
        }
        return true
    }

    companion object {
        const val COUNTDOWN_MS = 6000L
        private const val SLOW_STEP_MS = 500L

        private var face: Typeface? = null
        fun fraunces(c: Context): Typeface = face ?: runCatching {
            Typeface.Builder(c.assets, "fonts/fraunces.ttf")
                .setFontVariationSettings("'wght' 340, 'opsz' 48, 'SOFT' 60, 'WONK' 0").build()
        }.getOrNull().let { it ?: Typeface.SERIF }.also { face = it }
    }
}
