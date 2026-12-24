package dev.sysmoon.ferry.data

import androidx.room.InvalidationTracker
import dev.sysmoon.ferry.Logs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/** A programme the user asked to be told about when it starts. */
@Serializable
data class Reminder(
    val channelId: String,
    val epgKey: String,
    val start: Long,
    val stop: Long,
    val title: String,
    val channelName: String,
    /** Set for a football fixture reminder: the ESPN event id. Pops up [FIXTURE_LEAD_MS] before kick-off. */
    val fixtureId: String? = null,
    /** Set when a [ReminderRule] made this one ("every episode", every My teams match): the rule's key. */
    val rule: String? = null,
) {
    val key: String get() = "$epgKey@$start"
    val lead: Long get() = if (fixtureId != null) FIXTURE_LEAD_MS else LEAD_MS

    /** The showing itself, for telling two reminders for the same thing apart from two showings. A match keeps its own when its kick-off moves. */
    val showing: String get() = if (fixtureId != null) epgKey else key

    companion object {
        const val LEAD_MS = 120_000L
        const val FIXTURE_LEAD_MS = 5 * 60_000L

        fun of(channel: ChannelEntity, p: ProgrammeEntity) =
            Reminder(channel.primaryId ?: channel.id, channel.epgKey, p.start, p.stop, p.title, channel.displayName)

        fun of(f: Fixture, rule: String? = null) =
            Reminder("", "fixture:${f.id}", f.kickoff, f.kickoff + 2 * 3_600_000L, f.title, f.competition.label, f.id, rule)
    }
}

/**
 * "Every episode": a reminder for each later showing of one title on one channel, or (with no
 * channel) for every My teams match. Only the rule is the user's; the reminders it stands for are
 * worked out again when the listings change.
 */
@Serializable
data class ReminderRule(
    val channelId: String = "",
    val epgKey: String = "",
    val title: String = "",
    val channelName: String = "",
    /** Showings cancelled one at a time ([Reminder.showing]), which stay cancelled. */
    val skipped: List<String> = emptyList(),
) {
    val teams: Boolean get() = epgKey.isEmpty()
    val key: String get() = if (teams) TEAMS else "$epgKey|${showName(title)}"

    fun covers(epgKey: String, title: String): Boolean = !teams && this.epgKey == epgKey && showName(this.title) == showName(title)

    /** The showings still to come in [upcoming], the channel's listings from now on. */
    fun showings(upcoming: List<ProgrammeEntity>, now: Long): List<Reminder> {
        val name = showName(title)
        return upcoming.asSequence()
            .filter { it.start > now + Reminder.LEAD_MS && it.title.contains(name.substringBefore(' '), ignoreCase = true) && showName(it.title) == name }
            .map { Reminder(channelId, epgKey, it.start, it.stop, it.title, channelName, rule = key) }
            .filter { it.showing !in skipped }
            .take(MOST).toList()
    }

    companion object {
        const val TEAMS = "teams"
        /** Enough for a week of a daily programme. An hourly one gets the next day or so, topped up as the day goes on. */
        const val MOST = 20

        /** Labels guides put on some showings and not others: "New:", a raised "ᴺᵉʷ" or "ᴸᶦᵛᵉ", "(R)", "S2 E5". */
        private val LABELS = Regex("""^\s*(?:new|live|brand new)\s*:|\p{Lm}+|[(\[](?:new|r|rpt|repeat|live|hd)[)\]]|[(\[]?\bs\d{1,3}\s*[,:]?\s*ep?\s*\d{1,4}\b[)\]]?""", RegexOption.IGNORE_CASE)
        private val GAPS = Regex("""\s+""")
        /** [title] without what differs from one showing to the next. */
        fun showName(title: String): String =
            title.replace(LABELS, " ").replace(GAPS, " ").trim().trimEnd('-', ':', ',', ' ').lowercase().ifEmpty { title.trim().lowercase() }
    }
}

/** [old] with one rule's reminders replaced by [wanted]. One already set by hand for the same showing stands, and isn't doubled. */
internal fun withRule(old: List<Reminder>, rule: String, wanted: List<Reminder>, now: Long): List<Reminder> {
    // One about to go off is left alone: the listing may have moved, but it's too late to say so.
    val kept = old.filter { it.rule != rule || it.start <= now + it.lead }
    val have = kept.mapTo(HashSet()) { it.showing }
    return (kept + wanted.filter { it.showing !in have }).sortedBy { it.start }
}

/**
 * [old] after a look at the latest [fixtures]: follows kick-offs that have moved, drops matches
 * that are off, and with [rule] adds every match of [myTeams]. A match that isn't in the list (its
 * competition couldn't be loaded) is left as it was.
 */
