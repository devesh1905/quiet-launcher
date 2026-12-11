package app.quiet.launcher.feature.volume

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.quiet.launcher.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import rikka.shizuku.Shizuku

/**
 * Keeps Quiet registered as the system volume controller while the Meniscus panel is on.
 *
 * Flow: Shizuku running and allowed → bind [VolumeHelper] (shell uid) → read the phone's IVolumeController
 * codes → register our [VolumeController] binder. If anything is missing, nothing is registered and the
 * stock panel keeps working. Turning it off asks the helper to hand the panel back to SystemUI.
 *
 * Foreground so the process (and with it the controller binder AudioService holds) stays alive: if this
 * process died, AudioService would have no panel to show until Quiet registers again.
 */
class VolumePanelService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private var helper: IVolumeHelper? = null
    private var controller: VolumeController? = null
    private var panel: VolumePanel? = null
    private var bound = false

    private val args by lazy {
        Shizuku.UserServiceArgs(ComponentName(BuildConfig.APPLICATION_ID, VolumeHelper::class.java.name))
            .daemon(true).processNameSuffix("volume").debuggable(BuildConfig.DEBUG).version(BuildConfig.VERSION_CODE)
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            helper = IVolumeHelper.Stub.asInterface(binder)
            main.post { register() }
        }
        override fun onServiceDisconnected(name: ComponentName) { helper = null; bound = false }
    }

    private val binderReceived = Shizuku.OnBinderReceivedListener { main.post { connect() } }
    private val binderDead = Shizuku.OnBinderDeadListener { main.post { helper = null; bound = false; report(State.NO_SHIZUKU) } }
    private val permission = Shizuku.OnRequestPermissionResultListener { _, result ->
        if (result == PackageManager.PERMISSION_GRANTED) main.post { connect() } else setState(State.NO_PERMISSION)
    }

    /** SystemUI may take the controller back when it restarts; re-register when the screen comes on. */
    private val screenOn = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { main.post { register() } }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundCompat()
        Shizuku.addBinderReceivedListenerSticky(binderReceived)
        Shizuku.addBinderDeadListener(binderDead)
        Shizuku.addRequestPermissionResultListener(permission)
        ContextCompat.registerReceiver(this, screenOn, IntentFilter(Intent.ACTION_SCREEN_ON), ContextCompat.RECEIVER_NOT_EXPORTED)
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TEST -> panel?.test(false)
            ACTION_TEST_EXPANDED -> panel?.test(true)
            ACTION_TEST_DUAL -> panel?.testDual()
            ACTION_REREGISTER -> register()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        instance = null
        runCatching { unregisterReceiver(screenOn) }
        Shizuku.removeBinderReceivedListener(binderReceived)
        Shizuku.removeBinderDeadListener(binderDead)
        Shizuku.removeRequestPermissionResultListener(permission)
        val h = helper
        if (h != null && controller != null) {
            // Off: give the stock panel back.
            runCatching { h.restoreSystem() }.onFailure { Log.w(TAG, "restore", it) }
        }
        if (bound) runCatching { Shizuku.unbindUserService(args, conn, true) }
        runCatching { getSystemService(NotificationManager::class.java).cancel(PAUSED_ID) }
        panel?.release(); panel = null; controller = null; helper = null
        setState(State.OFF)
        super.onDestroy()
    }

    private fun connect() {
        val ok = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!ok) { report(State.NO_SHIZUKU); return }
        if (Shizuku.isPreV11()) { report(State.NO_SHIZUKU); return }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            setState(State.NO_PERMISSION)
            if (!Shizuku.shouldShowRequestPermissionRationale()) Shizuku.requestPermission(REQ)
            return
        }
        if (!Settings.canDrawOverlays(this)) { setState(State.NO_OVERLAY); return }
        if (helper != null) { register(); return }
        if (!bound) {
            bound = true
            runCatching { Shizuku.bindUserService(args, conn) }.onFailure { bound = false; Log.w(TAG, "bind", it); setState(State.ERROR) }
        }
    }

    private fun register() {
        val h = helper ?: return connect()
        try {
            if (panel == null) panel = VolumePanel(this, { runCatching { helper?.allowLoudVolume() } }) { on ->
                val c = controller; val hh = helper
                if (c != null && hh != null) runCatching { hh.setVisible(c, on) }.onFailure { Log.w(TAG, "visible", it) }
            }
            val c = controller ?: VolumeController(h.controllerCodes(), panel!!) { t -> fail(t) }.also { controller = it }
            if (!c.known) { setState(State.ERROR); Log.w(TAG, "unknown IVolumeController codes"); return }
            if (runCatching { h.current() }.getOrNull() == c) { report(State.ON); return }
            val err = h.register(c)
            if (err.isEmpty()) report(State.ON) else { Log.w(TAG, "register: $err"); setState(State.ERROR) }
        } catch (t: Throwable) {
            Log.w(TAG, "register", t)
            helper = null
            setState(State.ERROR)
        }
    }

    /**
     * Shizuku stops on every reboot (no root). Until it runs again the stock panel works, and a quiet
     * notification offers to open Shizuku; when Shizuku comes back the sticky binder listener
     * re-registers Meniscus by itself and the notification goes away.
     */
    private fun report(s: State) {
        setState(s)
        val nm = getSystemService(NotificationManager::class.java)
        if (s != State.NO_SHIZUKU) { nm.cancel(PAUSED_ID); return }
        nm.createNotificationChannel(NotificationChannel(ALERTS, "Volume panel paused", NotificationManager.IMPORTANCE_DEFAULT).apply {
            setSound(null, null); enableVibration(false); setShowBadge(false)
        })
        val open = shizukuIntent(this) ?: return
        val pi = android.app.PendingIntent.getActivity(this, 1, open, android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(this, ALERTS)
            .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
            .setContentTitle("Start Shizuku for the water volume panel")
            .setContentText("The system panel is in use until Shizuku is running. Tap to open Shizuku.")
            .setStyle(NotificationCompat.BigTextStyle().bigText("The system volume panel is in use until Shizuku is running. Tap to open Shizuku and start it; Meniscus comes back by itself. Tip: Shizuku's \"Start on boot\" does this for you when you're on Wi-Fi."))
            .setContentIntent(pi).setAutoCancel(true).setOnlyAlertOnce(true)
            .build()
        runCatching { nm.notify(PAUSED_ID, n) }
    }

    /** The panel threw: switch it off (the helper hands the stock panel back) rather than crash Quiet. */
    private fun fail(t: Throwable) {
        Log.e(TAG, "panel failed, turning it off", t)
        prefs(this).edit().putBoolean("on", false).apply()
        setState(State.ERROR)
        stopSelf()
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Volume panel", NotificationManager.IMPORTANCE_MIN).apply { setShowBadge(false) })
        val n: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
            .setContentTitle("Volume panel")
            .setContentText("Meniscus is showing your volume")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .build()
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, n, type)
    }

    enum class State(val text: String) {
        OFF("Off: the system volume panel."),
        NO_SHIZUKU("Shizuku isn't running. Start it in the Shizuku app (wireless debugging), then turn this on again."),
        NO_PERMISSION("Allow Quiet in Shizuku."),
        NO_OVERLAY("Allow Quiet to display over other apps."),
        ERROR("Couldn't take over the volume panel on this phone. The system panel stays."),
        ON("On: Meniscus replaces the system volume panel."),
    }

    companion object {
        private const val TAG = "QuietVolume"
        private const val CHANNEL = "volume_panel"
        private const val ALERTS = "volume_panel_paused"
        private const val PAUSED_ID = 4472
        const val SHIZUKU_PKG = "moe.shizuku.privileged.api"

        /** Opens the Shizuku app (to start it, or to turn on its "Start on boot"). */
        fun shizukuIntent(ctx: Context): Intent? =
            ctx.packageManager.getLaunchIntentForPackage(SHIZUKU_PKG)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        private const val NOTIFICATION_ID = 4471
        private const val REQ = 4471
        const val ACTION_TEST = "app.quiet.launcher.volume.TEST"
        const val ACTION_TEST_EXPANDED = "app.quiet.launcher.volume.TEST_EXPANDED"
        const val ACTION_TEST_DUAL = "app.quiet.launcher.volume.TEST_DUAL"
        const val ACTION_REREGISTER = "app.quiet.launcher.volume.REREGISTER"

        @Volatile private var instance: VolumePanelService? = null
        private val _state = MutableStateFlow(State.OFF)
        val state: StateFlow<State> = _state
        private fun setState(s: State) { _state.value = s; Log.i(TAG, "state $s") }

        fun prefs(ctx: Context) = ctx.getSharedPreferences("volume_panel", Context.MODE_PRIVATE)
        fun enabled(ctx: Context) = prefs(ctx).getBoolean("on", false)

        fun setEnabled(ctx: Context, on: Boolean) {
            prefs(ctx).edit().putBoolean("on", on).apply()
            sync(ctx)
        }

        fun sync(ctx: Context) {
            val app = ctx.applicationContext
            val intent = Intent(app, VolumePanelService::class.java)
            if (enabled(app)) runCatching { ContextCompat.startForegroundService(app, intent) }.onFailure { Log.w(TAG, "start", it) }
            else if (instance != null) app.stopService(intent)
        }

        fun send(ctx: Context, action: String) {
            if (!enabled(ctx)) return
            runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, VolumePanelService::class.java).setAction(action)) }
        }
    }
}
