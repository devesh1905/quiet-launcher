package app.quiet.launcher.feature.lock.water

import android.os.SystemClock
import app.quiet.launcher.feature.art.zoom.ArtZoomViewer
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asAndroidColorFilter
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import app.quiet.launcher.container
import app.quiet.launcher.core.data.NowPlayingRepository
import app.quiet.launcher.core.model.NowPlaying
import app.quiet.launcher.core.model.Track
import app.quiet.launcher.core.platform.Format
import app.quiet.launcher.designsystem.Feel
import app.quiet.launcher.designsystem.Haptics
import app.quiet.launcher.designsystem.MuseumLabel
import app.quiet.launcher.designsystem.Q
import app.quiet.launcher.designsystem.QType
import app.quiet.launcher.designsystem.QuietTheme
import app.quiet.launcher.designsystem.rememberHaptics
import app.quiet.launcher.feature.lock.LockClock
import app.quiet.launcher.feature.lock.LockContext
import app.quiet.launcher.feature.lock.PaintingTint
import app.quiet.launcher.feature.lock.charge.LocalCharge
import app.quiet.launcher.feature.lock.charge.rememberPaintingSwatches
import app.quiet.launcher.feature.lock.readSensorSpot
import app.quiet.launcher.feature.lock.rememberFileBitmap
import app.quiet.launcher.feature.underwater.HANG_LEAN
import app.quiet.launcher.feature.underwater.WaterTextShadow
import app.quiet.launcher.feature.underwater.engine.LocalWater
import app.quiet.launcher.feature.underwater.engine.WaterEngine
import app.quiet.launcher.feature.underwater.engine.WaterHost
import app.quiet.launcher.feature.underwater.engine.rememberWaterHost
import app.quiet.launcher.feature.underwater.engine.waterWorld
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * The live lock screen's handle on the Water theme, for [app.quiet.launcher.feature.lock.LockRoot]:
 * its gestures stay where they are and only report here (the unlock drag, the fingerprint touch,
 * the two-finger show-off). Null-safe: with no Water scene on screen every call does nothing.
 */
class WaterLockControl {
    internal var driver: WaterLockDriver? = null

    fun unlockDrag(lift: Float, h: Float, x: Float, dy: Float) { driver?.unlockDrag(lift, h, x, dy) }
    fun unlockEnd() { driver?.unlockEnd() }
    fun sensorPress(down: Boolean) { driver?.sensorPress(down) }
    fun unlocked() { driver?.unlocked() }
    /** The two-finger hold: Flood's plug-in moment without a charger. True when it started. */
    fun showOff(): Boolean = driver?.showOff() == true

    /** The painting close-up is showing: the lock's own gestures (unlock drag, long presses, Flood) stand down. */
    var zoomOpen by mutableStateOf(false)
    /** Where the framed painting hangs (lock coordinates), for the two-finger pinch that opens the close-up. */
    internal var artRect: Rect? = null
    internal var zoomAllowed = false

    /** Two fingers come down on the painting: open the close-up. True when it opened. */
    fun pinchOnArt(points: List<Offset>, slack: Float): Boolean {
        val r = artRect ?: return false
        if (!zoomAllowed || zoomOpen || points.size < 2 || !points.all { r.inflate(slack).contains(it) }) return false
        zoomOpen = true
        return true
    }
}

private val Ink = Color(0xFFEDEBE6)

/** dp kept between the gallery's bottom (with a song) and the sensor's top: the docked drop clears the ring by >= 96 dp. */
private const val MUSIC_CLEAR = 92f

/**
 * The Water lock theme (Quiet Underwater): a flooded gallery, the same room as the underwater Home.
 * Today's painting hangs in its walnut frame on a dark wall tinted by it, under a brass picture light,
 * with its museum label; the clock and date above. The water is the battery level, linearly (0% at
 * the bottom of the screen, 100% half way up the canvas): it rises up the wall and, high, over the
 * bottom of the frame, bending what is under it. A light sheen crosses the glass when the lock
 * appears, when the painting changes, when it is touched, and faintly every 6-7.6 s.
 *
 * A song hangs its cover as a second, smaller print under the painting's right side (it rises out of
 * the water when the music starts and sinks when it stops; a sideways fling on it changes the song),
 * with its own label; tap either for the full player. The play orb is a glass drop resting on the
 * waterline at the song's progress: tap it to play or pause, drag it along the line to seek.
 * [control] is the live lock's handle (null in the gallery of styles).
 */
