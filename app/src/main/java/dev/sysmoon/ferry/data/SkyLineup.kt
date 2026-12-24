package dev.sysmoon.ferry.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File

/**
 * Sky UK's channel line-up (numbers and genre sections) from the public feed behind sky.com's
 * TV guide, used to lay Ferry out like a Sky box: matched channels take their Sky number and sit
 * in Sky's sections in Sky order. Nothing is streamed from Sky; this is only the channel list.
 */
class SkyLineup(private val http: OkHttpClient, private val cacheDir: File) {
    /** [sid] is Sky's service id: it stays the same when Sky renames a channel (Action → NFL). */
    @Serializable data class SkyChannel(val number: Int, val title: String, val genre: Int, val sid: String = "") {
        val section: String get() = SECTIONS[genre] ?: "Other"
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** The line-up for a Sky region, cached for a day. Falls back to the cache if Sky can't be reached. */
    fun channels(region: Int): List<SkyChannel> {
        val cache = File(cacheDir, "sky_lineup_v3_$region.json")
        val fresh = cache.exists() && System.currentTimeMillis() - cache.lastModified() < 86_400_000L
        if (!fresh) {
            runCatching { fetch(region) }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { raw ->
                cache.writeText(json.encodeToString(kotlinx.serialization.builtins.ListSerializer(SkyChannel.serializer()), raw))
                return raw
            }
        }
        if (!cache.exists()) error("Couldn't load the Sky line-up")
        return json.decodeFromString(kotlinx.serialization.builtins.ListSerializer(SkyChannel.serializer()), cache.readText())
    }

    private fun fetch(region: Int): List<SkyChannel> {
        // 4096 is the full satellite line-up (SD-box numbering, so HD copies sit at 8xx and are
        // de-duplicated). Sky Q's IP line-up ("Atlantis") adds channels delivered over broadband,
        // such as 4K/UHD and TNT Sports Ultimate; anything it lists at a number the satellite
        // line-up doesn't use is merged in.
        for (bouquet in listOf(4096, 4097)) {
            val satellite = services("$API/services/$bouquet/$region", atlantis = false)
            if (satellite.isEmpty()) continue
            val ip = runCatching { services("$ATLANTIS/services/$bouquet/$region", atlantis = true) }.getOrDefault(emptyList())
            val used = satellite.map { it.number }.toHashSet()
            return (satellite + ip.filter { used.add(it.number) }).sortedBy { it.number }
        }
        return emptyList()
    }

    private fun services(url: String, atlantis: Boolean): List<SkyChannel> {
        val request = Request.Builder().url(url).header("X-SkyOTT-Territory", "GB")
        if (atlantis) request.header("X-SkyOTT-Proposition", "SKYQ").header("X-SkyOTT-Provider", "SKY")
        val body = http.newCall(request.build()).execute().use { if (it.isSuccessful) it.body?.string() else null }
            ?: return emptyList()
        val services = ((json.parseToJsonElement(body) as? JsonObject)?.get("services") as? JsonArray).orEmpty()
        return services.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val c = o.str("c") ?: return@mapNotNull null
            if (c.startsWith("0")) return@mapNotNull null // radio uses 0xxx
            val genre = o.str("sg")?.toIntOrNull() ?: return@mapNotNull null
            if (genre == 0 || genre == 4) return@mapNotNull null // line-up info, radio
            SkyChannel(c.toIntOrNull() ?: return@mapNotNull null, o.str("t") ?: return@mapNotNull null, genre, o.str("sid").orEmpty())
        }
    }

    /** A Sky schedule entry: start (epoch ms) and title. */
    data class SkyEvent(val start: Long, val title: String, val durationMs: Long = 0, val synopsis: String? = null)

    /** Today's schedule for each Sky service id (Sky's own guide), batched as Sky's site does it. */
    fun schedules(sids: List<String>, date: java.time.LocalDate): Map<String, List<SkyEvent>> {
        val day = date.format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE)
        val out = HashMap<String, MutableList<SkyEvent>>()
        sids.filter { it.isNotBlank() }.distinct().chunked(20).forEach { batch ->
            runCatching {
                val body = http.newCall(
                    Request.Builder().url("$API/schedule/$day/${batch.joinToString(",")}")
                        .header("X-SkyOTT-Territory", "GB").build()
                ).execute().use { if (it.isSuccessful) it.body?.string() else null } ?: return@runCatching
                val schedule = ((json.parseToJsonElement(body) as? JsonObject)?.get("schedule") as? JsonArray).orEmpty()
                for (entry in schedule) {
                    val o = entry as? JsonObject ?: continue
                    val sid = o.str("sid") ?: continue
                    val events = (o["events"] as? JsonArray).orEmpty()
                    for (e in events) {
                        val ev = e as? JsonObject ?: continue
                        val st = ev.str("st")?.toLongOrNull() ?: continue
                        val t = ev.str("t") ?: continue
                        val d = (ev.str("d")?.toLongOrNull() ?: 0) * 1000
                        out.getOrPut(sid) { mutableListOf() } += SkyEvent(st * 1000, t, d, ev.str("sy"))
                    }
                }
            }
        }
        return out
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

