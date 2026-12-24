package dev.sysmoon.ferry.data

/**
 * The competitions Sports can show. [espn] is the scores service's name for it.
 *
 * Only the ones that are ticked are ever asked about, so a long list here costs nothing.
 */
enum class Competition(
    val espn: String, val label: String, val short: String, val area: Area,
    /** What guides call it, when it can't be anything else. */
    val keywords: List<String>,
    /** Words in a channel's own name that make it a channel dedicated to this competition
     *  ("SuperSport Premier League", "Hub Premier 1", "V Sport Premier League"). */
    val channelWords: List<String> = emptyList(),
    /** Words that could be this or something else entirely ("Championship"): they only count beside a team's name. */
    val vague: List<String> = emptyList(),
    /** Beside its name, these make it another competition: "AFC Champions League", "2. Bundesliga". */
    not: String? = null,
    val women: Boolean = false,
    /** Countries play in it, not clubs. */
    val international: Boolean = false,
    /** On unless the user turns it off. */
    val default: Boolean = false,
    /** Never on the BBC, ITV or anything else that comes without a subscription. */
    val payTv: Boolean = false,
) {
    PREMIER_LEAGUE("eng.1", "Premier League", "PL", Area.ENGLAND, listOf("premier league", "english premier", "epl"),
        listOf("premier league", "premier football", "hub premier", "optus sport", "epl"), default = true, payTv = true),
    CHAMPIONSHIP("eng.2", "Championship", "Champ", Area.ENGLAND, listOf("efl championship", "sky bet championship", "championship football"),
        vague = listOf("championship", "efl"), not = "scottish|world|european|tour|pga|women s championship"),
    LEAGUE_ONE("eng.3", "League One", "L One", Area.ENGLAND, listOf("efl league one", "sky bet league one", "league one football"),
        vague = listOf("league one", "league 1", "efl"), not = "scottish|rugby|japan|esports"),
    LEAGUE_TWO("eng.4", "League Two", "L Two", Area.ENGLAND, listOf("efl league two", "sky bet league two", "league two football"),
        vague = listOf("league two", "league 2", "efl"), not = "scottish|rugby|premier league 2"),
    NATIONAL_LEAGUE("eng.5", "National League", "Nat", Area.ENGLAND, listOf("vanarama national league", "enterprise national league", "national league football"),
        vague = listOf("national league"), not = "baseball|north|south|rugby|scottish"),
    FA_CUP("eng.fa", "FA Cup", "FAC", Area.ENGLAND, listOf("fa cup", "emirates fa cup"), not = "scottish|irish|welsh|korean|malaysia|thai|chinese|youth"),
    EFL_CUP("eng.league_cup", "EFL Cup", "EFL Cup", Area.ENGLAND, listOf("efl cup", "carabao cup"), vague = listOf("league cup"), not = "scottish|premier sports cup|japanese|levain"),
    WOMENS_SUPER_LEAGUE("eng.w.1", "Women's Super League", "WSL", Area.ENGLAND, listOf("women s super league", "womens super league", "wsl", "barclays wsl"), women = true, not = "wsl 2|wsl2"),

    SCOTTISH_PREM("sco.1", "Scottish Premiership", "SPFL", Area.SCOTLAND_IRELAND, listOf("scottish premiership", "scottish premier", "william hill premiership", "cinch premiership"),
        vague = listOf("spfl", "premiership"), not = "rugby|gallagher|northern ireland|irish|south africa"),
    SCOTTISH_CHAMPIONSHIP("sco.2", "Scottish Championship", "SCh", Area.SCOTLAND_IRELAND, listOf("scottish championship", "william hill championship"), vague = listOf("championship", "spfl")),
    SCOTTISH_CUP("sco.tennents", "Scottish Cup", "SCup", Area.SCOTLAND_IRELAND, listOf("scottish cup", "scottish fa cup", "scottish gas scottish cup"), not = "women|youth"),
    SCOTTISH_LEAGUE_CUP("sco.cis", "Scottish League Cup", "SLC", Area.SCOTLAND_IRELAND, listOf("scottish league cup", "premier sports cup", "viaplay cup"), vague = listOf("league cup")),
    LEAGUE_OF_IRELAND("irl.1", "League of Ireland", "LOI", Area.SCOTLAND_IRELAND, listOf("league of ireland", "sse airtricity", "loi premier"), not = "first division|women"),

    CHAMPIONS_LEAGUE("uefa.champions", "Champions League", "UCL", Area.EUROPE, listOf(
        "champions league", "uefa champions", "ucl", "liga de campeones", "ligue des champions",
        "liga dos campeoes", "champions league uefa", "lega dei campioni", "liga mistrzow", "sampiyonlar ligi",
    ), listOf("champions league", "uefa champions"), not = "afc|caf|ofc|asian|african|concacaf|arab|oceania|youth", default = true, payTv = true),
    EUROPA_LEAGUE("uefa.europa", "Europa League", "UEL", Area.EUROPE, listOf("europa league", "uefa europa", "uel", "liga europy", "liga europa"), listOf("europa league"), payTv = true),
    CONFERENCE_LEAGUE("uefa.europa.conf", "Conference League", "UECL", Area.EUROPE, listOf("conference league", "uefa conference", "uecl", "liga konferencji"), listOf("conference league"), payTv = true),
    WOMENS_CHAMPIONS_LEAGUE("uefa.wchampions", "Women's Champions League", "UWCL", Area.EUROPE,
        listOf("women s champions league", "womens champions league", "uwcl", "uefa women s champions", "champions league women"), women = true),

    LA_LIGA("esp.1", "La Liga", "LIGA", Area.LEAGUES, listOf("la liga", "laliga", "liga ea sports"), listOf("laliga", "la liga"),
        vague = listOf("primera division"), not = "laliga 2|la liga 2|laliga2|hypermotion|smartbank|segunda|laliga next"),
    BUNDESLIGA("ger.1", "Bundesliga", "BUND", Area.LEAGUES, listOf("bundesliga"), listOf("bundesliga"),
        not = "2 bundesliga|2 fussball bundesliga|bundesliga 2|zweite|admiral|osterreich\\w*|austrian?|tipico bundesliga|easycredit"),
    SERIE_A("ita.1", "Serie A", "SA", Area.LEAGUES, listOf("serie a"), listOf("serie a"), not = "brasil\\w*|brazil\\w*|betano|ecuador\\w*|liga pro|superlega"),
    LIGUE_1("fra.1", "Ligue 1", "L1", Area.LEAGUES, listOf("ligue 1", "ligue1"), listOf("ligue 1"), not = "tunis\\w*|alger\\w*|ivoir\\w*|senegal\\w*|mobilis|lonaci|pro ligue 1"),
    EREDIVISIE("ned.1", "Eredivisie", "ERE", Area.LEAGUES, listOf("eredivisie"), listOf("eredivisie")),
    PRIMEIRA_LIGA("por.1", "Liga Portugal", "POR", Area.LEAGUES, listOf("primeira liga", "liga portugal", "liga betclic", "liga nos"), listOf("liga portugal"), not = "liga portugal 2|segunda|meu super|sabseg"),
    BELGIAN_PRO_LEAGUE("bel.1", "Belgian Pro League", "BEL", Area.LEAGUES, listOf("jupiler pro league", "jupiler", "belgian pro league"), listOf("jupiler"), vague = listOf("pro league"), not = "saudi|challenger"),
    SUPER_LIG("tur.1", "Turkish Süper Lig", "TUR", Area.LEAGUES, listOf("super lig", "turkish super league", "turkish super lig"), listOf("super lig")),
    MLS("usa.1", "MLS", "MLS", Area.LEAGUES, listOf("mls", "major league soccer"), listOf("mls"), not = "next pro|rugby"),
    BRASILEIRAO("bra.1", "Brasileirão", "BRA", Area.LEAGUES, listOf("brasileirao", "campeonato brasileiro", "brasileiro serie a", "brazilian serie a"), listOf("brasileirao"), not = "serie b|serie c|serie d"),
    SAUDI_PRO_LEAGUE("ksa.1", "Saudi Pro League", "KSA", Area.LEAGUES, listOf("saudi pro league", "roshn saudi league", "saudi league"), listOf("saudi pro league"), not = "first division"),

    COPA_DEL_REY("esp.copa_del_rey", "Copa del Rey", "CDR", Area.CUPS, listOf("copa del rey"), not = "acb|juvenil"),
    DFB_POKAL("ger.dfb_pokal", "DFB-Pokal", "DFB", Area.CUPS, listOf("dfb pokal", "german cup")),
    COPPA_ITALIA("ita.coppa_italia", "Coppa Italia", "CI", Area.CUPS, listOf("coppa italia"), not = "serie c|primavera"),
    COUPE_DE_FRANCE("fra.coupe_de_france", "Coupe de France", "CDF", Area.CUPS, listOf("coupe de france")),

    WC_QUALIFIERS("fifa.worldq.uefa", "World Cup qualifiers", "WCQ", Area.INTERNATIONAL, listOf("world cup qualifier", "world cup qualifiers", "world cup qualifying", "wc qualifier", "fifa world cup qualif"),
        not = "afc|caf|conmebol|concacaf|asian|african", international = true),
    EURO_QUALIFIERS("uefa.euroq", "Euro qualifiers", "EQ", Area.INTERNATIONAL, listOf("euro qualifier", "euro qualifiers", "euro qualifying", "european qualifier", "european qualifiers", "em qualifikation", "euro 2028 qualifying"),
        vague = listOf("euro 2028"), international = true),
    NATIONS_LEAGUE("uefa.nations", "Nations League", "UNL", Area.INTERNATIONAL, listOf("nations league", "uefa nations", "ligue des nations", "liga de naciones", "liga narodow"), not = "concacaf", international = true),
    WORLD_CUP("fifa.world", "World Cup", "WC", Area.INTERNATIONAL, listOf("fifa world cup"), vague = listOf("world cup"), not = "qualif\\w*|club|beach", international = true),
    EUROS("uefa.euro", "European Championship", "EURO", Area.INTERNATIONAL, listOf("uefa euro", "euro 2028"), vague = listOf("european championship"), not = "qualif\\w*", international = true),
    FRIENDLIES("fifa.friendly", "International friendlies", "INTL", Area.INTERNATIONAL, listOf("international friendly", "international football", "landerspiel"), vague = listOf("friendly"), international = true),
    ;

    enum class Area(val label: String) {
        ENGLAND("England"), SCOTLAND_IRELAND("Scotland and Ireland"), EUROPE("European cups"),
        LEAGUES("Leagues abroad"), CUPS("Cups abroad"), INTERNATIONAL("International"),
    }

    // Ready to look for in thousands of normalised texts.
    internal val named = keywords.map { " $it " }
    internal val maybe = vague.map { " $it " }
    private val lookalike = not?.let { Regex(" (?:$it) ") }

    /** Named outright in [text] (normalised). */
    fun isNamed(text: String): Boolean = named.any { text.contains(it) }
    /** Perhaps meant by [text]: a word it shares with other things. */
    fun isHinted(text: String): Boolean = maybe.any { text.contains(it) }
    /** [text] is about a competition that only sounds like this one. */
    fun isMistaken(text: String): Boolean = lookalike?.containsMatchIn(text) == true

    companion object {
        val DEFAULT: Set<String> = entries.filter { it.default }.map { it.name }.toSet()
        fun enabled(names: Set<String>): List<Competition> = entries.filter { it.name in names }.ifEmpty { entries.filter { it.default } }
    }
}
