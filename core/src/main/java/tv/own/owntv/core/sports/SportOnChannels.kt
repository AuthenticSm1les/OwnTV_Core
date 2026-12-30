package tv.own.owntv.core.sports

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.sports.model.Match

/**
 * A sport as a *guide* files it — wider than ESPN's [tv.own.owntv.core.sports.model.Sport], because
 * this row exists for the sports ESPN does not cover (handball, darts, snooker, cycling). Declaration
 * order is the row's group order. [OTHER] is a fixture on a sports channel whose sport is not named.
 */
enum class GuideSport {
    FOOTBALL, HANDBALL, BASKETBALL, TENNIS, ICE_HOCKEY, MOTORSPORT, DARTS, SNOOKER, CYCLING, CRICKET,
    COMBAT, AMERICAN_FOOTBALL, BASEBALL, GOLF, RUGBY, VOLLEYBALL, ATHLETICS, WINTER, OTHER,
}

/** One card in "Sport on your channels now" (the hub's middle row): a programme and every channel showing it. */
data class GuideSportItem(
    val sport: GuideSport,
    val title: String,
    val startMs: Long,
    val stopMs: Long,
    val channels: List<ChannelEntity>,
)

/**
 * What is **live now** on the user's channels that is a real sport fixture or event — a match
 * ("THW Kiel – SC Magdeburg", "Bundesliga: Eintracht Frankfurt – 1. FC Köln"), or a named
 * competition/session ("Darts: European Championship", "Snooker: English Open, QF", "Formula 1 -
 * Qualifying"). Local only: the guide and the playlist, no network, so it keeps working when ESPN is
 * unreachable. Studio/talk/news shows, placeholder titles ("Football Match") and programmes outside
 * their live window are rejected. Programmes the guide already confirmed for one of [observe]'s live
 * matches are left out; the hub shows those as matches.
 */
class SportOnChannels(private val data: WatchData, private val now: () -> Long = System::currentTimeMillis) {

    /** The row's content, again every [REFRESH_MS] while collected. */
    fun observe(matches: () -> List<Match> = { emptyList() }): Flow<Map<GuideSport, List<GuideSportItem>>> = flow {
        while (true) {
            emit(read(matches()))
            delay(REFRESH_MS)
        }
    }

    suspend fun read(matches: List<Match> = emptyList()): Map<GuideSport, List<GuideSportItem>> = withContext(Dispatchers.Default) { readNow(matches) }

    private suspend fun readNow(matches: List<Match>): Map<GuideSport, List<GuideSportItem>> {
        val t = now()
        val keys = matches.filter { it.isLive }.map { WatchMatcher.Keys(it) }
        val candidates = data.programmes(t - LOOKBACK_MS, t + 1, minStop = t).mapNotNull { p ->
            if (p.startMs > t || p.stopMs <= t) return@mapNotNull null
            val title = p.title.trim()
            if (title.isEmpty() || isStudioShow(title)) return@mapNotNull null
            val tokens = TeamNames.tokens(title).toSet()
            val words = CompetitionNames.words(title)
            if (keys.any { WatchMatcher.hit(it, tokens, words) == WatchMatcher.Hit.CONFIRMED }) return@mapNotNull null
            val sport = sportOf(title, p.categories)
            val fixture = isFixture(title)
            val event = hasEventEvidence(title)
            when {
                sport != null && (fixture || event) -> Triple(p, sport, false)
                fixture -> Triple(p, GuideSport.OTHER, true)
                else -> null
            }
        }
        if (candidates.isEmpty()) return emptyMap()
        val channels = data.channelsForGuideKeys(candidates.map { it.first.epgChannelId }.toSet())
        return candidates
            .mapNotNull { (p, sport, needsSportsChannel) ->
                // A bare fixture counts only on a sports channel: "Liebe – Lügen" on a drama channel is not sport.
                val on = channels[p.epgChannelId].orEmpty()
                    .filter { !needsSportsChannel || isSportsChannel(it.name) || isSportsChannel(p.epgChannelId) }
                if (on.isEmpty()) null else Triple(p, sport, on)
            }
            // One feed carried by two playlists, or two guides for one channel: one card.
            .groupBy { (p, _, _) -> p.title.trim().lowercase() to p.startMs }
            .map { (_, same) ->
                val (p, sport, _) = same.first()
                GuideSportItem(sport, p.title.trim(), p.startMs, p.stopMs, same.flatMap { it.third }.distinctBy { it.id })
            }
            .sortedWith(compareBy({ it.sport.ordinal }, { it.startMs }))
            .groupBy { it.sport }
    }

