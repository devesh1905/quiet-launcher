package app.quiet.launcher.feature.ebb

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Ebb: screenshots that leave on a timer.
 *
 * A new screenshot brings up a small glass card offering 45 min / 2 h / 7 days / Keep.
 * When its time comes it leaves the gallery: with All files access it moves into Quiet's private
 * holding folder for 7 days (restorable), then is deleted; without it, a quiet notification asks once
 * for the whole batch through the system's delete prompt. Nothing about screenshots appears on Home or
 * the lock screen.
 *
 * Everything here runs on Ebb's own background thread ([bg]) except the card, which is on the main thread.
 */
object Ebb {
    internal const val TAG = "QuietEbb"
    private const val ACTION_TICK = "app.quiet.launcher.ebb.TICK"
    private const val CHANNEL = "ebb"
    private const val NOTIFY_ID = 5121
    private const val WORK = "quiet_ebb_catchup"
    /** A card that was never answered (process died) gets the default after this long. */
    private const val PENDING_GRACE_MS = 2 * 60_000L

    private val thread by lazy { HandlerThread("quiet-ebb").apply { start() } }
    internal val bg by lazy { Handler(thread.looper) }
    internal val main = Handler(Looper.getMainLooper())

    // ------------------------------------------------------------------ start

    /** From QuietApp.onCreate: the watcher (once per process), the catch-up job, the next alarm. */
    fun start(c: Context) {
        val app = c.applicationContext
        if (!EbbMedia.supported) return
        EbbWatcher.register(app)
        sync(app)
    }

