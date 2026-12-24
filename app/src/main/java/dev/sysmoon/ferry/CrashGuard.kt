package dev.sysmoon.ferry

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.annotation.RequiresApi
import dev.sysmoon.ferry.player.PlayTarget
import dev.sysmoon.ferry.player.PlaybackState
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The most recent problem Ferry hit: a crash, or an error it caught and carried on from. */
data class CrashReport(
    val at: Long,
    /** True if it closed Ferry; false if Ferry logged it and kept going. */
    val fatal: Boolean,
    val error: String,
    val thread: String,
    val version: String,
    val stack: String,
    /** Crashes and caught errors since Ferry was installed. */
    val count: Int,
    /** Ferry reopened and went back to the channel after this crash. */
    val resumed: Boolean = false,
)

/** What Ferry leaves with Android for after it has gone: its version, and the channel that was on. */
internal data class ExitNote(val version: String, val channel: String?) {
    /** Android keeps at most 128 bytes. */
    fun encode(): ByteArray = "${version.take(40)}\n${channel.orEmpty()}".toByteArray().take(128).toByteArray()

    companion object {
        fun decode(bytes: ByteArray?): ExitNote? {
            val (version, channel) = bytes?.decodeToString()?.split('\n', limit = 2)?.takeIf { it.size == 2 } ?: return null
            return ExitNote(version, channel.ifEmpty { null })
        }
    }
}

/**
 * Crash protection.
 *  - A stray exception in background work is logged and recorded instead of closing Ferry
 *    ([handler], on the app scope).
 *  - A real crash is recorded, and if a live channel was on, Ferry reopens and resumes it when
 *    Android restarts the process (the foreground service is sticky), at most twice in 10 minutes
 *    so a crash loop can't keep it cycling.
 *  - Crashes in the decoder, freezes and being killed for memory never reach Ferry's own code, so
 *    those are read back from Android the next time Ferry starts (Android 11 and later).
 *  - Apart from that, opening Ferry doesn't go back to a channel that crashed it ([shouldResume]).
 *  - The last one is shown in Home Assistant ("Last crash" sensor) and at /api/debug/crash.
 */
object CrashGuard {
    private const val TAG = "FerryCrash"
    private const val PREFS = "ferry_crash"
    private const val RESUME_WITHIN_MS = 2 * 60_000L
    private const val MAX_RESUMES = 2
    private const val RESUME_WINDOW_MS = 10 * 60_000L
    /** Played this long since: the crash wasn't the channel, or it's over. */
    private const val STEADY_MS = 60_000L
    /** A channel isn't held responsible for longer than this. */
    private const val BLAME_MS = 24 * 3_600_000L

    private lateinit var prefs: SharedPreferences
    /** The channel on when Ferry last crashed, and when that was. */
    @Volatile private var blamed: Pair<String, Long>? = null
    /** Opens once Android's account of how Ferry last ended has been read. */
    private val exitsRead = CountDownLatch(1)
    private val _last = MutableStateFlow<CrashReport?>(null)
    val last: StateFlow<CrashReport?> = _last.asStateFlow()

    /** For the app scope: an exception escaping a background coroutine is recorded, not fatal. */
    val handler = CoroutineExceptionHandler { context, e ->
        Logs.e(TAG, "Caught error in background work ($context)", e)
        record(e, Thread.currentThread().name, fatal = false)
    }

