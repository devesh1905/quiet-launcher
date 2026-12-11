package app.quiet.launcher.core.platform

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

object Format {
    /** "1h 12m", "48m", "0m". */
    fun duration(ms: Long): String {
        val totalMin = (ms / 60_000L).toInt()
        val h = totalMin / 60
        val m = totalMin % 60
        return when {
            h > 0 && m > 0 -> "${h}h ${m}m"
            h > 0 -> "${h}h"
            else -> "${m}m"
        }
    }

    /** "2h" / "1h 30m" for budgets. */
    fun budget(minutes: Int): String = duration(minutes * 60_000L)

    /** "1:52" / "-2:09" style, tabular in the UI. */
    fun mmss(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return "%d:%02d".format(s / 60, s % 60)
    }

    fun clock(epochMs: Long, is24h: Boolean, zone: ZoneId = ZoneId.systemDefault()): String {
        val t = Instant.ofEpochMilli(epochMs).atZone(zone)
        return if (is24h) "%02d:%02d".format(t.hour, t.minute)
        else "%d:%02d".format(((t.hour + 11) % 12) + 1, t.minute)
    }

    /** "Thursday, 10 December": one order everywhere (Home and every lock scene), names in the device language. */
    fun longDate(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val t = Instant.ofEpochMilli(epochMs).atZone(zone)
        return t.format(DateTimeFormatter.ofPattern("EEEE, d MMMM", Locale.getDefault()))
    }

    /** More than a minute past the budget (a budget of 0 is no budget). */
    fun overBudget(totalMs: Long, budgetMs: Long): Boolean = budgetMs > 0L && totalMs - budgetMs >= 60_000L

    /**
     * The day in one line: "1h 40m of your 2h today · 53 pickups", or past the budget
     * "17m over your 2h today · 53 pickups". With no budget: "1h 40m today · 53 pickups".
     */
    fun usageLine(totalMs: Long, budgetMs: Long, pickups: Int): String {
        val head = when {
            budgetMs <= 0L -> "${duration(totalMs)} today"
            overBudget(totalMs, budgetMs) -> "${duration(totalMs - budgetMs)} over your ${duration(budgetMs)} today"
            else -> "${duration(totalMs)} of your ${duration(budgetMs)} today"
        }
        return "$head · " + if (pickups == 1) "1 pickup" else "$pickups pickups"
    }

    @Suppress("unused")
    fun shortDate(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
}
