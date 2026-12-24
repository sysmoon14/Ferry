package dev.sysmoon.ferry.data

import java.text.Normalizer

object TeamNames {
    /** Extra names guides use for clubs (keys: normalised ESPN display names). */
    private val EXTRA = mapOf(
        "manchester united" to listOf("man utd", "man united", "manchester utd", "man u"),
        "manchester city" to listOf("man city", "manchester c"),
        "tottenham hotspur" to listOf("tottenham", "spurs"),
        "wolverhampton wanderers" to listOf("wolves", "wolverhampton"),
        "brighton hove albion" to listOf("brighton"),
        "nottingham forest" to listOf("nottm forest", "nott m forest", "notts forest"),
        "newcastle united" to listOf("newcastle"),
        "west ham united" to listOf("west ham"),
        "afc bournemouth" to listOf("bournemouth"),
        "leeds united" to listOf("leeds"),
        "crystal palace" to listOf("palace"),
        "sheffield united" to listOf("sheff utd", "sheffield utd"),
        "bayern munich" to listOf("bayern", "bayern munchen", "fc bayern"),
        "internazionale" to listOf("inter", "inter milan", "inter milano"),
        "inter milan" to listOf("inter", "internazionale"),
        "ac milan" to listOf("milan"),
        "paris saint germain" to listOf("psg", "paris sg", "paris st germain", "paris"),
        "atletico madrid" to listOf("atletico", "atletico de madrid", "atleti"),
        "barcelona" to listOf("barca", "fc barcelona"),
        "real madrid" to listOf("real madrid cf"),
        "borussia dortmund" to listOf("dortmund", "bvb"),
        "bayer leverkusen" to listOf("leverkusen", "bayer 04"),
        "rb leipzig" to listOf("leipzig"),
        "eintracht frankfurt" to listOf("frankfurt"),
        "sporting cp" to listOf("sporting", "sporting lisbon", "sporting clube"),
        "psv eindhoven" to listOf("psv"),
        "club brugge" to listOf("brugge", "club bruges"),
        "olympique de marseille" to listOf("marseille", "om"),
        "marseille" to listOf("olympique de marseille"),
        "napoli" to listOf("ssc napoli"),
        "juventus" to listOf("juve"),
        "atalanta" to listOf("atalanta bc"),
        "benfica" to listOf("sl benfica"),
        "fc porto" to listOf("porto"),
        "galatasaray" to listOf("galatasaray sk"),
        "celtic" to listOf("celtic fc"),
        "ajax amsterdam" to listOf("ajax"),
        "slavia prague" to listOf("slavia praha"),
        "fc copenhagen" to listOf("copenhagen", "kobenhavn", "fc kobenhavn"),
        "bodo glimt" to listOf("bodoe glimt"),
        "athletic club" to listOf("athletic bilbao", "athletic de bilbao", "ath bilbao", "bilbao"),
        "real sociedad" to listOf("sociedad"),
        "fc cologne" to listOf("koln", "1 fc koln", "fc koln", "koeln", "cologne", "colonia"),
        "borussia monchengladbach" to listOf("gladbach", "m gladbach", "monchengladbach", "bor monchengladbach", "moenchengladbach"),
        "hamburg sv" to listOf("hamburg", "hamburger sv", "hsv"),
        "vfb stuttgart" to listOf("stuttgart"),
        "1 fc union berlin" to listOf("union berlin"),
        "red star belgrade" to listOf("crvena zvezda", "cervena zvezda", "etoile rouge", "roter stern belgrad", "estrella roja"),
        "union st gilloise" to listOf("union sg", "union saint gilloise", "royale union saint gilloise"),
        "sparta prague" to listOf("sparta praha", "sparta prag"),
        "olympiacos" to listOf("olympiakos", "olympiacos piraeus"),
        "olympiakos" to listOf("olympiacos"),
        "dynamo kyiv" to listOf("dynamo kiev", "dinamo kiev", "dynamo kiew"),
        "stade rennais" to listOf("rennes"),
        "lille" to listOf("losc"),
        "saint etienne" to listOf("st etienne", "asse"),
        "lyon" to listOf("olympique lyonnais"),
        "as roma" to listOf("roma"),
        "queens park rangers" to listOf("qpr"),
        "sheffield wednesday" to listOf("sheff wed", "sheffield wed"),
        "west bromwich albion" to listOf("west brom", "wba"),
        "preston north end" to listOf("preston"),
        "blackburn rovers" to listOf("blackburn"),
        "leicester city" to listOf("leicester"),
        "norwich city" to listOf("norwich"),
        "ipswich town" to listOf("ipswich"),
        "heart of midlothian" to listOf("hearts"),
        "hibernian" to listOf("hibs"),
        "st mirren" to listOf("saint mirren"),
        "milton keynes dons" to listOf("mk dons"),
        "fleetwood town" to listOf("fleetwood"),
        "salford city" to listOf("salford"),
        "southend united" to listOf("southend"),
        "kidderminster harriers" to listOf("kidderminster"),
        "inverness caledonian thistle" to listOf("inverness", "caley thistle", "inverness ct"),
        "queen s park" to listOf("queens park"),
        "kobenhavn" to listOf("copenhagen", "fc copenhagen", "fc kobenhavn", "kopenhagen", "copenhague"),
        "rb salzburg" to listOf("salzburg", "red bull salzburg", "fc salzburg"),
        "lask linz" to listOf("lask"),
        "viktoria plzen" to listOf("plzen", "viktoria pilsen", "pilsen"),
        "hapoel be er" to listOf("hapoel beer sheva", "hapoel be er sheva"),
        "celta vigo" to listOf("celta", "celta de vigo"),
        "deportivo" to listOf("deportivo la coruna", "deportivo de la coruna", "la coruna"),
        "vitoria de guimaraes" to listOf("vitoria guimaraes", "vitoria sc", "guimaraes"),
        "royal charleroi" to listOf("charleroi", "sporting charleroi"),
        "sint truidense" to listOf("sint truiden", "stvv"),
        "standard liege" to listOf("standard luik", "standard de liege"),
        "ol lyonnes" to listOf("lyon", "olympique lyonnais"),
        "d c united" to listOf("dc united"),
        "red bull new york" to listOf("new york red bulls", "ny red bulls"),
        "atletico mg" to listOf("atletico mineiro"),
        "athletico pr" to listOf("athletico paranaense", "atletico paranaense"),
    )