@Composable
fun WaterLockScene(
    ctx: LockContext,
    control: WaterLockControl?,
    np: NowPlaying?,
    repo: NowPlayingRepository,
    onArtLongPress: (() -> Unit)? = null,
    onMusicLongPress: () -> Unit = {},
    onOpenPlayer: () -> Unit = {},
) {
    val context = LocalContext.current
    val container = context.container
    val battery by container.device.battery.collectAsStateWithLifecycle()
    val swatches = rememberPaintingSwatches(ctx.art?.imagePath)
    val host = rememberWaterHost()
    val driver = remember(host) { WaterLockDriver(host) }
    val reduced = Q.reducedMotion
    val still = reduced || !ctx.animate
    val resumed = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.RESUMED)
    val scope = rememberCoroutineScope()

    // The cover shapes the room while a song plays (CoverLight.kt): a gentle grade on the canvas, its
    // colours in the picture light and the caustics, its light around the print. In over ~1 s; out
    // when the music stops or has rested paused for about 3 minutes (timed from the pause, so a later
    // wake still knows).
    var pausedLong by remember { mutableStateOf(false) }
    LaunchedEffect(np?.isPlaying, np?.track?.id) {
        val n = np
        if (n == null || n.isPlaying) { pausedLong = false; return@LaunchedEffect }
        val left = 180_000L - (SystemClock.elapsedRealtime() - n.positionUpdatedAt)
        if (left > 0) { pausedLong = false; delay(left) }
        pausedLong = true
    }
    val coverOn = np != null && !pausedLong
    val coverFx by animateFloatAsState(
        if (coverOn) 1f else 0f,
        tween(if (reduced) 0 else if (coverOn) 1000 else 1400, easing = FastOutSlowInEasing),
        label = "coverFx",
    )
    val coverPalHeld = remember { mutableStateOf<IntArray?>(null) }
    np?.palette?.let { coverPalHeld.value = it }
    val coverPal = rememberBlendedPalette(coverPalHeld.value)
    val waterOn = container.settings.settings.collectAsStateWithLifecycle().value.lockWater
    // The waterline glows only while charging; otherwise it is a faint line, not a bright rule across the art.
    host.menScale = if (battery.charging) 1f else 0.3f
    WaterEngine(host, battery.level, battery.charging, causticPalette(swatches, coverPal, coverFx), reduced = still, visible = true, on = waterOn)

    DisposableEffect(control, driver) {
        control?.driver = driver
        onDispose { if (control?.driver === driver) control.driver = null; driver.release() }
    }
    SideEffect {
        driver.showingMusic = np != null
        driver.playing = np?.isPlaying == true && resumed
        driver.kick()
    }

    // Charging: the plug-in moment when it happens in front of us; already charging, a settled inflow.
    var seenCharging by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(battery.charging, control) {
        val prev = seenCharging
        seenCharging = battery.charging
        if (control == null) return@LaunchedEffect
        if (battery.charging) driver.plugIn(jet = prev == false) else if (prev == true) driver.unplug()
    }
    // A faint drizzle for a few seconds after wake, then it settles still.
    LaunchedEffect(resumed, still) { if (resumed && !still && control != null) driver.wakeDrizzle() }

    LaunchedEffect(driver, resumed) {
        if (!resumed) return@LaunchedEffect
        var last = 0L
        while (true) {
            if (!driver.wantsFrames(SystemClock.uptimeMillis())) { last = 0L; driver.wakeCh.receive(); continue }
            withFrameNanos { t ->
                val dt = if (last == 0L) 1f / 60f else ((t - last) / 1e9f).coerceIn(0.001f, 0.05f)
                last = t
                driver.frame(dt)
            }
        }
    }

    // Near-white, only warmed by the painting.
    val clockTint = Color(PaintingTint.mix(Ink.toArgb(), swatches?.getOrNull(3) ?: 0xFFBFE3EC.toInt(), 0.18f))
    val tint by androidx.compose.animation.animateColorAsState(clockTint, tween(if (reduced) 0 else 900), label = "waterTint")

    // The painting, decoded once; its aspect sizes the frame (the last one is kept while a new one decodes).
    val bmp = rememberFileBitmap(ctx.art?.imagePath, maxSide = 1400)
    val aspectHeld = remember { floatArrayOf(0.8f) }
    if (bmp != null && bmp.height > 0) aspectHeld[0] = (bmp.width.toFloat() / bmp.height).coerceIn(0.4f, 2.6f)
    val aspect = aspectHeld[0]
    // Room under the painting for the cover print while a song shows.
    val musicT by animateFloatAsState(if (np != null) 1f else 0f, tween(if (reduced) 0 else 800, easing = FastOutSlowInEasing), label = "musicRoom")
    val sheen = rememberSheen(active = resumed && ctx.animate && !reduced, key = Unit)
    val sheenColor = swatches?.getOrNull(3)?.let { Color(PaintingTint.sheen(it)) } ?: Color.White
    val lamp = lampTint(coverPal, coverFx)
    val grade = remember(coverPal, coverFx) { gradeFilter(coverPal, coverFx)?.asAndroidColorFilter() }

    QuietTheme(dark = true, reducedMotion = reduced) {
        CompositionLocalProvider(LocalWater provides host) {
            BoxWithConstraints(
                Modifier
                    .fillMaxSize()
                    .waterWorld(host)
                    .background(Color.Black)
                    .pointerInput(driver) {
                        // Read only: a touch keeps the inflow awake. Never consumed.
                        awaitPointerEventScope {
                            while (true) {
                                val e = awaitPointerEvent(PointerEventPass.Initial)
                                if (e.changes.any { it.pressed }) driver.touched()
                            }
                        }
                    }
            ) {
                val density = LocalDensity.current
                val dp = density.density
                val wPx = constraints.maxWidth.toFloat()
                val hPx = constraints.maxHeight.toFloat().coerceAtLeast(1f)
                val topInset = WindowInsets.systemBars.getTop(density).toFloat()
                var clockH by remember { mutableIntStateOf(0) }
                val clockTop = topInset + 22f * dp
                val clockBottom = clockTop + if (clockH > 0) clockH.toFloat() else with(density) { (ctx.face.clockSp * 1.22f).sp.toPx() } + 46f * dp
                val sensorTop = hPx - with(density) { ctx.bottomReserve.toPx() } + 16f * dp
                // Without music the lock's unlock hint sits 64 dp over the sensor (about 32 dp tall): the wall,
                // the label band and the label's lean (~8 dp) all end above it.
                val hintTop = sensorTop - 66f * dp
                val hintBottom = sensorTop - 28f * dp
                // With a song, the gallery ends [MUSIC_CLEAR] over the sensor, so the play drop docked
                // under the song's label keeps >= 96 dp of air above the fingerprint ring.
                val spots = galleryLayout(wPx, clockBottom, sensorTop - (86f + (MUSIC_CLEAR - 86f) * musicT) * dp, aspect, musicT, dp)
                val spotsNow by rememberUpdatedState(spots)
                // The water: linear in the battery level, from the bottom of the screen (0%) to half way
                // up the canvas (100%), so 30-80% stands between the label and the lower part of the frame.
                val fullTop = (spots.fullY / hPx).coerceIn(0.05f, 0.95f)
                SideEffect {
                    if (abs(host.fullTop - fullTop) > 0.0004f || host.emptyBottom != 1f) {
                        host.fullTop = fullTop; host.emptyBottom = 1f; host.wake()
                    }
                }
                val rest = hPx * (fullTop + (1f - fullTop) * (1f - battery.level.coerceIn(0f, 1f)))
                val restNow by rememberUpdatedState(rest)
                val shift = 13f * dp * HANG_LEAN

                // ---- the wall, the picture light, the framed painting
                GalleryWall(host, bmp, swatches, art = { spotsNow.art }, lamp = lamp, grade = grade, reduced = still, onHung = { sheen.play(strong = true) })

                // ---- the cover print's light on the wall, and the sheen on the painting's glass
                val print = rememberPrintHang(np, host, reduced = still, pic = { spotsNow.print }, rest = { restNow })
                CoverGlow(host, driver, coverPal, rect = { if (print.shown != null) spotsNow.print.translate(print.swing.value, 0f) else null }, amount = { coverFx * (1f - print.lift.value) })
                SheenLayer(host, sheen, art = { spotsNow.art }, color = sheenColor)

                // ---- the clock and date, above the frame
                Box(
                    Modifier.fillMaxWidth().offset { IntOffset(0, clockTop.roundToInt()) }
                        .graphicsLayer { alpha = if (clockH > 0) 1f else 0f },
                    contentAlignment = Alignment.TopCenter,
                ) {
                    LockClock(ctx, Modifier.onSizeChanged { clockH = it.height }, tint = tint, features = clockFeatures(ctx))
                }
                // Its reflection in the water, while the water is low enough to show it (under the
                // labels): mirrored about the surface, fading with depth; the ripples bend it. High
                // water, or a song (its drop rests on the line): none.
                val reflA = 1f - musicT
                if (waterOn && clockH > 0 && reflA > 0.01f && rest > spots.contentBottom + 16f * dp) {
                    val reflTop = rest + 5f * dp
                    val fade = 30f * dp
                    // It ends above the unlock hint (or, under the hint, above the sensor).
                    val room = when {
                        reflTop < hintTop -> hintTop - 4f * dp - reflTop
                        reflTop > hintBottom -> sensorTop - 8f * dp - reflTop
                        else -> 0f
                    }
                    if (room > 20f * dp) Box(
                        Modifier
                            .fillMaxWidth()
                            .offset { IntOffset(0, reflTop.roundToInt()) }
                            .graphicsLayer {
                                scaleY = -1f
                                alpha = 0.5f * reflA
                                transformOrigin = TransformOrigin(0.5f, 0.5f)
                                compositingStrategy = CompositingStrategy.Offscreen
                            }
                            .drawWithContent {
                                drawContent()
                                drawRect(
                                    Brush.verticalGradient(0f to Color.Transparent, 0.45f to Color.Black.copy(alpha = 0.3f), 1f to Color.Black),
                                    blendMode = BlendMode.DstIn,
                                )
                                // Flipped: content y maps to reflTop + (height - y); keep only what lies above the sensor.
                                val cut = size.height - room
                                if (cut > 0f) drawRect(
                                    Brush.verticalGradient(0f to Color.Transparent, 1f to Color.Black, startY = cut, endY = cut + fade),
                                    blendMode = BlendMode.DstIn,
                                )
                            },
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        CompositionLocalProvider(LocalCharge provides null) { LockClock(ctx, tint = tint, features = clockFeatures(ctx)) }
                    }
                }

                // ---- the painting's museum label, under the frame (it leans with the painting)
                val art = ctx.art
                // TalkBack: the painting (drawn on the wall) as one node over its place.
                if (art != null) Box(
                    Modifier
                        .offset { IntOffset(spots.art.left.roundToInt(), spots.art.top.roundToInt()) }
                        .width(with(density) { spots.art.width.toDp() })
                        .height(with(density) { spots.art.height.toDp() })
                        .semantics { contentDescription = "Painting: ${art.title} by ${art.artist}" },
                )
                if (art != null) Box(
                    Modifier
                        .offset { IntOffset(spots.labelLeft.roundToInt(), spots.labelTop.roundToInt()) }
                        .width(with(density) { spots.labelW.toDp() })
                        .graphicsLayer { host.parTick; translationX = host.parX * shift; translationY = host.parY * shift },
                ) {
                    GalleryLabel(ctx, art.title, art.artist, listOfNotNull(art.year, art.museum).joinToString(", ").ifBlank { null })
                }

                // ---- the print and its label
                val shown = print.shown?.let { s -> if (np?.track?.id == s.id) np.track else s }
                if (shown != null) {
                    val dim by animateFloatAsState(if (np?.isPlaying == false) 1f else 0f, tween(if (reduced) 0 else 600), label = "printDim")
                    CoverPrint(
                        shown, spots.print,
                        dx = { host.parTick; print.swing.value + host.parX * shift },
                        dy = { host.parY * shift + print.lift.value * print.sinkDist(spotsNow.print, restNow, dp) },
                        alpha = { 1f - 0.85f * smooth(print.lift.value) },
                        darken = { 0.45f * print.lift.value },
                        dim = dim,
                    )
                    Box(
                        Modifier
                            .offset { IntOffset((spots.songRight - spots.songW).roundToInt(), spots.songTop.roundToInt()) }
                            .width(with(density) { spots.songW.toDp() })
                            .graphicsLayer {
                                host.parTick
                                translationX = host.parX * shift + print.swing.value * 0.4f
                                translationY = host.parY * shift + print.lift.value * 40f * dp
                                alpha = 1f - smooth(print.lift.value * 1.6f)
                            },
                    ) {
                        GalleryLabel(ctx, shown.title, shown.artist, shown.album?.takeIf { it.isNotBlank() }, align = Alignment.End)
                    }
                }

                // ---- the play drop: docked under the song's label, on a line as wide as the label (it
                // never touches the painting, the print or a label); out on the water only when the
                // waterline is clear below all of them (by the drop's size and 16 dp), along the open
                // water and around the fingerprint drop. A level or layout change makes it glide across.
                val orbR = 26f * dp
                val track = remember { OrbTrack() }
                val fp = remember(wPx, hPx) { readSensorSpot(wPx.toInt(), hPx.toInt()) }
                val clearY = spots.songBottom + 2f * orbR + 16f * dp
                val waterFits = rest + orbR <= hPx - 6f * dp
                // Out on the water only when the line is well clear of the fingerprint drop (96 dp of air
                // between them); nearer the sensor it stays docked.
                val fpClear = fp.radius * 0.62f + orbR + 96f * dp
                val farFromFp = abs(rest - fp.cy) >= fpClear + (if (track.onWater) -8f else 8f) * dp
                track.onWater = waterOn && np != null && waterFits && farFromFp && (if (track.onWater) rest >= clearY - 8f * dp else rest >= clearY + 8f * dp)
                if (track.onWater) {
                    track.y = rest
                    track.l = 40f * dp; track.r = wPx - 40f * dp
                    val fr = fp.radius * 0.62f
                    if (abs(rest - fp.cy) < fr + orbR + 8f * dp) { track.gapL = fp.cx - fr - orbR - 12f * dp; track.gapR = fp.cx + fr + orbR + 12f * dp }
                    else { track.gapL = Float.NaN; track.gapR = Float.NaN }
                } else {
                    track.y = spots.dockY
                    track.l = spots.dockL + 4f * dp; track.r = spots.dockR - 4f * dp
                    track.gapL = Float.NaN; track.gapR = Float.NaN
                }
                val onWaterT by animateFloatAsState(if (track.onWater) 1f else 0f, tween(if (reduced) 0 else 500), label = "orbOnWater")
                val seek = remember { SeekModel() }
                seek.np = np
                SideEffect { driver.orbR = orbR }
                LaunchedEffect(driver, np != null) {
                    if (np != null) driver.orbHome = { Offset(track.xAt(seek.fraction()), track.y) }
                    else { driver.orbHome = null; driver.releaseOrb() }
                }
                LaunchedEffect(np?.track?.id, np?.positionUpdatedAt, np?.isPlaying, track.onWater, track.y, track.l, track.r) { driver.nudge() }
                if (musicT > 0.001f) OrbOnLine(np, host, driver, track, onWaterT = { onWaterT }, alpha = musicT, seek = seek)
                // TalkBack: the drop's line as one button (touches pass through: semantics only).
                val npA = np
                if (npA != null && control != null) Box(
                    Modifier
                        .offset { IntOffset(track.l.roundToInt(), (track.y - orbR).roundToInt()) }
                        .width(with(density) { (track.r - track.l).coerceAtLeast(1f).toDp() })
                        .height(with(density) { (2f * orbR).toDp() })
                        .semantics {
                            role = Role.Button
                            contentDescription = if (npA.isPlaying) "Pause ${npA.track.title}" else "Play ${npA.track.title}"
                            onClick(label = if (npA.isPlaying) "Pause" else "Play") { repo.playPause(); true }
                            customActions = listOf(
                                CustomAccessibilityAction(if (npA.isPlaying) "Pause" else "Play") { repo.playPause(); true },
                                CustomAccessibilityAction("Next song") { repo.next(); true },
                                CustomAccessibilityAction("Previous song") { repo.previous(); true },
                            )
                        },
                )

                // ---- touches: the orb, the print and its label, the painting
                if (control != null) GalleryTouch(
                    driver = driver, host = host, scope = scope, spots = { spotsNow }, sheen = sheen, print = print,
                    music = { seek.np }, repo = repo, track = track, seek = seek,
                    onArtLongPress = onArtLongPress, onMusicLongPress = onMusicLongPress, onOpenPlayer = onOpenPlayer,
                    onArtDoubleTap = if (art != null) ({ control.zoomOpen = true }) else null,
                    labelRect = { Rect(spotsNow.labelLeft, spotsNow.labelTop, spotsNow.labelLeft + spotsNow.labelW, spotsNow.labelTop + 56f * dp) },
                    songRect = { Rect(spotsNow.songRight - spotsNow.songW, spotsNow.songTop - 4f * dp, spotsNow.songRight, spotsNow.songTop + 56f * dp) },
                )
                if (control != null) SensorDrop(driver)

                // ---- the close-up: double tap or pinch the painting
                SideEffect { control?.artRect = spotsNow.art; control?.zoomAllowed = art != null }
                if (control != null && control.zoomOpen && art != null) {
                    val st by container.settings.settings.collectAsStateWithLifecycle()
                    val favs by container.art.favourites.collectAsStateWithLifecycle()
                    ArtZoomViewer(
                        art = art,
                        from = spots.art.translate(host.parX * shift, host.parY * shift),
                        titleFont = ctx.face.label,
                        favourite = favs.any { it.id == art.id },
                        tilt = st.artZoomTilt, tour = st.artZoomTour,
                        onFavourite = { f -> scope.launch { container.art.setFavourite(art.id, f) } },
                        onClose = { control.zoomOpen = false },
                    )
                }
            }
        }
    }
}

