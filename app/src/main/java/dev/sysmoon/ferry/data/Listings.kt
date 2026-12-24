package dev.sysmoon.ferry.data

/** A stored listing, for comparing with what a guide says now. */
data class StoredListing(val channelKey: String, val start: Long, val stop: Long, val title: String, val description: String?, val sourceId: Long)

/** The parts of [ProgrammeDao] a [ListingWriter] needs. */
interface ListingStore {
    suspend fun stored(keys: List<String>): List<StoredListing>
    suspend fun insert(programmes: List<ProgrammeEntity>)
    suspend fun delete(key: String, starts: List<Long>)
    suspend fun upcomingKeys(sourceId: Long, keys: List<String>, now: Long): List<String>
    suspend fun deleteUpcoming(sourceId: Long, keys: List<String>, now: Long)
}

/**
 * Writes one guide's listings, touching only what changed: most of a guide is the same as last
 * time, and rewriting it all took minutes of a TV's slow storage. Old listings go only once the
 * guide has been read to the end ([finish]), so a failed download never empties the guide.
 */
class ListingWriter(private val store: ListingStore, private val sourceId: Long) {
    private val channels = HashMap<String, Channel>()
    private val batch = ArrayList<ProgrammeEntity>(BATCH)

    /** Channels this guide has given listings for. */
    val listed: Set<String> get() = channels.keys
    /** 0 when the guide was just as stored. */
    var changes = 0
        private set

    suspend fun add(programme: ProgrammeEntity) {
        batch += programme
        if (batch.size >= BATCH) flush()
    }

    private suspend fun flush() {
        val fresh = batch.mapTo(LinkedHashSet()) { it.channelKey }.filter { it !in channels }
        // A few channels at a time: a guide in time order brings hundreds of new ones per batch.
        for (keys in fresh.chunked(CHANNELS_AT_ONCE)) {
            val rows = store.stored(keys).groupBy { it.channelKey }
            keys.forEach { channels[it] = Channel(rows[it].orEmpty(), sourceId) }
        }
        val changed = batch.filter { channels.getValue(it.channelKey).differs(it) }
        if (changed.isNotEmpty()) store.insert(changed)
        changes += changed.size
        batch.clear()
    }

    /**
     * The guide is complete: removes this source's listings it no longer has. Those from before
     * the guide begins stay (they are the catch-up archive), and so does everything on the
     * channels in [incomplete], for which part of the guide couldn't be fetched.
     */
    suspend fun finish(incomplete: Set<String> = emptySet()) {
        flush()
        for ((key, channel) in channels) {
            if (key in incomplete) continue
            val gone = channel.gone()
            gone.chunked(500).forEach { store.delete(key, it) }
            changes += gone.size
        }
    }

    /**
     * Removes coming listings from this source on the channels in [keys] the guide left out. When
     * it left out more channels than it listed, something is wrong with the guide: they stay.
     */
    suspend fun dropUnlisted(keys: Collection<String>, now: Long) {
        val unlisted = keys.filter { it !in channels }.chunked(500).flatMap { store.upcomingKeys(sourceId, it, now) }
        if (unlisted.size > channels.size) return
        unlisted.chunked(500).forEach { store.deleteUpcoming(sourceId, it, now) }
        changes += unlisted.size
    }

    /** A channel's stored listings, packed small: a big guide has a million. */
    private class Channel(rows: List<StoredListing>, private val sourceId: Long) {
        private val starts: LongArray
        private val stops: LongArray
        private val texts: LongArray
        private val marks: ByteArray
        private var first = Long.MAX_VALUE
        private var lastNew = Long.MIN_VALUE

        init {
            val sorted = rows.sortedBy { it.start }
            starts = LongArray(rows.size) { sorted[it].start }
            stops = LongArray(rows.size) { sorted[it].stop }
            texts = LongArray(rows.size) { text(sorted[it].title, sorted[it].description) }
            marks = ByteArray(rows.size) { i -> sorted[i].sourceId.let { if (it == sourceId) MINE else if (it >= 0) PROVIDER else 0 }.toByte() }
        }

        /** Notes that the guide has [p]; true if it needs writing. */
        fun differs(p: ProgrammeEntity): Boolean {
            if (p.start < first) first = p.start
            val i = starts.binarySearch(p.start)
            if (i < 0) {
                // Listed twice: the first one counts, here and next time.
                if (p.start == lastNew) return false
                lastNew = p.start
                return true
            }
            val mark = marks[i].toInt()
            if (mark and SEEN != 0) return false
            marks[i] = (mark or SEEN).toByte()
            val same = stops[i] == p.stop && texts[i] == text(p.title, p.description)
            return when {
                mark and MINE != 0 -> !same
                // Another playlist's guide. Gap-filling never overwrites one, and two playlists
                // with the same guide shouldn't take turns to rewrite it.
                mark and PROVIDER != 0 -> sourceId >= 0 && !same
                else -> true
            }
        }

        fun gone(): List<Long> = starts.indices
            .filter { marks[it].toInt() and (SEEN or MINE) == MINE && stops[it] > first }
            .map { starts[it] }

        private fun text(title: String, description: String?): Long =
            (title.hashCode().toLong() shl 32) or ((description?.hashCode() ?: 1).toLong() and 0xffffffffL)
    }

    private companion object {
        const val BATCH = 2_000
        const val CHANNELS_AT_ONCE = 20
        const val MINE = 1
        const val PROVIDER = 2
        const val SEEN = 4
    }
}