internal fun withFixtures(old: List<Reminder>, fixtures: List<Fixture>, rule: ReminderRule?, myTeams: Set<String>, now: Long): List<Reminder> {
    val byId = fixtures.associateBy { it.id }
    fun mine(f: Fixture) = f.home.id in myTeams || f.away.id in myTeams
    val kept = old.mapNotNull { r ->
        if (r.rule == ReminderRule.TEAMS && rule == null) return@mapNotNull null
        val f = r.fixtureId?.let { byId[it] } ?: return@mapNotNull r
        when {
            !f.isAhead(now) -> null
            r.rule == ReminderRule.TEAMS && !mine(f) -> null
            f.kickoff != r.start -> r.copy(start = f.kickoff, stop = f.kickoff + (r.stop - r.start))
            else -> r
        }
    }
    if (rule == null) return kept.sortedBy { it.start }
    val have = kept.mapTo(HashSet()) { it.showing }
    val more = fixtures.filter { mine(it) && it.state == MatchState.UPCOMING && it.kickoff > now + Reminder.FIXTURE_LEAD_MS }
        .map { Reminder.of(it, ReminderRule.TEAMS) }.filter { it.showing !in have && it.showing !in rule.skipped }
    return (kept + more).distinctBy { it.showing }.sortedBy { it.start }
}

/**
 * [rules], remembering that the showings in [gone] were cancelled one at a time. That goes for one
 * set by hand too, if a rule would cover it: the rule would only bring it back.
 */
internal fun skipping(rules: List<ReminderRule>, gone: List<Reminder>): List<ReminderRule> = rules.map { rule ->
    fun covers(r: Reminder) = if (rule.teams) r.fixtureId != null else r.fixtureId == null && rule.covers(r.epgKey, r.title)
    val mine = gone.filter { it.rule == rule.key || (it.rule == null && covers(it)) }.map { it.showing }
    if (mine.isEmpty()) rule else rule.copy(skipped = (rule.skipped + mine).distinct().takeLast(60))
}

/**
 * When to look at the fixtures again for the sake of [reminders]: a few times a day, and a little
 * before the next one is due, in case the match has moved or is off.
 */
internal fun nextFixtureLook(reminders: List<Reminder>, now: Long): Long = reminders
    .filter { it.fixtureId != null }.map { it.start - it.lead - 10 * 60_000L - now }.filter { it > 60_000L }
    .minOrNull().let { minOf(it ?: Long.MAX_VALUE, 6 * 3_600_000L) }

/**
 * When an unanswered reminder goes: [after] past the start, but never less than two minutes after
 * it was first on screen. One that was late to be shown (Ferry was closed, or another was in front)
 * used to vanish as it appeared.
 */
internal fun goneBy(start: Long, firstShown: Long, after: Long): Long = maxOf(start + after, firstShown + 2 * 60_000L)

/** Reminders that have come due and nobody has answered, in the order they came. */
internal class DueQueue {
    private val waiting = ArrayList<Reminder>()
    private val shown = HashMap<String, Long>()

    @Synchronized fun add(due: List<Reminder>) { waiting += due.filter { d -> waiting.none { it.key == d.key } } }

    /** The one to show now. Any whose programme is over are dropped. */
    @Synchronized fun current(now: Long): Reminder? { waiting.removeAll { it.stop <= now }; return waiting.firstOrNull() }

    @Synchronized fun answered(key: String) { waiting.removeAll { it.key == key }; shown.remove(key) }

    /** Everything still worth showing, for someone else to show. */
    @Synchronized fun take(now: Long): List<Reminder> =
        waiting.filter { it.stop > now }.also { waiting.clear(); shown.clear() }

    /** When [r] was first on screen: now, if this is the first time. */
    @Synchronized fun firstShown(r: Reminder, now: Long): Long = shown.getOrPut(r.key) { now }
}

/**
 * Reminders for upcoming programmes. When one starts, [due] holds it until the user answers the
 * pop-up (or the programme ends), and [fired] tells Home Assistant. Two due together are shown one
 * after the other.
 */
class ReminderManager(private val settings: Settings, scope: CoroutineScope) {
    val reminders: StateFlow<List<Reminder>> = settings.reminders.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** Fired and not yet shown to anyone: Ferry's own pop-up works through these, or Harbour takes them to say over whatever else is on. */
    private val queue = DueQueue()
    private val _due = MutableStateFlow<Reminder?>(null)
    val due: StateFlow<Reminder?> = _due.asStateFlow()