// ------------------------------------------------------------------------------ labels

/**
 * The clock's figures. Bodoni Moda's default "4" is all hairline (diagonal and bar) and at the lock's
 * size "14" reads as "11"; its ss03 "4" has a weighted diagonal. ss03 only applies before tnum's
 * lookup has swapped in the tabular "4", so Bodoni's time is set in proportional lining figures.
 */
private fun clockFeatures(ctx: LockContext): String = if (ctx.face.name == "Bodoni Moda") "lnum, ss03" else "lnum, tnum"


/** A museum label on the wall: the title in italic (the lock face's serif), then the artist, then the rest. */
@Composable
private fun GalleryLabel(ctx: LockContext, title: String, line2: String, line3: String?, align: Alignment.Horizontal = Alignment.Start) {
    val c = Q.colors
    val ta = if (align == Alignment.End) TextAlign.End else TextAlign.Start
    MuseumLabel(
        title = title, line2 = line2, line3 = line3, modifier = Modifier.fillMaxWidth(),
        titleStyle = TextStyle(fontFamily = ctx.face.label, fontStyle = FontStyle.Italic, fontSize = 16.sp, lineHeight = 20.sp, shadow = WaterTextShadow, textAlign = ta),
        line2Style = QType.secondary(12.5.sp).copy(shadow = WaterTextShadow, textAlign = ta),
        line3Style = QType.small(11.sp).copy(shadow = WaterTextShadow, textAlign = ta),
        ink = c.ink.copy(alpha = 0.92f), muted = c.muted,
        gap = 2.dp, titleLines = 1, align = align,
    )
}

