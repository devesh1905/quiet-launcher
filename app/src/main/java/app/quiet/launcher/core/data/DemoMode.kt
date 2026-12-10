package app.quiet.launcher.core.data

import android.content.Context
import app.quiet.launcher.core.model.AppEntry
import app.quiet.launcher.core.model.AppKey
import app.quiet.launcher.core.model.UsageToday
import app.quiet.launcher.core.model.WeekUsage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Demo mode (staged content for filming) is not part of the public source. This stand-in keeps the
 * hooks compiling and is always off: every screen shows the phone's real data.
 */
object DemoMode {
    private val _state = MutableStateFlow(false)
    val state: StateFlow<Boolean> = _state.asStateFlow()
    val on: Boolean get() = false

    fun applySystemBars(activity: android.app.Activity) = Unit
    fun init(ctx: Context) = Unit
    fun set(ctx: Context, on: Boolean) = Unit
    fun isPlaceholder(key: AppKey) = false
    fun favourites(ctx: Context, all: List<AppEntry>): List<AppEntry> = all
    fun apps(ctx: Context, all: List<AppEntry>): List<AppEntry> = all
    fun usageToday(real: UsageToday): UsageToday = real
    fun week(real: WeekUsage?): WeekUsage? = real
}
