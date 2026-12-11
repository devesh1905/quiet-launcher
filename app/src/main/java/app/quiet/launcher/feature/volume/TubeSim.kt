package app.quiet.launcher.feature.volume

import app.quiet.launcher.feature.lock.charge.springStep
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * The water in one tube.
 *
 * The free surface of liquid in a narrow tube moves in standing waves: h(u) = Σ aₖ·cos(kπu), u across the
 * tube. Each mode is a damped oscillator whose frequency follows deep-water dispersion, ωₖ = ω₁·√k, so
 * a splash is many modes at once that drift out of phase and die away at different rates: that is why
 * real water looks irregular for a moment and then settles. The shader evaluates the same sum, so the
 * picture and the physics are the same curve.
 *
 *  - the level rides a slightly underdamped spring (it overshoots a hair, like a real column);
 *  - the surface stays level with the world ([tilt], screen-space slope from the accelerometer);
 *  - rising volume releases bubbles, which wobble up and kick the surface where they pop.
 *
 * Units: px. No allocation per step.
 */
internal class TubeSim(private val rnd: Random = Random(11)) {
    val a = FloatArray(MODES)
    private val v = FloatArray(MODES)
    val level = floatArrayOf(0f, 0f)
    var target = 0f
    private var ready = false
    var tilt = 0f
        private set
    var time = 0f
        private set

    // Inner size of the tube in px (set by the view).
    var w = 1f
    var h = 1f
    var dp = 1f

    val bx = FloatArray(MAX_BUBBLES); val by = FloatArray(MAX_BUBBLES)
    val br = FloatArray(MAX_BUBBLES); private val bp = FloatArray(MAX_BUBBLES); private val bv = FloatArray(MAX_BUBBLES)

    fun setTarget(px: Float, snap: Boolean = false) {
        target = px
        if (!ready || snap) { level[0] = px; level[1] = 0f; ready = true }
    }

    /** A step change: water rushes in or out, so the first slosh mode and a central swell are excited. */
    fun splash(strength: Float, up: Boolean) {
        val s = if (rnd.nextBoolean()) 1f else -1f
        val amp = strength * 3.2f * dp
        v[0] += s * amp * 9f
        v[1] += (if (up) 1f else -0.6f) * amp * 7f
        v[2] += -s * amp * 4f
        v[3] += amp * (rnd.nextFloat() - 0.5f) * 6f
        if (up) repeat(2 + rnd.nextInt(3)) { bubble() }
    }

    /** A local push at [u] (0..1): its projection onto each standing wave. */
    fun poke(u: Float, amount: Float) {
        for (k in 0 until MODES) v[k] += amount * cos((k + 1) * PI.toFloat() * u) * (1f / (1f + k * 0.35f))
    }

    fun bubble() {
        for (i in 0 until MAX_BUBBLES) if (br[i] <= 0f) {
            br[i] = (1.0f + rnd.nextFloat() * 1.9f) * dp
            bx[i] = br[i] + 2f * dp + rnd.nextFloat() * (w - 2 * br[i] - 4f * dp)
            by[i] = h - br[i] - rnd.nextFloat() * 14f * dp // from the bottom, y down within the inner tube
            bp[i] = rnd.nextFloat() * 6.28f
            bv[i] = (30f + rnd.nextFloat() * 26f) * dp
            return
        }
    }

    /** Still moving enough to be worth drawing another frame? */
    fun busy(eps: Float): Boolean {
        if (abs(level[0] - target) > eps || abs(level[1]) > eps * 4) return true
        for (k in 0 until MODES) if (abs(a[k]) > eps || abs(v[k]) > eps * 4) return true
        for (i in 0 until MAX_BUBBLES) if (br[i] > 0f) return true
        return false
    }

    fun surfaceAt(u: Float): Float {
        var s = 0f
        for (k in 0 until MODES) s += a[k] * cos((k + 1) * PI.toFloat() * u)
        return s + tilt * w * (u - 0.5f)
    }

    fun energy(): Float {
        var e = abs(level[1]) * 0.02f + abs(level[0] - target) * 0.1f
        for (k in 0 until MODES) e += abs(a[k]) + abs(v[k]) * 0.05f
        return e
    }

    /** [slope] = gx/gy in screen space; |gy| small (phone flat) means no meaningful level. */
    fun step(dt: Float, slope: Float) {
        time += dt
        springStep(level, target, 150f, 0.38f, dt)
        tilt += (slope - tilt) * (1f - exp(-dt * 5f))
        // Water sloshes visibly at a few hertz in a tube this size; heavier than jelly, lighter than syrup.
        val w1 = 2f * PI.toFloat() * 2.4f
        val sub = 2
        val h2 = dt / sub
        repeat(sub) {
            for (k in 0 until MODES) {
                val wk = w1 * sqrt((k + 1).toFloat())
                val zeta = 0.045f + 0.025f * k
                v[k] += (-wk * wk * a[k] - 2f * zeta * wk * v[k]) * h2
                a[k] += v[k] * h2
                val lim = 0.22f * w
                if (a[k] > lim) { a[k] = lim; v[k] = 0f } else if (a[k] < -lim) { a[k] = -lim; v[k] = 0f }
            }
        }
        val surfaceY = h - level[0]
        for (i in 0 until MAX_BUBBLES) if (br[i] > 0f) {
            by[i] -= bv[i] * dt
            bp[i] += dt * 8f
            bx[i] += kotlin.math.sin(bp[i]) * 6f * dp * dt
            val u = (bx[i] / w).coerceIn(0f, 1f)
            if (by[i] - br[i] < surfaceY - surfaceAt(u) || level[0] < 2f * dp) {
                if (level[0] >= 2f * dp) poke(u, 26f * br[i])
                br[i] = 0f
            }
        }
    }

    companion object {
        const val MODES = 8
        const val MAX_BUBBLES = 12
    }
}
