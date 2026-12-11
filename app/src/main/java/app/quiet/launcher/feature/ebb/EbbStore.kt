package app.quiet.launcher.feature.ebb

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.util.Calendar

/** What happens to a screenshot if nothing else is chosen; also the four pills on the card. */
enum class EbbChoice(val pill: String, val ms: Long) {
    MIN45("45 min", 45 * 60_000L),
    H2("2 h", 2 * 3_600_000L),
    D7("7 days", 7 * 86_400_000L),
    KEEP("Keep", 0L);

    val keeps get() = this == KEEP
}

@Serializable
enum class EbbState {
    /** The card is up and nothing is chosen yet. */
    PENDING,
    /** Leaves at [EbbItem.deleteAt]. */
    WAITING,
    /** Its time came but there is no All files access: waits for the one system prompt. */
    DUE,
    /** Out of the gallery, in Quiet's private holding folder until 7 days pass. */
    HELD,
    /** Gone for good. Kept as a record (size, when) for "Freed this month", then pruned. */
    GONE,
    /** The owner chose to keep it. Remembered so the catch-up never schedules it again. */
    KEPT,
}

@Serializable
data class EbbItem(
    val mediaId: Long,
    val displayName: String,
    val relativePath: String,
    val mime: String = "image/png",
    val size: Long = 0L,
    /** MediaStore DATE_ADDED, in seconds. */
    val addedSec: Long = 0L,
    val deleteAt: Long = 0L,
    val state: EbbState,
    val heldPath: String? = null,
    /** When it left the gallery (held or deleted); 0 if it never did. */
    val leftAt: Long = 0L,
    /** When the record last changed: used to prune old GONE / KEPT records. */
    val touchedAt: Long = System.currentTimeMillis(),
)

/**
 * Ebb's settings and its small list of screenshots, as JSON in SharedPreferences. A handful of
 * entries at most, so the whole list is read and written at once, under one lock.
 */
object EbbStore {
    private const val PREFS = "ebb"
    const val HOLD_MS = 7 * 86_400_000L
    private const val PRUNE_MS = 40 * 86_400_000L

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val listSer = ListSerializer(EbbItem.serializer())
    private val lock = Any()
    private val _items = MutableStateFlow<List<EbbItem>>(emptyList())
    private var loaded = false

    fun prefs(c: Context): SharedPreferences = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ------------------------------------------------------------------ settings

    fun enabled(c: Context) = prefs(c).getBoolean("on", false)
    fun choice(c: Context): EbbChoice =
        runCatching { EbbChoice.valueOf(prefs(c).getString("default", EbbChoice.MIN45.name)!!) }.getOrDefault(EbbChoice.MIN45)

    /** Seconds: the catch-up only ever looks at screenshots taken after the feature was turned on. */
    fun enabledSinceSec(c: Context) = prefs(c).getLong("since", 0L)
    fun lastScanSec(c: Context) = prefs(c).getLong("last_scan", 0L)
    fun setLastScanSec(c: Context, s: Long) = prefs(c).edit().putLong("last_scan", s).apply()

    fun setEnabled(c: Context, on: Boolean) {
        val e = prefs(c).edit().putBoolean("on", on)
        if (on) e.putLong("since", System.currentTimeMillis() / 1000).putLong("last_scan", System.currentTimeMillis() / 1000)
        e.apply()
        _settingsVersion.value++
    }
    fun setChoice(c: Context, ch: EbbChoice) { prefs(c).edit().putString("default", ch.name).apply(); _settingsVersion.value++ }

    private val _settingsVersion = MutableStateFlow(0)
    /** Bumps whenever a setting changes, so the settings page can re-read them. */
    val settingsVersion: StateFlow<Int> = _settingsVersion

    // ------------------------------------------------------------------ items

    fun items(c: Context): StateFlow<List<EbbItem>> { ensure(c); return _items }
    fun snapshot(c: Context): List<EbbItem> { ensure(c); return _items.value }
    fun find(c: Context, id: Long): EbbItem? = snapshot(c).firstOrNull { it.mediaId == id }

    private fun ensure(c: Context) {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            val raw = prefs(c).getString("items", null)
            _items.value = if (raw == null) emptyList() else runCatching { json.decodeFromString(listSer, raw) }
                .onFailure { Log.w(TAG, "items unreadable, starting empty", it) }.getOrDefault(emptyList())
            loaded = true
        }
    }

    /** Atomically replaces the list with [t] of it; prunes old records on the way. */
    fun update(c: Context, t: (List<EbbItem>) -> List<EbbItem>): List<EbbItem> {
        ensure(c)
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val next = t(_items.value).filterNot {
                (it.state == EbbState.GONE || it.state == EbbState.KEPT) && now - it.touchedAt > PRUNE_MS
            }
            _items.value = next
            prefs(c).edit().putString("items", json.encodeToString(listSer, next)).apply()
            return next
        }
    }

    fun upsert(c: Context, item: EbbItem) = update(c) { list -> list.filterNot { it.mediaId == item.mediaId } + item }

    fun change(c: Context, ids: Collection<Long>, f: (EbbItem) -> EbbItem) =
        update(c) { list -> list.map { if (it.mediaId in ids) f(it).copy(touchedAt = System.currentTimeMillis()) else it } }

    fun remove(c: Context, ids: Collection<Long>) = update(c) { list -> list.filterNot { it.mediaId in ids } }

    /** Bytes that left the gallery since the first of this month. */
    fun freedThisMonth(list: List<EbbItem>): Long {
        val cal = Calendar.getInstance().apply {
            set(Calendar.DAY_OF_MONTH, 1); set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val from = cal.timeInMillis
        return list.filter { (it.state == EbbState.HELD || it.state == EbbState.GONE) && it.leftAt >= from }.sumOf { it.size }
    }

    private const val TAG = "QuietEbb"
}
