package app.quiet.launcher.feature.lock.water

import android.graphics.Bitmap
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.quiet.launcher.core.model.Track
import app.quiet.launcher.designsystem.Feel
import app.quiet.launcher.designsystem.QMotion
import app.quiet.launcher.designsystem.TypographicCover
import app.quiet.launcher.feature.underwater.FRAME_W
import app.quiet.launcher.feature.underwater.HANG_LEAN
import app.quiet.launcher.feature.underwater.HangPainter
import app.quiet.launcher.feature.underwater.engine.WaterHost
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * The Water lock as a flooded gallery (the same room as the underwater Home, HomeGallery.kt): a dark
 * wall tinted by the painting, the painting in its walnut frame with the gilt slip at its own aspect,
 * a brass picture light over it, the museum label under it; while music plays a second, smaller
 * print (the cover) hangs beside the label. The water (the battery level) rises up the wall.
 */

/** The cover print's thin black moulding, each side. */
internal val PRINT_FRAME = 5.dp

/** Where everything hangs (world px). */
internal class GallerySpots(
    /** The painting's canvas, inside the frame. */
    val art: Rect,
    /** The frame's outside edge. */
    val frame: Rect,
    val labelLeft: Float,
    val labelTop: Float,
    val labelW: Float,
    /** The cover print's picture (inside its moulding). */
    val print: Rect,
    val songRight: Float,
    val songTop: Float,
    val songW: Float,
    /** Where 100% battery stands: half way up the canvas. 0% is the bottom of the screen. */
    val fullY: Float,
    /** The lowest thing on the wall (the clock's reflection keeps clear of it). */
    val contentBottom: Float,
    /** The bottom of the song's row (the lowest art or label while a song shows; the dock is on it). */
    val songBottom: Float,
    /** The play drop's dock: a line on the song's row, left of the song's label (world px). */
    val dockY: Float,
    val dockL: Float,
    val dockR: Float,
)

/**
 * The hang: under the clock ([top]) and above the fingerprint ([bottom]), the frame at about 72-78%
 * of the width (wider for landscape paintings) at its true [aspect], upper-middle; the label under it.
 * [music] (0..1) makes room for the cover print and its label under the painting's right side (the
 * painting eases a little smaller if it must; it stays the hero).
 */
internal fun galleryLayout(w: Float, top: Float, bottom: Float, aspect: Float, music: Float, dp: Float): GallerySpots {
    val fw = FRAME_W.value * dp
    val pf = PRINT_FRAME.value * dp
    val lamp = 30f * dp
    val top0 = top + 14f * dp + lamp
    val t = music.coerceIn(0f, 1f)
    // The label's reserved band: the gap and three lines (title 20 sp, 12.5 sp, 11 sp) with room to spare.
    val labelH = 12f * dp + 62f * dp
    // With a song: the cover print under the painting's right side (a third of the painting's width),
    // then one row with the song's label on the right and the play drop's line on the left. The row
    // starts under the print and under the painting's label, so it never touches either.
    val printGap = 14f * dp + 2f * pf + 10f * dp
    val songH = 52f * dp
    fun below(iw: Float) = labelH + (max(labelH, printGap + iw * PRINT_SHARE) + songH - labelH) * t
    val wantW = w * (0.73f + 0.05f * ((aspect - 0.8f) / 0.7f).coerceIn(0f, 1f))
    val room = bottom - top0 - 2f * fw
    var iw = wantW
    var ih = iw / aspect
    if (ih + below(iw) > room) {
        // The painting gives way just enough for what hangs under it at its real size: the print
        // shrinks with it, so the room is solved for both together.
        var h = (room - labelH * (1f - t) - t * (printGap + songH)) / (1f + t * aspect * PRINT_SHARE)
        if (printGap + h * aspect * PRINT_SHARE < labelH) h = room - labelH - t * songH
        ih = h.coerceAtLeast(90f * dp)
        iw = ih * aspect
    }
    val spare = max(0f, room - ih - below(iw))
    // Upper-middle: most of the spare wall goes below (it reads as more water), a little above.
    val start = top0 + spare * 0.22f
    val left = (w - iw) / 2f
    val art = Rect(left, start + fw, left + iw, start + fw + ih)
    val frame = Rect(art.left - fw, art.top - fw, art.right + fw, art.bottom + fw)
    val side = iw * PRINT_SHARE
    val print = Rect(frame.right - pf - side, frame.bottom + 14f * dp + pf, frame.right - pf, frame.bottom + 14f * dp + pf + side)
    val labelW = if (t > 0.01f) frame.width - side - 2f * pf - 14f * dp else frame.width
    val labelBottom = frame.bottom + labelH
    val songTop = max(print.bottom + pf + 10f * dp, labelBottom)
    val songBottom = songTop + songH
    // The drop's line keeps at least 96 dp (or 38% of the frame) on the left; the song's label the rest.
    val dockW = max(frame.width * 0.38f, 96f * dp)
    val songW = (frame.width - dockW - 12f * dp).coerceAtLeast(80f * dp)
    return GallerySpots(
        art = art, frame = frame,
        labelLeft = frame.left, labelTop = frame.bottom + 12f * dp, labelW = labelW,
        print = print, songRight = frame.right, songTop = songTop, songW = songW,
        fullY = art.top + art.height * 0.5f,
        contentBottom = labelBottom + (max(labelBottom, songBottom) - labelBottom) * t,
        songBottom = songBottom,
        dockY = songTop + songH * 0.5f,
        dockL = frame.left, dockR = frame.right - songW - 12f * dp,
    )
}