// ------------------------------------------------------------------------------ the print's moves

/**
 * The cover print's state: which song hangs ([shown]), how far it has sunk ([lift]: 0 hung .. 1 under
 * the water) and its sideways ride ([swing], px, the fling). It rises out of the water when a song
 * starts (or after a song change) and sinks when the music stops; when the lock comes up with a song
 * already playing, it is simply there.
 */
@Stable
internal class PrintHang {
    var shown by mutableStateOf<Track?>(null)
    val lift = Animatable(1f)
    val swing = Animatable(0f)
    var flingAt by mutableLongStateOf(0L)

    /** From the hung place down to fully under the water (px). */
    fun sinkDist(pic: Rect, rest: Float, dp: Float): Float = max(rest - pic.top, 0f) + pic.height + 34f * dp
}

@Composable
private fun rememberPrintHang(np: NowPlaying?, host: WaterHost, reduced: Boolean, pic: () -> Rect, rest: () -> Float): PrintHang {
    val ph = remember { PrintHang() }
    val first = remember { booleanArrayOf(true) }
    val dp = LocalDensity.current.density
    val npNow by rememberUpdatedState(np)
    suspend fun rise() {
        var crossed = false
        ph.lift.animateTo(0f, tween(1000, easing = LinearOutSlowInEasing)) {
            val p = pic()
            val top = p.top + value * ph.sinkDist(p, rest(), dp)
            if (!crossed && top < rest()) {
                crossed = true
                // It breaks the surface: a ring, a splash and a plunk.
                val x = p.center.x
                host.ring(x, host.waterY(x), 0.75f)
                host.ripple(x, host.waterY(x) + 10f * dp, 1f)
                host.feel(Feel.Plunk)
            }
        }
    }
    LaunchedEffect(np?.track?.id) {
        val t = np?.track
        val wasFirst = first[0]
        first[0] = false
        if (t == null) {
            if (ph.shown != null) {
                if (!reduced) {
                    val p = pic()
                    host.ring(p.center.x, host.waterY(p.center.x), 0.5f)
                    ph.lift.animateTo(1f, tween(900, easing = FastOutLinearInEasing))
                }
                ph.shown = null
            }
            return@LaunchedEffect
        }
        val cur = ph.shown
        if (cur?.id == t.id) {
            if (ph.lift.value > 0.001f) { ph.swing.snapTo(0f); if (reduced) ph.lift.snapTo(0f) else rise() }
            return@LaunchedEffect
        }
        if (cur == null && (wasFirst || reduced)) { ph.shown = t; ph.lift.snapTo(0f); ph.swing.snapTo(0f); return@LaunchedEffect }
        // A new song: the old print sinks (if a fling has not sunk it already), the new one rises.
        if (cur != null && ph.lift.value < 0.999f && !reduced) ph.lift.animateTo(1f, tween(420, easing = FastOutLinearInEasing))
        ph.shown = t
        ph.swing.snapTo(0f)
        if (reduced) ph.lift.snapTo(0f) else rise()
    }
    // A fling that did not change the song (the player ignored it): the print comes back up.
    LaunchedEffect(ph.flingAt) {
        if (ph.flingAt == 0L) return@LaunchedEffect
        delay(1800)
        if (ph.shown != null && ph.shown?.id == npNow?.track?.id && ph.lift.value > 0.9f) { ph.swing.snapTo(0f); rise() }
    }
    return ph
}

