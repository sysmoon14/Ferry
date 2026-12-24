package dev.sysmoon.ferry.data

/**
 * Matches the user's choices (favourite, hidden or shown by hand, order) to a playlist's channels.
 * Nothing here touches the database, so every rule can be tested.
 *
 * A choice finds its channel by stream and id together, then by id (the provider moved the
 * stream), then by stream (the provider renamed the channel).
 */
object ChannelChoices {
    /** Rows to write to and remove from the choices table. */
    data class Edit(val save: List<ChannelChoice>, val drop: List<ChannelChoice>)

    class Applied(val channels: List<ChannelEntity>, val edit: Edit)

    private val ChannelChoice.placed get() = favourite || sortOrder != Int.MAX_VALUE
    private val ChannelChoice.blank get() = !placed && hidden == null
    private fun ChannelChoice.of(ch: ChannelEntity) = copy(streamKey = ch.streamKey, channelId = ch.id)
    private fun none(ch: ChannelEntity) = ChannelChoice(ch.sourceId, ch.streamKey, ch.id)
    /** Same-named copies are numbered in playlist order ("id", "id-2"); this is the part they share. */
    private fun name(id: String) = id.substringBefore('-')

    /**
     * [channels] as the playlist gives them, with the choices put back: a channel's own choice
     * first, else whether its group is hidden. The edit keeps the table up to date with ids and
     * streams that changed, and with new copies of a channel hidden by hand: ones not among the ids
     * [here] already. Those are on show, so a refresh is no reason to hide them.
     */
    fun apply(
        channels: List<ChannelEntity>, choices: List<ChannelChoice>, hiddenGroups: Set<String>, merging: Boolean, here: Set<String> = emptySet(),
    ): Applied {
        val found = HashMap<String, ChannelChoice>()
        val save = ArrayList<ChannelChoice>()
        val drop = ArrayList<ChannelChoice>()
        if (choices.isNotEmpty()) {
            val byId = choices.groupBy { it.channelId }
            val byStream = choices.groupBy { it.streamKey }
            val streams = channels.map { it.streamKey }
            val ids = channels.mapTo(HashSet()) { it.id }
            val nameAt = HashMap<String, String>()
            channels.forEachIndexed { i, ch -> nameAt[streams[i]] = name(ch.id) }
            channels.forEachIndexed { i, ch ->
                val stream = streams[i]
                val sameId = byId[ch.id].orEmpty()
                val exact = sameId.firstOrNull { it.streamKey == stream }
                // A provider can shuffle same-named copies: then the stream says which one was chosen.
                val moved = if (exact != null) null else sameId.firstOrNull { nameAt[it.streamKey] != name(ch.id) }
                // Renamed, unless the channel it was called is still there: then the stream was reused.
                val choice = exact ?: moved
                    ?: byStream[stream]?.firstOrNull { it.channelId !in ids || name(it.channelId) == name(ch.id) }
                    ?: return@forEachIndexed
                found[ch.id] = choice
                if (exact == null) save += choice.of(ch)
                // Playlists with a new token in every URL would otherwise add a row per refresh.
                if (moved != null) drop += moved
            }
            if (merging) for (copy in newCopies(channels, found, here)) {
                val choice = (found[copy.id]?.of(copy) ?: none(copy)).copy(hidden = true)
                found[copy.id] = choice
                save += choice
            }
        }
        val out = channels.map { ch ->
            val choice = found[ch.id]
            val hidden = choice?.hidden ?: (ch.groupTitle != null && ch.groupTitle in hiddenGroups)
            if (choice == null && !hidden) ch
            else ch.copy(favourite = choice?.favourite ?: false, hidden = hidden, sortOrder = choice?.sortOrder ?: Int.MAX_VALUE)
        }
        return Applied(out, Edit(save, drop))
    }

    /** Streams of a channel hidden by hand that carry no choice yet: a backup the provider added since. */
    private fun newCopies(channels: List<ChannelEntity>, found: Map<String, ChannelChoice>, here: Set<String>): List<ChannelEntity> {
        val hidden = channels.filter { found[it.id]?.hidden == true && it.tvgId != null }
        if (hidden.isEmpty()) return emptyList()
        val guideIds = hidden.mapTo(HashSet()) { it.tvgId!!.trim().lowercase() }
        fun key(ch: ChannelEntity) = ch.tvgId!!.trim().lowercase() + "\u0000" + StreamQuality.matchKey(ch.name)
        val keys = hidden.mapTo(HashSet()) { key(it) }
        return channels.filter {
            it.tvgId != null && it.id !in here && found[it.id].let { own -> own == null || (own.hidden == null && !own.placed) } &&
                it.tvgId.trim().lowercase() in guideIds && key(it) in keys
        }
    }