/** The cover print is about a third of the painting's width. */
private const val PRINT_SHARE = 0.33f

internal fun smooth(t: Float): Float { val x = t.coerceIn(0f, 1f); return x * x * (3f - 2f * x) }

// ------------------------------------------------------------------------------ the wall and the painting

/**
 * The wall, the picture light's pool, the framed painting ([HangPainter], shared with Home) with the
 * lamp's light falling across its canvas, and the brass fixture. [art] is where the canvas hangs
 * (world px, read while drawing); [lamp] the light's colour (warm; toward the cover while a song
 * plays); [grade] the cover's gel on the canvas. A new painting: the old one sinks into the water and
 * the new one rises out of it, as on Home; [onHung] when it is in place (the sheen crosses it).
 */
@Composable
internal fun GalleryWall(
    host: WaterHost,
    bmp: Bitmap?,
    palette: IntArray?,
    art: () -> Rect,
    lamp: Int,
    grade: android.graphics.ColorFilter?,
    reduced: Boolean,
    onHung: () -> Unit,
) {
    val density = LocalDensity.current
    val dp = density.density
    val show = remember { Animatable(0f) }
    var cur by remember { mutableStateOf<Bitmap?>(null) }
    var old by remember { mutableStateOf<Bitmap?>(null) }
    val sink = remember { Animatable(1f) }
    val rise = remember { Animatable(1f) }
    val hung by rememberUpdatedState(onHung)
    LaunchedEffect(bmp) {
        val b = bmp ?: return@LaunchedEffect
        if (b === cur) return@LaunchedEffect
        val first = cur == null
        if (first || reduced || host.w <= 0f) {
            cur = b; old = null
            if (first) show.animateTo(1f, tween(if (reduced) 0 else 700))
            return@LaunchedEffect
        }
        old = cur; cur = b
        sink.snapTo(0f); rise.snapTo(0f)
        val a = art()
        // The old painting goes down through the water: rings spread as it sinks.
        host.ring(a.center.x, host.restLine + 40f * dp, 0.8f)
        host.ripple(a.left + a.width * 0.2f, host.restLine + 90f * dp, 0.9f)
        launch { sink.animateTo(1f, tween(900, easing = FastOutLinearInEasing)) }
        delay(260)
        var landed = false
        rise.animateTo(1f, tween(980, easing = LinearOutSlowInEasing)) {
            if (!landed && value > 0.62f) {
                landed = true
                // It breaks the surface: a ring, a splash and a plunk.
                val x = a.center.x
                host.ring(x, host.waterY(x), 1f)
                host.ripple(x, host.waterY(x) + 12f * dp, 1.3f)
                host.feel(Feel.Plunk)
            }
        }
        old = null
        hung()
    }
    val deep = palette?.getOrNull(0) ?: 0xFF0B1A22.toInt()
    val mid = palette?.getOrNull(2) ?: 0xFF1E3B47.toInt()
    // The wall: very dark, tinted by the painting (as Home's).
    val wallColor = remember(deep) { lerpRgb(deep, 0xFF0A0908.toInt(), 0.86f) }
    val placeholder = remember(mid) { lerpRgb(mid, 0xFF000000.toInt(), 0.45f) }
    val hang = remember { HangPainter() }
    val fixture = remember { GalleryLamp() }
    val shift = 13f * dp * HANG_LEAN
    val drift = 110f * dp
    val surfaceFrom = 80f * dp
    Canvas(Modifier.fillMaxSize()) {
        host.parTick
        val lx = host.parX * shift
        val ly = host.parY * shift
        val a0 = art()
        drawIntoCanvas { cv ->
            val nc = cv.nativeCanvas
            hang.wall(nc, size.width, size.height, wallColor, a0, 0f, 0f, dp, 0f)
            if (a0.isEmpty) return@drawIntoCanvas
            val r = a0.translate(lx, ly)
            fixture.pool(nc, r, lamp, dp)
            hang.canvasFilter = grade
            val o = old
            if (o != null) {
                val k = sink.value
                hang.painting(nc, 1, o, size.width, size.height, r.translate(0f, drift * k * k), 1f, 1f - smooth(k), 0.6f * k, 0f, 0f, 1f, dp, placeholder)
            }
            val k = 1f - rise.value
            val c = cur
            val alpha = if (c == null) 1f else show.value * (1f - smooth(k))
            val at = r.translate(0f, surfaceFrom * k)
            hang.painting(nc, 0, c, size.width, size.height, at, 1f, alpha, 0f, 0f, 0f, 1f, dp, placeholder)
            fixture.wash(nc, at, lamp, dp, alpha)
            fixture.fixture(nc, r, lamp, dp)
        }
    }
}