    companion object {
        private const val API = "https://awk.epgsky.com/hawk/linear"
        private const val ATLANTIS = "https://atlantis.epgsky.com/as"
        const val DEFAULT_REGION = 45

        /** Sky's genre ids ("sg") → section names, in the order Sky's guide shows them. */
        val SECTIONS = linkedMapOf(3 to "Entertainment", 6 to "Movies", 7 to "Sports", 5 to "News", 2 to "Kids", 1 to "Shopping")

        /** Sky region numbers (the line-up's sub-bouquet) → names, from Sky's region mapping. */
        val REGIONS: Map<Int, String> = linkedMapOf(
            1 to "London", 2 to "Essex", 3 to "West Midlands", 4 to "HTV West", 5 to "Meridian South",
            6 to "Westcountry", 7 to "Granada", 8 to "West Yorkshire", 9 to "Thames Valley", 10 to "Meridian East",
            12 to "Border England", 13 to "Tyne", 18 to "London / Essex", 19 to "Atherstone", 20 to "East Midlands",
            21 to "Norfolk", 24 to "Gloucester", 25 to "West Anglia", 26 to "North Yorkshire", 27 to "Tring",
            28 to "South Lakeland", 29 to "Humber", 32 to "Wales", 33 to "Northern Ireland", 34 to "Channel Isles",
            35 to "Grampian", 36 to "Border Scotland", 37 to "Scottish West", 38 to "Scottish East", 39 to "Dundee",
            41 to "Ridge Hill", 45 to "Merseyside", 50 to "Republic of Ireland", 60 to "Sheffield", 61 to "Scarborough",
            62 to "North East Midlands", 64 to "London Kent", 65 to "Brighton", 67 to "West Dorset",
            68 to "Meridian North", 69 to "Tees", 71 to "Oxford", 72 to "South Yorkshire",
        )

        /** ITV1 franchise per region, so "ITV1 HD" finds the right regional feed in a playlist. */
        val ITV_REGION: Map<Int, String> = mapOf(
            1 to "london", 18 to "london", 64 to "london", 2 to "angliaeast", 21 to "angliaeast", 25 to "angliawest",
            3 to "centralwest", 19 to "centralwest", 41 to "centralwest", 20 to "centraleast", 62 to "centraleast",
            4 to "westcountry", 24 to "west", 5 to "meridiansouth", 67 to "meridiansouth", 10 to "meridianeast",
            65 to "meridianeast", 68 to "meridiannorth", 9 to "meridianthamesvalley", 71 to "meridianthamesvalley",
            6 to "westcountry", 7 to "granada", 45 to "granada", 28 to "border", 12 to "border", 13 to "tyneteesnorth",
            69 to "tyneteessouth", 8 to "yorkshirewest", 26 to "yorkshireeast", 29 to "yorkshireeast", 60 to "yorkshirewest",
            61 to "yorkshireeast", 72 to "yorkshirewest", 32 to "wales", 34 to "channeltv",
        )
    }
}

/**
 * Matches Sky channels to playlist channels. Sky's titles are squeezed into ~12 characters
 * ("SkySpMainEvHD", "ComedyCent+1", "BBC One NW HD"), so both sides are expanded into one
 * canonical key; playlist channels also match on their guide ID stem ("comedycentralplus1.uk").
 */
object SkyMatcher {
    data class Candidate(
        val id: String, val name: String, val tvgId: String?, val group: String?, val quality: Int, val position: Int,
    )
    data class Match(val channelId: String, val sky: SkyLineup.SkyChannel)
    data class Result(val matches: List<Match>, val unmatched: List<SkyLineup.SkyChannel>)