    /** After a setting changes: the catch-up job runs while Ebb is on or anything is still waiting or held. */
    fun sync(c: Context) {
        val app = c.applicationContext
        val active = EbbStore.enabled(app) || EbbStore.snapshot(app).any { it.state in ACTIVE }
        val wm = WorkManager.getInstance(app)
        if (active) {
            wm.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP, PeriodicWorkRequestBuilder<EbbWorker>(15, TimeUnit.MINUTES).build())
        } else wm.cancelUniqueWork(WORK)
        bg.post { scheduleNext(app) }
        EbbWatcher.refreshFolders() // in case photo or All files access was just granted
    }

    private val ACTIVE = setOf(EbbState.PENDING, EbbState.WAITING, EbbState.DUE, EbbState.HELD)

    // ------------------------------------------------------------------ a new screenshot

    // ---- early cards (from the folder, before MediaStore shows the row). All on [bg].
    /** Final file name -> the provisional (negative) id its card was shown under. */
    private val early = LinkedHashMap<String, Long>()
    /** A choice made on an early card before its MediaStore row appeared. */
    private val earlyChoice = HashMap<Long, EbbChoice>()
    /** Provisional id -> the MediaStore id it turned out to be. */
    private val earlyReal = HashMap<Long, Long>()
    private var nextEarly = -1L

    /** On [bg]: the screenshot file was just written (folder watch): show the card now. */
    internal fun onEarly(c: Context, name: String, file: java.io.File) {
        if (early.containsKey(name)) return
        val locked = c.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        if (!Settings.canDrawOverlays(c) || locked) return // the MediaStore path applies the default
        val id = nextEarly--
        early[name] = id
        while (early.size > 50) early.remove(early.keys.first())
        val side = (96 * c.resources.displayMetrics.density).toInt()
        val thumb = EbbMedia.decodeFile(file.path, side)
            ?: run { Thread.sleep(120); EbbMedia.decodeFile(file.path, side) }
        Log.i(TAG, "early $name")
        main.post { EbbOverlay.get(c).show(id, thumb, EbbStore.choice(c), false) }
    }

    /** On [bg]: a screenshot was just taken (or the test hook asked). */
    internal fun onScreenshot(c: Context, shot: Shot, test: Boolean = false, dry: Boolean = false) {
        // Its card is already up (or was answered) from the folder watch: just bind the real id.
        val prov = if (test) null else early.remove(shot.displayName)
        if (prov != null) {
            EbbStore.upsert(c, EbbItem(shot.id, shot.displayName, shot.relativePath, shot.mime, shot.size, shot.addedSec, state = EbbState.PENDING))
            earlyReal[prov] = shot.id
            while (earlyReal.size > 50) earlyReal.remove(earlyReal.keys.first())
            earlyChoice.remove(prov)?.let { choose(c, listOf(shot.id), it) }
            return
        }
        if (!dry) EbbStore.upsert(
            c, EbbItem(shot.id, shot.displayName, shot.relativePath, shot.mime, shot.size, shot.addedSec, state = EbbState.PENDING),
        )
        val locked = c.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        if (!Settings.canDrawOverlays(c) || (locked && !test)) {
            // No card: the default applies straight away. Nothing shows over the lock screen.
            if (!dry) choose(c, listOf(shot.id), EbbStore.choice(c))
            return
        }
        val thumb = EbbMedia.thumbnail(c, shot.id, (96 * c.resources.displayMetrics.density).toInt())
        main.post { EbbOverlay.get(c).show(shot.id, thumb, EbbStore.choice(c), dry) }
    }

    // ------------------------------------------------------------------ choices

    /** Any thread. Applies a pill (or the default) to [ids]. */
    fun choose(c: Context, ids: Collection<Long>, choice: EbbChoice) {
        val app = c.applicationContext
        bg.post {
            // Early cards: a provisional id becomes its MediaStore id, or the choice waits for the row.
            val real = ids.mapNotNull { id ->
                if (id >= 0) id else earlyReal[id] ?: run { earlyChoice[id] = choice; null }
            }
            if (real.isEmpty()) return@post
            val now = System.currentTimeMillis()
            EbbStore.change(app, real) {
                if (choice.keeps) it.copy(state = EbbState.KEPT, deleteAt = 0L)
                else it.copy(state = EbbState.WAITING, deleteAt = now + choice.ms)
            }
            sync(app)
        }
    }

    /** Settings: keep one that was waiting. */
    fun keep(c: Context, id: Long) = choose(c, listOf(id), EbbChoice.KEEP)

    /**
     * Settings: leave now. With All files access it moves out straight away; without, the system's
     * delete prompt opens from [activity] (a settings page is in front, so it can start an activity).
     */
    fun leaveNow(c: Context, id: Long) {
        val app = c.applicationContext
        if (EbbMedia.allFiles(app)) {
            bg.post {
                EbbStore.change(app, listOf(id)) { it.copy(state = EbbState.WAITING, deleteAt = System.currentTimeMillis()) }
                tick(app)
            }
        } else {
            bg.post { EbbStore.change(app, listOf(id)) { it.copy(state = EbbState.DUE) } }
            runCatching { c.startActivity(EbbDeleteActivity.intent(c, longArrayOf(id)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }

    /** Settings: a held screenshot goes back into the gallery, and is kept. */
    fun restore(c: Context, id: Long, done: (Boolean) -> Unit = {}) {
        val app = c.applicationContext
        bg.post {
            val item = EbbStore.find(app, id)
            val newId = item?.let { EbbMedia.restore(app, it) { nid -> EbbWatcher.ignore(nid) } }
            if (item != null && newId != null) {
                EbbStore.update(app) { list ->
                    list.map {
                        if (it.mediaId == id) it.copy(mediaId = newId, state = EbbState.KEPT, heldPath = null, leftAt = 0L, touchedAt = System.currentTimeMillis())
                        else it
                    }
                }
            }
            scheduleNext(app)
            main.post { done(newId != null) }
        }
    }

    /** The delete prompt said yes: these left the gallery for good. */
    internal fun deleted(c: Context, ids: Collection<Long>) {
        val app = c.applicationContext
        bg.post {
            val now = System.currentTimeMillis()
            EbbStore.change(app, ids) { it.copy(state = EbbState.GONE, leftAt = now) }
            if (EbbStore.snapshot(app).none { it.state == EbbState.DUE }) cancelNotification(app)
            sync(app)
        }
    }

    // ------------------------------------------------------------------ the tide

    /**
     * On [bg]. Everything due leaves, held ones past 7 days are deleted, unanswered cards get the
     * default, and the next alarm is set.
     */
    internal fun tick(c: Context) {
        val now = System.currentTimeMillis()
        val def = EbbStore.choice(c)
        // Cards that never got an answer.
        val stale = EbbStore.snapshot(c).filter { it.state == EbbState.PENDING && now - it.touchedAt > PENDING_GRACE_MS && !EbbOverlay.showing(it.mediaId) }
        if (stale.isNotEmpty()) EbbStore.change(c, stale.map { it.mediaId }) {
            if (def.keeps) it.copy(state = EbbState.KEPT) else it.copy(state = EbbState.WAITING, deleteAt = now + def.ms)
        }

        val due = EbbStore.snapshot(c).filter { it.state == EbbState.WAITING && it.deleteAt <= now }
        if (due.isNotEmpty()) {
            if (EbbMedia.allFiles(c)) {
                for (item in due) when (val r = EbbMedia.hold(c, item)) {
                    is EbbMedia.HoldResult.Held -> EbbStore.change(c, listOf(item.mediaId)) { it.copy(state = EbbState.HELD, heldPath = r.path, leftAt = now) }
                    EbbMedia.HoldResult.Missing -> EbbStore.remove(c, listOf(item.mediaId)) // already gone from the gallery
                    EbbMedia.HoldResult.Failed -> EbbStore.change(c, listOf(item.mediaId)) { it.copy(deleteAt = now + 15 * 60_000L) } // try again later
                }
            } else {
                val missing = due.filterNot { EbbMedia.exists(c, it.mediaId) }.map { it.mediaId }
                if (missing.isNotEmpty()) EbbStore.remove(c, missing)
                val ready = due.map { it.mediaId } - missing.toSet()
                if (ready.isNotEmpty()) {
                    EbbStore.change(c, ready) { it.copy(state = EbbState.DUE) }
                    notifyDue(c)
                }
            }
        }

        // Seven days in the holding folder, then gone for good.
        val expired = EbbStore.snapshot(c).filter { it.state == EbbState.HELD && now - it.leftAt >= EbbStore.HOLD_MS }
        for (item in expired) {
            item.heldPath?.let { runCatching { File(it).delete() } }
            EbbStore.change(c, listOf(item.mediaId)) { it.copy(state = EbbState.GONE, heldPath = null) }
        }
        // Stray files whose record is gone (cleared data, a crash between steps).
        val known = EbbStore.snapshot(c).mapNotNull { it.heldPath }.toSet()
        EbbMedia.holdDir(c).listFiles()?.forEach { f ->
            if (f.absolutePath !in known && now - f.lastModified() > EbbStore.HOLD_MS) f.delete()
        }
        scheduleNext(c)
    }

    /**
     * On [bg], from the 15-minute job: screenshots taken while Quiet's process wasn't running (so no
     * card was shown) get the default, as if the card had timed out.
     */
    internal fun catchUp(c: Context) {
        if (!EbbStore.enabled(c) || !EbbMedia.canRead(c)) return
        val nowSec = System.currentTimeMillis() / 1000
        val since = maxOf(EbbStore.lastScanSec(c), EbbStore.enabledSinceSec(c), nowSec - 2 * 86_400L)
        // The last minute is the watcher's: it may be showing a card for it right now.
        val horizon = nowSec - 60
        val known = EbbStore.snapshot(c).map { it.mediaId }.toSet()
        val missed = EbbMedia.query(c, since, 200).filter { it.addedSec <= horizon && it.id !in known && !EbbWatcher.ignored(it.id) }
        if (missed.isNotEmpty()) {
            val def = EbbStore.choice(c)
            val now = System.currentTimeMillis()
            EbbStore.update(c) { list ->
                list + missed.map { s ->
                    EbbItem(
                        s.id, s.displayName, s.relativePath, s.mime, s.size, s.addedSec,
                        deleteAt = if (def.keeps) 0L else maxOf(now, s.addedSec * 1000 + def.ms),
                        state = if (def.keeps) EbbState.KEPT else EbbState.WAITING,
                    )
                }
            }
            Log.i(TAG, "catch-up: ${missed.size} missed screenshots")
        }
        EbbStore.setLastScanSec(c, maxOf(since, horizon))
    }

    // ------------------------------------------------------------------ alarm

    private fun pi(c: Context) = PendingIntent.getBroadcast(
        c, ACTION_TICK.hashCode(), Intent(c, EbbAlarmReceiver::class.java).setAction(ACTION_TICK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** One exact alarm at the earliest moment something has to happen (as SoundTimers does). */
    private fun scheduleNext(c: Context) {
        val list = EbbStore.snapshot(c)
        val next = (list.filter { it.state == EbbState.WAITING }.map { it.deleteAt } +
            list.filter { it.state == EbbState.HELD }.map { it.leftAt + EbbStore.HOLD_MS }).minOrNull()
        val am = c.getSystemService(AlarmManager::class.java)
        if (next == null) { am.cancel(pi(c)); return }
        val at = maxOf(next, System.currentTimeMillis() + 1_000L)
        val exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
        runCatching {
            if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi(c))
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi(c))
        }.onFailure { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi(c)) }
    }

    // ------------------------------------------------------------------ the one notification

    /** "3 screenshots are ready to leave · Review". Hidden on the lock screen; never on Home. */
    private fun notifyDue(c: Context) {
        val n = EbbStore.snapshot(c).count { it.state == EbbState.DUE }
        if (n == 0) return
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Screenshots ready to leave", NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false); lockscreenVisibility = Notification.VISIBILITY_SECRET
        })
        val open = PendingIntent.getActivity(
            c, NOTIFY_ID, EbbDeleteActivity.intent(c, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = if (n == 1) "1 screenshot is ready to leave" else "$n screenshots are ready to leave"
        val note = NotificationCompat.Builder(c, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setContentTitle(title)
            .setContentText("Review")
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOnlyAlertOnce(true).setAutoCancel(true)
            .setContentIntent(open)
            .build()
        runCatching { nm.notify(NOTIFY_ID, note) }
    }

    internal fun cancelNotification(c: Context) {
        runCatching { c.getSystemService(NotificationManager::class.java).cancel(NOTIFY_ID) }
    }

    // ------------------------------------------------------------------ test hook

    /** adb: show the card for the newest screenshot. [dry]: nothing saved or scheduled. */
    fun test(c: Context, dry: Boolean) {
        val app = c.applicationContext
        bg.post {
            val shot = EbbMedia.newest(app)
            if (shot == null) { Log.w(TAG, "test: no screenshot found (photos access: ${EbbMedia.canRead(app)})"); return@post }
            Log.i(TAG, "test: ${shot.displayName} dry=$dry")
            onScreenshot(app, shot, test = true, dry = dry)
        }
    }
}

class EbbAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val app = context.applicationContext
        Ebb.bg.post {
            try { Ebb.tick(app) } catch (t: Throwable) { Log.w(Ebb.TAG, "tick", t) } finally { pending.finish() }
        }
    }
}

/** Every 15 minutes while Ebb has work: missed screenshots, anything the alarm didn't reach, the 7-day purge. */
class EbbWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext
        val done = kotlinx.coroutines.CompletableDeferred<Unit>()
        Ebb.bg.post {
            try { Ebb.catchUp(app); Ebb.tick(app) } catch (t: Throwable) { Log.w(Ebb.TAG, "worker", t) } finally { done.complete(Unit) }
        }
        done.await()
        return Result.success()
    }
}
