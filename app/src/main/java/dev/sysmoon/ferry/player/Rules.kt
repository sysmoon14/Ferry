package dev.sysmoon.ferry.player

/**
 * A run of channel up/down presses. The list is read once and each press moves on from the last,
 * so three quick presses are three channels, however far the first one's tuning has got.
 */
class ZapRun(private val ids: List<String>, from: String?) {
    private var index = ids.indexOf(from)

    /** The channel [by] places on, wrapping at the ends; null when there is nothing to move through. */
    fun move(by: Int): String? {
        if (ids.isEmpty()) return null
        index = if (index < 0) 0 else Math.floorMod(index + by, ids.size)
        return ids[index]
    }
}

/** What to do when a recording stops playing. */
enum class AfterRecording {
    /** The connection dropped part-way: carry on from the same place. */
    RESUME,
    /** It finished: play what was on after it. */
    NEXT,
    /** Caught up with the broadcast, or the recordings won't play: the live channel. */
    LIVE,
}

/**
 * [position] into a programme [length] long, after [played] of watching (all ms). [stillOn]: the
 * programme hasn't finished being broadcast. Never answers RESUME or NEXT twice running for a
 * recording that stops as soon as it starts, so a broken archive can't be raced through.
 */
fun afterRecording(position: Long, length: Long, played: Long, stillOn: Boolean): AfterRecording = when {
    stillOn -> AfterRecording.LIVE
    position >= length - END_SLACK_MS -> AfterRecording.NEXT
    played >= WORKING_MS -> AfterRecording.RESUME
    position >= WORKING_MS -> AfterRecording.NEXT // shorter than its listing
    else -> AfterRecording.LIVE
}

/** Recordings often stop a little before the listed end. */
private const val END_SLACK_MS = 3 * 60_000L
/** Played this long, a recording counts as working. */
private const val WORKING_MS = 60_000L

/**
 * Whether live TV paused [away] ms ago should carry on from the archive. The player goes on filling
 * its buffer for a while ([loading]) and can simply play on; after that the provider hangs up.
 */
fun carryOnFromArchive(away: Long, loading: Boolean): Boolean = away > PAUSE_KEPT_MS && !loading

private const val PAUSE_KEPT_MS = 30_000L