    /**
     * Sky's seasonal renames that playlists are slow to pick up (same channel, old name). The
     * schedule comparison in [matchBySchedule] catches renames not listed here.
     */
    private val SEASONAL = mapOf(
        "skysportsnfl" to listOf("skysportsaction"),
        "skysportsaction" to listOf("skysportsnfl"),
        "skysportsdarts" to listOf("skysportsaction", "skysportsarena"),
        "skysportsarena" to listOf("skysportsaction"),
        "tntsportsultimate" to listOf("btsportultimate", "tntsportsultimate4k", "tntultimate"),
    )

    private val EXPANSIONS = listOf(
        "skysp" to "sky sports ", "mainev" to "main event", "f'ball" to "football", "netwrk" to "network",
        "cartoon net " to "cartoon network ", "bbc parl" to "bbc parliament",
        "disc." to "discovery ", "crime+inv" to "crime investigation", "tntultimate" to "tnt sports ultimate", "tntsports" to "tnt sports ",
        "nickelodeonhd" to "nickelodeon", "bbcscotland" to "bbc scotland", "food netwrk" to "food network",
        "talkingpictures" to "talking pictures", "skypremiere" to "sky premiere", "skyanimation" to "sky animation",
        "g! mystery" to "great mystery", "great! xmas" to "great christmas", "great!christmas" to "great christmas",
        "great!" to "great ", "mstHveIdeas".lowercase() to "must have ideas", "boxoff" to " box office",
    )
    private val BBC_REGIONS = mapOf(
        "nw" to "north west", "ne" to "north east and cumbria", "yks" to "yorkshire", "y&l" to "yorkshire lincolnshire",
        "wm" to "west midlands", "emid" to "east midlands", "east" to "east", "se" to "south east", "wst" to "west",
        "sth" to "south", "sw" to "south west", "ci" to "channel islands", "scot" to "scotland", "wal" to "wales",
        "ni" to "northern ireland", "lon" to "london",
    )

    // Compiled once: canon() runs over every channel of a playlist, several times per refresh.
    private val UK_PREFIX = Regex("""^uk\s*[:|]\s*""")
    private val COMEDY_CENT = Regex("""comedycent(?!ral)""")
    private val TNTS = Regex("""^tnts\b""")
    private val FINAL_X = Regex("""\s+x$""")
    private val SKY_SPORTS_PL = Regex("""\bsky sports\s+pl\b""")
    private val SKY_SPORTS_PLUS = Regex("""\bsky sports\s*\+(?!\s*1)""")
    private val CN_PLUS_1 = Regex("""\bcn\+1""")
    private val BBC_REGION = Regex("""^bbc (one|two) ([a-z&]+)\s*hd$""")
    private val JOINED_UHD = Regex("""([a-z0-9])uhd\b""")
    private val JOINED_HD = Regex("""([a-eg-tv-z0-9])hd\b""")
    private val PLUS_1 = Regex("""\s*\+\s*1\b""")
    private val U_AND = Regex("""^u\s*&\s*""")
    private val FIVE = Regex("""^5(\s+hd)?\s*$""")
    private val FIVE_PLUS_1 = Regex("""^5\s*plus1\s*$""")
    private val SKY_ONE = Regex("""\bsky one\b""")
    private val NICK_JR = Regex("""\bnick jr\.?""")
    private val PREMIER = Regex("""^premier(\d)$""")
    private val NOT_WORD = Regex("""[^a-z0-9]+""")

    /** Canonical comparison key: lower case, "+1" as "plus1", quality tags and punctuation removed. */
    fun canon(raw: String): String {
        var s = raw.lowercase().replace("ᴴᴰ", " ")
        // Drop a country prefix like "UK: " or "UK | ".
        s = s.replace(UK_PREFIX, "")
        // "SkySp PL HD" → "sky sports premier league"
        EXPANSIONS.forEach { (a, b) -> s = s.replace(a, b) }
        s = s.replace(COMEDY_CENT, "comedy central")
            .replace(TNTS, "tnt sports")
            .replace(FINAL_X, " xtra")                 // "TRUE CRIME X"
            .replace(SKY_SPORTS_PL, "sky sports premier league")
            .replace(SKY_SPORTS_PLUS, "sky sports plus")
            .replace(CN_PLUS_1, "cartoon network+1")
        // "BBC One NW HD" → "bbc one north west"
        BBC_REGION.find(s.trim())?.let { m ->
            BBC_REGIONS[m.groupValues[2]]?.let { s = "bbc ${m.groupValues[1]} $it" }
        }
        s = s.replace(JOINED_UHD, "$1 uhd")            // "TNTUltimateUHD"
            .replace(JOINED_HD, "$1 hd")               // "SkyPremiereHD" → "skypremiere hd" (not FHD/UHD)
            .replace(PLUS_1, " plus1")
            .replace(U_AND, "")                        // "U&Dave" → "dave"
            .replace(FIVE, "channel 5")                // "5 HD" → "channel 5" (not "5USA")
            .replace(FIVE_PLUS_1, "channel 5 plus1")
            .replace(SKY_ONE, "sky showcase")          // Sky's feed still says Sky One
            .replace(NICK_JR, "nick jr")
        return StreamQuality.matchKey(s).replace("+", "")
    }