    private val _fired = MutableSharedFlow<Reminder>(extraBufferCapacity = 8)
    val fired: SharedFlow<Reminder> = _fired

    fun has(channel: ChannelEntity, programme: ProgrammeEntity): Boolean =
        reminders.value.any { it.epgKey == channel.epgKey && it.start == programme.start }

    /** Adds or removes a reminder; returns true if one is now set. */
    suspend fun toggle(channel: ChannelEntity, programme: ProgrammeEntity): Boolean {
        val on = !has(channel, programme)
        set(channel, programme, on)
        return on
    }

    /** Adds a reminder, or removes it. */
    suspend fun set(channel: ChannelEntity, programme: ProgrammeEntity, on: Boolean) {
        val r = Reminder.of(channel, programme)
        if (on) settings.updateReminders { list -> (list.filterNot { it.key == r.key } + r).sortedBy(Reminder::start) }
        else cancel { it.key == r.key }
    }

    /** Cancels [r] alone: if a rule made it, the rule carries on without this showing. */
    suspend fun cancel(r: Reminder) = cancel { it.key == r.key }

    private suspend fun cancel(which: (Reminder) -> Boolean) = settings.editReminders { list, rules ->
        val (gone, left) = list.partition(which)
        left to skipping(rules, gone)
    }

    /** Hands over what has fired and is still on. Whoever takes it shows it, so Ferry doesn't ask again. */
    fun take(now: Long = System.currentTimeMillis()): List<Reminder> = queue.take(now).also { _due.value = queue.current(now) }

    /** Adds or removes a reminder for a match (five minutes before kick-off); true if one is now set. */
    suspend fun toggleFixture(f: Fixture): Boolean {
        var set = false
        settings.editReminders { list, rules ->
            val (had, others) = list.partition { it.fixtureId == f.id }
            when {
                had.isNotEmpty() -> others to skipping(rules, had)
                // A match that's off has nothing to be reminded of.
                f.state == MatchState.OFF -> list to rules
                else -> { set = true; (list + Reminder.of(f)).sortedBy { it.start } to rules }
            }
        }
        return set
    }

    /** The one on screen has been answered: on to the next, if another is waiting. */
    fun dismiss() {
        _due.value?.let { queue.answered(it.key) }
        _due.value = queue.current(System.currentTimeMillis())
    }

    /** When the pop-up for [r] should go by itself: [after] past the start. See [goneBy]. */
    fun goesAt(r: Reminder, after: Long): Long = goneBy(r.start, queue.firstShown(r, System.currentTimeMillis()), after)

    init {
        scope.launch {
            while (isActive) {
                runCatching { check() }
                delay(15_000)
            }
        }
    }

    private suspend fun check() {
        val now = System.currentTimeMillis()
        _due.value = queue.current(now)
        val startingNow = settings.reminders.first().filter { it.start <= now + it.lead }
        if (startingNow.isEmpty()) return
        settings.updateReminders { list -> list.filterNot { r -> startingNow.any { it.key == r.key } } }
        // Only remind about programmes still on (Ferry may have been off when one started).
        val on = startingNow.filter { it.stop > now }.sortedBy { it.start }
        if (on.isEmpty()) return
        queue.add(on)
        _due.value = queue.current(now)
        on.forEach(_fired::tryEmit)
    }
}

/**
 * Turns each [ReminderRule] into ordinary reminders, so everything that knows about reminders (the
 * guide, the phone page, Home Assistant, Harbour) needs to know nothing about rules.
 *
 * Listings are only looked at after they change, at most every [LISTINGS_GAP_MS], and only for the
 * channels that have a rule. Fixtures are looked at a few times a day and shortly before a match
 * someone is to be reminded of.
 */
