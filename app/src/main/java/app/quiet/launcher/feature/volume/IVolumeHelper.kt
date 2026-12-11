package app.quiet.launcher.feature.volume

import android.os.Binder
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel

/**
 * The helper's binder interface, written by hand (what AIDL would generate). Runs as the shell user
 * through Shizuku. Small and fixed: no shell strings cross it.
 */
interface IVolumeHelper : IInterface {
    /** IVolumeController transaction codes on this phone, "name=code;name=code". */
    fun controllerCodes(): String
    /** Make [controller] the system volume controller. Empty string, or the error. */
    fun register(controller: IBinder): String
    /** The user confirmed the loud-volume warning. */
    fun allowLoudVolume()
    /** Last resort to give the panel back to SystemUI. Empty string, or the output. */
    fun restoreSystem(): String
    /** The controller AudioService holds now (SystemUI's, before Quiet takes over), or null. */
    fun current(): IBinder?
    /** Tell AudioService whether the panel is on screen: key presses only change the volume while it is. */
    fun setVisible(controller: IBinder, visible: Boolean)
    fun destroy()

    abstract class Stub : Binder(), IVolumeHelper {
        init { attachInterface(this, DESCRIPTOR) }
        override fun asBinder(): IBinder = this

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) { reply?.writeString(DESCRIPTOR); return true }
            if (code !in listOf(T_CODES, T_REGISTER, T_LOUD, T_RESTORE, T_CURRENT, T_VISIBLE, T_DESTROY)) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(DESCRIPTOR)
            when (code) {
                T_CODES -> { val r = controllerCodes(); reply?.writeNoException(); reply?.writeString(r) }
                T_REGISTER -> { val r = register(data.readStrongBinder()); reply?.writeNoException(); reply?.writeString(r) }
                T_LOUD -> { allowLoudVolume(); reply?.writeNoException() }
                T_RESTORE -> { val r = restoreSystem(); reply?.writeNoException(); reply?.writeString(r) }
                T_CURRENT -> { val r = current(); reply?.writeNoException(); reply?.writeStrongBinder(r) }
                T_VISIBLE -> { val b = data.readStrongBinder(); val v = data.readInt() != 0; setVisible(b, v); reply?.writeNoException() }
                T_DESTROY -> { destroy(); reply?.writeNoException() }
            }
            return true
        }

        companion object {
            fun asInterface(b: IBinder?): IVolumeHelper? {
                if (b == null) return null
                (b.queryLocalInterface(DESCRIPTOR) as? IVolumeHelper)?.let { return it }
                return Proxy(b)
            }
        }
    }

    class Proxy internal constructor(private val remote: IBinder) : IVolumeHelper {
        override fun asBinder(): IBinder = remote
        private fun <T> call(code: Int, write: (Parcel) -> Unit, read: (Parcel) -> T): T {
            val d = Parcel.obtain(); val r = Parcel.obtain()
            try {
                d.writeInterfaceToken(DESCRIPTOR); write(d)
                remote.transact(code, d, r, 0)
                r.readException()
                return read(r)
            } finally { d.recycle(); r.recycle() }
        }
        override fun controllerCodes(): String = call(T_CODES, {}) { it.readString().orEmpty() }
        override fun register(controller: IBinder): String = call(T_REGISTER, { it.writeStrongBinder(controller) }) { it.readString().orEmpty() }
        override fun allowLoudVolume() = call(T_LOUD, {}) { }
        override fun restoreSystem(): String = call(T_RESTORE, {}) { it.readString().orEmpty() }
        override fun current(): IBinder? = call(T_CURRENT, {}) { it.readStrongBinder() }
        override fun setVisible(controller: IBinder, visible: Boolean) = call(T_VISIBLE, { it.writeStrongBinder(controller); it.writeInt(if (visible) 1 else 0) }) { }
        override fun destroy() = call(T_DESTROY, {}) { }
    }

    companion object {
        const val DESCRIPTOR = "app.quiet.launcher.feature.volume.IVolumeHelper"
        const val T_CODES = IBinder.FIRST_CALL_TRANSACTION
        const val T_REGISTER = IBinder.FIRST_CALL_TRANSACTION + 1
        const val T_LOUD = IBinder.FIRST_CALL_TRANSACTION + 2
        const val T_RESTORE = IBinder.FIRST_CALL_TRANSACTION + 3
        const val T_CURRENT = IBinder.FIRST_CALL_TRANSACTION + 4
        const val T_VISIBLE = IBinder.FIRST_CALL_TRANSACTION + 5
        /** Shizuku's server calls this code to destroy a user service. */
        const val T_DESTROY = 16777115
    }
}