    /** What countries are called where the foreign guides come from, and by other scores services. */
    private val COUNTRIES = mapOf(
        "england" to listOf("inglaterra", "angleterre", "inghilterra", "engeland", "anglia"),
        "scotland" to listOf("schottland", "escocia", "ecosse", "scozia", "schotland", "skottland", "szkocja"),
        "wales" to listOf("gales", "pays de galles", "galles", "walia"),
        "northern ireland" to listOf("nordirland", "irlanda del norte", "irlande du nord", "irlanda del nord", "noord ierland"),
        "republic of ireland" to listOf("ireland", "rep of ireland", "irland", "irlanda", "irlande", "ierland"),
        "ireland" to listOf("republic of ireland", "irland", "irlanda", "irlande", "ierland"),
        "germany" to listOf("deutschland", "alemania", "allemagne", "germania", "duitsland", "tyskland", "niemcy", "alemanha"),
        "spain" to listOf("spanien", "espana", "espagne", "spagna", "spanje", "hiszpania", "espanha"),
        "france" to listOf("frankreich", "francia", "frankrijk", "frankrike", "francja"),
        "italy" to listOf("italien", "italia", "italie", "wlochy"),
        "netherlands" to listOf("holland", "niederlande", "paises bajos", "pays bas", "paesi bassi", "nederland", "holandia", "holanda"),
        "belgium" to listOf("belgien", "belgica", "belgique", "belgio", "belgie", "belgia"),
        "croatia" to listOf("kroatien", "croacia", "croatie", "croazia", "kroatie", "chorwacja", "hrvatska"),
        "denmark" to listOf("danemark", "dinamarca", "danimarca", "denemarken", "danmark", "dania"),
        "sweden" to listOf("schweden", "suecia", "suede", "svezia", "zweden", "sverige", "szwecja"),
        "norway" to listOf("norwegen", "noruega", "norvege", "norvegia", "noorwegen", "norge", "norwegia"),
        "poland" to listOf("polen", "polonia", "pologne", "polska"),
        "switzerland" to listOf("schweiz", "suiza", "suisse", "svizzera", "zwitserland", "sveits", "szwajcaria"),
        "austria" to listOf("osterreich", "autriche", "oostenrijk", "osterrike"),
        "turkiye" to listOf("turkey", "turkei", "turquia", "turquie", "turchia", "turkije", "turcja"),
        "turkey" to listOf("turkiye", "turkei", "turquia", "turquie", "turchia", "turkije", "turcja"),
        "czechia" to listOf("czech republic", "tschechien", "republica checa", "chequia", "tchequie", "tsjechie", "cesko", "repubblica ceca"),
        "greece" to listOf("griechenland", "grecia", "grece", "griekenland", "hellas", "grecja"),
        "hungary" to listOf("ungarn", "hungria", "hongrie", "ungheria", "hongarije", "wegry", "magyarorszag"),
        "ukraine" to listOf("ucrania", "ucraina", "oekraine", "ukraina"),
        "romania" to listOf("rumanien", "rumania", "roumanie", "roemenie", "rumunia"),
        "serbia" to listOf("serbien", "serbie", "servie", "srbija"),
        "slovakia" to listOf("slowakei", "eslovaquia", "slovaquie", "slovacchia", "slowakije", "slowacja"),
        "slovenia" to listOf("slowenien", "eslovenia", "slovenie", "slovenija"),
        "finland" to listOf("finnland", "finlandia", "finlande", "suomi"),
        "iceland" to listOf("island", "islandia", "islande", "ijsland"),
        "bosnia herzegovina" to listOf("bosnia", "bosnia and herzegovina", "bosnien", "bosnie", "bosnia i hercegovina"),
        "north macedonia" to listOf("nordmazedonien", "macedonia del norte", "macedoine du nord", "macedonia"),
        "portugal" to listOf("portogallo", "portugalia"),
        "albania" to listOf("albanien", "albanie"),
        "georgia" to listOf("georgien", "georgie"),
        "israel" to listOf("israele", "izrael"),
        "brazil" to listOf("brasil", "brasilien", "bresil", "brasile"),
        "argentina" to listOf("argentinien", "argentine"),
        "congo dr" to listOf("dr congo", "democratic republic of congo"),
        "cape verde" to listOf("cabo verde", "kap verde", "cap vert"),
        "ivory coast" to listOf("cote d ivoire", "elfenbeinkuste", "costa de marfil"),
        "south korea" to listOf("korea republic", "sudkorea", "corea del sur"),
        "united states" to listOf("usa", "estados unidos", "etats unis", "stati uniti", "usmnt"),
    )