    /**
     * Favourites and places whose stream is no longer in the playlist, passed to another stream of
     * the same row (going by [oldRows], as they were before this refresh). The provider dropping
     * the best copy of a channel shouldn't cost it its star.
     */
    fun passOn(choices: List<ChannelChoice>, playlist: List<ChannelEntity>, oldRows: List<ChannelEntity>): Edit {
        if (oldRows.isEmpty()) return Edit(emptyList(), emptyList())
        val present = playlist.associateBy { it.id }
        val rows = oldRows.groupBy { it.primaryId ?: it.id }
        val rowOf = oldRows.associate { it.id to (it.primaryId ?: it.id) }
        val save = LinkedHashMap<String, ChannelChoice>()
        val drop = ArrayList<ChannelChoice>()
        for (choice in missing(choices, playlist)) {
            val heir = rows[rowOf[choice.channelId]].orEmpty().sortedByDescending { it.quality }.firstNotNullOfOrNull { present[it.id] } ?: continue
            val own = save[heir.id] ?: choices.firstOrNull { it.channelId == heir.id } ?: none(heir)
            if (own in choices) drop += own
            drop += choice
            save[heir.id] = own.of(heir).copy(
                favourite = own.favourite || choice.favourite, hidden = own.hidden ?: choice.hidden, sortOrder = minOf(own.sortOrder, choice.sortOrder),
            )
        }
        return Edit(save.values.toList(), drop)
    }

    /** Favourites and places whose channel isn't in [playlist] under either its id or its stream. */
    fun missing(choices: List<ChannelChoice>, playlist: List<ChannelEntity>): List<ChannelChoice> {
        val placed = choices.filter { it.placed }
        if (placed.isEmpty()) return emptyList()
        val ids = playlist.mapTo(HashSet()) { it.id }
        val gone = placed.filter { it.channelId !in ids }
        if (gone.isEmpty()) return emptyList()
        val streams = playlist.mapTo(HashSet()) { it.streamKey }
        return gone.filter { it.streamKey !in streams }
    }

    // ---- Choices made on this device. [streams] is the row's streams, primary first; [related]
    // every stored choice that could come back to one of them, so an old one can't undo the new.

    fun favourite(streams: List<ChannelEntity>, related: List<ChannelChoice>, on: Boolean): Edit {
        if (!on) return edit(related.filter { it.favourite }.map { it.copy(favourite = false) })
        return edit(listOf(own(streams.first(), related).copy(favourite = true)))
    }

    /** Hiding or showing covers every stream of the row: any of them could lead it after a refresh. */
    fun hide(streams: List<ChannelEntity>, related: List<ChannelChoice>, hidden: Boolean): Edit {
        val own = streams.map { own(it, related).copy(hidden = hidden) }
        return edit(related.filter { it.hidden != null }.map { it.copy(hidden = hidden) } + own)
    }

    fun place(streams: List<ChannelEntity>, related: List<ChannelChoice>, order: Int): Edit {
        val others = related.filter { it.sortOrder != Int.MAX_VALUE }.map { it.copy(sortOrder = Int.MAX_VALUE) }
        return edit(others + own(streams.first(), related).copy(sortOrder = order))
    }

    private fun own(ch: ChannelEntity, related: List<ChannelChoice>): ChannelChoice =
        (related.firstOrNull { it.channelId == ch.id && it.streamKey == ch.streamKey }
            ?: related.firstOrNull { it.channelId == ch.id } ?: related.firstOrNull { it.streamKey == ch.streamKey })?.of(ch) ?: none(ch)

    /** Later entries win; a choice that no longer says anything is removed. */
    private fun edit(choices: List<ChannelChoice>): Edit {
        val last = choices.associateBy { Triple(it.sourceId, it.streamKey, it.channelId) }.values
        return last.partition { !it.blank }.let { (save, drop) -> Edit(save, drop) }
    }

    /** Imported choices ([seedPrefs][ChannelRepository.seedPrefs]) as rows for the table. */
    fun imported(sourceId: Long, prefs: List<ChannelPrefs>): List<ChannelChoice> =
        prefs.map { ChannelChoice(sourceId, streamKey(sourceId, it.streamUrl), it.id, it.favourite, it.hidden, it.sortOrder) }.filterNot { it.blank }

    // ---- Groups

    /**
     * The groups to hide when only [visible] ones should show. A hidden group the provider left out
     * of its latest list stays hidden: it wasn't on the page to tick.
     */
    fun groupsToHide(all: Collection<String>, visible: Set<String>, hiddenBefore: Set<String>): Set<String> = (all + hiddenBefore).toSet() - visible

    // ---- Upgrade from v6, where the channel rows were the only record

    class Row(
        val sourceId: Long, val id: String, val streamUrl: String, val group: String?, val primaryId: String?,
        val favourite: Boolean, val hidden: Boolean, val sortOrder: Int,
    )

    /** Rows that carry a choice, and the other streams of hidden rows (v6 hid only the first). */
    const val CUSTOMISED_V6 =
        """SELECT sourceId, id, streamUrl, groupTitle, primaryId, favourite, hidden, sortOrder FROM channels
           WHERE favourite = 1 OR hidden = 1 OR sortOrder != 2147483647
              OR primaryId IN (SELECT id FROM channels WHERE hidden = 1 AND primaryId IS NULL)"""

    fun fromV6(rows: List<Row>, hiddenGroups: Set<String>): List<ChannelChoice> {
        fun byHand(row: Row) = row.hidden && (row.group == null || row.group !in hiddenGroups)
        val hiddenRows = rows.filter { it.primaryId == null && byHand(it) }.mapTo(HashSet()) { it.id }
        return rows.mapNotNull { row ->
            val hidden = when {
                byHand(row) || (row.primaryId != null && row.primaryId in hiddenRows) -> true
                !row.hidden && row.group != null && row.group in hiddenGroups -> false
                else -> null
            }
            ChannelChoice(row.sourceId, streamKey(row.sourceId, row.streamUrl), row.id, row.favourite, hidden, row.sortOrder).takeUnless { it.blank }
        }
    }
}
