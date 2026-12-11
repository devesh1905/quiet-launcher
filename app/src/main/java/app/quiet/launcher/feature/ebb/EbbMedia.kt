package app.quiet.launcher.feature.ebb

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import androidx.core.content.ContextCompat
import java.io.File

/** One screenshot row from MediaStore. */
data class Shot(
    val id: Long,
    val displayName: String,
    val relativePath: String,
    val mime: String,
    val size: Long,
    val addedSec: Long,
    /** The real path (DATA), when MediaStore still gives one. */
    val path: String?,
) {
    val uri: Uri get() = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
}

/** MediaStore reads and writes for Ebb: finding screenshots, holding and restoring. */
object EbbMedia {
    private const val TAG = "QuietEbb"

    /** Ebb leans on MediaStore.createDeleteRequest and All files access, both Android 11+. */
    val supported: Boolean get() = Build.VERSION.SDK_INT >= 30

    val readPermission: String
        get() = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE

    fun canRead(c: Context) =
        ContextCompat.checkSelfPermission(c, readPermission) == PackageManager.PERMISSION_GRANTED || allFiles(c)

    fun allFiles(c: Context): Boolean = Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()

    // ------------------------------------------------------------------ finding screenshots

    /**
     * Screenshots (not recordings: only the images collection is read), finished (IS_PENDING = 0),
     * added at or after [sinceSec], newest first.
     */
    @Suppress("DEPRECATION") // DATA: still readable, used only as a fallback path
    fun query(c: Context, sinceSec: Long, limit: Int = 20): List<Shot> {
        if (!supported) return emptyList()
        val cols = arrayOf(
            MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.MIME_TYPE, MediaStore.Images.Media.SIZE, MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.DATA,
        )
        val sel = "${MediaStore.Images.Media.DATE_ADDED} >= ? AND ${MediaStore.Images.Media.IS_PENDING} = 0 AND " +
            "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?"
        val out = ArrayList<Shot>()
        runCatching {
            c.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cols, sel, arrayOf(sinceSec.toString(), "%screenshots%"),
                "${MediaStore.Images.Media.DATE_ADDED} DESC",
            )?.use { cur ->
                while (cur.moveToNext() && out.size < limit) {
                    val rel = cur.getString(2).orEmpty()
                    if (!rel.contains("screenshots", ignoreCase = true)) continue // LIKE is ASCII case-insensitive; be sure
                    out += Shot(
                        id = cur.getLong(0), displayName = cur.getString(1).orEmpty(), relativePath = rel,
                        mime = cur.getString(3) ?: "image/png", size = cur.getLong(4), addedSec = cur.getLong(5),
                        path = cur.getString(6),
                    )
                }
            }
        }.onFailure { Log.w(TAG, "query", it) }
        return out
    }

    fun newest(c: Context): Shot? = query(c, 0L, 1).firstOrNull()

    fun exists(c: Context, id: Long): Boolean = runCatching {
        c.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Images.Media._ID),
            "${MediaStore.Images.Media._ID} = ?", arrayOf(id.toString()), null,
        )?.use { it.count > 0 } ?: false
    }.getOrDefault(false)

    fun uriOf(id: Long): Uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)

    // ------------------------------------------------------------------ thumbnails

    /** A small bitmap of a screenshot still in the gallery, or of one in the holding folder. */
    fun thumbnail(c: Context, item: EbbItem, maxSide: Int): Bitmap? =
        item.heldPath?.let { decodeFile(it, maxSide) } ?: thumbnail(c, item.mediaId, maxSide)

    fun thumbnail(c: Context, id: Long, maxSide: Int): Bitmap? = runCatching {
        if (Build.VERSION.SDK_INT >= 29) c.contentResolver.loadThumbnail(uriOf(id), Size(maxSide, maxSide), null)
        else null
    }.getOrNull() ?: runCatching {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        c.contentResolver.openInputStream(uriOf(id))?.use { BitmapFactory.decodeStream(it, null, o) }
        val s = sample(o.outWidth, o.outHeight, maxSide)
        c.contentResolver.openInputStream(uriOf(id))?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = s }) }
    }.getOrNull()

    internal fun decodeFile(path: String, maxSide: Int): Bitmap? = runCatching {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, o)
        BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample(o.outWidth, o.outHeight, maxSide) })
    }.getOrNull()

    private fun sample(w: Int, h: Int, maxSide: Int): Int {
        var s = 1
        while (maxOf(w, h) / (s * 2) >= maxSide) s *= 2
        return s
    }

    // ------------------------------------------------------------------ leaving and coming back

    fun holdDir(c: Context) = File(c.filesDir, "ebb").apply { mkdirs() }

    sealed interface HoldResult { data class Held(val path: String) : HoldResult; data object Missing : HoldResult; data object Failed : HoldResult }

    /** With All files access: copy into the private holding folder, then take it out of the gallery. */
    fun hold(c: Context, item: EbbItem): HoldResult {
        if (!exists(c, item.mediaId)) return HoldResult.Missing
        val dest = File(holdDir(c), "${item.mediaId}-${item.displayName.replace('/', '_')}")
        return try {
            val copied = c.contentResolver.openInputStream(uriOf(item.mediaId))?.use { i -> dest.outputStream().use { i.copyTo(it) } }
            if (copied == null || dest.length() == 0L) { dest.delete(); return HoldResult.Failed }
            if (!deleteRow(c, item)) { dest.delete(); return HoldResult.Failed }
            HoldResult.Held(dest.absolutePath)
        } catch (t: Throwable) {
            Log.w(TAG, "hold ${item.mediaId}", t); dest.delete(); HoldResult.Failed
        }
    }

    private fun deleteRow(c: Context, item: EbbItem): Boolean {
        val n = runCatching { c.contentResolver.delete(uriOf(item.mediaId), null, null) }
            .onFailure { Log.w(TAG, "delete row", it) }.getOrDefault(0)
        if (n > 0) return true
        // Fall back to the file itself, then let the scanner drop the row.
        val path = File(Environment.getExternalStorageDirectory(), item.relativePath.trimEnd('/') + "/" + item.displayName)
        if (path.exists() && path.delete()) {
            MediaScannerConnection.scanFile(c, arrayOf(path.absolutePath), null, null)
            return true
        }
        return !exists(c, item.mediaId)
    }

    /** Puts a held screenshot back where it was (or Pictures/Screenshots); returns its new MediaStore id. */
    fun restore(c: Context, item: EbbItem, beforePublish: (Long) -> Unit): Long? {
        if (Build.VERSION.SDK_INT < 29) return null
        val src = item.heldPath?.let(::File)?.takeIf { it.exists() } ?: return null
        val rel = item.relativePath.takeIf { it.isNotBlank() } ?: "Pictures/Screenshots/"
        val cr = c.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, item.displayName)
            put(MediaStore.Images.Media.MIME_TYPE, item.mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, rel)
            if (item.addedSec > 0) put(MediaStore.Images.Media.DATE_TAKEN, item.addedSec * 1000)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = runCatching { cr.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values) }
            .onFailure { Log.w(TAG, "restore insert", it) }.getOrNull() ?: return null
        val id = ContentUris.parseId(uri)
        beforePublish(id) // so the watcher doesn't greet it as a new screenshot
        return try {
            cr.openOutputStream(uri)?.use { o -> src.inputStream().use { it.copyTo(o) } } ?: error("no stream")
            cr.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            src.delete()
            id
        } catch (t: Throwable) {
            Log.w(TAG, "restore write", t)
            runCatching { cr.delete(uri, null, null) }
            null
        }
    }
}