    /** Longer names that hold a shorter one and are someone else: "Queens Park Rangers" isn't Rangers. */
    private val LONGER = mapOf(
        "rangers" to listOf("queens park rangers", "texas rangers", "new york rangers", "ny rangers", "berwick rangers", "enugu rangers", "carrick rangers"),
        "dundee" to listOf("dundee united", "dundee utd"),
        "newcastle" to listOf("newcastle jets", "newcastle falcons", "newcastle red bulls", "newcastle eagles", "newcastle town"),
        "leicester" to listOf("leicester tigers", "leicester riders"),
        "liverpool" to listOf("liverpool montevideo", "liverpool uruguay"),
        "everton" to listOf("everton de vina", "everton vina"),
        "arsenal" to listOf("arsenal de sarandi", "arsenal sarandi", "arsenal tula"),
        "barcelona" to listOf("barcelona sc", "barcelona sporting club", "espanyol de barcelona", "espanyol barcelona", "barcelona guayaquil"),
        "real madrid" to listOf("real madrid castilla"),
        "porto" to listOf("porto alegre"),
        "brest" to listOf("dynamo brest", "dinamo brest"),
        "ireland" to listOf("northern ireland"),
        "irland" to listOf("nordirland"),
        "irlanda" to listOf("irlanda del norte", "irlanda del nord"),
        "irlande" to listOf("irlande du nord"),
        "ierland" to listOf("noord ierland"),
        "macedonia" to listOf("macedonia greece"),
        "georgia" to listOf("georgia bulldogs", "georgia tech"),
        "queens park" to listOf("queens park rangers"),
        "salford" to listOf("salford red devils"),
        "atletico" to listOf("atletico mineiro", "atletico paranaense", "atletico goianiense", "atletico nacional", "atletico tucuman", "atletico mg"),
        "brugge" to listOf("cercle brugge"),
        "guinea" to listOf("guinea bissau", "equatorial guinea"),
        "congo" to listOf("dr congo", "congo dr"),
    )
    private val DROP = setOf("fc", "afc", "cf", "sc", "the")
    /** Too generic to stand alone (would match unrelated programmes). */
    private val AMBIGUOUS = setOf(
        "city", "united", "real", "inter", "paris", "om", "milan", "forest", "palace", "sporting", "athletic", "union", "racing",
        "nice", "lens", "brest", "como", "derby", "hearts", "reading", "lincoln", "burton", "bolton", "oxford", "cambridge", "barrow", "preston",
        "crawley", "newport", "island", "hellas", "hull", "bilbao", "santos", "nacional", "america", "orlando", "vitoria", "red star",
        "york", "boston", "sparta", "standard", "celta", "deportivo", "fortuna", "vienna", "sabah", "salzburg", "inverness",
        // Cities with a dozen teams in other sports.
        "atlanta", "austin", "charlotte", "chicago", "cincinnati", "colorado", "columbus", "dallas", "houston", "kansas city", "miami",
        "minnesota", "nashville", "new england", "philadelphia", "portland", "salt lake", "san diego", "san jose", "seattle", "st louis",
        "toronto", "vancouver",
    )
    /** Three letters are usually too few to go by. These are clubs, and nothing else a guide would say. */
    private val INITIALS = setOf("psg", "bvb", "psv", "qpr", "hsv", "wba", "aek", "usa")