// ------------------------------------------------------------------------------ the orb and the thread

/**
 * The drop's track (world px): the dock line under the song's label, or the open water ([onWater]),
 * with a gap around the fingerprint drop when the water stands at its height. Song progress 0..1 maps
 * onto its length (the gap skipped).
 */
internal class OrbTrack {
    var onWater = false
    var y = 0f
    var l = 0f
    var r = 0f
    var gapL = Float.NaN
    var gapR = Float.NaN
    private val gap: Float get() = if (gapL.isNaN()) 0f else gapR - gapL
    private val len: Float get() = (r - l - gap).coerceAtLeast(1f)

    fun xAt(f: Float): Float {
        var x = l + len * f.coerceIn(0f, 1f)
        if (!gapL.isNaN() && x > gapL) x += gap
        return x
    }

    fun clamp(x: Float): Float {
        var c = x.coerceIn(l, r)
        if (!gapL.isNaN() && c > gapL && c < gapR) c = if (c - gapL < gapR - c) gapL else gapR
        return c
    }

    fun fAt(x: Float): Float {
        val c = clamp(x)
        val d = c - l - if (!gapL.isNaN() && c >= gapR) gap else 0f
        return (d / len).coerceIn(0f, 1f)
    }
}

/** Where the song is: live, or held at a seek until the player catches up (or 2 s). */
internal class SeekModel {
    var np: NowPlaying? = null
    private var heldPos = -1L
    private var heldAt = 0L
    /** While dragging: the position under the finger (ms), for the time shown over the drop. */
    var dragMs by mutableLongStateOf(-1L)

