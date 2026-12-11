package app.quiet.launcher.feature.gesture

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp
import app.quiet.launcher.designsystem.Q
import app.quiet.launcher.designsystem.QType

/**
 * One-time hints, counted in SharedPreferences "quiet_hints" and then gone for good:
 *  - Home's swipe line ("Swipe left for all apps · right for Focus") until All apps and Focus have
 *    each been opened by a swipe from Home [TIMES] times;
 *  - the lock player's "Drag sideways for next song", the first [TIMES] times music shows on the lock.
 */
object QuietHints {
    const val TIMES = 3
    private const val PREFS = "quiet_hints"
    private const val K_APPS = "swipe_to_apps"
    private const val K_FOCUS = "swipe_to_focus"
    private const val K_LOCK_MUSIC = "lock_music_drag"

    private var loaded = false

    /** Home's swipe line is still wanted. Read in composition (state). */
    var swipeHint by mutableStateOf(false)
        private set

    private fun prefs(ctx: Context): SharedPreferences = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun wanted(p: SharedPreferences) = p.getInt(K_APPS, 0) < TIMES || p.getInt(K_FOCUS, 0) < TIMES

    fun ensure(ctx: Context) {
        if (loaded) return
        loaded = true
        swipeHint = wanted(prefs(ctx))
    }

    /** Home was left by a horizontal swipe: to All apps ([toApps]) or to Focus. */
    fun swiped(ctx: Context, toApps: Boolean) {
        val p = prefs(ctx)
        val k = if (toApps) K_APPS else K_FOCUS
        val n = p.getInt(k, 0)
        if (n < TIMES) p.edit().putInt(k, n + 1).apply()
        loaded = true
        swipeHint = wanted(p)
    }

    /** True for the first [TIMES] showings of music on the lock screen; each true counts one. */
    fun takeLockMusicHint(ctx: Context): Boolean {
        val p = prefs(ctx)
        val n = p.getInt(K_LOCK_MUSIC, 0)
        if (n >= TIMES) return false
        p.edit().putInt(K_LOCK_MUSIC, n + 1).apply()
        return true
    }
}

/** The single small line under Home's app list, while [QuietHints.swipeHint] holds. */
@Composable
fun SwipeHintLine(modifier: Modifier = Modifier, shadow: Shadow? = null) {
    val ctx = LocalContext.current
    remember { QuietHints.ensure(ctx) }
    if (!QuietHints.swipeHint) return
    BasicText(
        "Swipe left for all apps · right for Focus",
        style = QType.small(12.sp).copy(color = Q.colors.muted, shadow = shadow),
        maxLines = 1,
        modifier = modifier,
    )
}
