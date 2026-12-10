package app.quiet.launcher.feature.art.zoom

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import app.quiet.launcher.core.model.Artwork
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The lock screen close-up: the painting lifts out of its frame and fills the screen. Pinch or double tap to
 * get close (to the brushstrokes: the museum's full-resolution pixels stream in where you look), drag to look
 * around (with momentum; the edges give a little), pinch out or pull down to hang it back. The museum label
 * and a favourite heart along the bottom; tap the painting to hide them. Optional: tilt the phone to look
 * around ([tilt]) and a "Details" tour of the busiest parts of the painting ([tour]).
 * Goes back to the wall by itself after 20 s untouched; the screen stays on while it shows.
 */
@Composable
fun ArtZoomViewer(
    art: Artwork,
    from: Rect,
    titleFont: FontFamily,
    favourite: Boolean,
    tilt: Boolean,
    tour: Boolean,
    onFavourite: (Boolean) -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val view = LocalView.current
    val closeNow by rememberUpdatedState(onClose)

    // The cached painting (up to 2400 px) is the base layer; full-resolution tiles land on top.
    val preview by produceState<Bitmap?>(null, art.imagePath) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(art.imagePath, o)
                var s = 1
                while (max(o.outWidth, o.outHeight) / (s * 2) >= 2400) s *= 2
                BitmapFactory.decodeFile(art.imagePath, BitmapFactory.Options().apply { inSampleSize = s })
            }.getOrNull()
        }
    }
    val hi by produceState<HiSource?>(null, art.id) { value = HiRes.resolve(context, art) }
    val tiles = remember(hi) { hi?.let { TileCache(it, scope) } }
    DisposableEffect(tiles) { onDispose { tiles?.close() } }

    val open = remember { Animatable(0f) }
    val scale = remember { Animatable(1f) }
    val off = remember { Animatable(Offset.Zero, Offset.VectorConverter) }
    var chrome by remember { mutableStateOf(true) }
    val chromeA = remember { Animatable(0f) }
    var lastTouch by remember { mutableLongStateOf(SystemClock.uptimeMillis()) }
    var touching by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    var tourAt by remember { mutableIntStateOf(-1) }
    val details by produceState<List<Offset>>(emptyList(), preview, tour) {
        val b = preview
        value = if (tour && b != null) withContext(Dispatchers.Default) { findDetails(b, 4) } else emptyList()
    }

    LaunchedEffect(Unit) { open.animateTo(1f, spring(dampingRatio = 0.86f, stiffness = 260f)) }
    LaunchedEffect(chrome, closing) { chromeA.animateTo(if (chrome && !closing) 1f else 0f, tween(220)) }
    // Untouched for 20 s: back on the wall (and the lock can sleep again).
    LaunchedEffect(lastTouch) { delay(20_000); if (!closing) closing = true }
    DisposableEffect(Unit) { view.keepScreenOn = true; onDispose { view.keepScreenOn = false } }
    BackHandler { closing = true }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val W = constraints.maxWidth.toFloat()
        val H = constraints.maxHeight.toFloat()
        val dp = density.density
        val bmp = preview
        val aspect = if (bmp != null && bmp.height > 0) bmp.width.toFloat() / bmp.height
            else if (from.height > 0f) from.width / from.height else 0.8f
        // Fitted: the whole painting, with a little air around it.
        val fit = remember(W, H, aspect) {
            val aw = W - 24f * dp; val ah = H - 220f * dp
            val fw = min(aw, ah * aspect); val fh = fw / aspect
            Rect(Offset((W - fw) / 2f, (H - fh) / 2f - 12f * dp), Size(fw, fh))
        }
        val srcW = (hi?.w ?: bmp?.width ?: 1).toFloat()
        val maxScale = (srcW * 2f / fit.width).coerceIn(4f, 16f)

        fun bounds(s: Float): Rect {   // allowed range for the painting's centre at scale s
            val dw = fit.width * s; val dh = fit.height * s
            val cx0 = if (dw <= W) W / 2f else W - dw / 2f; val cx1 = if (dw <= W) W / 2f else dw / 2f
            val cy0 = if (dh <= H) H / 2f else H - dh / 2f; val cy1 = if (dh <= H) H / 2f else dh / 2f
            return Rect(cx0, cy0, cx1, cy1)
        }
        fun offFor(center: Offset) = center - fit.center
        fun clampCenter(c: Offset, s: Float): Offset { val b = bounds(s); return Offset(c.x.coerceIn(b.left, b.right), c.y.coerceIn(b.top, b.bottom)) }
        fun rubber(c: Offset, s: Float): Offset {
            val b = bounds(s)
            fun r(v: Float, lo: Float, hi: Float) = when { v < lo -> lo - (lo - v) * 0.35f; v > hi -> hi + (v - hi) * 0.35f; else -> v }
            return Offset(r(c.x, b.left, b.right), r(c.y, b.top, b.bottom))
        }
        fun goTo(s: Float, center: Offset) {
            val ts = s.coerceIn(1f, maxScale)
            val c = clampCenter(center, ts)
            val sp = spring<Float>(dampingRatio = 0.9f, stiffness = 240f)
            scope.launch { scale.animateTo(ts, sp) }
            scope.launch { off.animateTo(offFor(c), spring(dampingRatio = 0.9f, stiffness = 240f)) }
        }
        /** Zoom to [s] with the painting point under screen point [at] brought to the screen's centre. */
        fun zoomAt(at: Offset, s: Float) {
            val c = fit.center + off.value
            val rel = (at - c) / scale.value
            goTo(s, Offset(W / 2f, H / 2f) - rel * s)
        }

        // Closing: back into the frame on the wall.
        LaunchedEffect(closing) {
            if (!closing) return@LaunchedEffect
            launch { scale.animateTo(1f, tween(260)) }
            launch { off.animateTo(Offset.Zero, tween(260)) }
            open.animateTo(0f, spring(dampingRatio = 1f, stiffness = 320f))
            closeNow()
        }

        // Tilt to look around (optional): the low-power gravity sensor, only while zoomed in and not touched.
        if (tilt) DisposableEffect(Unit) {
            val sm = context.getSystemService(SensorManager::class.java)
            val g = sm?.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            var bx = Float.NaN; var by = 0f; var last = 0L
            val l = object : SensorEventListener {
                override fun onSensorChanged(e: SensorEvent) {
                    if (bx.isNaN()) { bx = e.values[0]; by = e.values[1] }
                    val t = e.timestamp; val dt = if (last == 0L) 0f else ((t - last) / 1e9f).coerceIn(0f, 0.05f); last = t
                    val s = scale.value
                    if (touching || closing || s < 1.15f || scale.isRunning || off.isRunning) { bx += (e.values[0] - bx) * 0.05f; by += (e.values[1] - by) * 0.05f; return }
                    val dx = e.values[0] - bx; val dy = e.values[1] - by
                    fun dead(v: Float) = if (abs(v) < 0.25f) 0f else v - 0.25f * Math.signum(v)
                    val v = Offset(dead(dx), -dead(dy)) * (260f * dp * dt)
                    if (v != Offset.Zero) scope.launch { off.snapTo(offFor(clampCenter(fit.center + off.value + v, s))) }
                }
                override fun onAccuracyChanged(s: Sensor?, a: Int) {}
            }
            if (g != null) sm.registerListener(l, g, SensorManager.SENSOR_DELAY_GAME)
            onDispose { sm?.unregisterListener(l) }
        }

        val o = open.value
        val s = scale.value
        val center = fit.center + off.value
        val full = Rect(center - Offset(fit.width * s / 2f, fit.height * s / 2f), Size(fit.width * s, fit.height * s))
        val dst = Rect(
            Offset(from.left + (full.left - from.left) * o, from.top + (full.top - from.top) * o),
            Size(from.width + (full.width - from.width) * o, from.height + (full.height - from.height) * o),
        )

        // The room goes dark behind it.
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = o }.background(Color(0xF2050608)))

        Canvas(
            Modifier.fillMaxSize().pointerInput(maxScale, fit) {
                var lastTapAt = 0L; var lastTapPos = Offset.Zero
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    touching = true; lastTouch = SystemClock.uptimeMillis()
                    scope.launch { scale.stop(); off.stop() }
                    tourAt = -1
                    val tracker = VelocityTracker()
                    tracker.addPosition(down.uptimeMillis, down.position)
                    var moved = false; var multi = false; var travel = 0f; var pull = 0f
                    val slop = viewConfiguration.touchSlop
                    while (true) {
                        val e = awaitPointerEvent()
                        val pressed = e.changes.count { it.pressed }
                        if (pressed == 0) break
                        if (pressed > 1) multi = true
                        val zoom = e.calculateZoom(); val pan = e.calculatePan(); val cen = e.calculateCentroid(useCurrent = true)
                        travel += pan.getDistance()
                        if (!moved && (travel > slop || abs(zoom - 1f) > 0.02f)) moved = true
                        if (moved) {
                            val s0 = scale.value
                            if (!multi && s0 <= 1.01f && abs(pan.y) > abs(pan.x) * 1.2f && (pull > 0f || pan.y > 0f)) {
                                // Not zoomed in: pull down to hang it back.
                                pull = max(0f, pull + pan.y)
                                scope.launch { off.snapTo(Offset(0f, pull * 0.6f)); scale.snapTo(1f - min(0.25f, pull / (H * 2f))) }
                            } else {
                                val ns = (s0 * zoom).coerceIn(0.6f, maxScale * 1.25f)
                                val c0 = fit.center + off.value
                                val c1 = if (cen.isSpecified()) (c0 - cen) * (ns / s0) + cen + pan else c0 + pan
                                scope.launch { scale.snapTo(ns); off.snapTo(offFor(rubber(c1, max(1f, min(ns, maxScale))))) }
                            }
                        }
                        if (cen.isSpecified()) tracker.addPosition(e.changes.first().uptimeMillis, cen)
                        e.changes.forEach { it.consume() }
                    }
                    touching = false; lastTouch = SystemClock.uptimeMillis()
                    val now = SystemClock.uptimeMillis()
                    if (!moved) {
                        if (now - lastTapAt < 300 && (down.position - lastTapPos).getDistance() < 48f * dp) {
                            lastTapAt = 0L
                            if (scale.value < 1.6f) zoomAt(down.position, min(3f, maxScale)) else goTo(1f, fit.center)
                        } else {
                            lastTapAt = now; lastTapPos = down.position
                            val tapAt = now
                            scope.launch { delay(300); if (lastTapAt == tapAt) chrome = !chrome }
                        }
                        return@awaitEachGesture
                    }
                    if (pull > 90f * dp || scale.value < 0.82f) { closing = true; return@awaitEachGesture }
                    val v = runCatching { tracker.calculateVelocity() }.getOrNull()
                    val vel = if (v != null) Offset(v.x, v.y) else Offset.Zero
                    val ts = scale.value.coerceIn(1f, maxScale)
                    // Momentum: project the fling a little way, then settle inside the edges.
                    goTo(ts, fit.center + off.value + (if (multi) Offset.Zero else vel * 0.22f))
                }
            }
        ) {
            if (bmp != null) {
                drawImage(bmp.asImageBitmap(), dstOffset = IntOffset(dst.left.roundToInt(), dst.top.roundToInt()),
                    dstSize = IntSize(dst.width.roundToInt().coerceAtLeast(1), dst.height.roundToInt().coerceAtLeast(1)),
                    filterQuality = FilterQuality.High)
            }
            val src = hi; val tc = tiles
            if (src != null && tc != null && o > 0.98f) {
                tc.version.intValue                                   // redraw when a tile lands
                val k = dst.width / src.w                              // screen px per source px
                val basePx = (bmp?.width ?: 0) / dst.width              // base layer px per screen px
                if (basePx < 1.1f) {                                   // the base is getting soft: stream detail
                    var level = 1
                    while (level * 2 <= 1f / k) level *= 2
                    val span = src.tile * level
                    val vx0 = max(0f, (0f - dst.left) / k); val vy0 = max(0f, (0f - dst.top) / k)
                    val vx1 = min(src.w.toFloat(), (size.width - dst.left) / k); val vy1 = min(src.h.toFloat(), (size.height - dst.top) / k)
                    if (vx1 > vx0 && vy1 > vy0) {
                        for (ty in (vy0 / span).toInt()..min(tc.rows(level) - 1, (vy1 / span).toInt())) {
                            for (tx in (vx0 / span).toInt()..min(tc.cols(level) - 1, (vx1 / span).toInt())) {
                                val b = tc.get(level, tx, ty) ?: continue        // until it lands, the base shows through
                                val x0 = tx * span; val y0 = ty * span
                                val w = min(span, src.w - x0); val h = min(span, src.h - y0)
                                val l = dst.left + x0 * k; val t = dst.top + y0 * k
                                drawImage(b.asImageBitmap(),
                                    dstOffset = IntOffset(l.roundToInt(), t.roundToInt()),
                                    dstSize = IntSize((dst.left + (x0 + w) * k).roundToInt() - l.roundToInt(), (dst.top + (y0 + h) * k).roundToInt() - t.roundToInt()),
                                    filterQuality = FilterQuality.High)
                            }
                        }
                    }
                }
            }
        }

        // ---- chrome: close, the museum label and the heart, the detail tour
        val ca = chromeA.value * o
        if (ca > 0.01f) {
            Box(
                Modifier.align(Alignment.TopEnd).windowInsetsPadding(WindowInsets.statusBars).padding(12.dp).size(44.dp)
                    .graphicsLayer { alpha = ca }.clip(CircleShape).background(Color(0x33FFFFFF))
                    .clickable(remember { MutableInteractionSource() }, null) { closing = true },
                contentAlignment = Alignment.Center,
            ) { BasicText("✕", style = TextStyle(color = Color.White, fontSize = 18.sp)) }

            Column(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .graphicsLayer { alpha = ca }
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC000000))))
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .padding(start = 22.dp, end = 14.dp, top = 40.dp, bottom = 22.dp),
            ) {
                if (tour && details.isNotEmpty()) {
                    val label = if (tourAt < 0) "Details" else "Detail ${tourAt + 1} of ${details.size}"
                    Box(
                        Modifier.clip(RoundedCornerShape(50)).background(Color(0x33FFFFFF))
                            .clickable(remember { MutableInteractionSource() }, null) {
                                lastTouch = SystemClock.uptimeMillis()
                                val next = tourAt + 1
                                if (next >= details.size) { tourAt = -1; goTo(1f, fit.center) }
                                else {
                                    tourAt = next
                                    val p = details[next]
                                    val s2 = min(3.2f, maxScale)
                                    goTo(s2, Offset(W / 2f, H / 2f) - Offset((p.x - 0.5f) * fit.width, (p.y - 0.5f) * fit.height) * s2)
                                }
                            }
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                    ) { BasicText(label, style = TextStyle(color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)) }
                    Spacer(Modifier.size(14.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        BasicText(art.title, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            style = TextStyle(color = Color(0xFFF3EFE8), fontFamily = titleFont, fontStyle = FontStyle.Italic, fontSize = 20.sp, lineHeight = 25.sp))
                        Spacer(Modifier.size(3.dp))
                        BasicText(art.artist, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = TextStyle(color = Color(0xD9FFFFFF), fontSize = 14.sp))
                        val line3 = listOfNotNull(art.year, art.museum).joinToString(" · ")
                        if (line3.isNotBlank()) BasicText(line3, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = TextStyle(color = Color(0x99FFFFFF), fontSize = 12.sp))
                    }
                    if (!art.isUserProvided) Box(
                        Modifier.size(48.dp).clip(CircleShape)
                            .clickable(remember { MutableInteractionSource() }, null) { lastTouch = SystemClock.uptimeMillis(); onFavourite(!favourite) },
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(if (favourite) "♥" else "♡",
                            style = TextStyle(color = if (favourite) Color(0xFFFF6B6B) else Color.White, fontSize = 26.sp))
                    }
                }
            }
        }
    }
}