    /**
     * Lower case, no accents or punctuation, one space between words and one at each end, so
     * " word " finds a whole word. Nearly every name is plain English letters, which needs none of
     * the Unicode work: those go through a single pass.
     */
    fun normalise(s: String): String {
        val out = StringBuilder(s.length + 8).append(' ')
        for (c in s) when {
            c in 'a'..'z' || c in '0'..'9' -> out.append(c)
            c in 'A'..'Z' -> out.append(c + 32)
            c.code >= 128 -> return normaliseAny(s)
            else -> {
                if (out.last() != ' ') out.append(' ')
                if (c == '+') out.append("plus ")
            }
        }
        if (out.last() != ' ' || out.length == 1) out.append(' ')
        return out.toString()
    }

    private val MARKS = Regex("\\p{M}+")
    private val NOT_WORD = Regex("[^a-z0-9]+")
    internal fun normaliseAny(s: String): String {
        val plain = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(MARKS, "")
            .replace("ø", "o").replace("æ", "ae").replace("ß", "ss").replace("&", " ").replace("+", " plus ")
        return " " + plain.replace(NOT_WORD, " ").trim() + " "
    }

    fun aliases(t: Team): Set<String> {
        val base = listOf(t.name, t.short).map { normalise(it).trim() }
        val set = LinkedHashSet<String>()
        for (b in base) {
            set += b
            // "Arsenal Women" is just Arsenal in "WSL: Arsenal v Chelsea".
            val plain = b.replace(WOMENS_SIDE, "")
            set += plain
            set += plain.split(' ').filterNot { it in DROP }.joinToString(" ")
            EXTRA[plain]?.let { set += it }
            COUNTRIES[plain]?.let { set += it }
        }
        set += set.filter { it.startsWith("st ") }.map { "saint" + it.drop(2) }
        return set.filter { it.length >= 4 || it in INITIALS }.toSet()
    }
    private val WOMENS_SIDE = Regex(" (women|ladies|wfc|w)$")

