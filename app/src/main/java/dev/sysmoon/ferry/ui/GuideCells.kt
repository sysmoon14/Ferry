package dev.sysmoon.ferry.ui

import dev.sysmoon.ferry.data.ProgrammeEntity
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

/**
 * One block of a guide row: a programme, or several short ones that would each be too narrow to
 * read and so share a block and a label.
 */
class CellBlock(val programmes: List<ProgrammeEntity>) {
    val start: Long get() = programmes.first().start
    val stop: Long get() = programmes.last().stop
}

/** Splits a row into blocks: neighbours shorter than [readable] are joined until they last [enough]. */
fun guideBlocks(programmes: List<ProgrammeEntity>, readable: Long, enough: Long): List<CellBlock> {
    val out = ArrayList<CellBlock>(programmes.size)
    val run = ArrayList<ProgrammeEntity>()
    fun close() { if (run.isNotEmpty()) { out += CellBlock(run.toList()); run.clear() } }
    for (p in programmes) {
        if (p.stop - p.start >= readable) { close(); out += CellBlock(listOf(p)); continue }
        // A gap in the listings, or enough to read: start another.
        if (run.isNotEmpty() && (p.start - run.last().stop > MAX_GAP_MS || run.last().stop - run.first().start >= enough)) close()
        run += p
    }
    close()
    return out
}

private const val MAX_GAP_MS = 60_000L

/** "Bluey ×3 · Bing": the titles in a block, with repeats counted instead of repeated. */
fun blockLabel(titles: List<String>): String {
    val out = ArrayList<Pair<String, Int>>()
    for (t in titles) if (out.lastOrNull()?.first == t) out[out.lastIndex] = t to out.last().second + 1 else out += t to 1
    return out.joinToString("  ·  ") { (t, n) -> if (n > 1) "$t ×$n" else t }
}

/**
 * The programme a row's highlight is on: the one at [time], or the nearest to it of those showing
 * between [from] and [until]. Null when the row has none.
 */
fun programmeAt(row: List<ProgrammeEntity>, time: Long, from: Long, until: Long): ProgrammeEntity? {
    var best: ProgrammeEntity? = null
    var away = Long.MAX_VALUE
    for (p in row) {
        if (p.stop <= from || p.start >= until) continue
        val d = if (time < p.start) p.start - time else if (time >= p.stop) time - p.stop + 1 else 0L
        if (d < away) { away = d; best = p }
        if (d == 0L) break
    }
    return best
}

/** Morning, midday and evening: where fast-forward and rewind take the guide. */
private val STOPS = listOf(LocalTime.of(6, 0), LocalTime.of(12, 0), LocalTime.of(20, 0))

/**
 * The next place to jump to from [from] ([by] = 1) or the one before (-1), within [first]..[last].
 * [now] is always a stop: going past it lands on it.
 */
fun guideJump(from: Long, by: Int, now: Long, first: Long, last: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
    val day = Instant.ofEpochMilli(from).atZone(zone).toLocalDate()
    val stops = (-1L..2L).flatMap { d -> STOPS.map { it.atDate(day.plusDays(d)).atZone(zone).toInstant().toEpochMilli() } } + now
    val to = if (by > 0) stops.filter { it > from }.min() else stops.filter { it < from }.max()
    return to.coerceIn(minOf(first, last), last)
}

/** "Tonight", "Tomorrow evening", "Saturday evening"…: the evenings the listings reach, for the channel menu. */
fun guideEvenings(now: Long, until: Long, zone: ZoneId = ZoneId.systemDefault()): List<Pair<String, Long>> {
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    return (0L..6L).mapNotNull { d ->
        val day = today.plusDays(d)
        val at = STOPS.last().atDate(day).atZone(zone).toInstant().toEpochMilli()
        if (at <= now || at >= until) return@mapNotNull null
        val name = when (d) {
            0L -> "Tonight"
            1L -> "Tomorrow evening"
            else -> day.dayOfWeek.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.getDefault()) + " evening"
        }
        name to at
    }
}

/** Where the window and the highlight go for a press sideways. */
class Sideways(val windowStart: Long, val time: Long)

/**
 * One programme along ([by] 1 or -1) from the one highlighted at [time]. The window follows by one [step]
 * when that one is off its edge; a programme longer than that (a film) stays highlighted while the
 * window moves through it.
 */
fun guideSideways(row: List<ProgrammeEntity>, by: Int, time: Long, windowStart: Long, window: Long, step: Long): Sideways {
    val p = programmeAt(row, time, windowStart, windowStart + window)
    val next = if (p == null) null else row.getOrNull(row.indexOf(p) + by)
    fun showing(from: Long) = next != null && next.stop > from && next.start < from + window
    // Stays within the programme's visible part, so up and down go to what's on beside it.
    if (showing(windowStart)) return Sideways(windowStart, maxOf(next!!.start, windowStart))
    val to = windowStart + by * step
    return Sideways(to, maxOf((if (showing(to)) next else p)?.start ?: to, to))
}