private fun Offset.isSpecified() = !x.isNaN() && !y.isNaN()

/**
 * The most detailed parts of a painting (normalised 0..1 points), for the detail tour: edge energy on a small
 * grid, the top [n] cells kept apart from each other, in reading order.
 */
internal fun findDetails(b: Bitmap, n: Int): List<Offset> {
    val sw = 96; val sh = (96f * b.height / b.width).roundToInt().coerceIn(24, 240)
    val sm = Bitmap.createScaledBitmap(b, sw, sh, true)
    val px = IntArray(sw * sh); sm.getPixels(px, 0, sw, 0, 0, sw, sh)
    if (sm !== b) sm.recycle()
    val lum = FloatArray(px.size) { i -> val c = px[i]; ((c shr 16 and 255) * 0.3f + (c shr 8 and 255) * 0.59f + (c and 255) * 0.11f) }
    val gx = 6; val gy = max(4, (6f * sh / sw).roundToInt())
    val energy = Array(gy) { FloatArray(gx) }
    for (y in 1 until sh - 1) for (x in 1 until sw - 1) {
        val i = y * sw + x
        val g = abs(lum[i + 1] - lum[i - 1]) + abs(lum[i + sw] - lum[i - sw])
        energy[min(gy - 1, y * gy / sh)][min(gx - 1, x * gx / sw)] += g
    }
    val cells = ArrayList<Triple<Int, Int, Float>>()
    for (y in 0 until gy) for (x in 0 until gx) {
        // Keep away from the very edge (frames, signatures in corners are fine but rarely the best detail).
        val edge = if (x == 0 || y == 0 || x == gx - 1 || y == gy - 1) 0.8f else 1f
        cells += Triple(x, y, energy[y][x] * edge)
    }
    cells.sortByDescending { it.third }
    val picked = ArrayList<Offset>()
    for ((x, y, _) in cells) {
        val p = Offset((x + 0.5f) / gx, (y + 0.5f) / gy)
        if (picked.all { q -> sqrt((q.x - p.x) * (q.x - p.x) + (q.y - p.y) * (q.y - p.y)) > 0.3f }) picked += p
        if (picked.size == n) break
    }
    return picked.sortedWith(compareBy({ (it.y * 3).toInt() }, { it.x }))
}
