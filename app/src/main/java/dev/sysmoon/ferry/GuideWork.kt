package dev.sysmoon.ferry

import dev.sysmoon.ferry.data.SourceEntity
import dev.sysmoon.ferry.data.SourceType
import dev.sysmoon.ferry.player.PlaybackState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What to bring up to date: playlists to download again (by source id), the guides alone of others whose guide
 * failed last time, the Sky layout, the gaps in the guide.
 */
data class GuideJobs(
    val sources: Set<Long> = emptySet(), val sky: Boolean = false, val gaps: Boolean = false, val guides: Set<Long> = emptySet(),
) {
    val none: Boolean get() = sources.isEmpty() && guides.isEmpty() && !sky && !gaps
    operator fun plus(o: GuideJobs) = GuideJobs(sources + o.sources, sky || o.sky, gaps || o.gaps, guides + o.guides)

    /** What is left once [done] is: downloading a playlist ends with the layout and the gaps. */
    operator fun minus(done: GuideJobs): GuideJobs {
        val all = done.sources.isNotEmpty()
        return GuideJobs(sources - done.sources, sky && !done.sky && !all, gaps && !done.gaps && !all, guides - done.guides - done.sources)
    }
}

/**
 * Reloading playlists, matching the Sky layout and filling guide gaps is minutes of CPU and I/O on a
 * TV, so it waits here until nothing is playing (two hours at most). Requests that pile up meanwhile
 * become one pass, and two passes never run at once.
 */
class GuideWork(
    private val scope: CoroutineScope,
    /** Something is playing or starting to. The first value is how things stand now. */
    private val playing: Flow<Boolean>,
    private val longestWaitMs: Long = 2 * 3_600_000L,
    /** After playback stops: whoever stopped it may be about to put something else on. */
    private val settleMs: Long = 20_000L,
    /** Saving on the phone asks for several of these in a row. */
    private val gatherMs: Long = 1_500L,
    private val failed: (Throwable) -> Unit = { Logs.w("GuideWork", "Guide work failed", it) },
    private val work: suspend (GuideJobs) -> Unit,
) {
    private val onePass = Mutex()
    private var queued = GuideJobs()
    private var worker: Job? = null
    /** In hand, or next in line because someone asked. A source can be in here twice. */
    private val asked = ArrayList<GuideJobs>()

    /** Runs [jobs] once nothing is playing. */
    @Synchronized fun later(jobs: GuideJobs) {
        queued += jobs
        if (worker == null && !queued.none) worker = scope.launch { workThrough() }
    }

    /** Somebody pressed a button for [jobs]: straight away, whatever is playing, or after the pass already running. */
    fun start(jobs: GuideJobs) {
        if (jobs.none) return
        note(jobs, true)
        scope.launch { try { pass(jobs) } finally { note(jobs, false) } }
    }

    /**
     * Runs [jobs] while the caller waits, and returns true. When a pass is already running, or something
     * is playing and [whilePlaying] is false, queues them and returns false.
     */
    suspend fun now(jobs: GuideJobs, whilePlaying: Boolean): Boolean {
        if (!whilePlaying && playing.first()) { later(jobs); return false }
        if (!onePass.tryLock()) { if (whilePlaying) start(jobs) else later(jobs); return false }
        note(jobs, true)
        try { run(jobs) } finally { onePass.unlock(); note(jobs, false) }
        return true
    }

    /** Being done now, or next. */
    @Synchronized fun underway(): GuideJobs = asked.fold(GuideJobs(), GuideJobs::plus)

    /** Held back until nothing is playing. */
    @Synchronized fun waiting(): GuideJobs = queued

    private suspend fun workThrough() {
        delay(gatherMs)
        while (true) {
            if (finished()) return
            awaitQuiet()
            val jobs = take()
            if (!jobs.none) try { pass(jobs) } finally { note(jobs, false) }
        }
    }

    @Synchronized private fun finished(): Boolean = queued.none.also { if (it) worker = null }
    @Synchronized private fun take(): GuideJobs = queued.also { queued = GuideJobs(); asked += it }
    @Synchronized private fun note(jobs: GuideJobs, on: Boolean) { if (on) asked += jobs else asked -= jobs }
    @Synchronized private fun drop(done: GuideJobs) { queued -= done }

    private suspend fun pass(jobs: GuideJobs) {
        onePass.lock()
        try { run(jobs) } finally { onePass.unlock() }
    }

    private suspend fun run(jobs: GuideJobs) {
        drop(jobs) // the same thing waiting for its turn is about to be done
        try { work(jobs) } catch (e: Throwable) {
            // Whatever it was (out of memory, a time-out inside), the next pass still gets its turn.
            currentCoroutineContext().ensureActive()
            failed(e)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun awaitQuiet() {
        if (!playing.first()) return
        withTimeoutOrNull(longestWaitMs) {
            playing.mapLatest { on -> if (!on) delay(settleMs); !on }.first { it }
        }
    }

    companion object {
        fun of(g: AppGraph) = GuideWork(
            g.scope,
            g.player.state.map { it.state == PlaybackState.PLAYING || it.state == PlaybackState.BUFFERING }.distinctUntilChanged(),
        ) { jobs ->
            if (jobs.sources.isNotEmpty() || jobs.guides.isNotEmpty()) g.repository.refreshAll(jobs.sources, jobs.guides)
            if (jobs.sources.isEmpty()) {
                if (jobs.sky) g.repository.applySky()
                if (jobs.gaps) g.repository.fillGuideGaps()
            }
        }

        /**
         * The sources whose time has come, and the guides that failed and are worth another try. One that can't
         * load without its login isn't tried until it has it.
         */
        fun due(sources: List<SourceEntity>, now: Long): GuideJobs {
            val (due, rest) = sources.filter { !it.needsLogin }.partition { now - it.lastRefreshed > it.refreshHours * 3_600_000L }
            return GuideJobs(due.map { it.id }.toSet(), guides = rest.filter { it.guideRetryAt in 1..now }.map { it.id }.toSet())
        }

        /** Everything again, because someone asked for it. */
        fun everything(sources: List<SourceEntity>) = GuideJobs(sources.filter { !it.needsLogin }.map { it.id }.toSet())
    }
}

/** Came from an export without passwords, which left out the link or login it can't load without. */
val SourceEntity.needsLogin: Boolean get() = when (type) {
    SourceType.M3U -> url.isBlank()
    SourceType.XTREAM -> url.isBlank() || username.isNullOrBlank()
    SourceType.BBC -> false
}