    /** First thing in [FerryApp.onCreate], before the app graph exists. */
    fun install(context: Context) {
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        _last.value = read()
        blamed = prefs.getString("bad_channel", null)?.let { it to prefs.getLong("bad_at", 0) }
        // Off the main thread: the first screen is waiting.
        thread(name = "ferry-exits") {
            try { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) readExits(context) }
            catch (e: Exception) { Logs.w(TAG, "Couldn't read how Ferry last ended", e) }
            finally { exitsRead.countDown() }
        }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching {
                record(e, thread.name, fatal = true)
                // Remember what was on so the restarted process can put it back.
                val graph = (context.applicationContext as? FerryApp)?.graphOrNull
                val s = graph?.player?.state?.value
                val live = s?.channel != null && !s.catchup &&
                    (s.state == PlaybackState.PLAYING || s.state == PlaybackState.BUFFERING)
                val now = System.currentTimeMillis()
                if (live) blame(s!!.channel!!.id, now)
                val recent = prefs.getString("resumes", "").orEmpty().split(',')
                    .mapNotNull { it.toLongOrNull() }.filter { it > now - RESUME_WINDOW_MS }
                if (live && recent.size >= MAX_RESUMES) Logs.w(TAG, "Crashed ${recent.size + 1} times in 10 minutes: not reopening")
                if (live && recent.size < MAX_RESUMES) {
                    val id = s!!.channel!!.id
                    prefs.edit()
                        .putString("resume_channel", id)
                        .putLong("resume_at", now)
                        .putString("resumes", (recent + now).joinToString(","))
                        .commit() // the process is about to die: write now
                    // Android restarts the service only after a back-off (25 s+), so ask it to open
                    // Ferry on the channel in a couple of seconds instead.
                    reopenSoon(context, id)
                }
            }
            previous?.uncaughtException(thread, e)
        }
    }

    private fun reopenSoon(context: Context, channelId: String) {
        val intent = DeepLinks.playIntent(context, PlayTarget.Id(channelId))
        val pending = android.app.PendingIntent.getActivity(
            context, 7001, intent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        val alarms = context.getSystemService(android.app.AlarmManager::class.java)
        val at = System.currentTimeMillis() + 2_000
        // Exact alarms need extra permission from Android 12; a normal one is close enough there.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            alarms.set(android.app.AlarmManager.RTC_WAKEUP, at, pending)
        } else {
            alarms.setExact(android.app.AlarmManager.RTC_WAKEUP, at, pending)
        }
    }

    /**
     * False when [channelId] was on when Ferry last crashed and hasn't played for a minute since:
     * opening on it by itself would only crash again, every time. Picking it by hand still plays it.
     */
    fun shouldResume(channelId: String?): Boolean {
        // Read long before this is asked in practice; never worth holding the screen for.
        runCatching { exitsRead.await(300, TimeUnit.MILLISECONDS) }
        val (id, at) = blamed ?: return true
        return id != channelId || System.currentTimeMillis() - at > BLAME_MS
    }

    private fun blame(channelId: String, at: Long) {
        blamed = channelId to at
        prefs.edit().putString("bad_channel", channelId).putLong("bad_at", at).commit()
    }

    /**
     * Leaves a note with Android of which channel is on, to come back with the reason if the process
     * dies (kept by the system: nothing is written to disk). Forgives the channel once it plays steadily.
     */
    private suspend fun watch(graph: AppGraph) {
        val am = graph.context.getSystemService(ActivityManager::class.java)
        graph.player.state
            .map { s -> s.channel?.id?.takeIf { !s.catchup && (s.state == PlaybackState.PLAYING || s.state == PlaybackState.BUFFERING) } }
            .distinctUntilChanged()
            .collectLatest { id ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    runCatching { am.setProcessStateSummary(ExitNote(BuildConfig.VERSION_NAME, id).encode()) }
                }
                if (id != null && id == blamed?.first) {
                    delay(STEADY_MS)
                    blamed = null
                    prefs.edit().remove("bad_channel").remove("bad_at").apply()
                }
            }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun readExits(context: Context) {
        val am = context.getSystemService(ActivityManager::class.java)
        val exits = am.getHistoricalProcessExitReasons(context.packageName, 0, 8).sortedBy { it.timestamp }
        val seen = prefs.getLong("exits_seen", 0)
        // 1 when there are none yet (a new installation), so that the first one after this counts.
        prefs.edit().putLong("exits_seen", exits.lastOrNull()?.timestamp ?: maxOf(seen, 1)).apply()
        if (seen == 0L) return // the first look: what happened before Ferry kept count isn't news
        for (exit in exits.filter { it.timestamp > seen }) {
            val what = describeExit(exit.reason, exit.status, ActivityManager.isLowMemoryKillReportSupported()) ?: continue
            val note = ExitNote.decode(exit.processStateSummary)
            val frozen = exit.reason == ApplicationExitInfo.REASON_ANR
            val trace = if (frozen) runCatching { exit.traceInputStream?.bufferedReader()?.useLines(::mainThread) }.getOrNull() else null
            save(
                CrashReport(
                    at = exit.timestamp, fatal = true,
                    error = listOfNotNull(what, exit.description?.takeIf { it.isNotBlank() }).joinToString(": ").take(300),
                    thread = if (frozen) "main" else "", version = note?.version ?: BuildConfig.VERSION_NAME,
                    stack = trace ?: exit.toString().take(1_000), count = prefs.getInt("count", 0) + 1,
                )
            )
            Logs.w(TAG, "Last time, Ferry ended with: $what")
            // Being killed for memory isn't the channel's doing.
            if (exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE || frozen) note?.channel?.let { blame(it, exit.timestamp) }
        }
    }

    /**
     * What to call the way Ferry ended, or null when there is nothing to report: closed, stopped or
     * updated, or a crash in Ferry's own code, which was recorded as it happened.
     */
    internal fun describeExit(reason: Int, status: Int, saysLowMemory: Boolean): String? = when (reason) {
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "Crash in the system's own code (often the video decoder)"
        ApplicationExitInfo.REASON_ANR -> "Ferry stopped responding"
        ApplicationExitInfo.REASON_LOW_MEMORY -> LOW_MEMORY
        // Where the TV can't tell that it was memory, all it says is "killed" (signal 9).
        ApplicationExitInfo.REASON_SIGNALED -> LOW_MEMORY.takeIf { !saysLowMemory && status == 9 }
        else -> null
    }

    private const val LOW_MEMORY = "Closed by the TV to free memory"

    /** The main thread's part of a "stopped responding" trace: what it was stuck on. */
    internal fun mainThread(lines: Sequence<String>): String =
        lines.dropWhile { !it.startsWith("\"main\"") }.takeWhile { it.isNotBlank() }.joinToString("\n").take(4_000)

    /**
     * After the graph is up: if Ferry crashed mid-channel moments ago, make sure it's back on that
     * channel (normally the reopen alarm has already done it; this covers it not firing).
     */
    fun resumeAfterCrash(graph: AppGraph) {
        graph.scope.launch { watch(graph) }
        val id = prefs.getString("resume_channel", null) ?: return
        val at = prefs.getLong("resume_at", 0)
        prefs.edit().remove("resume_channel").remove("resume_at").apply()
        if (System.currentTimeMillis() - at > RESUME_WITHIN_MS) return
        graph.scope.launch {
            delay(4_000) // give the reopen alarm's deep link time to start the channel
            if (graph.player.state.value.channel == null) {
                Logs.i(TAG, "Reopening Ferry on the channel that was playing before the crash")
                graph.commands.play(PlayTarget.Id(id))
            } else Logs.i(TAG, "Back on the channel that was playing before the crash")
            _last.value?.let { r ->
                _last.value = r.copy(resumed = true)
                prefs.edit().putBoolean("resumed", true).apply()
            }
        }
    }

    fun record(e: Throwable, thread: String, fatal: Boolean) {
        if (!::prefs.isInitialized) return
        save(CrashReport(
            at = System.currentTimeMillis(),
            fatal = fatal,
            error = "${e.javaClass.simpleName}: ${e.message.orEmpty()}".take(300),
            thread = thread,
            version = BuildConfig.VERSION_NAME,
            stack = android.util.Log.getStackTraceString(e).take(4_000),
            count = prefs.getInt("count", 0) + 1,
        ))
    }

    private fun save(report: CrashReport) {
        prefs.edit()
            .putLong("at", report.at)
            .putBoolean("fatal", report.fatal)
            .putString("error", report.error)
            .putString("thread", report.thread)
            .putString("version", report.version)
            .putString("stack", report.stack)
            .putInt("count", report.count)
            .putBoolean("resumed", false)
            .commit()
        _last.value = report
    }

    private fun read(): CrashReport? {
        val at = prefs.getLong("at", 0).takeIf { it > 0 } ?: return null
        return CrashReport(
            at = at,
            fatal = prefs.getBoolean("fatal", true),
            error = prefs.getString("error", "").orEmpty(),
            thread = prefs.getString("thread", "").orEmpty(),
            version = prefs.getString("version", "").orEmpty(),
            stack = prefs.getString("stack", "").orEmpty(),
            count = prefs.getInt("count", 0),
            resumed = prefs.getBoolean("resumed", false),
        )
    }
}
