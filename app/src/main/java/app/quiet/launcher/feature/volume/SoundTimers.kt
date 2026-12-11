package app.quiet.launcher.feature.volume

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.util.Log

/**
 * Silent for a while, Do Not Disturb for a while. The end is an alarm, so the sound comes back on time
 * even if Quiet's process was asleep; the end times are saved so the panel can show "until 3:45 PM".
 * Silent and DND need notification-policy (DND) access.
 */
object SoundTimers {
    private const val PREFS = "sound_timers"
    const val ACTION_END_SILENT = "app.quiet.launcher.volume.END_SILENT"
    const val ACTION_END_DND = "app.quiet.launcher.volume.END_DND"
    val STOPS_MIN = intArrayOf(30, 60, 180, 480)

    fun label(min: Int): String = when {
        min < 60 -> "$min min"
        min % 60 == 0 -> "${min / 60} h"
        else -> "${min / 60} h ${min % 60} min"
    }

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun canControl(c: Context) = c.getSystemService(NotificationManager::class.java).isNotificationPolicyAccessGranted

    fun silentUntil(c: Context): Long = prefs(c).getLong("silent_end", 0L).takeIf { it > System.currentTimeMillis() } ?: 0L
    fun dndUntil(c: Context): Long = prefs(c).getLong("dnd_end", 0L).takeIf { it > System.currentTimeMillis() } ?: 0L

    fun dndOn(c: Context) = c.getSystemService(NotificationManager::class.java).currentInterruptionFilter.let {
        it != NotificationManager.INTERRUPTION_FILTER_ALL && it != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
    }

    fun setDnd(c: Context, on: Boolean): Boolean = runCatching {
        c.getSystemService(NotificationManager::class.java).setInterruptionFilter(
            if (on) NotificationManager.INTERRUPTION_FILTER_PRIORITY else NotificationManager.INTERRUPTION_FILTER_ALL,
        )
        if (!on) cancel(c, ACTION_END_DND, "dnd_end")
        true
    }.getOrElse { Log.w("QuietVolume", "dnd", it); false }

    /** Ringer mode; silent falls back to vibrate when DND access is missing. */
    fun setRinger(c: Context, mode: Int): Int {
        val am = c.getSystemService(AudioManager::class.java)
        runCatching { am.ringerMode = mode }.onFailure { if (mode == AudioManager.RINGER_MODE_SILENT) runCatching { am.ringerMode = AudioManager.RINGER_MODE_VIBRATE } }
        if (mode == AudioManager.RINGER_MODE_NORMAL) cancel(c, ACTION_END_SILENT, "silent_end")
        return am.ringerMode
    }

    fun silentFor(c: Context, minutes: Int) {
        val am = c.getSystemService(AudioManager::class.java)
        if (am.ringerMode != AudioManager.RINGER_MODE_SILENT) prefs(c).edit().putInt("silent_prev", am.ringerMode).apply()
        runCatching { am.ringerMode = AudioManager.RINGER_MODE_SILENT }
        schedule(c, ACTION_END_SILENT, "silent_end", minutes)
    }

    fun dndFor(c: Context, minutes: Int) {
        if (setDnd(c, true)) schedule(c, ACTION_END_DND, "dnd_end", minutes)
    }

    fun endSilent(c: Context) {
        val prev = prefs(c).getInt("silent_prev", AudioManager.RINGER_MODE_NORMAL).takeIf { it != AudioManager.RINGER_MODE_SILENT } ?: AudioManager.RINGER_MODE_NORMAL
        runCatching { c.getSystemService(AudioManager::class.java).ringerMode = prev }
        cancel(c, ACTION_END_SILENT, "silent_end")
    }

    fun endDnd(c: Context) {
        runCatching { c.getSystemService(NotificationManager::class.java).setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL) }
        cancel(c, ACTION_END_DND, "dnd_end")
    }

    private fun pi(c: Context, action: String) = PendingIntent.getBroadcast(
        c, action.hashCode(), Intent(c, SoundTimerReceiver::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun schedule(c: Context, action: String, key: String, minutes: Int) {
        val end = System.currentTimeMillis() + minutes * 60_000L
        prefs(c).edit().putLong(key, end).apply()
        val am = c.getSystemService(AlarmManager::class.java)
        val exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
        runCatching {
            if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, end, pi(c, action))
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, end, pi(c, action))
        }.onFailure { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, end, pi(c, action)) }
    }

    private fun cancel(c: Context, action: String, key: String) {
        prefs(c).edit().remove(key).apply()
        c.getSystemService(AlarmManager::class.java).cancel(pi(c, action))
    }
}

class SoundTimerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            SoundTimers.ACTION_END_SILENT -> SoundTimers.endSilent(context)
            SoundTimers.ACTION_END_DND -> SoundTimers.endDnd(context)
        }
    }
}