    /** Whole-word match; generic one-word names ("Inter", "City") only count as part of longer names elsewhere. */
    fun mentions(normalisedText: String, aliases: Set<String>): Boolean =
        aliases.any { a -> a !in AMBIGUOUS && normalisedText.contains(" $a ") }

    /**
     * The two teams of a match, ready to look for in thousands of texts. A name that means other
     * things too ("Inter", "Milan", "Sporting", "Palace") only counts when something else in the
     * text says it's football: the other team, or the competition.
     */
    class Sides(home: Set<String>, away: Set<String>) {
        private class Side(aliases: Set<String>) {
            val sure = aliases.filter { it !in AMBIGUOUS }.map { " $it " }
            val loose = aliases.filter { it in AMBIGUOUS }.map { " $it " }
            private val others = aliases.flatMap { LONGER[it].orEmpty() }.filter { it !in aliases }.distinct().map { " $it " }

            /** Named outright, and not as part of a longer name that is someone else's. */
            fun isIn(text: String): Boolean {
                if (sure.none { text.contains(it) }) return false
                if (others.none { text.contains(it) }) return true
                val rest = others.fold(text) { t, name -> t.replace(name, " | ") }
                return sure.any { rest.contains(it) }
            }
        }
        private val home = Side(home)
        private val away = Side(away)
        /** A text with none of these names neither side. */
        val words: List<String> = this.home.run { sure + loose } + this.away.run { sure + loose }

        /** Which of the two [text] (normalised) names: [NONE], [HOME], [AWAY] or [BOTH]. [competition] is only asked when it matters. */
        inline fun named(text: String, competition: () -> Boolean): Int {
            val sure = sure(text)
            if (sure == BOTH) return BOTH
            val loose = loose(text, sure)
            if (loose == NONE) return sure
            return if (sure != NONE || competition()) sure or loose else NONE
        }

        @PublishedApi internal fun sure(text: String): Int =
            (if (home.isIn(text)) HOME else NONE) or (if (away.isIn(text)) AWAY else NONE)

        /** The sides named only by a common word, once the full name of the other is taken out: "Inter Milan" isn't AC Milan too. */
        @PublishedApi internal fun loose(text: String, sure: Int): Int {
            val h = sure and HOME == 0 && home.loose.isNotEmpty() && said(text, home, away, sure and AWAY != 0)
            val a = sure and AWAY == 0 && away.loose.isNotEmpty() && said(text, away, home, sure and HOME != 0)
            return (if (h) HOME else NONE) or (if (a) AWAY else NONE)
        }

        private fun said(text: String, side: Side, other: Side, otherSure: Boolean): Boolean {
            if (side.loose.none { text.contains(it) }) return false
            if (!otherSure) return true
            val rest = other.sure.sortedByDescending { it.length }.fold(text) { t, name -> t.replace(name, " | ") }
            return side.loose.any { rest.contains(it) }
        }

        /** Either team's name, common words included: for a club's own channel ("Inter TV"). */
        fun either(text: String): Boolean = sure(text) != NONE || (home.loose + away.loose).any { text.contains(it) }