private fun lerpRgb(a: Int, b: Int, t: Float): Int {
    fun ch(s: Int) = (((a shr s) and 0xFF) + ((((b shr s) and 0xFF) - ((a shr s) and 0xFF)) * t)).roundToInt().coerceIn(0, 255)
    return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
}

/**
 * The picture light: a small brass fixture on an arm over the frame, its warm pool on the wall and
 * the light falling off down the canvas. Shaders are made once; a frame only moves matrices.
 */
internal class GalleryLamp {
    private val m = Matrix()
    private val pool = Paint(Paint.DITHER_FLAG)
    private val poolShader = RadialGradient(0f, 0f, 1f, intArrayOf(0x26FFFFFF, 0x0DFFFFFF, 0x00FFFFFF), floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
    private val wash = Paint(Paint.DITHER_FLAG)
    private val washShader = RadialGradient(0f, 0f, 1f, intArrayOf(0x30FFFFFF, 0x12FFFFFF, 0x00FFFFFF), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
    private val glow = Paint(Paint.DITHER_FLAG)
    private val glowShader = RadialGradient(0f, 0f, 1f, intArrayOf(0x70FFFFFF, 0x1CFFFFFF, 0x00FFFFFF), floatArrayOf(0f, 0.4f, 1f), Shader.TileMode.CLAMP)
    private val shade = Paint(Paint.DITHER_FLAG)
    private val shadeShader = RadialGradient(0f, 0f, 1f, intArrayOf(0x66000000, 0x00000000), null, Shader.TileMode.CLAMP)
    private val brass = Paint(Paint.ANTI_ALIAS_FLAG)
    private val brassShader = LinearGradient(
        0f, 0f, 0f, 1f,
        intArrayOf(0xFFF3E1AE.toInt(), 0xFFC7A05A.toInt(), 0xFF8A6632.toInt(), 0xFF3E2C14.toInt()),
        floatArrayOf(0f, 0.28f, 0.62f, 1f), Shader.TileMode.CLAMP,
    )
    private val rod = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rodShader = LinearGradient(
        0f, 0f, 1f, 0f,
        intArrayOf(0xFF4A3519.toInt(), 0xFFD9BD7E.toInt(), 0xFF5C4320.toInt()), floatArrayOf(0f, 0.4f, 1f), Shader.TileMode.CLAMP,
    )
    private val flat = Paint(Paint.ANTI_ALIAS_FLAG)
    private val slit = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private var tint = 0
    private var tintFilter: android.graphics.ColorFilter? = null

    init {
        pool.shader = poolShader; wash.shader = washShader; glow.shader = glowShader; shade.shader = shadeShader
        brass.shader = brassShader; rod.shader = rodShader
        if (android.os.Build.VERSION.SDK_INT >= 29) wash.blendMode = android.graphics.BlendMode.SCREEN
    }

    private fun tinted(color: Int): android.graphics.ColorFilter {
        val f = tintFilter
        if (f != null && tint == color) return f
        tint = color
        return PorterDuffColorFilter(color, PorterDuff.Mode.MULTIPLY).also { tintFilter = it }
    }

    /** The warm pool on the wall around the top of the frame. */
    fun pool(c: android.graphics.Canvas, art: Rect, color: Int, dp: Float) {
        val cx = art.center.x
        val cy = art.top - 24f * dp
        val rx = art.width * 1.1f
        val ry = art.width * 0.95f
        m.setScale(rx, ry); m.postTranslate(cx, cy)
        poolShader.setLocalMatrix(m)
        pool.colorFilter = tinted(color)
        c.drawRect(cx - rx, cy - ry, cx + rx, cy + ry, pool)
    }

    /** The light falling off down the canvas (strongest at the top, under the lamp). */
    fun wash(c: android.graphics.Canvas, art: Rect, color: Int, dp: Float, alpha: Float) {
        if (alpha <= 0.004f) return
        val cx = art.center.x
        val cy = art.top - 12f * dp
        m.setScale(art.width * 0.72f, art.height * 0.62f + 24f * dp); m.postTranslate(cx, cy)
        washShader.setLocalMatrix(m)
        wash.colorFilter = tinted(color)
        wash.alpha = (255 * alpha).toInt()
        c.save()
        c.clipRect(art.left, art.top, art.right, art.bottom)
        c.drawRect(art.left, art.top, art.right, art.bottom, wash)
        c.restore()
    }

    /** The brass fixture: a mount on the moulding, a short arm, the hood with its lit slit and glow. */
    fun fixture(c: android.graphics.Canvas, art: Rect, color: Int, dp: Float) {
        val cx = art.center.x
        val oy = art.top - FRAME_W.value * dp
        val hoodW = (art.width * 0.36f).coerceIn(64f * dp, 132f * dp)
        val hoodH = 7f * dp
        val hoodTop = oy - 21f * dp
        val hoodBottom = hoodTop + hoodH
        // A soft shade on the wall behind the hood (it blocks the room light a little).
        m.setScale(hoodW * 0.62f, 10f * dp); m.postTranslate(cx + 1f * dp, hoodTop + hoodH * 0.7f)
        shadeShader.setLocalMatrix(m)
        c.drawRect(cx - hoodW * 0.7f, hoodTop - 12f * dp, cx + hoodW * 0.7f, hoodBottom + 14f * dp, shade)
        // The arm, from the mount on the moulding up to the hood.
        m.setScale(2.4f * dp, 1f); m.postTranslate(cx - 1.2f * dp, 0f)
        rodShader.setLocalMatrix(m)
        c.drawRect(cx - 1.2f * dp, hoodBottom - 1f * dp, cx + 1.2f * dp, oy - 1.5f * dp, rod)
        m.setScale(9f * dp, 1f); m.postTranslate(cx - 4.5f * dp, 0f)
        rodShader.setLocalMatrix(m)
        c.drawRoundRect(cx - 4.5f * dp, oy - 3.5f * dp, cx + 4.5f * dp, oy + 0.5f * dp, 1.2f * dp, 1.2f * dp, rod)
        // The hood: a brass cylinder, lit along its top.
        m.setScale(1f, hoodH); m.postTranslate(0f, hoodTop)
        brassShader.setLocalMatrix(m)
        c.drawRoundRect(cx - hoodW / 2f, hoodTop, cx + hoodW / 2f, hoodBottom, hoodH / 2f, hoodH / 2f, brass)
        // Its end caps, a touch darker, with a glint.
        flat.color = 0xFF5E4522.toInt()
        c.drawCircle(cx - hoodW / 2f + hoodH * 0.45f, hoodTop + hoodH / 2f, hoodH * 0.42f, flat)
        c.drawCircle(cx + hoodW / 2f - hoodH * 0.45f, hoodTop + hoodH / 2f, hoodH * 0.42f, flat)
        flat.color = 0x99FFF1CC.toInt()
        c.drawCircle(cx - hoodW / 2f + hoodH * 0.42f, hoodTop + hoodH * 0.32f, hoodH * 0.12f, flat)
        // The lit slit along its underside and the bloom of light just under it.
        slit.strokeWidth = 1.3f * dp
        slit.color = (0xE6 shl 24) or (color and 0xFFFFFF)
        c.drawLine(cx - hoodW * 0.41f, hoodBottom - 0.4f * dp, cx + hoodW * 0.41f, hoodBottom - 0.4f * dp, slit)
        m.setScale(hoodW * 0.62f, 13f * dp); m.postTranslate(cx, hoodBottom + 1f * dp)
        glowShader.setLocalMatrix(m)
        glow.colorFilter = tinted(color)
        c.drawRect(cx - hoodW * 0.65f, hoodBottom - 4f * dp, cx + hoodW * 0.65f, hoodBottom + 15f * dp, glow)
    }
}

// ------------------------------------------------------------------------------ the sheen

/**
 * The picture light passing over the glass (classic Quiet's frameLightSweep, ported): a soft
 * diagonal sheen in the painting's light colour crosses the canvas in 2.6 s (ease in-out) when the
 * lock appears, when the painting changes and whenever the owner touches the painting or frame; then
 * every 6-7.6 s, fainter. Only while [active] (the lock in front, motion allowed): off with the screen.
 * Between sweeps nothing runs (a timer, no frames).
 */
@Stable
internal class Sheen {
    val sweep = Animatable(-0.4f)
    var strength by mutableFloatStateOf(0.10f)
        private set
    internal var scope: kotlinx.coroutines.CoroutineScope? = null
    private var job: Job? = null
    internal var lastStart = 0L
        private set
    internal var on = false

    val busy: Boolean get() = job?.isActive == true

    fun play(strong: Boolean) {
        val s = scope ?: return
        if (!on) return
        job?.cancel()
        lastStart = SystemClock.uptimeMillis()
        job = s.launch {
            strength = if (strong) 0.10f else 0.06f
            sweep.snapTo(-0.4f)
            sweep.animateTo(1.4f, tween(2600, easing = QMotion.EaseInOutSine))
        }
    }

    /** A touch on the painting or the frame: a sweep now, unless one is still crossing. */
    fun touch() { if (!busy || sweep.value > 0.75f) play(strong = true) }

    suspend fun join() { job?.join() }

    fun stop() { job?.cancel(); job = null }
}

@Composable
internal fun rememberSheen(active: Boolean, key: Any?): Sheen {
    val s = remember { Sheen() }
    s.scope = rememberCoroutineScope()
    LaunchedEffect(active, key) {
        s.on = active
        if (!active) { s.stop(); s.sweep.snapTo(-0.4f); return@LaunchedEffect }
        // When the lock appears or the painting changes: once, full; then faintly every 6-7.6 s.
        delay(320)
        s.play(strong = true)
        while (true) {
            s.join()
            delay(3_500L + kotlin.random.Random.nextLong(1_500L))
            if (!s.busy && SystemClock.uptimeMillis() - s.lastStart >= 6_000L) s.play(strong = false)
        }
    }
    return s
}

/** Draws the sheen over the canvas only (clipped to it), leaning with the painting. */
@Composable
internal fun SheenLayer(host: WaterHost, sheen: Sheen, art: () -> Rect, color: Color) {
    val dp = LocalDensity.current.density
    val shift = 13f * dp * HANG_LEAN
    Canvas(Modifier.fillMaxSize()) {
        val v = sheen.sweep.value
        if (v <= -0.399f || v >= 1.399f) return@Canvas
        host.parTick
        val a0 = art()
        if (a0.isEmpty) return@Canvas
        val r = a0.translate(host.parX * shift, host.parY * shift)
        val x = r.left + r.width * v
        clipRect(r.left, r.top, r.right, r.bottom) {
            drawRect(
                Brush.linearGradient(
                    0f to Color.Transparent, 0.5f to color.copy(alpha = sheen.strength), 1f to Color.Transparent,
                    start = Offset(x - r.width * 0.35f, r.top), end = Offset(x + r.width * 0.35f, r.bottom),
                ),
                topLeft = r.topLeft, size = r.size,
                blendMode = BlendMode.Plus,
            )
        }
    }
}

// ------------------------------------------------------------------------------ the cover print

/**
 * The song's cover as a small print on the same wall: a thin black moulding with a gilt hairline, a
 * soft shadow on the wall. [pic] is the picture (world px); [dx], [dy], [alpha], [darken] are read
 * while drawing (the fling, the sink and rise). [dim]: paused, it steps back a little.
 */
@Composable
internal fun CoverPrint(track: Track, pic: Rect, dx: () -> Float, dy: () -> Float, alpha: () -> Float, darken: () -> Float, dim: Float) {
    val density = LocalDensity.current
    val dp = density.density
    val margin = 36f * dp
    val pf = PRINT_FRAME.value * dp
    val img = remember(track.art) { track.art?.asImageBitmap() }
    val shadow = remember { Paint(Paint.ANTI_ALIAS_FLAG) }
    Box(
        Modifier
            .offset { IntOffset((pic.left - margin).roundToInt(), (pic.top - margin).roundToInt()) }
            .size(with(density) { (pic.width + 2f * margin).toDp() }, with(density) { (pic.height + 2f * margin).toDp() })
            .graphicsLayer {
                translationX = dx(); translationY = dy()
                this.alpha = alpha().coerceIn(0f, 1f)
            }
            .drawWithContent {
                drawContent()
                val k = (darken() + 0.22f * dim).coerceIn(0f, 1f)
                if (k > 0.004f) drawRect(Color.Black.copy(alpha = k), topLeft = Offset(margin - pf, margin - pf), size = Size(pic.width + 2f * pf, pic.height + 2f * pf))
            },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val l = margin; val t = margin
            val r = l + pic.width; val b = t + pic.height
            drawIntoCanvas { cv ->
                shadow.color = 0xFF000000.toInt()
                shadow.setShadowLayer(16f * dp, 0f, 8f * dp, android.graphics.Color.argb(150, 0, 0, 0))
                cv.nativeCanvas.drawRect(l - pf + 2f * dp, t - pf + 2f * dp, r + pf - 2f * dp, b + pf - 2f * dp, shadow)
            }
            drawRect(Color(0xFF100E0C), topLeft = Offset(l - pf, t - pf), size = Size(pic.width + 2f * pf, pic.height + 2f * pf))
            // The moulding's top arris catches a little of the lamp.
            drawLine(Color(0x47FFF0D6), Offset(l - pf + 1f * dp, t - pf + 0.6f * dp), Offset(r + pf - 1f * dp, t - pf + 0.6f * dp), 1f * dp)
            drawLine(Color(0x66000000), Offset(l - pf + 1f * dp, b + pf - 0.6f * dp), Offset(r + pf - 1f * dp, b + pf - 0.6f * dp), 1f * dp)
            if (img != null) {
                val iw = img.width; val ih = img.height
                val s = min(iw, ih)
                drawImage(
                    img,
                    srcOffset = IntOffset((iw - s) / 2, (ih - s) / 2), srcSize = IntSize(s, s),
                    dstOffset = IntOffset(l.roundToInt(), t.roundToInt()), dstSize = IntSize(pic.width.roundToInt(), pic.height.roundToInt()),
                    filterQuality = FilterQuality.High,
                )
            }
            // A gilt hairline around the picture.
            drawRect(Color(0xD69A8152), topLeft = Offset(l - 0.9f * dp, t - 0.9f * dp), size = Size(pic.width + 1.8f * dp, pic.height + 1.8f * dp), style = Stroke(1.2f * dp))
            // The moulding's lip shades the top of the picture.
            drawRect(Brush.verticalGradient(0f to Color(0x52000000), 1f to Color.Transparent, startY = t, endY = t + 6f * dp), topLeft = Offset(l, t), size = Size(pic.width, 6f * dp))
        }
        if (img == null) {
            Box(Modifier.fillMaxSize().padding(with(density) { margin.toDp() })) {
                TypographicCover(track.title, Modifier.fillMaxSize())
            }
        }
    }
}
