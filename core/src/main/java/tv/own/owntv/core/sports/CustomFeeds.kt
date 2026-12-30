package tv.own.owntv.core.sports

import org.json.JSONArray
import org.json.JSONObject
import tv.own.owntv.core.sports.model.Broadcast
import tv.own.owntv.core.sports.model.Competitor
import tv.own.owntv.core.sports.model.League
import tv.own.owntv.core.sports.model.Match
import tv.own.owntv.core.sports.model.MatchClock
import tv.own.owntv.core.sports.model.MatchState
import tv.own.owntv.core.sports.model.MatchSummary
import tv.own.owntv.core.sports.model.Score
import tv.own.owntv.core.sports.model.StandingsGroup
import tv.own.owntv.core.sports.model.StandingsRow
import tv.own.owntv.core.sports.model.StandingsTable
import tv.own.owntv.core.sports.model.Team
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.YearMonth
import java.time.ZoneOffset

/**
 * TheSportsDB's JSON → OwnTV models, for leagues ESPN does not carry (built-ins: Algerian Ligue 1).
 * Pure like [EspnParser]; every event/team/table entry that does not parse is skipped rather than
 * failing the whole feed.
 */
internal object TheSportsDbParser {

    /** Ligue 1 Mobilis clubs, used by the My teams search even when TheSportsDB's free teams search
     *  returns only a partial page. Ids match the events feed's `idHomeTeam` / `idAwayTeam`. */
    val algerianLigue1Teams: List<Team> = listOf(
        Team("139276", "ASO Chlef"),
        Team("139278", "CR Belouizdad"),
        Team("139282", "CS Constantine"),
        Team("147483", "ES Ben Aknoun"),
        Team("149024", "ES Mostaganem"),
        Team("139104", "ES Sétif"),
        Team("146557", "El Bayadh"),
        Team("139092", "JS Kabylie"),
        Team("139320", "JS Saoura"),
        Team("146558", "Khenchela"),
        Team("152714", "MB Rouissat"),
        Team("139283", "MC Alger"),
        Team("139279", "MC Oran"),
        Team("149025", "Olympique Akbou"),
        Team("139273", "Paradou AC"),
        Team("139096", "USM Alger"),
    )

    fun scoreboard(league: League, body: String): List<Match> = matches(league, body)

    /** Parses an event list (`events`), filtering to [month] when given. */
    fun matches(league: League, body: String, month: YearMonth? = null): List<Match> {
        val events = JSONObject(body).optJSONArray("events") ?: return emptyList()
        return (0 until events.length()).mapNotNull { i ->
            val e = events.optJSONObject(i) ?: return@mapNotNull null
            runCatching { event(league, e) }.getOrNull()
        }.filter { m ->
            if (month == null) true
            else YearMonth.from(Instant.ofEpochMilli(m.startMs).atOffset(ZoneOffset.UTC)) == month
        }
    }

    fun standings(league: League, body: String): StandingsTable {
        val table = JSONObject(body).optJSONArray("table") ?: return StandingsTable(league.key, emptyList())
        val rows = (0 until table.length()).mapNotNull { i ->
            val r = table.optJSONObject(i) ?: return@mapNotNull null
            runCatching {
                val played = r.optString("intPlayed").toIntOrNull() ?: 0
                val won = r.optString("intWin").toIntOrNull() ?: 0
                val drawn = r.optString("intDraw").toIntOrNull() ?: 0
                val lost = r.optString("intLoss").toIntOrNull() ?: 0
                val scored = r.optString("intGoalsFor").toIntOrNull() ?: 0
                val conceded = r.optString("intGoalsAgainst").toIntOrNull() ?: 0
                val diff = r.optString("intGoalDifference").toIntOrNull() ?: (scored - conceded)
                StandingsRow(
                    rank = r.optString("intRank").toIntOrNull() ?: 0,
                    team = Team(
                        id = r.optString("idTeam"),
                        name = r.optString("strTeam"),
                        shortName = r.optString("strTeamShort").ifEmpty { r.optString("strTeam") },
                        logoUrl = r.optString("strBadge").takeIf { it.isNotEmpty() },
                    ),
                    played = played, won = won, drawn = drawn, lost = lost,
                    scored = scored, conceded = conceded,
                    difference = if (diff > 0) "+$diff" else diff.toString(),
                    points = r.optString("intPoints").toIntOrNull() ?: 0,
                )
            }.getOrNull()
        }.sortedBy { if (it.rank > 0) it.rank else Int.MAX_VALUE }
        return StandingsTable(league.key, if (rows.isEmpty()) emptyList() else listOf(StandingsGroup(league.name, rows)))
    }

