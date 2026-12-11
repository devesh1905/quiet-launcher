package app.quiet.launcher.feature.ebb

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowManager
import java.util.Collections

/**
 * The overlay window for [EbbCard]. Main thread only (apart from [showing]). Never focusable and not
 * touch-modal: everything outside the card keeps working. Screenshots in quick succession share one
 * card ("+1"), and the choice applies to all of them.
 */
internal class EbbOverlay private constructor(private val ctx: Context) : EbbCard.Host {

    private val wm = ctx.getSystemService(WindowManager::class.java)
    private var card: EbbCard? = null
    private val batch = LinkedHashSet<Long>()
    /** Ids from a dry test: shown, never scheduled. */
    private val dryIds = HashSet<Long>()
    private val queued = ArrayList<Arrival>()

    private class Arrival(val id: Long, val thumb: Bitmap?, val def: EbbChoice, val dry: Boolean)

    fun show(id: Long, thumb: Bitmap?, def: EbbChoice, dry: Boolean) {
        if (!Settings.canDrawOverlays(ctx)) { if (!dry) Ebb.choose(ctx, listOf(id), def); return }
        val c = card
        if (c != null && c.leaving) { queued += Arrival(id, thumb, def, dry); return }
        batch += id; if (dry) dryIds += id
        visible.clear(); visible.addAll(batch)
        if (c != null) { c.bind(thumb, batch.size - 1, def); return }

        val v = EbbCard(ctx, this, topInset())
        val p = WindowManager.LayoutParams(
            v.wantW, v.wantH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0; y = 0
            title = "Quiet screenshot"
            if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            windowAnimations = 0
        }
        v.bind(thumb, 0, def)
        try {
            wm.addView(v, p)
        } catch (t: Throwable) {
            Log.w(Ebb.TAG, "overlay", t)
            if (!dry) Ebb.choose(ctx, listOf(id), def)
            batch.clear(); dryIds.clear(); visible.clear()
            return
        }
        card = v
        v.enter()
    }

    override fun onChoice(choice: EbbChoice) {
        val ids = batch.filterNot { it in dryIds }
        if (ids.isNotEmpty()) Ebb.choose(ctx, ids, choice)
        Log.i(Ebb.TAG, "choice $choice for ${batch.size} (${batch.size - ids.size} dry)")
    }

    override fun onGone() {
        card?.let { runCatching { wm.removeViewImmediate(it) } }
        card = null
        batch.clear(); dryIds.clear(); visible.clear()
        val next = ArrayList(queued); queued.clear()
        next.forEach { show(it.id, it.thumb, it.def, it.dry) }
    }

    /** Below the status bar; the card slides in from above it. */
    private fun topInset(): Int {
        if (Build.VERSION.SDK_INT >= 30) runCatching {
            return wm.currentWindowMetrics.windowInsets.getInsets(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top
        }
        val res = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (res > 0) ctx.resources.getDimensionPixelSize(res) else (24 * ctx.resources.displayMetrics.density).toInt()
    }

    companion object {
        @Volatile private var instance: EbbOverlay? = null
        private val visible: MutableSet<Long> = Collections.synchronizedSet(HashSet())

        fun get(c: Context): EbbOverlay = instance ?: synchronized(this) {
            instance ?: EbbOverlay(c.applicationContext).also { instance = it }
        }

        /** Any thread: is a card up for this screenshot right now? */
        fun showing(id: Long) = id in visible
    }
}