    fun hold(pos: Long) { heldPos = pos; heldAt = SystemClock.elapsedRealtime() }

    fun position(): Long {
        val n = np ?: return 0L
        val now = SystemClock.elapsedRealtime()
        if (heldPos >= 0L) {
            if (n.positionUpdatedAt >= heldAt || now - heldAt > 2000L) heldPos = -1L
            else return heldPos + if (n.isPlaying) now - heldAt else 0L
        }
        return n.positionAt(now)
    }

    fun fraction(): Float {
        val d = np?.track?.durationMs ?: return 0f
        if (d <= 0L) return 0f
        return (position() / d.toFloat()).coerceIn(0f, 1f)
    }
}

/**
 * The thread along the waterline (the song's length; the played part brighter) and the play / pause
 * glyph under the drop (the lens magnifies it). Drawn in the water, so the waves bend both. While a
 * seek drag runs, the time under the finger shows over the drop.
 */
@Composable
private fun OrbOnLine(np: NowPlaying?, host: WaterHost, driver: WaterLockDriver, track: OrbTrack, onWaterT: () -> Float, alpha: Float, seek: SeekModel) {
    val density = LocalDensity.current
    val paused by animateFloatAsState(if (np?.isPlaying != false) 0f else 1f, if (Q.reducedMotion) tween(0) else tween(260), label = "glyph")
    val path = remember { Path() }
    val tri = remember { Path() }
    Canvas(Modifier.fillMaxSize().graphicsLayer { this.alpha = alpha }) {
        host.tick
        if (!driver.orbOn) return@Canvas
        val ox = driver.orbX
        val oy = driver.orbY
        // No water, so no glass shader: draw the drop as a quiet disc so the controls still read.
        if (host.off) {
            drawCircle(Ink.copy(alpha = 0.10f), driver.orbR, Offset(ox, oy))
            drawCircle(Ink.copy(alpha = 0.35f), driver.orbR, Offset(ox, oy), style = Stroke(1.dp.toPx()))
        }
        // The line: straight under the song's label at the dock; on the water a thread just under the
        // surface, broken around the fingerprint drop. The played part is brighter. Cross-faded as the
        // drop glides between them.
        val t = onWaterT()
        path.rewind()
        val step = 8.dp.toPx()
        var x = track.l
        var pen = false
        while (true) {
            val inGap = !track.gapL.isNaN() && x > track.gapL && x < track.gapR
            if (inGap) pen = false
            else {
                val y = if (track.onWater) host.waterY(x) + 1.5.dp.toPx() else track.y
                if (!pen) { path.moveTo(x, y); pen = true } else path.lineTo(x, y)
            }
            if (x >= track.r) break
            x = if (inGap) track.gapR else min(x + step, track.r).let { if (!track.gapL.isNaN() && x < track.gapL && it > track.gapL) track.gapL else it }
        }
        val a = if (track.onWater) t else 1f - t
        if (a > 0.01f) {
            drawPath(path, Ink.copy(alpha = 0.18f * a), style = Stroke(1.dp.toPx(), cap = StrokeCap.Round))
            clipRect(right = ox) { drawPath(path, Ink.copy(alpha = 0.55f * a), style = Stroke(1.4.dp.toPx(), cap = StrokeCap.Round)) }
        }
        // The glyph under the glass: two bars while playing, a triangle while paused.
        val u = 3.4.dp.toPx()
        val bars = 1f - paused
        if (bars > 0.01f) {
            val a = Ink.copy(alpha = 0.9f * bars)
            drawLine(a, Offset(ox - u * 0.9f, oy - u * 1.5f), Offset(ox - u * 0.9f, oy + u * 1.5f), u * 0.8f, StrokeCap.Round)
            drawLine(a, Offset(ox + u * 0.9f, oy - u * 1.5f), Offset(ox + u * 0.9f, oy + u * 1.5f), u * 0.8f, StrokeCap.Round)
        }
        if (paused > 0.01f) {
            tri.rewind()
            tri.moveTo(ox - u * 1.0f, oy - u * 1.6f); tri.lineTo(ox + u * 1.7f, oy); tri.lineTo(ox - u * 1.0f, oy + u * 1.6f); tri.close()
            drawPath(tri, Ink.copy(alpha = 0.9f * paused))
        }
    }
    // The time under the finger while seeking.
    val ms = seek.dragMs
    if (ms >= 0L) {
        val w = with(density) { 80.dp.toPx() }
        BasicText(
            Format.mmss(ms),
            style = QType.secondary(13.sp).copy(color = Ink, shadow = WaterTextShadow, textAlign = TextAlign.Center),
            modifier = Modifier
                .offset { host.tick; IntOffset((driver.orbX - w / 2f).roundToInt(), (driver.orbY - driver.orbR - 30.dp.toPx()).roundToInt()) }
                .width(with(density) { w.toDp() }),
        )
    }
}