    companion object {
        const val REFRESH_MS = 5 * 60_000L
        const val SOON_MS = 30 * 60_000L

        /** How long before now a programme may have started and still be on (a Test match day, a GP). */
        private const val LOOKBACK_MS = 8 * 60 * 60_000L

        // Guide words per sport, after TeamNames folding (lower case, no accents). Several languages,
        // because the guide speaks the user's: German, English, French, Spanish, Italian, Turkish.
        private val WORDS: List<Pair<GuideSport, Set<String>>> = listOf(
            GuideSport.HANDBALL to setOf("handball", "balonmano", "pallamano", "hentbol", "hbl", "ehf"),
            GuideSport.DARTS to setOf("darts", "dart", "pdc"),
            GuideSport.SNOOKER to setOf("snooker"),
            GuideSport.CYCLING to setOf("radsport", "cycling", "cyclisme", "ciclismo", "bisiklet", "radrennen"),
            GuideSport.TENNIS to setOf("tennis", "tenis", "atp", "wta"),
            GuideSport.BASKETBALL to setOf("basketball", "basket", "baloncesto", "basketbol", "nba", "euroleague", "bbl"),
            GuideSport.ICE_HOCKEY to setOf("eishockey", "hockey", "nhl", "del", "hokey"),
            GuideSport.MOTORSPORT to setOf("motorsport", "formel", "formula", "motogp", "nascar", "indycar", "rallye", "rally", "dtm", "superbike", "grand", "prix"),
            GuideSport.CRICKET to setOf("cricket", "ipl", "odi"),
            GuideSport.COMBAT to setOf("boxen", "boxing", "boxe", "boks", "ufc", "mma", "kickboxing", "wrestling", "wwe"),
            GuideSport.AMERICAN_FOOTBALL to setOf("nfl", "superbowl", "ncaaf"),
            GuideSport.BASEBALL to setOf("baseball", "mlb", "beisbol"),
            GuideSport.GOLF to setOf("golf", "pga"),
            GuideSport.RUGBY to setOf("rugby"),
            GuideSport.VOLLEYBALL to setOf("volleyball", "volley", "voleibol", "voleybol", "pallavolo"),
            GuideSport.ATHLETICS to setOf("leichtathletik", "athletics", "athletisme", "atletismo", "marathon"),
            GuideSport.WINTER to setOf("biathlon", "skispringen", "ski", "langlauf", "bobsleigh", "rodeln"),
            GuideSport.FOOTBALL to setOf(
                "fussball", "fusball", "football", "soccer", "futbol", "calcio", "futebol", "voetbal",
                "bundesliga", "premier", "league", "laliga", "liga", "serie", "ligue", "champions", "europa", "pokal", "dfb", "uefa", "fifa", "super", "lig",
            ),
        )

        // "American football" is not football; "Formel 1" is not "1"; these phrases decide first.
        private val PHRASES: List<Pair<GuideSport, List<String>>> = listOf(
            GuideSport.AMERICAN_FOOTBALL to listOf("american football", "football americain", "futbol americano"),
            GuideSport.WINTER to listOf("ski alpin", "alpine skiing", "ski jumping"),
            GuideSport.ICE_HOCKEY to listOf("ice hockey"),
            GuideSport.MOTORSPORT to listOf("formula 1", "formula one", "formel 1", "grand prix", "grosser preis"),
        )

        // XMLTV categories that say "this is sport" without saying which.
        private val SPORT_CATEGORY = setOf("sport", "sports", "deporte", "deportes", "spor", "esporte", "live sport")

        // A sport-word that alone is too common in other programmes' titles ("Grand Designs", "Super Size").
        private val WEAK = setOf("grand", "prix", "super", "lig", "liga", "serie", "premier", "league", "europa", "champions", "formula", "basket", "del", "odi", "ski")

        private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")
        private val FIXTURE = Regex("\\s+(?:[-–—:]|v|vs\\.?|gegen|contre|x)\\s+", RegexOption.IGNORE_CASE)
        private val EVENT_SEPARATOR = Regex("(?::|\\s+[-–—]\\s+)")
        private val LIVE_PREFIX = Regex("^\\s*live\\s*[:\\-–—]\\s*", RegexOption.IGNORE_CASE)
        private val SPORTS_CHANNEL = Regex(
            "sport|dazn|eurosport|bein|espn|tsn|arena|eleven|setanta|tnt ?sport|premier ?sports|canal\\+ ?(?:sport|foot)|movistar ?(?:deportes|liga)|dyn|magenta ?sport|sky ?sport|laliga ?tv|nba ?tv|nfl|mlb|nhl",
            RegexOption.IGNORE_CASE,
        )

        // Words that name a sport or a placeholder slot, never a team, competition or event on their own.
        // "Football Match", "Football" and "NFL Live" reduce to only these, so they cannot become rows.
        private val PLACEHOLDER: Set<String> = WORDS.flatMap { it.second }.toSet() - WEAK + setOf(
            "match", "matches", "game", "games", "live", "event", "events", "show", "programme", "program",
            "team", "teams", "home", "away", "tba", "tbd", "unknown", "test", "footy",
        )

        // Studio, talk, news, highlights and magazine shows: sport words in their titles do not make them a game.
        private val STUDIO_WORDS = setOf(
            "morning", "breakfast", "news", "studio", "talk", "podcast", "documentary", "highlights",
            "highlight", "replay", "review", "preview", "pregame", "postgame", "halftime", "countdown",
            "magazine",
        )
        private val STUDIO_PHRASE = Regex(
            "\\b(?:good morning|morning footy|match of the day|first take|sports? news|nfl live|" +
                "studio show|talk show|pre[- ]?game|post[- ]?game|half[- ]?time|highlights?|replay|preview|review)\\b",
            RegexOption.IGNORE_CASE,
        )

        /** The sport a programme is, from its categories and title; null when neither names one. */
        fun sportOf(title: String, categories: String?): GuideSport? {
            val text = listOfNotNull(categories, title).joinToString(" ")
            val raw = text.lowercase().split(NON_WORD).filter { it.isNotEmpty() }
            // Both spellings: folded ("americain") and raw with its digits ("formula 1").
            val phrases = " ${TeamNames.tokens(text).joinToString(" ")} | ${raw.joinToString(" ")} "
            PHRASES.firstOrNull { (_, ps) -> ps.any { " $it " in phrases } }?.let { return it.first }
            val tokens = TeamNames.tokens(text).toSet() + raw
            val catTokens = categories?.let { TeamNames.tokens(it).toSet() }.orEmpty()
            for ((sport, words) in WORDS) {
                val strong = words - WEAK
                if (tokens.any { it in strong }) return sport
                // A weak word counts when a sports category backs it ("Super Lig" under "Sport").
                if (catTokens.any { it in SPORT_CATEGORY } && tokens.any { it in words }) return sport
                if (tokens.any { it in words } && words.count { it in tokens } >= 2) return sport
            }
            return null
        }

        /** A studio, talk, news or highlights show — never a live game, whatever its EPG category. */
        fun isStudioShow(title: String): Boolean {
            val clean = LIVE_PREFIX.replace(title.trim(), "")
            val tokens = TeamNames.tokens(clean).toSet()
            return tokens.any { it in STUDIO_WORDS } || STUDIO_PHRASE.containsMatchIn(clean)
        }

        /** The tokens that can identify a team, competition or event; sport names and placeholders are dropped. */
        private fun meaningful(tokens: Collection<String>): List<String> =
            tokens.filter { it.length >= 2 && it !in PLACEHOLDER }

        /**
         * A real fixture ("Kiel – Magdeburg", "Liverpool vs Arsenal"): two sides, each with a meaningful
         * name, and not the same name twice. A sport/event label ("Darts: European Championship",
         * "Formula 1 - Qualifying") is not a fixture.
         */
        fun isFixture(title: String): Boolean {
            val clean = LIVE_PREFIX.replace(title.trim(), "")
            for (m in FIXTURE.findAll(clean)) {
                val left = meaningful(TeamNames.tokens(clean.substring(0, m.range.first))).toSet()
                val right = meaningful(TeamNames.tokens(clean.substring(m.range.last + 1))).toSet()
                if (left.isNotEmpty() && right.isNotEmpty() && left != right) return true
            }
            return false
        }

        /**
         * A named event or session ("Darts: European Championship", "Snooker: English Open, QF",
         * "Formula 1 - Qualifying"): a sport/event label followed by a meaningful name. Rejects bare
         * sport/placeholder titles ("Football Match") and studio shows.
         */
        private fun hasEventEvidence(title: String): Boolean {
            if (isStudioShow(title)) return false
            val clean = LIVE_PREFIX.replace(title.trim(), "")
            val sep = EVENT_SEPARATOR.find(clean) ?: return false
            val rest = clean.substring(sep.range.last + 1)
            if (isStudioShow(rest)) return false
            return meaningful(TeamNames.tokens(rest)).isNotEmpty()
        }

        /** A channel (by name or guide id) that carries sport. */
        fun isSportsChannel(nameOrId: String): Boolean = SPORTS_CHANNEL.containsMatchIn(nameOrId)
    }
}
