package app.quiet.launcher.feature.volume

import android.content.Context
import android.os.IBinder
import androidx.annotation.Keep
import kotlin.system.exitProcess

/**
 * Shizuku user service: runs in its own process as the shell user (uid 2000), started by app_process,
 * so hidden framework APIs are reachable here without hidden-API exemptions. The shell user holds
 * STATUS_BAR_SERVICE, which IAudioService.setVolumeController needs.
 *
 * Only three fixed actions cross the binder. No shell strings, no general command runner.
 */
@Keep
class VolumeHelper() : IVolumeHelper.Stub() {

    @Keep
    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context) : this()

    private val audio: Any by lazy {
        val sm = Class.forName("android.os.ServiceManager")
        val binder = sm.getMethod("getService", String::class.java).invoke(null, "audio") as IBinder
        Class.forName("android.media.IAudioService\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)!!
    }

    override fun controllerCodes(): String {
        val stub = Class.forName("android.media.IVolumeController\$Stub")
        return stub.declaredFields.filter { it.name.startsWith("TRANSACTION_") }.joinToString(";") {
            it.isAccessible = true
            it.name.removePrefix("TRANSACTION_") + "=" + it.getInt(null)
        }
    }

    /** SystemUI's controller, saved the first time Quiet takes over; handed back by [restoreSystem]. */
    @Volatile private var system: IBinder? = null
    @Volatile private var ours: IBinder? = null
    private val oursDied = IBinder.DeathRecipient { restoreSystem() }

    /**
     * Saves whatever controller AudioService holds (SystemUI's), installs [controller], and watches it:
     * if Quiet's process dies, this daemon puts SystemUI's panel straight back, so the phone is never left
     * without a volume panel.
     */
    override fun register(controller: IBinder): String = try {
        val cur = current()
        if (cur != null && cur != controller && cur != ours && cur.isBinderAlive) system = cur
        set(controller)
        ours?.let { runCatching { it.unlinkToDeath(oursDied, 0) } }
        ours = controller
        controller.linkToDeath(oursDied, 0)
        ""
    } catch (t: Throwable) {
        (t.cause ?: t).toString()
    }

    private fun set(binder: IBinder) {
        val iface = Class.forName("android.media.IVolumeController")
        val vc = Class.forName("android.media.IVolumeController\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        audio.javaClass.getMethod("setVolumeController", iface).invoke(audio, vc)
    }

    override fun current(): IBinder? = try {
        val vc = audio.javaClass.getMethod("getVolumeController").invoke(audio)
        vc?.javaClass?.getMethod("asBinder")?.invoke(vc) as IBinder?
    } catch (_: Throwable) {
        null
    }

    /**
     * AudioService ignores the first key press while it thinks the panel is hidden (that press only shows
     * it). SystemUI reports its dialog's visibility here; so must Quiet, or no press ever changes the volume.
     */
    override fun setVisible(controller: IBinder, visible: Boolean) {
        runCatching {
            val iface = Class.forName("android.media.IVolumeController")
            val vc = Class.forName("android.media.IVolumeController\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, controller)
            audio.javaClass.getMethod("notifyVolumeControllerVisible", iface, Boolean::class.javaPrimitiveType).invoke(audio, vc, visible)
        }
    }

    override fun allowLoudVolume() {
        runCatching { audio.javaClass.getMethod("disableSafeMediaVolume", String::class.java).invoke(audio, "com.android.shell") }
    }

    /**
     * Gives the panel back to SystemUI: its saved controller if that is still alive; otherwise SystemUI is
     * restarted (am crash; force-stop does not stop it on HyperOS), and it registers its own on start.
     */
    @Synchronized
    override fun restoreSystem(): String {
        ours?.let { runCatching { it.unlinkToDeath(oursDied, 0) } }
        ours = null
        val sys = system
        if (sys != null && sys.isBinderAlive && runCatching { set(sys) }.isSuccess) return ""
        return try {
            val p = ProcessBuilder("am", "crash", "com.android.systemui").redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            out.trim()
        } catch (t: Throwable) {
            t.toString()
        }
    }

    override fun destroy() {
        exitProcess(0)
    }
}