// ------------------------------------------------------------------------------ touches

/**
 * One router for the gallery's own touches (overlapping siblings would steal each other's): the drop
 * (tap: play / pause; drag along the line: seek), the print (tap: the player; long press: the music
 * menu; a sideways fling: another song) and its label, the painting and its label (long press: the
 * painting menu). Any touch on the painting or the frame sends the sheen across it. Everything else
 * passes through to the lock's own gestures (unlock, the styles).
 */
@Composable
private fun GalleryTouch(
    driver: WaterLockDriver, host: WaterHost, scope: CoroutineScope, spots: () -> GallerySpots, sheen: Sheen, print: PrintHang,
    music: () -> NowPlaying?, repo: NowPlayingRepository, track: OrbTrack, seek: SeekModel,
    onArtLongPress: (() -> Unit)?, onMusicLongPress: () -> Unit, onOpenPlayer: () -> Unit,
    labelRect: () -> Rect, songRect: () -> Rect,
    onArtDoubleTap: (() -> Unit)? = null,
) {
    val artDouble by rememberUpdatedState(onArtDoubleTap)
    val lastArtTap = remember { longArrayOf(0L) }
    val haptics = rememberHaptics()
    val artPress by rememberUpdatedState(onArtLongPress)
    val musicPress by rememberUpdatedState(onMusicLongPress)
    val openPlayer by rememberUpdatedState(onOpenPlayer)
    val repoNow by rememberUpdatedState(repo)
    Box(
        Modifier.fillMaxSize().pointerInput(driver) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val p = down.position
                val sp = spots()
                if (sp.frame.contains(p)) sheen.touch()
                val n = music()
                val hung = n != null && print.shown != null && print.lift.value < 0.5f
                val orbHit = n != null && driver.orbOn && (p - Offset(driver.orbX, driver.orbY)).getDistance() < driver.orbR * 1.6f
                val onPrint = hung && sp.print.translate(print.swing.value, 0f).inflate(10.dp.toPx()).contains(p)
                val onSong = hung && songRect().contains(p)
                when {
                    orbHit && n != null -> {
                        down.consume()
                        val start = awaitHorizontalTouchSlopOrCancellation(down.id) { ch, _ -> ch.consume() }
                        if (start == null) {
                            val up = currentEvent.changes.firstOrNull { it.id == down.id }
                            if (up != null && !up.pressed && !up.isConsumed && up.uptimeMillis - down.uptimeMillis < 450) {
                                repoNow.playPause(); driver.orbTap()
                            }
                            return@awaitEachGesture
                        }
                        val dur = n.track.durationMs
                        if (dur <= 0L) return@awaitEachGesture
                        haptics.play(Feel.Tick)
                        val x0 = driver.orbX - down.position.x
                        val tracker = VelocityTracker()
                        fun at(px: Float) = track.clamp(px + x0)
                        fun msAt(x: Float) = (track.fAt(x) * dur).toLong()
                        driver.seekTo(at(start.position.x)); seek.dragMs = msAt(driver.seekX)
                        tracker.addPosition(start.uptimeMillis, start.position)
                        horizontalDrag(start.id) { ch ->
                            tracker.addPosition(ch.uptimeMillis, ch.position)
                            driver.seekTo(at(ch.position.x)); seek.dragMs = msAt(driver.seekX)
                            ch.consume()
                        }
                        val target = msAt(driver.seekX).coerceIn(0L, dur)
                        seek.hold(target)
                        repoNow.seekTo(target)
                        driver.seekTo(Float.NaN, tracker.calculateVelocity().x)
                        seek.dragMs = -1L
                        haptics.play(Feel.Click)
                    }
                    onPrint || onSong -> {
                        when (val r = pressOrSwipe(down, sideways = onPrint)) {
                            Press.Hold -> musicPress()
                            Press.Tap -> openPlayer()
                            is Press.Swipe -> swingPrint(r.start, down, print, host, scope, haptics, repoNow)
                            null -> {}
                        }
                    }
                    (artPress != null || artDouble != null) && (sp.frame.contains(p) || labelRect().contains(p)) -> {
                        when (pressOrSwipe(down, sideways = false)) {
                            Press.Hold -> artPress?.invoke()
                            Press.Tap -> if (sp.frame.contains(p)) {
                                val t = SystemClock.uptimeMillis()
                                if (t - lastArtTap[0] < 320L) { lastArtTap[0] = 0L; haptics.play(Feel.Tick); artDouble?.invoke() } else lastArtTap[0] = t
                            }
                            else -> {}
                        }
                    }
                }
            }
        }
    )
}