    /** "comedycentralplus1.uk" → "comedycentralplus1"; null for ids that aren't UK-style stems. */
    fun tvgStem(tvgId: String?): String? {
        val t = tvgId?.trim()?.lowercase() ?: return null
        if (!t.endsWith(".uk")) return null
        return t.removeSuffix(".uk").filter { it.isLetterOrDigit() }.ifEmpty { null }
    }

    fun match(sky: List<SkyLineup.SkyChannel>, candidates: List<Candidate>, region: Int): Result {
        // Index every candidate under its name key and guide-ID stem.
        val index = HashMap<String, MutableList<Candidate>>()
        for (c in candidates) {
            // UK channels only: other countries' copies share names ("PL | Comedy Central").
            val uk = c.tvgId?.trim()?.lowercase()?.endsWith(".uk") == true || c.group?.startsWith("UK", ignoreCase = true) == true
            if (!uk) continue
            listOfNotNull(canon(c.name), tvgStem(c.tvgId)).distinct().forEach { k -> index.getOrPut(k) { mutableListOf() } += c }
        }
        fun best(list: List<Candidate>) = list.sortedWith(
            compareByDescending<Candidate> { it.tvgId?.lowercase()?.endsWith(".uk") == true }
                .thenByDescending { it.group?.startsWith("UK", ignoreCase = true) == true }
                .thenByDescending { it.quality }
                .thenBy { it.position }
        ).first()

        val itv = SkyLineup.ITV_REGION[region]
        val usedChannels = HashSet<String>()
        val usedKeys = HashSet<String>()
        val matches = mutableListOf<Match>()
        val unmatched = mutableListOf<SkyLineup.SkyChannel>()
        for (ch in sky.sortedBy { it.number }) {
            val key = canon(ch.title)
            if (!usedKeys.add(key)) continue // HD duplicate at 8xx of a channel already placed
            val keys = buildList {
                if (itv != null && key.startsWith("itv1") && !key.startsWith("itv1granada")) add("itv1$itv" + key.removePrefix("itv1"))
                add(key)
                if (ch.genre == 6 && key.startsWith("sky") && !key.startsWith("skycinema")) add("skycinema" + key.removePrefix("sky"))
                if (key.endsWith("hd")) add(key.removeSuffix("hd"))
                if (key.endsWith("tv") && key.length > 4) add(key.removeSuffix("tv"))          // "LFCTV" → "LFC"
                SEASONAL[key]?.let { addAll(it) }
                PREMIER.find(key)?.let { m ->                                                  // Premier Sports
                    add("premiersports${m.groupValues[1]}"); add("premiersports${m.groupValues[1]}ire")
                }
            }
            val found = keys.firstNotNullOfOrNull { k -> index[k]?.filter { it.id !in usedChannels }?.takeIf { it.isNotEmpty() } }
            if (found == null) { unmatched += ch; continue }
            val c = best(found)
            usedChannels += c.id
            matches += Match(c.id, ch)
        }
        return Result(matches, unmatched)
    }

    /** Channels a Sky box shows one region of, where the playlist often carries every region. */
    private val REGIONAL_FAMILIES = listOf("itv1", "stv", "utv", "bbcone", "bbctwo")

    /**
     * The regional family a channel belongs to: "itv1" for ITV 1, ITV 1 Granada or ITV1 HD,
     * "itv1plus1" for any ITV 1 +1. Null for everything else, including foreign copies ("CH: BBC One").
     */
    fun regionalFamily(name: String): String? {
        val key = canon(name)
        val family = REGIONAL_FAMILIES.firstOrNull { key.startsWith(it) } ?: return null
        return if (key.endsWith("plus1")) family + "plus1" else family
    }

