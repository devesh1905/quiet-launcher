package app.quiet.launcher.feature.volume

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * Draws one volume slider in the glass keyboard's language: flat and a little frosted, not a 3D tube.
 *  - the body is a flat pane of smoked glass: a faint lift toward the top, one thin rim, almost no shadow;
 *  - the level is frosted water: a flat milky fill up to a soft bright surface line. The surface still
 *    moves (it sloshes when the level changes and leans with the phone), but there is no lensing, no
 *    silvered sides, no reflections or caustics;
 *  - the stream the keys move gets a slightly brighter rim.
 * Android 8-12 get the same look from plain Canvas paths (without the moving surface).
 */
internal class TubeRenderer(private val dp: Float) {

    private val shader: Any? = if (Build.VERSION.SDK_INT >= 33) RuntimeShader(AGSL) else null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    // almost no shadow, as on the keyboard: just enough to lift the pane off a bright screen
    private val pShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(2, 0, 0, 0); setShadowLayer(8 * dp, 0f, 2 * dp, Color.argb(48, 0, 0, 0))
    }
    // fallback (Android 8-12)
    private val fBody = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(220, 30, 33, 36) }
    private val fWater = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fRim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f * dp }
    private val clip = Path()

    /** The fill runs edge to edge, as on HyperOS's own slider: no glass wall inside the pane. */
    val wall = 0f

    /**
     * [r] slider bounds; [sim] its water (inner size must already match); [tint] fill tint (1,1,1 = clear);
     * [emph] 0..1 brighter rim (the stream the keys move); [corner] the corner radius (default: a pill).
     */
    fun draw(c: Canvas, r: RectF, sim: TubeSim, tint: FloatArray, emph: Float, corner: Float = r.width() / 2) {
        val rad = corner.coerceIn(0f, r.width() / 2)
        c.drawRoundRect(r, rad, rad, pShadow)
        if (Build.VERSION.SDK_INT >= 33) drawShader(c, r, sim, tint, emph, rad) else drawFallback(c, r, sim, tint, emph, rad)
    }

    /** Where the water's surface is (screen y), for drawing the icon dark when the water covers it. */
    fun surfaceY(r: RectF, sim: TubeSim): Float = r.bottom - wall - sim.level[0].coerceAtLeast(0f)

    @RequiresApi(33)
    private fun drawShader(c: Canvas, r: RectF, sim: TubeSim, tint: FloatArray, emph: Float, rad: Float) {
        val s = shader as RuntimeShader
        s.setFloatUniform("size", r.width(), r.height())
        s.setFloatUniform("rad", rad)
        s.setFloatUniform("level", sim.level[0].coerceAtLeast(0f))
        s.setFloatUniform("m0", sim.a[0], sim.a[1], sim.a[2], sim.a[3])
        s.setFloatUniform("m1", sim.a[4], sim.a[5], sim.a[6], sim.a[7])
        s.setFloatUniform("tilt", sim.tilt)
        s.setFloatUniform("tint", tint[0], tint[1], tint[2])
        s.setFloatUniform("dp", dp)
        s.setFloatUniform("emph", emph)
        paint.shader = s
        c.save()
        c.translate(r.left, r.top)
        c.drawRect(0f, 0f, r.width(), r.height(), paint)
        c.restore()
    }

    private fun drawFallback(c: Canvas, r: RectF, sim: TubeSim, tint: FloatArray, emph: Float, rad: Float) {
        c.drawRoundRect(r, rad, rad, fBody)
        if (sim.level[0] > 0.5f) {
            clip.reset(); clip.addRoundRect(r, rad, rad, Path.Direction.CW)
            c.save(); c.clipPath(clip)
            fWater.color = Color.argb(188, (236 * tint[0]).toInt(), (238 * tint[1]).toInt(), (240 * tint[2]).toInt())
            c.drawRect(r.left, surfaceY(r, sim), r.right, r.bottom, fWater)
            c.restore()
        }
        fRim.color = Color.argb((40 + 34 * emph).toInt(), 255, 255, 255)
        c.drawRoundRect(r, rad, rad, fRim)
    }

    companion object {
        private const val AGSL = """
uniform float2 size;
uniform float rad;
uniform float level;
uniform float4 m0;
uniform float4 m1;
uniform float tilt;
uniform float3 tint;
uniform float dp;
uniform float emph;

const float PI = 3.14159265;

float surf(float u, float w) {
    float s = m0.x * cos(1.0 * PI * u) + m0.y * cos(2.0 * PI * u) + m0.z * cos(3.0 * PI * u) + m0.w * cos(4.0 * PI * u)
            + m1.x * cos(5.0 * PI * u) + m1.y * cos(6.0 * PI * u) + m1.z * cos(7.0 * PI * u) + m1.w * cos(8.0 * PI * u);
    return s + tilt * w * (u - 0.5);
}

half4 over(half4 dst, float3 c, float a) {
    return half4(half3(c * a) + dst.rgb * half(1.0 - a), half(a) + dst.a * half(1.0 - a));
}

half4 main(float2 p) {
    float W = size.x;
    float H = size.y;
    float2 q = abs(p - size * 0.5) - (size * 0.5 - rad);
    float d = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - rad;   // signed distance to the pane's edge (<0 inside)
    float cover = 1.0 - smoothstep(-1.0, 0.0, d);
    if (cover <= 0.0) { return half4(0.0); }
    float v = p.y / H;

    // ---- the pane: flat smoked glass, a touch lighter toward the top (lit from above). Dense enough
    // that what is behind only shows as a faint hint: an overlay cannot blur it as the keyboard does.
    half4 o = half4(0.0);
    o = over(o, mix(float3(0.17, 0.18, 0.19), float3(0.11, 0.12, 0.13), v), 0.86);

    // ---- frosted water: a flat milky fill, its surface a soft bright line
    float u = clamp(p.x / W, 0.0, 1.0);
    float ys = H - level - surf(u, W);
    float has = smoothstep(0.2, 1.6, level);
    float depth = p.y - ys;
    float wcov = has * smoothstep(-0.7, 0.7, depth);
    if (wcov > 0.0) {
        float3 wc = tint * mix(float3(0.93, 0.94, 0.95), float3(0.84, 0.86, 0.88), clamp(depth / H, 0.0, 1.0));
        o = over(o, wc, 0.92 * wcov);
        float line = exp(-max(depth, 0.0) / (1.6 * dp)) * smoothstep(-0.6, 0.4, depth);
        o = over(o, float3(1.0), line * 0.45 * has);
    }

    // ---- one thin rim, a little brighter along the top, brighter still on the active stream
    float rim = 1.0 - smoothstep(0.0, 0.9 * dp, abs(d + 0.6 * dp));
    float top = clamp(1.0 - v * 2.2, 0.0, 1.0);
    o = over(o, float3(1.0), rim * (0.13 + 0.10 * top + 0.12 * emph));

    return o * half(cover);
}
"""
    }
}