private sealed class Press {
    object Tap : Press()
    object Hold : Press()
    class Swipe(val start: PointerInputChange) : Press()
}

/**
 * Waits out a press that stays put: [Press.Hold] after the long-press timeout, [Press.Tap] on a quick
 * release, [Press.Swipe] once it moves sideways past the slop (only when [sideways]); null when it
 * moves otherwise (the lock's unlock drag takes it) or is taken. Never consumes the down, so the lock's
 * own long press still sees the gesture (and stands down for the one handled here).
 */
private suspend fun AwaitPointerEventScope.pressOrSwipe(down: PointerInputChange, sideways: Boolean): Press? {
    val slop = viewConfiguration.touchSlop
    var result: Press? = null
    val ended = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
        while (true) {
            val e = awaitPointerEvent()
            val ch = e.changes.firstOrNull { it.id == down.id } ?: break
            if (!ch.pressed) { if (!ch.isConsumed) result = Press.Tap; break }
            if (ch.isConsumed) break
            val d = ch.position - down.position
            if (sideways && abs(d.x) > slop && abs(d.x) > abs(d.y) * 1.2f) { ch.consume(); result = Press.Swipe(ch); break }
            if (d.getDistance() > slop) break
        }
        true
    }
    return if (ended == null) Press.Hold else result
}

/** The print follows the finger sideways; let go far enough (or flung) and the song changes. */
private suspend fun AwaitPointerEventScope.swingPrint(
    start: PointerInputChange, down: PointerInputChange, print: PrintHang, host: WaterHost, scope: CoroutineScope,
    haptics: Haptics, repo: NowPlayingRepository,
) {
    val w = host.w.coerceAtLeast(1f)
    val tracker = VelocityTracker()
    tracker.addPosition(down.uptimeMillis, down.position)
    tracker.addPosition(start.uptimeMillis, start.position)
    var armed = false
    var off = 0f
    fun follow(px: Float) {
        val raw = px - down.position.x
        val lim = w * 0.34f
        off = if (abs(raw) < lim) raw else sign(raw) * (lim + (abs(raw) - lim) * 0.3f)
        val past = abs(off) > w * 0.2f
        if (past != armed) { armed = past; if (past) haptics.play(Feel.Tick) }
        scope.launch { print.swing.snapTo(off) }
    }
    follow(start.position.x)
    horizontalDrag(start.id) { ch ->
        tracker.addPosition(ch.uptimeMillis, ch.position)
        follow(ch.position.x)
        ch.consume()
    }
    val vx = tracker.calculateVelocity().x
    val fling = abs(vx) > 700f * host.dp
    if (abs(off) > w * 0.2f || fling) {
        val dir = if (fling) (if (vx > 0) 1 else -1) else (if (off > 0) 1 else -1)
        host.feel(Feel.Pop)
        // The old print goes on its way and down into the water; the new one rises when the song changes.
        scope.launch { print.swing.animateTo(dir * w * 0.42f, tween(460, easing = FastOutLinearInEasing)) }
        scope.launch { print.lift.animateTo(1f, tween(480, easing = FastOutLinearInEasing)) }
        print.flingAt = SystemClock.uptimeMillis()
        if (dir < 0) repo.next() else repo.previous()
    } else {
        scope.launch { print.swing.animateTo(0f, spring(0.72f, 420f), initialVelocity = vx) }
    }
}

// ------------------------------------------------------------------------------ fingerprint drop

/** The fingerprint ring as a small glass drop on the sensor, over a faint print that it magnifies. */
@Composable
private fun SensorDrop(driver: WaterLockDriver) {
    var spot by remember { mutableStateOf<app.quiet.launcher.feature.lock.SensorSpot?>(null) }
    Box(Modifier.fillMaxSize().onSizeChanged { s -> spot = readSensorSpot(s.width, s.height) }) {
        val sp = spot ?: return@Box
        LaunchedEffect(sp) { driver.sensor(sp.cx, sp.cy, sp.radius * 0.62f) }
        Canvas(Modifier.fillMaxSize()) {
            // A neutral hairline ring at the glass's rim, centred on the sensor, so it reads as a ring.
            drawCircle(Ink.copy(alpha = 0.30f), sp.radius * 0.62f - 0.5.dp.toPx(), Offset(sp.cx, sp.cy), style = Stroke(1.dp.toPx()))
            val r = sp.radius * 0.34f
            val ink = Ink.copy(alpha = 0.32f)
            val st = 1.1.dp.toPx()
            for (i in 0 until 4) {
                val rr = r * (0.3f + i * 0.24f)
                drawArc(
                    ink, 150f + i * 6f, 240f - i * 14f, false,
                    topLeft = Offset(sp.cx - rr, sp.cy - rr * 1.08f),
                    size = androidx.compose.ui.geometry.Size(rr * 2, rr * 2.16f),
                    style = Stroke(st, cap = StrokeCap.Round),
                )
            }
        }
    }
}
