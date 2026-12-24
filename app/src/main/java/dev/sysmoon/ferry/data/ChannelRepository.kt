package dev.sysmoon.ferry.data

import dev.sysmoon.ferry.Logs
import android.util.Xml
import androidx.room.withTransaction
import dev.sysmoon.ferry.parse.M3uEntry
import dev.sysmoon.ferry.parse.M3uParser
import dev.sysmoon.ferry.parse.XmltvParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

class ChannelRepository(
    private val db: FerryDatabase,
    private val http: OkHttpClient,
    private val settings: Settings,
    private val bbc: BbcIplayer,
    private val sky: SkyLineup,
    private val cacheDir: java.io.File,
    /** The playlist's own order, saved on each refresh for the provider list. */
    val providerList: ProviderList = ProviderList(db, java.io.File(cacheDir, "provider")),
) {
    private val refreshLock = Mutex()
    /** Held while a source's channel rows are worked out and written: seconds, not a whole refresh. */
    private val rowsLock = Mutex()
    private val gapLock = Mutex()
    private val xtream = XtreamClient(http)

    /** How much of its allowance the account behind [streamUrl] is using, if the provider will say within a few seconds. */
    suspend fun accountUsage(streamUrl: String): XtreamClient.Usage? {
        val account = XtreamClient.account(streamUrl) ?: return null
        return kotlinx.coroutines.withTimeoutOrNull(5_000) {
            kotlinx.coroutines.runInterruptible(Dispatchers.IO) { runCatching { xtream.usage(account) }.getOrNull() }
        }
    }

    data class SkyReport(
        val region: Int,
        val total: Int,
        val matched: Int,
        val unmatched: List<SkyLineup.SkyChannel>,
        val error: String? = null,
        /** Matches found by comparing schedules or picked by hand (412 SkySp NFL HD → Sky Sports Action). */
        val notes: List<SkyNote> = emptyList(),
    )
    data class SkyNote(val number: Int, val title: String, val channel: String, val how: String)

    /** Outcome of the last Sky layout pass, for the web page. */
    @Volatile var skyReport: SkyReport? = null
        private set

    /**
     * Sky layout: number and group matched channels like a Sky box. Runs after every refresh
     * (refreshing rebuilds channel rows) and whenever the Sky settings or visible groups change.
     */
    suspend fun applySky() = withContext(Dispatchers.IO) {
        if (!settings.skyLayout()) {
            db.channels().clearSky()
            skyReport = null
            return@withContext
        }
        val region = settings.skyRegion()
        val lineup = try {
            sky.channels(region)
        } catch (e: Exception) {
            Logs.w(TAG, "Sky line-up unavailable", e)
            skyReport = SkyReport(region, 0, 0, emptyList(), e.message ?: e.javaClass.simpleName)
            return@withContext
        }
        val rows = db.channels().skyCandidates()
        val notes = mutableListOf<SkyNote>()

        // 1. Hand-picked matches win, keyed by stream so they survive provider renames.
        val rowByKey = rows.associateBy { streamKey(it.sourceId, it.streamUrl) }
        val manual = settings.skyOverrides().mapNotNull { (number, key) ->
            val sky = lineup.firstOrNull { it.number == number } ?: return@mapNotNull null
            val row = rowByKey[key] ?: return@mapNotNull null
            notes += SkyNote(sky.number, sky.title, row.name, "picked")
            SkyMatcher.Match(row.id, sky)
        }
        val manualIds = manual.map { it.channelId }.toSet()
        val manualNumbers = manual.map { it.sky.number }.toSet()

        // 2. Names and guide IDs.
        val candidates = rows.filter { it.id !in manualIds }
            .map { SkyMatcher.Candidate(it.id, it.name, it.tvgId, it.groupTitle, it.quality, it.position) }
        val byName = SkyMatcher.match(lineup.filter { it.number !in manualNumbers }, candidates, region)

        // 3. Schedules, for renames the playlist hasn't caught up with.
        val usedIds = manualIds + byName.matches.map { it.channelId }
        val bySchedule = runCatching { matchBySchedule(byName.unmatched, rows.filter { it.id !in usedIds }) }
            .onFailure { Logs.w(TAG, "Sky schedule matching failed", it) }
            .getOrDefault(emptyList())
        val nameById = rows.associate { it.id to it.name }
        bySchedule.forEach { notes += SkyNote(it.sky.number, it.sky.title, nameById[it.channelId].orEmpty(), "schedule") }

        val matches = manual + byName.matches + bySchedule
        val unmatched = byName.unmatched.filter { u -> bySchedule.none { it.sky.number == u.number } }
        placeSky(matches.associate { it.channelId to it.sky })
        val total = matches.size + unmatched.size
        skyReport = SkyReport(region, total, matches.size, unmatched, notes = notes)
        Logs.i(TAG, "Sky layout: matched ${matches.size} of $total for region $region (${bySchedule.size} by schedule)")
    }

    /** Writes the layout, touching only the channels whose place changed: mostly there are none. */
    private suspend fun placeSky(places: Map<String, SkyLineup.SkyChannel>) = db.withTransaction {
        val dao = db.channels()
        val old = dao.skyPlaces().associateBy { it.id }
        old.keys.filter { it !in places }.forEach { dao.setSky(it, null, null) }
        places.forEach { (id, sky) ->
            val at = old[id]
            if (at?.skyNumber != sky.number || at.skySection != sky.section) dao.setSky(id, sky.number, sky.section)
        }
    }

    /** Compares Sky's schedule for unmatched Sky channels with the playlist guide (next ~10 hours). */
    private suspend fun matchBySchedule(
        unmatched: List<SkyLineup.SkyChannel>,
        rows: List<SkyCandidateRow>,
    ): List<SkyMatcher.Match> {
        val uk = rows.filter {
            it.tvgId?.lowercase()?.endsWith(".uk") == true || it.groupTitle?.startsWith("UK", ignoreCase = true) == true
        }
        if (unmatched.isEmpty() || uk.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        val from = now - 2 * 3_600_000L
        val until = now + 10 * 3_600_000L
        val today = java.time.LocalDate.now(java.time.ZoneId.of("Europe/London"))
        val sids = unmatched.map { it.sid }.filter { it.isNotBlank() }
        if (sids.isEmpty()) return emptyList()
        val schedules = HashMap<String, MutableList<SkyLineup.SkyEvent>>()
        for (day in listOf(today, today.plusDays(1))) {
            sky.schedules(sids, day).forEach { (sid, events) -> schedules.getOrPut(sid) { mutableListOf() } += events }
        }
        val idsByKey = uk.groupBy({ it.tvgId ?: it.name }, { it.id })
        val guide = idsByKey.keys.toList().chunked(500).flatMap { db.programmes().window(it, from, until) }
            .flatMap { p -> idsByKey[p.channelKey].orEmpty().map { id -> SkyMatcher.GuideEntry(id, p.start, p.title) } }
        return SkyMatcher.matchBySchedule(unmatched, schedules, guide, from, until)
    }

    data class GapReport(
        val missing: Int,
        val fromSky: Int,
        val fromBackup: Int,
        val errors: List<String> = emptyList(),
        /** Sports channels (hidden ones included) filled from other countries' guides. */
        val fromSportsGuides: Int = 0,
        val at: Long = System.currentTimeMillis(),
    )

    /** Outcome of the last guide gap fill, for the web page. */
    @Volatile var gapReport: GapReport? = null
        private set

    /**
     * Backup guide data for channels the provider's guide doesn't cover (next 6 hours empty):
     * Sky's own schedule for channels the Sky layout matched, then any backup XMLTV feeds,
     * matched by guide ID or channel name. Never overrides the provider's listings. A feed that
     * fails or comes back empty leaves the listings it gave last time.
     */
    suspend fun fillGuideGaps() = gapLock.withLock { withContext(Dispatchers.IO) { fillGaps() } }

    private suspend fun fillGaps() {
        val now = System.currentTimeMillis()
        val covered = db.programmes().coveredKeys(now, now + 6 * HOUR).toHashSet()
        val missing = db.channels().guideRows().filter { it.epgKey !in covered }.distinctBy { it.epgKey }
        /** Which source filled each channel in this pass. */
        val filled = HashMap<String, Long>()
        val errors = mutableListOf<String>()

        // 1. Sky's schedule, for Sky-matched channels.
        val skyLayout = settings.skyLayout()
        if (skyLayout) runCatching { fillFromSky(missing, now) }
            .onSuccess { keys -> keys.forEach { filled[it] = SKY_GUIDE_SOURCE } }
            .onFailure { errors += "Sky schedule: ${reason(it)}" }
        val fromSky = filled.size

        // 2. Backup XMLTV feeds, for whatever is still empty.
        val backups = settings.backupEpgUrls()
        for (url in backups) {
            val left = missing.filter { it.epgKey !in filled }
            if (left.isEmpty()) break
            val byTvg = left.filter { it.tvgId != null }.groupBy({ it.tvgId!!.lowercase() }, { it.epgKey })
            val byName = left.groupBy({ SkyMatcher.canon(it.name) }, { it.epgKey })
            runCatching {
                fillFromFeed(cachedFeed(url), BACKUP_GUIDE_SOURCE, now - HOUR..Long.MAX_VALUE) { id, names ->
                    byTvg[id.lowercase()] ?: names.firstNotNullOfOrNull { byName[SkyMatcher.canon(it)] }
                }
            }.onSuccess { keys -> keys.forEach { filled[it] = BACKUP_GUIDE_SOURCE } }
                .onFailure { errors += "${redact(url)}: ${reason(it)}" }
        }
        val fromBackup = filled.size - fromSky

        // 3. Other countries' guides, for sports channels.
        val sports = if (settings.sportsGuides()) fillSportsGuides(covered, filled, now, errors) else emptySet()
        val fromSports = filled.size - fromSky - fromBackup

        // A channel the provider covers again, or another source filled, no longer needs these.
        dropGaps(SKY_GUIDE_SOURCE, if (skyLayout) missing.filter { it.skyNumber != null }.map { it.epgKey } else emptyList(), filled)
        dropGaps(BACKUP_GUIDE_SOURCE, if (backups.isNotEmpty()) missing.map { it.epgKey } else emptyList(), filled)
        dropGaps(SPORTS_GUIDE_SOURCE, sports, filled)
        dropOldFeeds(now)
        gapReport = GapReport(missing.size, fromSky, fromBackup, errors, fromSportsGuides = fromSports)
        Logs.i(TAG, "Guide gaps: ${missing.size} empty, Sky filled $fromSky, backup feeds $fromBackup, sports guides $fromSports")
    }

    /** Removes a gap source's listings on every channel but those in [wanted] that no other source has filled. */
    private suspend fun dropGaps(source: Long, wanted: Collection<String>, filled: Map<String, Long>) {
        val keep = wanted.filterTo(HashSet()) { (filled[it] ?: source) == source }
        val unwanted = db.programmes().keysOf(source).filter { it !in keep }
        if (unwanted.isNotEmpty()) db.withTransaction { unwanted.chunked(CHUNK).forEach { db.programmes().deleteKeys(source, it) } }
    }

    private suspend fun fillFromSky(missing: List<GuideRow>, now: Long): Set<String> {
        val sidByNumber = sky.channels(settings.skyRegion()).associate { it.number to it.sid }
        val wanted = missing.mapNotNull { r -> r.skyNumber?.let { sidByNumber[it] }?.takeIf { it.isNotBlank() }?.let { it to r.epgKey } }
        if (wanted.isEmpty()) return emptySet()
        val today = java.time.LocalDate.now(java.time.ZoneId.of("Europe/London"))
        val days = listOf(today, today.plusDays(1)).map { day -> sky.schedules(wanted.map { it.first }, day) }
        val writer = ListingWriter(db.programmes(), SKY_GUIDE_SOURCE)
        for ((sid, key) in wanted) {
            val list = days.flatMap { it[sid].orEmpty() }.sortedBy { it.start }.distinctBy { it.start }
            list.forEachIndexed { i, e ->
                val stop = if (e.durationMs > 0) e.start + e.durationMs else list.getOrNull(i + 1)?.start ?: (e.start + HOUR / 2)
                if (stop >= now - HOUR) writer.add(ProgrammeEntity(key, e.start, stop, e.title, e.synopsis, SKY_GUIDE_SOURCE))
            }
        }
        // A day that didn't arrive says nothing about what is on then.
        val incomplete = wanted.filter { (sid, _) -> days.any { it[sid].isNullOrEmpty() } }.mapTo(HashSet()) { it.second }
        db.withTransaction { writer.finish(incomplete) }
        return writer.listed
    }

    /**
     * Fills channels from an XMLTV [feed]. [keysFor] says which guide keys a feed channel covers;
     * the first feed channel to cover a key keeps it. [times] bounds the listings kept: from its
     * start (by when they end) to its end (by when they begin).
     */
    private suspend fun fillFromFeed(feed: InputStream, source: Long, times: LongRange, keysFor: (id: String, names: List<String>) -> List<String>?): Set<String> {
        val claimed = HashSet<String>()
        val idMap = HashMap<String, List<String>>()
        val writer = ListingWriter(db.programmes(), source)
        feed.use { input ->
            XmltvParser.parse(input, Xml.newPullParser(), accept = { it in idMap },
                onChannel = { id, names ->
                    val keys = keysFor(id, names)?.filter { it !in claimed }
                    if (!keys.isNullOrEmpty()) { idMap[id] = keys; claimed += keys }
                },
            ) { p ->
                if (p.stop < times.first || p.start > times.last) return@parse
                idMap[p.channel]?.forEach { key -> writer.add(ProgrammeEntity(key, p.start, p.stop, p.title, p.description, source)) }
            }
        }
        db.withTransaction { writer.finish() }
        return writer.listed
    }

    /**
     * Sports channels without listings, hidden groups included, from other countries' guides
     * (beIN's own feed, then up to [MAX_COUNTRY_FEEDS] countries: football-rights markets first).
     * Only the next two days are kept, to keep the database small. Returns every channel these
     * guides are for, and adds those they had listings for to [filled].
     */
    private suspend fun fillSportsGuides(covered: Set<String>, filled: MutableMap<String, Long>, now: Long, errors: MutableList<String>): Set<String> {
        data class Row(val key: String, val tvg: String?, val name: String, val country: String?)
        val rows = db.channels().namedKeys()
            .filter { it.epgKey !in covered && it.epgKey !in filled && isSports(it) }
            .map { Row(it.epgKey, it.tvgId, it.name, SportsGuides.country(it.name, it.groupTitle, it.tvgId)) }
            .distinctBy { it.key }
        if (rows.isEmpty()) return emptySet()
        // Countries that have unguided sports channels, football-rights markets first, then by count.
        val counts = rows.mapNotNull { it.country }.groupingBy { it }.eachCount()
        val feeds = listOf(SportsGuides.BEIN) + counts.keys.sortedWith(
            compareBy<String> { SportsGuides.FOOTBALL_PRIORITY.indexOf(it).let { i -> if (i < 0) 999 else i } }
                .thenByDescending { counts[it] }
        ).take(MAX_COUNTRY_FEEDS)
        // epgshare01's file names change now and then (US1 went away): read its listing (daily).
        val index = runCatching {
            cachedFeed(SportsGuides.INDEX_URL, maxAgeMs = 24 * HOUR).use { SportsGuides.parseIndex(it.reader().readText()) }
        }.getOrNull()?.takeIf { it.isNotEmpty() }
        for (code in feeds) for (file in SportsGuides.filesFor(code, index)) {
            val left = rows.filter { it.key !in filled && (code == SportsGuides.BEIN || it.country == code) }
            if (left.isEmpty()) continue
            val byId = left.filter { it.tvg != null }.groupBy({ SportsGuides.idKey(it.tvg!!) }, { it })
            val byName = left.groupBy({ SportsGuides.nameKey(it.name) }, { it })
            runCatching {
                fillFromFeed(cachedFeed(SportsGuides.fileUrl(file)), SPORTS_GUIDE_SOURCE, now - 6 * HOUR..now + 2 * DAY) { id, names ->
                    // Same-named channels exist in many countries (beIN Sports 1 FR/US/MENA…).
                    val feedCountry = SportsGuides.feedCountry(id) ?: code.takeIf { it != SportsGuides.BEIN }
                    (byId[SportsGuides.idKey(id)]
                        ?: names.firstNotNullOfOrNull { n -> byName[SportsGuides.nameKey(n)] }
                            ?.filter { r -> r.country == null || feedCountry == null || r.country == feedCountry })
                        ?.map { it.key }
                }
            }.onSuccess { keys -> keys.forEach { filled[it] = SPORTS_GUIDE_SOURCE } }
                .onFailure { errors += "Sports guide $file: ${reason(it)}" }
        }
        return rows.mapTo(HashSet()) { it.key }
    }

    private fun isSports(row: NamedKey) =
        TeamNames.isSportsChannel(ChannelEntity("", 0, row.name, row.tvgId, null, row.groupTitle, "", 0, null))

    /** Backup feeds are big and change slowly: download at most every 6 hours. The last copy serves when a download fails. */
    private fun cachedFeed(url: String, maxAgeMs: Long = 6 * HOUR): InputStream {
        val file = java.io.File(cacheDir, FEED_PREFIX + Integer.toHexString(url.hashCode()))
        if (!file.exists() || System.currentTimeMillis() - file.lastModified() > maxAgeMs) {
            runCatching { download(url, file) }.onFailure {
                if (!file.exists()) throw it
                Logs.w(TAG, "${redact(url)}: ${reason(it)}. Using the copy from ${java.util.Date(file.lastModified())}")
            }
        }
        return gunzipIfNeeded(BufferedInputStream(file.inputStream()))
    }

    private fun download(url: String, file: java.io.File) {
        val response = http.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).execute()
        response.use {
            if (!it.isSuccessful) error("HTTP ${it.code}")
            val tmp = java.io.File(file.path + ".part")
            tmp.outputStream().use { out -> it.body!!.byteStream().copyTo(out) }
            tmp.renameTo(file)
        }
    }

    /** Feeds no longer used, or too old to have anything left to show. */
    private fun dropOldFeeds(now: Long) {
        cacheDir.listFiles { f -> f.name.startsWith(FEED_PREFIX) && now - f.lastModified() > 7 * DAY }?.forEach { it.delete() }
    }

    suspend fun addSource(source: SourceEntity): Long = db.sources().insert(source)

    // ---- The user's choices

    /**
     * Imported favourites / hidden / order for [sourceId], in place of the ones here. They are
     * stored at once, and show from the source's next refresh or [applyPrefsNow].
     */
    suspend fun seedPrefs(sourceId: Long, prefs: List<ChannelPrefs>) = db.withTransaction {
        db.channels().deleteChoices(sourceId)
        ChannelChoices.imported(sourceId, prefs).chunked(CHUNK).forEach { db.channels().saveChoices(it) }
    }

    /**
     * Makes a source's channels match [prefs] straight away, without downloading anything: the
     * stored playlist is sorted into rows again under the current groups and settings. The Sky
     * layout isn't matched again; call [applySky] once every source is done.
     */
    suspend fun applyPrefsNow(sourceId: Long, prefs: List<ChannelPrefs>) = withContext(Dispatchers.IO) {
        seedPrefs(sourceId, prefs)
        if (db.channels().countForSource(sourceId) > 0) writeRows(sourceId) { playlistRows(sourceId) }
        Unit
    }

    /** A source's rows as its playlist gave them, before merging and the user's choices. */
    private suspend fun playlistRows(sourceId: Long): List<ChannelEntity> {
        val order = providerList.order(sourceId)
        return db.channels().forSource(sourceId).map { row ->
            val listed = order[row.id]
            row.copy(
                groupTitle = if (listed != null) listed.value else row.groupTitle, position = listed?.index ?: row.position,
                primaryId = null, streamCount = 1, rowCatchupDays = 0, skyNumber = null, skySection = null,
                favourite = false, hidden = false, sortOrder = Int.MAX_VALUE,
            )
        }.sortedBy { it.position }
    }

    /** Hides or shows one group, now and after every refresh. Hiding it hides channels shown by hand too. */
    suspend fun setGroupHidden(group: String, hidden: Boolean) {
        val before = settings.hiddenGroups()
        settings.setHiddenGroups(if (hidden) before + group else before - group)
        db.withTransaction {
            if (hidden) { db.channels().forgetShown(listOf(group)); db.channels().hideGroups(listOf(group)) }
            else db.channels().showGroups(listOf(group))
        }
    }

    /** Shows only [visible] groups, now and after every refresh. Channels hidden or shown one at a time stay so. */
    suspend fun showOnlyGroups(visible: Set<String>) {
        val all = db.channels().groups()
        val before = settings.hiddenGroups()
        val hidden = ChannelChoices.groupsToHide(all, visible, before)
        settings.setHiddenGroups(hidden)
        db.withTransaction {
            (hidden - before).chunked(CHUNK).forEach { db.channels().forgetShown(it) }
            hidden.chunked(CHUNK).forEach { db.channels().hideGroups(it) }
            all.filter { it !in hidden }.chunked(CHUNK).forEach { db.channels().showGroups(it) }
        }
    }

    suspend fun deleteSource(id: Long) {
        db.withTransaction {
            // Another playlist with the same guide may have left some of its listings to this one.
            if (db.channels().sharesGuide(id)) db.sources().guidesWanted()
            db.channels().deleteForSource(id)
            db.channels().deleteChoices(id)
            db.programmes().deleteForSource(id)
            db.sources().delete(id)
        }
        providerList.delete(id)
    }

    // ---- Refreshing

    /**
     * Refreshes the sources [ids] in turn, and only the guides of [guidesOnly], then lays out Sky and fills
     * guide gaps once for all of them. When, and that it isn't twice at once, is up to GuideWork.
     */
    suspend fun refreshAll(ids: Set<Long>, guidesOnly: Set<Long> = emptySet()) {
        if (ids.isEmpty() && guidesOnly.isEmpty()) return
        refreshLock.withLock {
            withContext(Dispatchers.IO) {
                // Channels first: they take seconds, and a guide can take minutes.
                val results = ids.associateWith { refreshChannels(it) }
                val newRows = results.values.any { it == true }
                if (newRows) layOutSky()
                val guides = ids.filter { results[it] != null } + (guidesOnly - ids)
                // Nothing could be reached: the gaps are as they were, until the backup feeds are due again.
                if (guides.isEmpty() && System.currentTimeMillis() - (gapReport?.at ?: 0) < 6 * HOUR) return@withContext
                val newListings = guides.map { refreshGuide(it) }.any { it }
                // Again only if there are new listings to compare with Sky's schedule.
                if (!newRows || newListings) layOutSky()
                runCatching { fillGuideGaps() }.onFailure { Logs.w(TAG, "Guide gap fill failed", it) }
                runCatching { dropOldListings() }.onFailure { Logs.w(TAG, "Couldn't clear old listings", it) }
            }
        }
    }

    private suspend fun layOutSky() = runCatching { applySky() }.onFailure { Logs.w(TAG, "Sky layout failed", it) }

    /** Whether any channel changed, or null if the refresh failed (the source says why). */
    private suspend fun refreshChannels(sourceId: Long): Boolean? {
        val src = db.sources().get(sourceId) ?: return null
        try {
            val started = System.currentTimeMillis()
            var timezone: String? = null
            val stored = when (src.type) {
                SourceType.XTREAM -> {
                    val live = xtream.liveChannels(XtreamClient.Account(src.url.trimEnd('/'), src.username.orEmpty(), src.password.orEmpty()))
                    // Without groups every hidden one would come back.
                    check(live.grouped || !db.channels().hasGroups(src.id)) { "The provider didn't send its groups, so Ferry kept the old list" }
                    timezone = live.timezone
                    storeChannels(src, live.entries.asSequence())
                }
                SourceType.M3U -> open(resolveUrls(src).first).bufferedReader().use { reader ->
                    // Xtream-style M3Us also list films and series; Ferry is live TV only.
                    storeChannels(src, M3uParser.parse(reader).filterNot { it.isVod() })
                }
                SourceType.BBC -> storeChannels(src, bbc.entries(bbcRegion(src)).asSequence())
            }
            val now = System.currentTimeMillis()
            Logs.i(TAG, "${src.name}: ${stored.count} channels in ${now - started}ms")
            db.sources().channelsDone(src.id, src.url, now, stored.count, timezone, guideBy = now + guideRetryDelay(0))
            return stored.changed
        } catch (e: CancellationException) {
            throw e
        } catch (e: ShortPlaylist) {
            Logs.w(TAG, "${src.name}: ${e.message}")
            db.sources().channelsRefused(src.id, e.count, e.message)
        } catch (e: Exception) {
            Logs.w(TAG, "Refresh failed for ${src.name}", e)
            db.sources().channelsFailed(src.id, reason(e))
        }
        return null
    }

    /** Whether any listing changed. A failure is noted on the source and tried again later, on its own. */
    private suspend fun refreshGuide(sourceId: Long): Boolean {
        val src = db.sources().get(sourceId) ?: return false
        val changed = try {
            val writer = when (src.type) {
                SourceType.BBC -> refreshBbcSchedules(src)
                else -> resolveUrls(src).second?.let { refreshEpg(src, it) }
            }
            writer?.let { Logs.i(TAG, "${src.name}: guide for ${it.listed.size} channels, ${it.changes} changes") }
            db.sources().guideDone(src.id)
            writer != null && writer.changes > 0
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logs.w(TAG, "Guide failed for ${src.name}", e)
            db.sources().guideFailed(src.id, "Guide: ${reason(e)}", System.currentTimeMillis() + guideRetryDelay(src.guideFailures))
            true // some of it may have been written
        }
        // Deleted while its guide was downloading: no refresh or delete would ever clear these.
        if (db.sources().get(src.id) == null) db.programmes().deleteForSource(src.id)
        return changed
    }

    /** A playlist much shorter than last time: more likely a provider's bad day than its new line-up. */
    private class ShortPlaylist(val count: Int, previous: Int) : Exception() {
        override val message = "The playlist came back with only $count channels instead of $previous, so Ferry kept the old list. " +
            "If the next refresh finds the same, Ferry will use it."
    }

    private class Stored(val count: Int, val changed: Boolean)

    private suspend fun storeChannels(src: SourceEntity, entries: Sequence<M3uEntry>): Stored {
        // Entries with the same name and guide ID (backup copies, or regions a provider names
        // alike) each keep a row: the second gets "<id>-2" and so on, and duplicate merging folds
        // them into one channel with the rest as alternative streams.
        val seen = HashMap<String, Int>()
        val parsed = entries
            .mapIndexed { index, entry -> entry.toChannel(src.id, index, seen.merge(channelId(src.id, entry), 1, Int::plus)!!) }
            .toList()
        require(parsed.isNotEmpty()) { "No live channels found" }
        val previous = db.channels().countForSource(src.id)
        if (tooShort(parsed.size, previous, db.sources().get(src.id)?.refusedCount ?: 0)) throw ShortPlaylist(parsed.size, previous)
        val stored = writeRows(src.id) { parsed }
        // Before merging, rows still have the playlist's own categories and order.
        runCatching { providerList.save(src.id, parsed.map { ProviderList.Entry(it.groupTitle?.takeIf(String::isNotBlank), it.id) }) }
            .onFailure { Logs.w(TAG, "Couldn't save the provider list for ${src.name}", it) }
        return stored
    }

    /** Turns a [playlist] into a source's channel rows: the user's choices, merged duplicates and Sky places put back. */
    private suspend fun writeRows(sourceId: Long, playlist: suspend () -> List<ChannelEntity>): Stored = rowsLock.withLock {
        val dao = db.channels()
        val channels = playlist()
        val merging = settings.mergeDuplicates()
        var stored: Stored? = null
        while (stored == null) {
            val choices = dao.choices(sourceId)
            val hiddenGroups = settings.hiddenGroups()
            val gone = ChannelChoices.missing(choices, channels).map { it.channelId }
            val passed = ChannelChoices.passOn(choices, channels, gone.chunked(CHUNK).flatMap { dao.rowsOf(it) })
            val here = if (merging && choices.any { it.hidden == true }) dao.idsForSource(sourceId).toHashSet() else emptySet()
            val applied = ChannelChoices.apply(channels, choices - passed.drop.toSet() + passed.save, hiddenGroups, merging, here)
            val merged = Duplicates.merge(applied.channels, merging)
            stored = db.withTransaction {
                // Deleted while its playlist was downloading: writing now would leave channels for a
                // source that no longer exists, which no refresh or delete would ever clear.
                check(db.sources().get(sourceId) != null) { "The playlist was removed during the refresh" }
                // Something was hidden or starred meanwhile: work it out again rather than undo it.
                if (dao.choices(sourceId) != choices || settings.hiddenGroups() != hiddenGroups) return@withTransaction null
                dao.apply(passed)
                dao.apply(applied.edit)
                val changed = replaceRows(sourceId, SkyMatcher.keepPlaces(merged, dao.skyPlaces().filter { it.sourceId == sourceId }))
                Stored(merged.count { it.primaryId == null }, changed)
            }
        }
        stored
    }

    /** Writes only the rows that differ, so lists on screen aren't rebuilt for nothing. True if any did. */
    private suspend fun replaceRows(sourceId: Long, rows: List<ChannelEntity>): Boolean {
        val dao = db.channels()
        val old = dao.idsForSource(sourceId).toHashSet()
        val gone = old - rows.mapTo(HashSet()) { it.id }
        gone.chunked(CHUNK).forEach { dao.deleteIds(it) }
        var changed = gone.isNotEmpty()
        for (some in rows.chunked(CHUNK)) {
            val stored = if (old.isEmpty()) emptyMap() else dao.byIds(some.map { it.id }).associateBy { it.id }
            val different = some.filter { stored[it.id] != it }
            if (different.isNotEmpty()) { dao.upsert(different); changed = true }
        }
        return changed
    }

    private suspend fun refreshBbcSchedules(src: SourceEntity): ListingWriter {
        val schedules = bbc.schedules(bbcRegion(src), src.id)
        if (schedules.programmes.isEmpty()) error(schedules.error ?: "BBC iPlayer sent no schedules")
        val writer = ListingWriter(db.programmes(), src.id)
        val recent = System.currentTimeMillis() - HOUR
        schedules.programmes.forEach { if (it.stop >= recent) writer.add(it) }
        db.withTransaction { writer.finish(schedules.incomplete) }
        return writer
    }

    private fun bbcRegion(src: SourceEntity) =
        src.url.takeIf { it in BbcIplayer.REGIONS } ?: BbcIplayer.DEFAULT_REGION

    private suspend fun refreshEpg(src: SourceEntity, url: String): ListingWriter {
        val keys = db.channels().epgKeys(src.id).toHashSet()
        val now = System.currentTimeMillis()
        // Channels with catch-up keep their past programmes for the archive window (max 7 days).
        val archive = db.channels().catchupKeys().associate { it.epgKey to now - archiveMs(it.days) }
        // Hidden channels only need a guide to be looked at when shown again, except sports: the
        // football finder searches those days ahead.
        val hidden = db.channels().hiddenKeys(src.id).groupBy { it.epgKey }
        val brief = HashMap<String, Boolean>()
        val writer = ListingWriter(db.programmes(), src.id)
        open(url).use { input ->
            XmltvParser.parse(input, Xml.newPullParser(), accept = { it in keys }) { p ->
                if (p.stop < (archive[p.channel] ?: (now - HOUR))) return@parse
                if (p.start > now + 2 * DAY && brief.getOrPut(p.channel) { hidden[p.channel]?.none(::isSports) ?: false }) return@parse
                writer.add(ProgrammeEntity(p.channel, p.start, p.stop, p.title, p.description, src.id))
            }
        }
        db.withTransaction { writer.finish(); writer.dropUnlisted(keys, now) }
        if (writer.listed.isEmpty() && db.programmes().hasUpcoming(src.id, now)) error("the provider sent an empty guide, so Ferry kept the old one")
        return writer
    }

    /** Listings past their channel's catch-up window, and those of channels no playlist has any more. */
    private suspend fun dropOldListings() {
        val now = System.currentTimeMillis()
        val dao = db.programmes()
        val channels = db.channels().allEpgKeys().toHashSet()
        dao.keys().filter { it !in channels }.chunked(CHUNK).forEach { dao.deleteAll(it) }
        dao.deletePast(now - HOUR)
        db.channels().catchupKeys().map { it.days }.distinct().forEach { dao.deleteArchived(it, now - archiveMs(it)) }
    }

    private fun open(url: String): InputStream {
        val response = http.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).execute()
        if (!response.isSuccessful) {
            response.close()
            error("HTTP ${response.code} from ${redact(url)}")
        }
        return gunzipIfNeeded(BufferedInputStream(response.body!!.byteStream()))
    }

    /** Sniff gzip magic bytes: many EPG feeds are .xml.gz without Content-Encoding. */
    private fun gunzipIfNeeded(stream: BufferedInputStream): InputStream {
        stream.mark(2)
        val gz = stream.read() == 0x1f && stream.read() == 0x8b
        stream.reset()
        return if (gz) GZIPInputStream(stream) else stream
    }

    companion object {
        private const val TAG = "ChannelRepository"
        /** Rows per statement: SQLite takes 999 variables. */
        private const val CHUNK = 500
        private const val HOUR = 3_600_000L
        private const val DAY = 24 * HOUR
        private const val FEED_PREFIX = "backup_epg_"
        /** Pseudo source ids for backup guide data, so each fill can replace its own rows. */
        const val SKY_GUIDE_SOURCE = -1L
        const val BACKUP_GUIDE_SOURCE = -2L
        /** Other countries' sports guides (epgshare01). */
        const val SPORTS_GUIDE_SOURCE = -3L
        private const val MAX_COUNTRY_FEEDS = 14
        const val USER_AGENT = "Ferry/0.1 (Android TV)"

        fun resolveUrls(src: SourceEntity): Pair<String, String?> = when (src.type) {
            SourceType.M3U -> src.url to src.epgUrl?.takeIf { it.isNotBlank() }
            SourceType.BBC -> "" to null
            SourceType.XTREAM -> {
                val base = src.url.trimEnd('/')
                val auth = "username=${enc(src.username)}&password=${enc(src.password)}"
                "$base/get.php?$auth&type=m3u_plus&output=ts" to
                    (src.epgUrl?.takeIf { it.isNotBlank() } ?: "$base/xmltv.php?$auth")
            }
        }

        private fun enc(s: String?) = URLEncoder.encode(s.orEmpty(), "UTF-8")

        /** The server in [url], for logs and errors. A login can be anywhere else in it. */
        fun redact(url: String): String =
            url.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#').substringAfterLast('@')

        private fun reason(e: Throwable) = e.message ?: e.javaClass.simpleName

        private fun archiveMs(days: Int) = days.coerceAtMost(7) * DAY

        /**
         * Whether to turn down a playlist of [count] channels when the source had [previous]:
         * under half of a big list, unless the last refresh ([refused]) came back about as short
         * or the source's address has changed since.
         */
        fun tooShort(count: Int, previous: Int, refused: Int): Boolean = when {
            previous < 200 || count * 2 >= previous || refused == SourceEntity.ANY_SIZE -> false
            else -> refused == 0 || kotlin.math.abs(count - refused) > maxOf(10, refused / 10)
        }

        /** How long to wait after a guide has failed [failures] times before: half an hour, doubling to 8 hours. */
        fun guideRetryDelay(failures: Int): Long = (HOUR / 2) shl failures.coerceIn(0, 4)

        private val VOD_PATH = Regex("/(movie|series)/[^/]+/[^/]+/")
        private val VOD_EXT = Regex("\\.(mkv|mp4|avi|m4v)(\\?.*)?$", RegexOption.IGNORE_CASE)
        fun M3uEntry.isVod() = VOD_PATH.containsMatchIn(url) || VOD_EXT.containsMatchIn(url)

        fun channelId(sourceId: Long, entry: M3uEntry): String = channelId(sourceId, entry.tvgId, entry.name)

        fun channelId(sourceId: Long, tvgId: String?, name: String): String {
            val raw = "$sourceId|${tvgId.orEmpty()}|$name"
            val digest = MessageDigest.getInstance("SHA-1").digest(raw.toByteArray())
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }

        /** The channel as the playlist has it; [ChannelChoices] adds what the user chose. */
        fun M3uEntry.toChannel(sourceId: Long, index: Int, occurrence: Int = 1): ChannelEntity = ChannelEntity(
            id = channelId(sourceId, this).let { if (occurrence > 1) "$it-$occurrence" else it },
            sourceId = sourceId,
            name = name,
            tvgId = tvgId,
            logo = logo,
            groupTitle = group,
            streamUrl = url,
            position = index,
            number = number,
            catchupDays = catchupDays ?: 0,
        )
    }
}
