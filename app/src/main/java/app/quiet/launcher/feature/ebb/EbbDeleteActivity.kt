package app.quiet.launcher.feature.ebb

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log

/**
 * Without All files access: a see-through activity that asks the system once, for the whole batch,
 * to delete the screenshots whose time has come (MediaStore.createDeleteRequest). Opened from the
 * "ready to leave" notification or from Leave now in Settings.
 */
class EbbDeleteActivity : Activity() {

    private var ids: LongArray = LongArray(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) { ids = savedInstanceState.getLongArray(EXTRA_IDS) ?: LongArray(0); return } // prompt still up
        if (Build.VERSION.SDK_INT < 30) { finish(); return }
        val asked = intent.getLongArrayExtra(EXTRA_IDS)
        Ebb.bg.post {
            val list = EbbStore.snapshot(this).filter { it.state == EbbState.DUE && (asked == null || it.mediaId in asked) }
            val (here, gone) = list.partition { EbbMedia.exists(this, it.mediaId) }
            if (gone.isNotEmpty()) EbbStore.remove(this, gone.map { it.mediaId })
            Ebb.main.post { ask(here.map { it.mediaId }.toLongArray()) }
        }
    }

    private fun ask(batch: LongArray) {
        if (isFinishing || isDestroyed) return
        if (batch.isEmpty() || Build.VERSION.SDK_INT < 30) { Ebb.cancelNotification(this); finish(); return }
        ids = batch
        try {
            val pi = MediaStore.createDeleteRequest(contentResolver, batch.map { EbbMedia.uriOf(it) })
            @Suppress("DEPRECATION")
            startIntentSenderForResult(pi.intentSender, REQ, null, 0, 0, 0)
        } catch (t: Throwable) {
            Log.w(Ebb.TAG, "delete request", t)
            finish()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLongArray(EXTRA_IDS, ids)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ && resultCode == RESULT_OK) Ebb.deleted(this, ids.toList())
        // Cancelled: they stay "ready to leave" in Settings, with Leave now.
        finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }

    companion object {
        private const val EXTRA_IDS = "ids"
        private const val REQ = 5122

        /** [ids] null: everything that is ready to leave. */
        fun intent(c: Context, ids: LongArray?): Intent =
            Intent(c, EbbDeleteActivity::class.java).apply { if (ids != null) putExtra(EXTRA_IDS, ids) }
    }
}