@OptIn(FlowPreview::class)
class ReminderRules(
    private val settings: Settings,
    private val db: FerryDatabase,
    private val football: FootballData,
    scope: CoroutineScope,
) {
    val rules: StateFlow<List<ReminderRule>> = settings.reminderRules.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** The rule that covers [programme], if there is one. */
    fun ruleFor(channel: ChannelEntity, programme: ProgrammeEntity): ReminderRule? =
        rules.value.firstOrNull { it.covers(channel.epgKey, programme.title) }

    /** Reminds about [programme] and every later showing on [channel]. Returns how many are in the guide so far. */
    suspend fun add(channel: ChannelEntity, programme: ProgrammeEntity): Int {
        val rule = ReminderRule(channel.primaryId ?: channel.id, channel.epgKey, programme.title, channel.displayName)
        val now = System.currentTimeMillis()
        val showings = rule.showings(upcoming(rule, now), now)
        settings.editReminders { list, rules ->
            // Ones already set by hand for this programme become the rule's, so cancelling it cancels them all.
            val others = list.filterNot { it.rule == null && it.fixtureId == null && rule.covers(it.epgKey, it.title) }
            withRule(others, rule.key, showings, now) to (rules.filterNot { it.key == rule.key } + rule)
        }
        return showings.size
    }

    /** Forgets the rule and every reminder it made. */
    suspend fun remove(rule: ReminderRule) = settings.editReminders { list, rules ->
        list.filterNot { it.rule == rule.key } to rules.filterNot { it.key == rule.key }
    }

    /** "Remind me" for every My teams match, on or off. */
    suspend fun setTeams(on: Boolean) {
        val rule = ReminderRule(title = "Every My teams match")
        if (!on) { remove(rule); return }
        settings.editReminders { list, rules -> list to (rules.filterNot { it.teams } + rule) } // the matches follow in a moment, from init
    }

    /** Fixtures have just been loaded for the Sports screen: use them while they're here. */
    suspend fun follow(fixtures: List<Fixture>) {
        val teams = rules.value.firstOrNull { it.teams }
        val now = System.currentTimeMillis()
        val mine = if (teams == null) emptySet() else settings.myTeams.first()
        val old = settings.reminders.first()
        if (withFixtures(old, fixtures, teams, mine, now) == old) return
        settings.editReminders { list, rules -> withFixtures(list, fixtures, rules.firstOrNull { it.teams }, mine, now) to rules }
    }

    private suspend fun upcoming(rule: ReminderRule, now: Long) = withContext(Dispatchers.IO) { db.programmes().upcoming(rule.epgKey, now, 1_000) }

    private suspend fun lookAtListings() {
        val now = System.currentTimeMillis()
        for (rule in settings.reminderRules.first().filterNot { it.teams }) {
            // No listings at all is a guide that didn't load, not a programme that was dropped.
            val upcoming = upcoming(rule, now)
            if (upcoming.isEmpty()) continue
            settings.editReminders { list, rules ->
                val current = rules.firstOrNull { it.key == rule.key } ?: return@editReminders list to rules
                withRule(list, rule.key, current.showings(upcoming, now), now) to rules
            }
        }
    }

    private suspend fun lookAtFixtures() {
        val labels = settings.reminders.first().filter { it.fixtureId != null }.map { it.channelName }.toSet()
        val wanted = Competition.enabled(settings.competitions()).toSet() + Competition.entries.filter { it.label in labels }
        follow(wanted.flatMap { c -> runCatching { football.fixtures(c, FootballData.today(), FootballData.DAYS_AHEAD) }.getOrDefault(emptyList()) })
    }

    private fun listingChanges(): Flow<Unit> = callbackFlow {
        val observer = object : InvalidationTracker.Observer("programmes") {
            override fun onInvalidated(tables: Set<String>) { trySend(Unit) }
        }
        trySend(Unit) // whatever changed while nobody was looking
        db.invalidationTracker.addObserver(observer)
        awaitClose { db.invalidationTracker.removeObserver(observer) }
    }

    init {
        scope.launch(Dispatchers.IO) {
            settings.reminderRules.map { list -> list.any { !it.teams } }.distinctUntilChanged().collectLatest { any ->
                if (!any) return@collectLatest
                // A guide refresh writes for minutes: wait for it to go quiet, then look once.
                listingChanges().debounce(QUIET_MS).conflate().collect {
                    runCatching { lookAtListings() }.onFailure { Logs.w("Reminders", "Couldn't look for later showings", it) }
                    delay(LISTINGS_GAP_MS)
                }
            }
        }
        scope.launch {
            var startUp = true
            combine(settings.reminderRules, settings.reminders, settings.myTeams, settings.competitions) { rules, reminders, teams, comps ->
                Triple(rules.any { it.teams } || reminders.any { it.fixtureId != null }, teams, comps)
            }.distinctUntilChanged().collectLatest { (any, _, _) ->
                delay(if (startUp) 30_000 else 300) // the first tune comes first
                startUp = false
                if (!any) return@collectLatest
                while (true) {
                    runCatching { lookAtFixtures() }.onFailure { Logs.w("Reminders", "Couldn't look at the fixtures", it) }
                    delay(nextFixtureLook(settings.reminders.first(), System.currentTimeMillis()))
                }
            }
        }
    }

    private companion object {
        const val QUIET_MS = 2 * 60_000L
        const val LISTINGS_GAP_MS = 5 * 3_600_000L
    }
}
