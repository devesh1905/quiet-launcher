package app.quiet.launcher.feature.volume

import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.os.Parcel

/**
 * Quiet's side of android.media.IVolumeController, written by hand so it needs no hidden classes in
 * the app. AudioService calls it (oneway) instead of SystemUI's. Transaction codes come from the
 * phone itself ([VolumeHelper.controllerCodes]), so a HyperOS update that reorders or adds methods
 * still maps correctly; unknown calls are ignored.
 *
 * Every call is posted to the main thread.
 */
internal class VolumeController(codes: String, private val sink: Sink, private val failed: (Throwable) -> Unit) : Binder() {

    interface Sink {
        fun volumeChanged(stream: Int, flags: Int)
        fun masterMuteChanged(flags: Int)
        fun dismiss()
        fun loudWarning(flags: Int)
        fun csdWarning(warning: Int, durationMs: Int)
    }

    private val byCode: Map<Int, String> = codes.split(';').mapNotNull {
        val p = it.split('=')
        p.getOrNull(1)?.trim()?.toIntOrNull()?.let { c -> c to p[0].trim() }
    }.toMap()

    private val main = Handler(Looper.getMainLooper())

    init {
        attachInterface(null, DESCRIPTOR)
    }

    /** A bug in the panel must never take the launcher down: report it and let the service step aside. */
    private fun post(block: () -> Unit) = main.post { try { block() } catch (t: Throwable) { failed(t) } }

    val known: Boolean get() = byCode.values.contains("volumeChanged")

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        val name = byCode[code] ?: return super.onTransact(code, data, reply, flags)
        data.enforceInterface(DESCRIPTOR)
        when (name) {
            "volumeChanged" -> { val s = data.readInt(); val f = data.readInt(); post { sink.volumeChanged(s, f) } }
            "masterMuteChanged" -> { val f = data.readInt(); post { sink.masterMuteChanged(f) } }
            "dismiss" -> post { sink.dismiss() }
            "displaySafeVolumeWarning" -> { val f = data.readInt(); post { sink.loudWarning(f) } }
            "displayCsdWarning" -> { val w = data.readInt(); val d = data.readInt(); post { sink.csdWarning(w, d) } }
            else -> Unit // setLayoutDirection, setA11yMode, anything HyperOS adds
        }
        return true
    }

    companion object {
        const val DESCRIPTOR = "android.media.IVolumeController"
        const val FLAG_SHOW_UI = 1
    }
}