    fun teams(body: String): List<Team> {
        val arr = JSONObject(body).optJSONArray("teams") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val t = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = t.optString("idTeam").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val name = t.optString("strTeam").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            Team(
                id = id,
                name = name,
                shortName = t.optString("strTeamShort").ifEmpty { name },
                abbreviation = t.optString("strTeamShort"),
                logoUrl = t.optString("strBadge").takeIf { it.isNotEmpty() },
            )
        }.distinctBy { it.id }
    }

    private fun event(league: League, e: JSONObject): Match {
        val id = e.optString("idEvent").ifEmpty { e.optString("idAPIfootball") }.ifEmpty {
            throw IllegalArgumentException("no event id")
        }
        val homeName = e.optString("strHomeTeam")
        val awayName = e.optString("strAwayTeam")
        val homeId = e.optString("idHomeTeam").ifEmpty { "home-$id" }
        val awayId = e.optString("idAwayTeam").ifEmpty { "away-$id" }
        val homeScore = intOrNull(e.opt("intHomeScore"))
        val awayScore = intOrNull(e.opt("intAwayScore"))
        val status = e.optString("strStatus").uppercase()
        val postponed = e.optString("strPostponed").equals("yes", ignoreCase = true)
        val state = when {
            postponed -> MatchState.POSTPONED
            status in setOf("PST", "POSTPONED", "ABD", "ABANDONED") -> MatchState.POSTPONED
            status in setOf("CANC", "CANCELLED", "CANCELED") -> MatchState.CANCELLED
            status in setOf("FT", "AET", "PEN", "FET", "AP", "AWD", "WO") -> MatchState.POST
            status in setOf("1H", "2H", "HT", "LIVE", "ET", "BT", "P", "IN") -> MatchState.IN
            status in setOf("NS", "", "TBD", "SCHEDULED", "NOT STARTED") -> MatchState.PRE
            homeScore != null && awayScore != null -> MatchState.POST
            else -> MatchState.PRE
        }
        val home = Team(homeId, homeName, homeName, abbreviation = "", logoUrl = e.optString("strHomeTeamBadge").takeIf { it.isNotEmpty() })
        val away = Team(awayId, awayName, awayName, abbreviation = "", logoUrl = e.optString("strAwayTeamBadge").takeIf { it.isNotEmpty() })
        val title = e.optString("strEvent").ifEmpty { "$homeName vs $awayName" }
        return Match(
            id = id,
            sport = league.sport,
            feed = league.key,
            leagueSlug = league.slug,
            leagueName = league.name,
            startMs = startMs(e),
            state = state,
            statusText = when (state) {
                MatchState.PRE -> ""
                MatchState.IN -> e.optString("strStatus").ifEmpty { "LIVE" }
                MatchState.POST -> e.optString("strStatus").ifEmpty { "FT" }
                MatchState.POSTPONED -> "PST"
                MatchState.CANCELLED -> "CANC"
            },
            title = title,
            clock = MatchClock("", 0),
            competitors = listOf(
                Competitor(home, home = true, winner = winner(homeScore, awayScore, true), score = homeScore?.let { Score(it.toString(), it) }),
                Competitor(away, home = false, winner = winner(homeScore, awayScore, false), score = awayScore?.let { Score(it.toString(), it) }),
            ),
            venue = e.optString("strVenue").takeIf { it.isNotEmpty() },
            broadcasts = emptyList(),
        )
    }

    private fun startMs(e: JSONObject): Long {
        val ts = e.optString("strTimestamp").trim()
        if (ts.isNotEmpty()) parseTime(ts)?.let { return it }
        val date = e.optString("dateEvent").trim()
        val time = e.optString("strTime").trim().ifEmpty { "00:00:00" }
        if (date.isNotEmpty()) {
            runCatching { LocalDateTime.parse("${date}T${time.take(8)}").toInstant(ZoneOffset.UTC).toEpochMilli() }.getOrNull()?.let { return it }
            runCatching { LocalDate.parse(date).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() }.getOrNull()?.let { return it }
        }
        throw IllegalArgumentException("no start time")
    }

    private fun parseTime(text: String): Long? = runCatching {
        Instant.parse(text).toEpochMilli()
    }.getOrNull() ?: runCatching {
        OffsetDateTime.parse(text).toInstant().toEpochMilli()
    }.getOrNull() ?: runCatching {
        LocalDateTime.parse(text).toInstant(ZoneOffset.UTC).toEpochMilli()
    }.getOrNull()

    private fun intOrNull(v: Any?): Int? = when (v) {
        is Number -> v.toInt()
        is String -> v.trim().toIntOrNull()
        else -> null
    }

    private fun winner(home: Int?, away: Int?, isHome: Boolean): Boolean? =
        if (home == null || away == null) null else if (isHome) home > away else away > home

    /** TheSportsDB seasons run July–June for the leagues we use; derive the label from a date. */
    fun seasonFor(date: LocalDate): String {
        val start = if (date.monthValue >= 7) date.year else date.year - 1
        return "$start-${start + 1}"
    }

    /** UTC epoch of a season's start (1 July), used for the calendar's lower bound. */
    fun seasonStartMs(season: String): Long? {
        val startYear = season.substringBefore('-').toIntOrNull() ?: return null
        return runCatching { LocalDate.of(startYear, 7, 1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() }.getOrNull()
    }
}

