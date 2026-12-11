package app.quiet.launcher.feature.ebb

import android.content.Context
import android.database.ContentObserver
import android.os.Environment
import android.os.FileObserver
import java.io.File
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import java.util.Collections

/**
 * Watches MediaStore for new screenshots. Registered once per process from QuietApp (the launcher's
 * process lives as long as the phone is on). MediaStore fires several changes per screenshot (insert,
 * pending cleared, thumbnail) and the gallery keeps indexing right after one. Changes are throttled, not
 * debounced: the first one is looked at almost at once (a debounce kept being pushed back by the
 * gallery's own changes and the card came ~4 s late), later ones at most every [THROTTLE_MS], and a
 * last look follows the final change. Each _ID is handled once.
 */
internal object EbbWatcher {
    private const val WINDOW_SEC = 15L
    private const val FIRST_MS = 40L
    private const val THROTTLE_MS = 150L

    @Volatile private var registered = false
    private lateinit var app: Context
    private val seen: MutableSet<Long> = Collections.synchronizedSet(LinkedHashSet())
    private val ignoredIds: MutableSet<Long> = Collections.synchronizedSet(HashSet())

    @Volatile private var scanQueued = false
    @Volatile private var lastScan = 0L
    private val scan = Runnable { scanQueued = false; lastScan = android.os.SystemClock.uptimeMillis(); scanNow() }

    private val observer by lazy {
        object : ContentObserver(Ebb.bg) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                if (!EbbStore.enabled(app)) return
                if (scanQueued) return
                scanQueued = true
                val since = android.os.SystemClock.uptimeMillis() - lastScan
                Ebb.bg.postDelayed(scan, if (since >= THROTTLE_MS) FIRST_MS else THROTTLE_MS - since)
            }
        }
    }

    fun register(c: Context) {
        if (registered) return
        synchronized(this) {
            if (registered) return
            app = c.applicationContext
            runCatching {
                app.contentResolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, observer)
                registered = true
                Ebb.bg.post { watchFolders() }
            }.onFailure { Log.w(Ebb.TAG, "observer", it) }
        }
    }

    // ---- the fast path: the screenshots folder itself
    // HyperOS writes the image (as ".pending-<n>-Screenshot_….jpg") ~0.15 s after the key press, but
    // MediaStore only shows the row to other apps ~3.5 s later, when it clears IS_PENDING. Watching the
    // folder (as Mark does) puts the card up at once; the MediaStore row, when it comes, is matched to it
    // by name and carries the choice (see Ebb.onEarly / Ebb.onScreenshot).
    private val folderWatchers = ArrayList<FileObserver>()
    private val PENDING_PREFIX = Regex("^\\.pending-\\d+-")

    private fun watchFolders() {
        if (folderWatchers.isNotEmpty() || !EbbMedia.canRead(app)) return
        val dirs = listOf(Environment.DIRECTORY_DCIM, Environment.DIRECTORY_PICTURES)
            .map { File(Environment.getExternalStoragePublicDirectory(it), "Screenshots") }
            .filter { it.isDirectory }
        for (dir in dirs) runCatching {
            val o = object : FileObserver(dir, CLOSE_WRITE or MOVED_TO) {
                override fun onEvent(event: Int, path: String?) {
                    val raw = path ?: return
                    if (raw.startsWith(".trashed-")) return
                    val name = raw.replace(PENDING_PREFIX, "")
                    if (name.startsWith(".")) return
                    val low = name.lowercase()
                    if (!(low.endsWith(".jpg") || low.endsWith(".jpeg") || low.endsWith(".png") || low.endsWith(".webp"))) return
                    val file = File(dir, raw)
                    Ebb.bg.post { if (EbbStore.enabled(app)) Ebb.onEarly(app, name, file) }
                }
            }
            o.startWatching()
            folderWatchers += o
        }.onFailure { Log.w(Ebb.TAG, "folder watch $dir", it) }
    }

    /** All files access (or photo access) was just granted: start watching the folder too. */
    fun refreshFolders() { if (registered) Ebb.bg.post { watchFolders() } }

    /** A screenshot Quiet itself put back (restore): not a new one. */
    fun ignore(id: Long) { ignoredIds += id; seen += id }
    fun ignored(id: Long) = id in ignoredIds

    private fun scanNow() {
        if (!EbbStore.enabled(app) || !EbbMedia.canRead(app)) return
        val nowSec = System.currentTimeMillis() / 1000
        val fresh = EbbMedia.query(app, nowSec - WINDOW_SEC, 10)
            .filter { it.id !in seen && EbbStore.find(app, it.id) == null }
            .sortedBy { it.addedSec } // oldest first, so the card ends on the newest
        for (shot in fresh) {
            seen += shot.id
            trim()
            Log.i(Ebb.TAG, "screenshot ${shot.id}")
            runCatching { Ebb.onScreenshot(app, shot) }.onFailure { Log.w(Ebb.TAG, "onScreenshot", it) }
        }
    }

    private fun trim() {
        synchronized(seen) {
            while (seen.size > 200) { val it = seen.iterator(); it.next(); it.remove() }
        }
    }
}
