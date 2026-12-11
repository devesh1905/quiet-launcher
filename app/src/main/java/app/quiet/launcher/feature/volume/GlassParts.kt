package app.quiet.launcher.feature.volume

import kotlin.math.min

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import kotlin.math.max

internal enum class Glyph(val path: String) {
    MEDIA(LucideIcons.VOLUME), MEDIA_MUTED(LucideIcons.VOLUME_X), RING(LucideIcons.PHONE_CALL), BELL(LucideIcons.BELL_RING),
    VIBRATE(LucideIcons.VIBRATE), SILENT(LucideIcons.BELL_OFF), NOTIFICATION(LucideIcons.MESSAGE_DOT), ALARM(LucideIcons.ALARM),
    ASSISTANT(LucideIcons.SPARKLES), CALL(LucideIcons.PHONE), MOON(LucideIcons.MOON), DOTS(LucideIcons.ELLIPSIS),
    GEAR(LucideIcons.SLIDERS), TIMER(LucideIcons.TIMER), X(LucideIcons.X),
}

/**
 * Lucide icons, etched: a hairline stroke with a faint frosted halo, as a mark cut into glass reads.
 * [dark] is for icons sitting on milky (frosted) glass, where the marks read darker.
 */
internal class Etch(private val dp: Float) {
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val halo = Paint(line)
    private val cache = HashMap<Glyph, Path>()
    private val m = android.graphics.Matrix()
    private val tmp = Path()

    fun draw(c: Canvas, g: Glyph, cx: Float, cy: Float, size: Float, dark: Boolean = false, alpha: Float = 1f) {
        val src = cache.getOrPut(g) { androidx.core.graphics.PathParser.createPathFromPathData(g.path) }
        val k = size / 24f
        m.setScale(k, k); m.postTranslate(cx - size / 2, cy - size / 2)
        src.transform(m, tmp)
        val base = if (dark) Color.rgb(38, 42, 46) else Color.WHITE
        val w = max(1.25f * dp, 1.9f * k)
        if (!dark) {
            halo.color = base; halo.alpha = (40 * alpha).toInt(); halo.strokeWidth = w * 2.4f
            c.drawPath(tmp, halo)
        }
        line.color = base; line.alpha = ((if (dark) 215 else 225) * alpha).toInt(); line.strokeWidth = w
        c.drawPath(tmp, line)
    }
}

/**
 * A glass button in the keyboard's language: flat. Off, a pane of smoked glass with one thin rim; on,
 * flat frosted (milky) glass with the glyph drawn dark. Held, the face lifts a little brighter.
 */
internal class GlassButton(private val dp: Float) {
    private val body = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(2, 0, 0, 0); setShadowLayer(8 * dp, 0f, 2 * dp, Color.argb(48, 0, 0, 0)) }
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f * dp }
    private val o = RectF()

    fun draw(c: Canvas, cx: Float, cy: Float, r: Float, on: Float, pressed: Float, etch: Etch, glyph: Glyph) {
        o2.set(cx - r, cy - r, cx + r, cy + r); draw(c, o2, on, pressed, etch, glyph)
    }
    private val o2 = RectF(); private val b = RectF()

    /** A glass button filling [box]: a circle when square, a pill (like HyperOS's) when wider. */
    fun draw(c: Canvas, box: RectF, on: Float, pressed: Float, etch: Etch, glyph: Glyph) {
        b.set(box)
        val cx = b.centerX(); val cy = b.centerY()
        val rr = min(b.width(), b.height()) / 2
        c.drawRoundRect(b, rr, rr, shadow)
        body.color = blend(Color.argb(218, 34, 37, 40), Color.argb(240, 234, 236, 238), on)
        c.drawRoundRect(b, rr, rr, body)
        if (pressed > 0f) { body.color = Color.argb((34 * pressed).toInt(), 255, 255, 255); c.drawRoundRect(b, rr, rr, body) }
        rim.color = Color.argb((46 - 20 * on + 50 * pressed).toInt().coerceIn(0, 255), 255, 255, 255)
        o.set(b.left + 0.5f * dp, b.top + 0.5f * dp, b.right - 0.5f * dp, b.bottom - 0.5f * dp)
        c.drawRoundRect(o, rr - 0.5f * dp, rr - 0.5f * dp, rim)
        etch.draw(c, glyph, cx, cy, rr * 0.82f, dark = on > 0.5f)
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        fun ch(s: Int) = (((a shr s) and 255) + ((((b shr s) and 255) - ((a shr s) and 255)) * t)).toInt().coerceIn(0, 255)
        return (ch(24) shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }
}

