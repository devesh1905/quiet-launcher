package app.quiet.launcher.feature.art.zoom

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.util.Log
import android.util.LruCache
import androidx.compose.runtime.mutableIntStateOf
import app.quiet.launcher.core.model.Artwork
import app.quiet.launcher.feature.art.ArtHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.io.File

/**
 * The full-resolution pixels behind a painting, for the lock screen close-up.
 *  - Art Institute of Chicago: the original (often 6-9k px) as 256-px IIIF tiles, fetched only where you look.
 *  - The Met: the original file; Cleveland: its 3400-px print file (downloaded once into the cache).
 *  - Your own pictures and pins: the cached file itself.
 * Any network is fine (the owner is on unlimited mobile data).
 */
sealed interface HiSource {
    val w: Int
    val h: Int
    /** Tile edge in source px at level 1 (the decode / fetch unit). */
    val tile: Int
}

class IiifSource(val base: String, override val w: Int, override val h: Int) : HiSource { override val tile = 256 }
class FileSource(val path: String, override val w: Int, override val h: Int) : HiSource { override val tile = 512 }

object HiRes {
    private const val TAG = "QuietZoom"
    private val http by lazy { ArtHttp() }
    private val memo = HashMap<String, HiSource>()

    suspend fun resolve(context: Context, art: Artwork): HiSource? = withContext(Dispatchers.IO) {
        memo[art.id]?.let { return@withContext it }
        val id = art.id
        val src = runCatching {
            when {
                id.startsWith("aic_") -> aic(id.removePrefix("aic_"))
                id.startsWith("met_") -> met(context, id.removePrefix("met_"))
                id.startsWith("cma_") -> cma(context, id.removePrefix("cma_"))
                else -> null
            }
        }.onFailure { Log.w(TAG, "resolve $id failed", it) }.getOrNull() ?: local(art.imagePath)
        if (src != null) memo[id] = src
        src
    }

    private fun json(url: String): JSONObject? = url.toHttpUrlOrNull()?.let { http.getString(it) }?.let { JSONObject(it) }

    private fun aic(id: String): HiSource? {
        val imageId = json("https://api.artic.edu/api/v1/artworks/$id?fields=image_id")
            ?.optJSONObject("data")?.optString("image_id")?.takeIf { it.isNotBlank() } ?: return null
        val base = "https://www.artic.edu/iiif/2/$imageId"
        val info = json("$base/info.json") ?: return null
        val w = info.optInt("width"); val h = info.optInt("height")
        return if (w > 0 && h > 0) IiifSource(base, w, h) else null
    }

    private fun met(context: Context, id: String): HiSource? {
        val url = json("https://collectionapi.metmuseum.org/public/collection/v1/objects/$id")
            ?.optString("primaryImage")?.takeIf { it.isNotBlank() } ?: return null
        return download(context, "met_$id", url)
    }

    private fun cma(context: Context, id: String): HiSource? {
        val url = json("https://openaccess-api.clevelandart.org/api/artworks/$id")
            ?.optJSONObject("data")?.optJSONObject("images")?.optJSONObject("print")?.optString("url")
            ?.takeIf { it.isNotBlank() } ?: return null
        return download(context, "cma_$id", url)
    }

    private fun download(context: Context, key: String, url: String): HiSource? {
        val dir = File(context.cacheDir, "art_hi").apply { mkdirs() }
        val f = File(dir, "$key.jpg")
        if (!f.exists() || f.length() < 1000) {
            val bytes = http.getBytes(url, 30L * 1024 * 1024) ?: return null
            val tmp = File(dir, "$key.tmp"); tmp.writeBytes(bytes)
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
            // Keep the cache small: the newest 8 originals.
            dir.listFiles { x -> x.name.endsWith(".jpg") }?.sortedByDescending { it.lastModified() }?.drop(8)?.forEach { it.delete() }
        }
        return local(f.absolutePath)
    }

    private fun local(path: String): HiSource? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, o)
        return if (o.outWidth > 0 && o.outHeight > 0) FileSource(path, o.outWidth, o.outHeight) else null
    }
}

/**
 * Tiles of one [HiSource] at power-of-two levels ([level] = source px per tile px). Loads off the main
 * thread (4 at a time), keeps ~64 MB in memory, and bumps [version] so the close-up redraws.
 */
class TileCache(private val src: HiSource, private val scope: CoroutineScope) {
    val version = mutableIntStateOf(0)
    private val lru = object : LruCache<String, Bitmap>(64 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val inFlight = HashSet<String>()
    private val gate = Semaphore(4)
    private val http by lazy { ArtHttp() }
    private var decoder: BitmapRegionDecoder? = null

    fun cols(level: Int) = (src.w + src.tile * level - 1) / (src.tile * level)
    fun rows(level: Int) = (src.h + src.tile * level - 1) / (src.tile * level)

    /** The tile if it is in memory; otherwise null, and it starts loading. */
    fun get(level: Int, tx: Int, ty: Int): Bitmap? {
        val key = "$level/$tx/$ty"
        lru.get(key)?.let { return it }
        synchronized(inFlight) { if (!inFlight.add(key)) return null }
        scope.launch(Dispatchers.IO) {
            val bmp = gate.withPermit { runCatching { load(level, tx, ty) }.getOrNull() }
            synchronized(inFlight) { inFlight.remove(key) }
            if (bmp != null) { lru.put(key, bmp); withContext(Dispatchers.Main) { version.intValue++ } }
        }
        return null
    }

    /** Only from memory (for the coarser level under a tile that is still loading). */
    fun peek(level: Int, tx: Int, ty: Int): Bitmap? = lru.get("$level/$tx/$ty")

    private fun load(level: Int, tx: Int, ty: Int): Bitmap? {
        val span = src.tile * level
        val x0 = tx * span; val y0 = ty * span
        val w = minOf(span, src.w - x0); val h = minOf(span, src.h - y0)
        if (w <= 0 || h <= 0) return null
        return when (src) {
            is IiifSource -> {
                val outW = ((w + level - 1) / level).coerceAtLeast(1)
                http.getBytes("${src.base}/$x0,$y0,$w,$h/$outW,/0/default.jpg", 4L * 1024 * 1024)
                    ?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
            }
            is FileSource -> {
                val d = synchronized(this) {
                    decoder ?: @Suppress("DEPRECATION") BitmapRegionDecoder.newInstance(src.path, false).also { decoder = it }
                } ?: return null
                d.decodeRegion(android.graphics.Rect(x0, y0, x0 + w, y0 + h), BitmapFactory.Options().apply { inSampleSize = level })
            }
        }
    }

    fun close() { lru.evictAll(); synchronized(this) { decoder?.recycle(); decoder = null } }
}
