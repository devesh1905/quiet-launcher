package app.quiet.launcher.feature.volume

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * HyperOS's slide-to-set timer, filled with frosted water (flat, like the glass keyboard). Put a finger anywhere on the glass pill and slide:
 * water follows the finger, its front wobbling as it moves, pulled gently toward the four stops
 * (30 min, 1 h, 3 h, 8 h) with a tick at each. Let go and it settles on the nearest stop; let go at the
 * start and the timer is off. While a timer runs, the water shows the time left and drains as it passes.
 */
internal class TimerWater(private val dp: Float, private val etch: Etch) {
    var t = 0f; private set
    private var v = 0f
    var target = 0f
    var dragging = false
    private var amp = 0f
    private var phase = 0f
    private var marks = 0f

    private val track = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f * dp; color = Color.argb(46, 255, 255, 255) }
    private val water = Paint(Paint.ANTI_ALIAS_FLAG)
    private val front = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.6f * dp; strokeCap = Paint.Cap.ROUND }
    private val mark = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1f * dp }
    private val title = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 15.5f * dp; textAlign = Paint.Align.CENTER; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val sub = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 13f * dp; textAlign = Paint.Align.CENTER; typeface = Typeface.create("sans-serif", Typeface.NORMAL) }
    private val clip = Path(); private val body = Path(); private val edge = Path()

    fun step(dt: Float, reduceMotion: Boolean) {
        if (reduceMotion) { t = target; v = 0f; amp = 0f; marks = if (dragging) 1f else 0f; return }
        // critically damped: follows the finger and settles without bouncing
        val k = if (dragging) 900f else 260f
        val c = 2f * sqrt(k)
        v += (-k * (t - target) - c * v) * dt
        t += v * dt
        if (t < 0f) { t = 0f; v = 0f } else if (t > 1f) { t = 1f; v = 0f }
        // the water's front wobbles with how fast it moved, then calms
        amp = (amp * exp(-dt * 3.2f) + abs(v) * dt * 90f * dp).coerceAtMost(7f * dp)
        phase += dt * 13f
        marks += ((if (dragging) 1f else 0f) - marks) * (1f - exp(-dt * 12f))
    }

    val moving: Boolean get() = abs(v) > 0.002f || abs(t - target) > 0.002f || amp > 0.25f * dp || (!dragging && marks > 0.01f)

    private fun inset() = 6f * dp
    fun fractionAt(r: RectF, x: Float) = ((x - r.left - inset()) / (r.width() - 2 * inset())).coerceIn(0f, 1f)
    private fun xAt(r: RectF, f: Float) = r.left + inset() + f.coerceIn(0f, 1f) * (r.width() - 2 * inset())

    fun draw(c: Canvas, r: RectF, stops: Int, main: String, second: String?) {
        val rad = r.height() / 2
        track.color = Color.argb(22, 255, 255, 255) // a flat pane, as the keyboard's keys
        c.drawRoundRect(r, rad, rad, track)

        // water, clipped to the glass
        if (t > 0.002f) {
            clip.reset(); clip.addRoundRect(r, rad, rad, Path.Direction.CW)
            c.save(); c.clipPath(clip)
            val ex = if (t >= 0.999f) r.right + 8 * dp else xAt(r, t)
            val h = r.height(); val n = 14
            body.reset(); edge.reset()
            body.moveTo(r.left - 2 * dp, r.top)
            for (i in 0..n) {
                val y = r.top + h * i / n
                val u = i / n.toFloat()
                val x = ex + sin(u * 2f * PI.toFloat() + phase) * amp * sin(u * PI.toFloat())
                body.lineTo(x, y)
                if (i == 0) edge.moveTo(x, y) else edge.lineTo(x, y)
            }
            body.lineTo(r.left - 2 * dp, r.bottom); body.close()
            // frosted water: one flat milky fill (light enough that the white label still reads on it)
            water.color = Color.argb(84, 232, 236, 240)
            c.drawPath(body, water)
            // its front: a soft bright line
            front.color = Color.argb(150, 255, 255, 255)
            c.drawPath(edge, front)
            c.restore()
        }
        c.drawRoundRect(r, rad, rad, rim)

        // etched stops, only while sliding
        if (marks > 0.01f) for (i in 1 until stops) {
            val x = xAt(r, i / stops.toFloat())
            mark.color = Color.argb((90 * marks).roundToInt(), 255, 255, 255)
            c.drawLine(x, r.top + 9 * dp, x, r.top + 15 * dp, mark)
            c.drawLine(x, r.bottom - 15 * dp, x, r.bottom - 9 * dp, mark)
        }

        title.color = Color.argb(240, 255, 255, 255); sub.color = Color.argb(175, 255, 255, 255)
        title.setShadowLayer(4 * dp, 0f, 1 * dp, Color.argb(120, 0, 0, 0)); sub.setShadowLayer(4 * dp, 0f, 1 * dp, Color.argb(120, 0, 0, 0))
        val cx = r.centerX()
        if (second == null) c.drawText(main, cx, r.centerY() + title.textSize * 0.35f, title)
        else {
            c.drawText(main, cx, r.centerY() - 2f * dp, title)
            c.drawText(second, cx, r.centerY() + sub.textSize + 0.5f * dp, sub)
        }
    }
}