        companion object {
            const val NONE = 0
            const val HOME = 1
            const val AWAY = 2
            const val BOTH = 3
        }
    }

    private val SPORT_WORDS = listOf("sport", "football", "soccer", "futbol", "fussball", "calcio", "bein", "dazn", "espn",
        "tnt", "sky sports", "canal", "eleven", "supersport", "arena", "premier", "laliga", "movistar", "ziggo", "viaplay",
        "nova sport", "polsat", "cosmote", "ssc", "astro", "optus", "stan", "fox", "tsn", "sportsnet", "usa network",
        "peacock", "paramount", "cbs", "nbc", "telemundo", "univision", "tudn", "rmc", "eurosport", "setanta", "match")

    private val OTHER_SPORTS = Regex("""\b(rugby|super league|rhinos|nrl|nfl|nba|wnba|nhl|mlb|cricket|t20|darts|pdc|snooker|tennis|golf|pga|boxing(?! day)|ufc|wwe|f1|formula|motogp|nascar|hockey|basketball|baseball|netball|kabaddi""" +
        // The big clubs have teams at these too, in leagues of the same name.
        """|handball|balonmano|handbal|pallamano|ehf|basket|baloncesto|basquete?|basquetbol|koszykowka|pallacanestro|euroleague|euroliga|eurocup|acb|endesa|volleyball|volley|voleibol|voleybol|volleybal|pallavolo|siatkowka|cev|water polo|waterpolo|badminton|cycling|padel)\b""")
    fun otherSport(name: String) = OTHER_SPORTS.containsMatchIn(normalise(name))
    /** Another sport altogether. [c]'s own name doesn't count against it: only rugby's "Super League" is rugby. */
    fun otherSportNorm(normalisedName: String, c: Competition? = null): Boolean = OTHER_SPORTS.findAll(normalisedName)
        .any { it.value != "super league" || c == null || c.keywords.none { k -> k.endsWith("super league") && normalisedName.contains(" $k ") } }

    /** Other "Premier Leagues" and "premierships" that share a name with the English one. */
    private val OTHER_LEAGUE = Regex("""\b(canadian|scottish|irish|welsh|northern irish|indian|russian|ukrainian|hong kong|saudi|egyptian|nigerian|kenyan|ghana|south african|australian|malaysian|singapore|cypriot|israeli|belarus|kazakh|azerbaijan|armenian|georgian|icelandic|maltese|bangladesh|caribbean|lanka|zambian|ugandan|tanzanian?|jamaican?|bahraini?|iraqi?|kuwaiti?|lebanese|ethiopian|rwandan) (premier|super|pro) ?(league|ship)?\b""")
    /** Another country's "Premier League", or anything else that only sounds like [c]. */
    fun otherLeague(normalisedText: String, c: Competition? = null): Boolean =
        OTHER_LEAGUE.findAll(normalisedText).any { m -> c == null || c.keywords.none { it.startsWith(m.value.trim()) } } || c?.isMistaken(normalisedText) == true

    private val MULTI_VIEW = Regex("""\b(multi view|multiview|goal rush|goal zone|goals show|golazo|red zone|redzone)\b""")
    fun isMultiView(normalisedName: String) = MULTI_VIEW.containsMatchIn(normalisedName)

    /** Club TV channels, which only ever show their own club. */
    private val CLUB_CHANNEL = Regex("""\b(mutv|lfc|lfctv|liverpool fc tv|chelsea tv|arsenal tv|spurs tv|tottenham tv|city tv|man city tv|rangers tv|celtic tv|barca tv|real madrid tv|psg tv|juventus tv|milan tv|inter tv|roma tv|lazio style|bayern tv|bvb tv|benfica tv|porto canal|sporting tv|olympique tv|ajax tv|villa tv|avtv|everton tv|newcastle tv|nufc tv|leeds tv|lutv|wolves tv|forest tv|palace tv|hammers tv|whu tv|saints tv|brighton tv|leicester tv|lcfc tv|fulham tv|brentford tv|bournemouth tv|afcb tv|sunderland tv|safc tv|ipswich tv|burnley tv)\b""")
    /** A club's own channel, and the club isn't in this match. */
    fun isOtherClubChannel(ch: ChannelEntity, sides: Sides): Boolean {
        val n = normalise(ch.name)
        val club = CLUB_CHANNEL.containsMatchIn(n) || normalise(ch.groupTitle.orEmpty()).let { it.contains(" team") || it.contains(" club") }
        return club && !sides.either(n)
    }