/** What a custom JSON feed contains, after one GET. All fields except matches are optional. */
data class CustomFeedData(
    val matches: List<Match>,
    val standings: StandingsTable? = null,
    val teams: List<Team> = emptyList(),
    val seasonStartMs: Long? = null,
)

/**
 * The custom JSON fixture feed schema (`feed: JSON`, URL in `feedRef`):
 *
 * ```json
 * {
 *   "seasonStart": "2026-08-01T00:00:00Z",
 *   "matches": [
 *     {
 *       "id": "dz-1", "home": {"id": "139278", "name": "CR Belouizdad"},
 *       "away": {"id": "139282", "name": "CS Constantine"},
 *       "start": "2026-12-30T19:00:00Z", "state": "PRE",
 *       "score": {"home": 0, "away": 0}, "venue": "Stade 5 Juillet 1962"
 *     }
 *   ],
 *   "standings": [
 *     {"rank": 1, "team": {"id": "139283", "name": "MC Alger"},
 *      "played": 11, "won": 8, "drawn": 2, "lost": 1, "goalsFor": 19, "goalsAgainst": 7, "points": 26}
 *   ],
 *   "teams": [{"id": "139283", "name": "MC Alger", "shortName": "MCA"}]
 * }
 * ```
 *
 * `state` is PRE / IN / POST / POSTPONED / CANCELLED (a numeric score with no state implies POST).
 * Dates are ISO-8601 with an offset (or Z). A snapshot feed may list every match of the season: the
 * caller filters by day/month. Pure, unit-tested; malformed entries are skipped.
 */
internal object CustomFeedParser {

    fun parse(league: League, body: String): CustomFeedData {
        val root = JSONObject(body)
        val matches = root.optJSONArray("matches")?.let { arr ->
            (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { m -> runCatching { match(league, m, i) }.getOrNull() } }
        }.orEmpty()
        val standings = root.optJSONArray("standings")?.let { arr ->
            val rows = (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { r -> runCatching { row(r) }.getOrNull() } }
                .sortedBy { if (it.rank > 0) it.rank else Int.MAX_VALUE }
            if (rows.isEmpty()) null else StandingsTable(league.key, listOf(StandingsGroup(league.name, rows)))
        }
        val teams = root.optJSONArray("teams")?.let { arr ->
            (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { t -> runCatching { team(t) }.getOrNull() } }
                .distinctBy { it.id }
        }.orEmpty()
        val seasonStart = root.optString("seasonStart").trim().takeIf { it.isNotEmpty() }?.let(::parseTime)
        return CustomFeedData(matches, standings, teams, seasonStart)
    }

