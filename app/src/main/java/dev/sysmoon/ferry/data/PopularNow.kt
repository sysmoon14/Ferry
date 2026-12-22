package dev.sysmoon.ferry.data

/**
 * What most people are likely to be watching right now: a big match that's on, then the UK's most
 * watched channels, in that order. Nobody publishes live viewing figures for free, so this goes by
 * which channels the country watches most rather than claiming to know who is watching.
 */
object PopularNow {
    data class Pick(val channel: ChannelEntity, val fixture: Fixture? = null)

    /** Most watched first. Each is a [SkyMatcher.canon] key. Where [whole] is false there are regional versions, named after it. */
    private class Big(val key: String, val whole: Boolean = true)

    private val BIG = listOf(
        Big("bbcone", whole = false), Big("itv1", whole = false), Big("channel4", whole = false), Big("bbctwo", whole = false), Big("channel5"),
        Big("itv2"), Big("itv3"), Big("e4"), Big("dave"), Big("film4"), Big("more4"), Big("skyshowcase"), Big("itv4"), Big("bbcthree"), Big("bbcfour"),
        Big("skyatlantic"), Big("skymax"), Big("gold"), Big("comedycentral"), Big("bbcnews"), Big("skynews"),
    )

    /** What [canon] gives when a playlist uses a channel's older or shorter name. */
    private val ALSO = mapOf("itv" to "itv1", "bbc1" to "bbcone", "bbc2" to "bbctwo", "bbc3" to "bbcthree", "bbc4" to "bbcfour", "ch4" to "channel4", "ch5" to "channel5", "five" to "channel5")

    /** Cheap enough to run over a playlist of thousands before the careful comparison. */
    private val HINT = Regex("""bbc|itv|channel ?[45]|\bch ?[45]\b|\b5\b|five|\be4\b|more ?4|film ?4|dave|gold|comedy|sky""", RegexOption.IGNORE_CASE)

    /** Where [name] comes in the list, or null when it isn't one of them. "+1" channels never are: that isn't on now. */
    internal fun place(name: String): Int? {
        val canon = if (HINT.containsMatchIn(name)) SkyMatcher.canon(name) else ""
        val key = ALSO[canon] ?: canon
        val at = BIG.indexOfFirst { if (it.whole) key == it.key else key.startsWith(it.key) && key.getOrNull(it.key.length)?.isDigit() != true }
        return at.takeIf { it >= 0 && !canon.endsWith("plus1") }
    }

    /** The one copy of each big channel to offer: a favourite, else the one Sky's layout chose, else the best stream. */
    fun channels(rows: List<ChannelEntity>): List<ChannelEntity> = rows
        .mapNotNull { c -> place(c.displayName)?.let { it to c } }
        .groupBy({ it.first }, { it.second })
        .toSortedMap().values.map { it.minWith(BEST) }

    private val BEST = compareByDescending<ChannelEntity> { it.favourite }.thenBy { it.skyNumber ?: Int.MAX_VALUE }.thenByDescending { it.quality }.thenBy { it.position }

    /** Channels that could be showing a match, asked about only while one is being played. */
    fun sports(rows: List<ChannelEntity>): List<ChannelEntity> = rows.filter { TeamNames.isSportsChannel(it) && !TeamNames.isReplay(it) }

    /** A channel for each match being played whose own listing names both teams. [on] is what each channel is showing. */
    fun matches(rows: List<ChannelEntity>, on: Map<String, ProgrammeEntity>, live: List<Fixture>): List<Pick> = live.mapNotNull { f ->
        val home = TeamNames.aliases(f.home)
        val away = TeamNames.aliases(f.away)
        rows.filter { c ->
            val p = on[c.id] ?: return@filter false
            val title = TeamNames.normalise(p.title)
            val text = TeamNames.normalise(p.title + " " + p.description.orEmpty())
            !TeamNames.isMagazineShow(title) && !TeamNames.notFirstTeam(text) && TeamNames.mentions(text, home) && TeamNames.mentions(text, away)
        }.minWithOrNull(BEST)?.let { Pick(it, f) }
    }

    /** Matches first, then the big channels that are showing something, never the same channel twice. */
    fun pick(matches: List<Pick>, channels: List<ChannelEntity>, on: Map<String, ProgrammeEntity>, most: Int): List<Pick> =
        (matches + channels.filter { on[it.id]?.let { p -> !OFF_AIR.containsMatchIn(p.title) } == true }.map { Pick(it) }).distinctBy { it.channel.id }.take(most)

    private val OFF_AIR = Regex("""(?i)^\s*(close(down)?|off[ -]?air|teleshopping|to be announced|tba|no (programme|program|information).*|this is bbc.*|programmes? (start|resume).*|void)\s*\.?$""")
}