    private val NOT_FIRST_TEAM = Regex("""\b(u1[5-9]|u2[0-3]|under (?:1[5-9]|2[0-3])|sub (?:1[5-9]|2[0-3])|premier league 2|pl2|youth|academy|primavera|juvenil|juniors?|reserves|futsal|legends|esports|efootball|fifa 2\d|ea sports fc|walking football)\b""")
    private val WOMEN = Regex("""\b(women|womens|wsl|wsl2|uwcl|ladies|frauen|femenin[oa]|feminin[oae]?|feminines|femminile|vrouwen|dames|damen|kvinner|kvinder|damallsvenskan|liga f)\b""")
    fun isWomens(normalisedText: String) = WOMEN.containsMatchIn(normalisedText)
    /** Youth, legends or e-sports versions of a competition aren't the match, and nor is the women's game when it's the men's, or the other way round. */
    fun notFirstTeam(normalisedText: String, c: Competition? = null): Boolean =
        NOT_FIRST_TEAM.containsMatchIn(normalisedText) || (c?.women != true && isWomens(normalisedText))

    private val OLD_WORDS = Regex("""\b(replay|repeat|full match|relive|re live|rewind|encore|wiederholung|wdh|aufzeichnung|rediffusion|repeticion|redifusion|replica|herhaling|powtorka|classic|classics|throwback|vintage|archive)\b""")
    private val YEARS = Regex("""\b((?:19|20)\d\d)(?: (\d\d))?\b""")
    /** An earlier meeting shown again: it says so, or names a year that has gone ("Liverpool v Chelsea 2012", but not a season still going, "2026/27"). */
    fun isOld(normalisedTitle: String, year: Int): Boolean {
        if (OLD_WORDS.containsMatchIn(normalisedTitle)) return true
        val years = YEARS.findAll(normalisedTitle).map { m -> m.groupValues[1].toInt() to m.groupValues[2] }.toList()
        // "2025/26" in the spring of 2026 is now.
        return years.isNotEmpty() && years.all { (y, to) -> y < year && to != "%02d".format(year % 100) }
    }

    /** "X v Y", "X vs Y", "X - Y" in normalised text (the dash becomes a double space-free gap, so check the raw-ish forms). */
    fun hasVersus(normalisedText: String) =
        normalisedText.contains(" vs ") || normalisedText.contains(" v ") || normalisedText.contains(" versus ") || normalisedText.contains(" x ")

    private val DASH = Regex("""\S\s+[-\u2013\u2014]\s+\S""")
    /** Two sides set against each other, as it was written: "X v Y" or "X - Y". */
    fun isPairing(raw: String) = hasVersus(normalise(raw)) || DASH.containsMatchIn(raw)

    private val SHOW_WORDS = Regex("""\b(preview|review|highlights|show|news|classic|classics|rewind|magazine|magazyn|talk|tonight|extra|goals|gameday|matchday live|reaction|countdown|build up|jej wysokosc|studio|resumen|resumo|zusammenfassung|le mag|podsumowanie|skrot|skroty|analisis|debate|el chiringuito)\b""")
    fun isMagazineShow(normalisedTitle: String) = SHOW_WORDS.containsMatchIn(normalisedTitle)

    private val REPLAY = Regex("""\b(replay|replays|vod|24 7|highlights|classic|classics|rewind)\b""")
    /** Replay / VOD / 24-7 loops: never the live match. */
    fun isReplay(ch: ChannelEntity) = REPLAY.containsMatchIn(normalise(ch.name + " " + ch.groupTitle.orEmpty()))