    /**
     * Backup streams for a Sky-placed regional channel (ITV 1 Granada on 103): the playlist's other
     * rows of the same family, after the channel's own streams. National rows ("ITV 1") come
     * first, then the other regions by name; each row's streams stay together, best first.
     * Off the main thread: it compares hundreds of names while a channel is being tuned.
     */
    suspend fun regionalBackups(primary: ChannelEntity, candidates: List<ChannelEntity>, exclude: Set<String>): List<ChannelEntity> = withContext(Dispatchers.Default) {
        if (primary.skyNumber == null) return@withContext emptyList()
        val family = regionalFamily(primary.name) ?: return@withContext emptyList()
        val rows = candidates
            .filter { it.id !in exclude && regionalFamily(it.name) == family }
            .groupBy { it.primaryId ?: it.id }
            .values
            .map { row -> row.sortedWith(compareBy<ChannelEntity> { it.primaryId != null }.thenByDescending { it.quality }.thenBy { it.position }) }
        rows.sortedWith(compareBy<List<ChannelEntity>> { canon(it.first().name) != family }.thenBy { it.first().name.lowercase() })
            .flatten()
    }

    /**
     * Freshly read [channels] with their Sky numbers still on, so the layout stays put until the
     * next matching. A place follows its channel's id, else its stream (the provider renamed it),
     * to whichever stream now leads the row.
     */
    fun keepPlaces(channels: List<ChannelEntity>, places: List<SkyPlace>): List<ChannelEntity> {
        if (places.isEmpty()) return channels
        val byId = channels.associateBy { it.id }
        val byStream by lazy { channels.associateBy { it.streamKey } }
        val placed = HashMap<String, SkyPlace>()
        for (place in places) {
            val ch = byId[place.id] ?: byStream[streamKey(place.sourceId, place.streamUrl)] ?: continue
            placed.putIfAbsent(ch.primaryId ?: ch.id, place)
        }
        return channels.map { ch ->
            val place = placed[ch.id].takeUnless { ch.hidden } ?: return@map ch
            ch.copy(skyNumber = place.skyNumber, skySection = place.skySection)
        }
    }

    /** A programme in the playlist's guide, for schedule comparison. */
    data class GuideEntry(val channelId: String, val start: Long, val title: String)

    /**
     * Finds playlist channels for Sky channels that the names couldn't match (typically a Sky
     * rename the provider hasn't caught up with) by comparing schedules: the same programmes at
     * the same times are the same channel. Ambiguous cases (e.g. BBC One regions, which air
     * mostly the same programmes) are skipped rather than guessed.
     */
    fun matchBySchedule(
        unmatched: List<SkyLineup.SkyChannel>,
        skySchedules: Map<String, List<SkyLineup.SkyEvent>>,
        guide: List<GuideEntry>,
        from: Long,
        until: Long,
    ): List<Match> {
        val stop = setOf("live", "new", "the", "and", "with", "from")
        fun words(t: String) = t.lowercase().split(NOT_WORD).filter { it.length >= 3 && it !in stop }.toSet()
        fun similar(a: String, b: String): Boolean {
            val wa = words(a); val wb = words(b)
            if (wa.isEmpty() || wb.isEmpty()) return false
            return (wa intersect wb).size * 2 >= minOf(wa.size, wb.size)
        }
        // Bucket the playlist guide by 5-minute start slot.
        val buckets = HashMap<Long, MutableList<GuideEntry>>()
        for (g in guide) if (g.start in from until until) buckets.getOrPut(g.start / 300_000) { mutableListOf() } += g
        val used = HashSet<String>()
        val out = mutableListOf<Match>()
        for (ch in unmatched) {
            if (ch.genre == 1) continue // shopping: the same title all day matches anything
            val events = skySchedules[ch.sid].orEmpty().filter { it.start in from until until }
            if (events.size < 3) continue
            val score = HashMap<String, Int>()
            val titles = HashMap<String, MutableSet<String>>() // distinct Sky titles matched per channel
            for (e in events) {
                val slot = e.start / 300_000
                val hits = (slot - 1..slot + 1).flatMap { buckets[it].orEmpty() }
                    .filter { kotlin.math.abs(it.start - e.start) <= 180_000 && similar(it.title, e.title) }
                    .map { it.channelId }.toSet()
                hits.forEach {
                    score[it] = (score[it] ?: 0) + 1
                    titles.getOrPut(it) { HashSet() } += words(e.title).sorted().joinToString(" ")
                }
            }
            val ranked = score.entries.filter { it.key !in used }.sortedByDescending { it.value }
            val best = ranked.firstOrNull() ?: continue
            val second = ranked.getOrNull(1)?.value ?: 0
            val distinct = titles[best.key]?.size ?: 0
            if (best.value >= 3 && distinct >= 3 && best.value * 2 >= events.size && second * 5 < best.value * 4) {
                used += best.key
                out += Match(best.key, ch)
            }
        }
        return out
    }

}
