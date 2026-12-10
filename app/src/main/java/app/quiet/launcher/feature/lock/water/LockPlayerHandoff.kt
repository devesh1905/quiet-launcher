package app.quiet.launcher.feature.lock.water

import android.os.SystemClock

/**
 * The Water lock's "open the player": tapping the cover print (or its label) asks for the unlock and
 * leaves this note; Home opens its full player the first time it is resumed after that. The note goes
 * stale after [TTL_MS] (an unlock that was cancelled and done much later does not open the player)
 * and is cleared when a new lock screen comes up.
 */
object LockPlayerHandoff {
    @Volatile private var at = 0L

    fun request() { at = SystemClock.uptimeMillis() }

    fun clear() { at = 0L }

    /** True once, if a request is pending and fresh. */
    fun take(): Boolean {
        val t = at
        at = 0L
        return t != 0L && SystemClock.uptimeMillis() - t < TTL_MS
    }

    private const val TTL_MS = 20_000L
}