    private val FEED_NUMBER = Regex(""" (\d{1,2}) (?:uhd |fhd |hd |sd |4k |1080p |720p |50fps )*$""")
    /** The feed number in "optus sport 8 fhd", "hub premier 10", "peacock event 3". */
    fun feedNumber(normalisedName: String): Int? = FEED_NUMBER.find(normalisedName)?.groupValues?.get(1)?.toIntOrNull()

    /** "Peacock | Event 3" / "Peacock Event 3" for broadcaster [key]. */
    fun isEventChannelOf(name: String, key: String): Boolean = isEventChannelOfNorm(normalise(name), key)
    fun isEventChannelOfNorm(n: String, key: String): Boolean = n.contains(" $key ") && n.contains(" event ") && feedNumber(n) != null

    private val DATE = Regex("""(?<!\d)(\d{1,2})[/.](\d{1,2})(?![\d:])""")
    private val ISO_DATE = Regex("""(?<!\d)(20\d\d)-(\d\d)-(\d\d)(?!\d)""")
    // Whole words: "Marseille 3" isn't the third of March.
    private const val MONTHS = "jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|june?|july?|aug(?:ust)?|sept?(?:ember)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?"
    private const val FIRST_LETTERS = "janfebmaraprmayjunjulaugsepoctnovdec"
    private val DAY_MONTH = Regex("""(?<!\d)(\d{1,2})(?:st|nd|rd|th)?[ -]($MONTHS)\b""", RegexOption.IGNORE_CASE)
    private val MONTH_DAY = Regex("""\b($MONTHS)\.? (\d{1,2})(?:st|nd|rd|th)?(?![\d:])""", RegexOption.IGNORE_CASE)
    /** A date in a channel name: "31/10", "31.10", "31 Oct", "Oct 31st", "2026-10-31", and "10/31" where nothing else makes sense. */
    fun dateIn(name: String, year: Int): java.time.LocalDate? {
        fun date(y: Int, m: Int, d: Int) = runCatching { java.time.LocalDate.of(y, m, d) }.getOrNull()
        fun month(s: String) = FIRST_LETTERS.indexOf(s.take(3).lowercase()) / 3 + 1
        if (name.none { it.isDigit() }) return null
        ISO_DATE.find(name)?.destructured?.let { (y, m, d) -> return date(y.toInt(), m.toInt(), d.toInt()) }
        // "24/7" is a channel that never stops.
        DATE.find(name)?.takeIf { it.value != "24/7" }?.destructured?.let { (a, b) -> return date(year, b.toInt(), a.toInt()) ?: date(year, a.toInt(), b.toInt()) }
        DAY_MONTH.find(name)?.destructured?.let { (d, m) -> return date(year, month(m), d.toInt()) }
        return MONTH_DAY.find(name)?.destructured?.let { (m, d) -> date(year, month(m), d.toInt()) }
    }

    private val NETWORK_SUFFIX = setOf("hd", "fhd", "uhd", "4k", "us", "usa", "east", "west", "sports", "network", "1", "2", "3", "4")
    /** [name] is the broadcaster [key] itself, maybe with a quality/region suffix. */
    fun isNetwork(name: String, key: String): Boolean {
        val n = normalise(name.substringAfterLast('|')).trim()
        if (!n.startsWith(key)) return false
        val rest = n.removePrefix(key).trim().split(' ').filter { it.isNotEmpty() }
        return rest.size <= 2 && rest.all { it in NETWORK_SUFFIX }
    }

    fun isSportsChannel(ch: ChannelEntity, lenient: Boolean = false): Boolean {
        val text = normalise(ch.name + " " + ch.groupTitle.orEmpty())
        return lenient || SPORT_WORDS.any { text.contains(it) }
    }
}
