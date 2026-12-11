package app.quiet.launcher

import android.app.Application
import android.content.Context
import app.quiet.launcher.core.data.*
import app.quiet.launcher.feature.art.ArtRepositoryImpl
import app.quiet.launcher.feature.media.NowPlayingRepositoryImpl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class QuietApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        app.quiet.launcher.designsystem.Fonts.init(this)
        app.quiet.launcher.core.data.DemoMode.init(this) // staged content for filming, if it was left on
        // A crash or reboot while the lock screen was up must not leave a 10 s timeout behind.
        if (!getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) app.quiet.launcher.feature.lock.LockTimeout.restore(this)
        container = AppContainer(this)
        // Quiet Underwater sits beside classic Quiet: no background device work unless it is the home app.
        if (!app.quiet.launcher.feature.underwater.engine.Underwater.ownsDevice(this)) {
            androidx.work.WorkManager.getInstance(this).cancelUniqueWork(app.quiet.launcher.feature.art.ArtScheduler.UNIQUE_NAME)
            app.quiet.launcher.service.LockService.startIfEnabled(this) // stops it if it was running
            return
        }
        startDeviceWork()
    }

    private var deviceWork = false

    /**
     * Background device work (screenshot watcher, volume panel, focus, art, receipt), once per process.
     * Runs at start when Quiet is the home app, and again from MainActivity whenever it is resumed as
     * home: a process that started while another launcher was home (after an update, or switching
     * back) must not stay without it until the next restart, as Ebb's watcher once did.
     */
    fun startDeviceWork() {
        if (deviceWork || !app.quiet.launcher.feature.underwater.engine.Underwater.ownsDevice(this)) return
        deviceWork = true
        app.quiet.launcher.feature.art.ArtScheduler.schedule(this)
        app.quiet.launcher.service.LockService.startIfEnabled(this)
        app.quiet.launcher.feature.monochrome.MonochromeController.get(this).start()
        app.quiet.launcher.feature.focus.FocusService.sync(this)
        app.quiet.launcher.feature.volume.VolumePanelService.sync(this)
        // Ebb: watches for new screenshots (once per process), its catch-up job and next alarm.
        app.quiet.launcher.feature.ebb.Ebb.start(this)
        // Day receipt: off the main thread, a prefs read and at most one inexact alarm per boot.
        container.appScope.launch { app.quiet.launcher.feature.receipt.ReceiptScheduler.ensure(this@QuietApp) }
    }
}

/** Manual DI. Every repository is a process-wide singleton. */
class AppContainer(context: Context) {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ctx = context.applicationContext

    val settings: SettingsRepository by lazy { SettingsRepositoryImpl(ctx, appScope) }
    val apps: AppsRepository by lazy { AppsRepositoryImpl(ctx, appScope) }
    val usage: UsageRepository by lazy { UsageRepositoryImpl(ctx, appScope, settings) }
    val device: DeviceStateRepository by lazy { DeviceStateRepositoryImpl(ctx, appScope) }
    val nowPlaying: NowPlayingRepository by lazy { NowPlayingRepositoryImpl(ctx, appScope) }
    val art: ArtRepository by lazy { ArtRepositoryImpl(ctx, appScope, settings) }
    val foreground: ForegroundTracker by lazy { app.quiet.launcher.feature.focus.ForegroundTrackerImpl(ctx, appScope) }
}

val Context.container: AppContainer get() = (applicationContext as QuietApp).container