    private fun match(league: League, o: JSONObject, index: Int): Match {
        val home = o.optJSONObject("home")?.let(::team) ?: throw IllegalArgumentException("no home team")
        val away = o.optJSONObject("away")?.let(::team) ?: throw IllegalArgumentException("no away team")
        val start = o.optString("start").trim().takeIf { it.isNotEmpty() }?.let(::parseTime)
            ?: throw IllegalArgumentException("no start")
        val score = o.optJSONObject("score")
        val homeScore = score?.opt("home")?.let(::intOrNull)
        val awayScore = score?.opt("away")?.let(::intOrNull)
        val state = o.optString("state").trim().uppercase().takeIf { it.isNotEmpty() }?.let {
            runCatching { MatchState.valueOf(it) }.getOrNull() ?: throw IllegalArgumentException("bad state")
        } ?: if (homeScore != null && awayScore != null) MatchState.POST else MatchState.PRE
        val id = o.optString("id").trim().ifEmpty { "$index-$start" }
        val title = o.optString("title").trim().ifEmpty { "${home.name} vs ${away.name}" }
        return Match(
            id = id,
            sport = league.sport,
            feed = league.key,
            leagueSlug = league.slug,
            leagueName = league.name,
            startMs = start,
            state = state,
            statusText = o.optString("statusText"),
            title = title,
            clock = MatchClock("", 0),
            competitors = listOf(
                Competitor(home, home = true, winner = winner(homeScore, awayScore, true), score = homeScore?.let { Score(it.toString(), it) }),
                Competitor(away, home = false, winner = winner(homeScore, awayScore, false), score = awayScore?.let { Score(it.toString(), it) }),
            ),
            venue = o.optString("venue").takeIf { it.isNotEmpty() },
            broadcasts = o.optJSONArray("broadcasts")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    val b = arr.opt(i)
                    when (b) {
                        is String -> Broadcast(b)
                        is JSONObject -> b.optString("name").takeIf { it.isNotEmpty() }?.let { Broadcast(it, b.optString("market").takeIf { v -> v.isNotEmpty() }) }
                        else -> null
                    }
                }
            }.orEmpty(),
        )
    }

    private fun row(o: JSONObject): StandingsRow {
        val team = o.optJSONObject("team")?.let(::team) ?: throw IllegalArgumentException("no team")
        val scored = o.optInt("goalsFor", o.optInt("scored"))
        val conceded = o.optInt("goalsAgainst", o.optInt("conceded"))
        return StandingsRow(
            rank = o.optInt("rank"),
            team = team,
            played = o.optInt("played"),
            won = o.optInt("won"),
            drawn = o.optInt("drawn"),
            lost = o.optInt("lost"),
            scored = scored,
            conceded = conceded,
            difference = o.optString("difference").ifEmpty { (scored - conceded).let { if (it > 0) "+$it" else it.toString() } },
            points = o.optInt("points"),
            note = o.optString("note").takeIf { it.isNotEmpty() },
        )
    }

    private fun team(o: JSONObject): Team {
        val name = o.optString("name").trim().takeIf { it.isNotEmpty() } ?: throw IllegalArgumentException("no team name")
        return Team(
            id = o.optString("id").trim().ifEmpty { name.lowercase().replace(Regex("\\s+"), "-") },
            name = name,
            shortName = o.optString("shortName").trim().ifEmpty { name },
            abbreviation = o.optString("abbreviation").trim(),
            location = o.optString("location").trim().takeIf { it.isNotEmpty() },
            logoUrl = o.optString("logo").trim().takeIf { it.isNotEmpty() },
        )
    }

    private fun parseTime(text: String): Long? = runCatching { Instant.parse(text).toEpochMilli() }.getOrNull()
        ?: runCatching { OffsetDateTime.parse(text).toInstant().toEpochMilli() }.getOrNull()
        ?: runCatching { LocalDateTime.parse(text).toInstant(ZoneOffset.UTC).toEpochMilli() }.getOrNull()
        ?: throw IllegalArgumentException("bad time")

    private fun intOrNull(v: Any?): Int? = when (v) {
        is Number -> v.toInt()
        is String -> v.trim().toIntOrNull()
        else -> null
    }

    private fun winner(home: Int?, away: Int?, isHome: Boolean): Boolean? =
        if (home == null || away == null) null else if (isHome) home > away else away > home

    fun matchesInMonth(feed: CustomFeedData, month: YearMonth): List<Match> =
        feed.matches.filter { YearMonth.from(Instant.ofEpochMilli(it.startMs).atOffset(ZoneOffset.UTC)) == month }

    fun summary(match: Match): MatchSummary = MatchSummary(match, emptyList(), emptyList(), emptyList())
}
