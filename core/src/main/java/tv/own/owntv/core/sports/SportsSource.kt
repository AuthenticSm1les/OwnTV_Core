package tv.own.owntv.core.sports

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import tv.own.owntv.core.network.cancelledWithCaller
import tv.own.owntv.core.sports.model.League
import tv.own.owntv.core.sports.model.LeagueFeed
import tv.own.owntv.core.sports.model.Match
import tv.own.owntv.core.sports.model.MatchState
import tv.own.owntv.core.sports.model.MatchSummary
import tv.own.owntv.core.sports.model.Ranking
import tv.own.owntv.core.sports.model.Sport
import tv.own.owntv.core.sports.model.StandingsTable
import tv.own.owntv.core.sports.model.Team
import java.io.IOException
import java.net.URLEncoder
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/** Where scores come from. One implementation today ([EspnSportsSource]); the interface keeps ESPN replaceable. */
interface SportsSource {
    /** A league's matches on [day] (the source's own "today" when null). */
    suspend fun scoreboard(league: League, day: LocalDate? = null): List<Match>
    suspend fun summary(match: Match): MatchSummary
    suspend fun standings(league: League): StandingsTable
    suspend fun teams(league: League): List<Team>

    /** A league's whole [month] in one call. Not for cricket, whose feed answers one day at a time. */
    suspend fun month(league: League, month: YearMonth): MonthBoard

    /** The rankings of a league [SportsWindow.hasRanking] names: a racing series' standings, a tennis tour's players. */
    suspend fun rankings(league: League): Ranking

    /** [teamId]'s matches in [league]: [fixtures] those to come, else the results. Football reads every competition the club plays. */
    suspend fun teamSchedule(league: League, teamId: String, fixtures: Boolean): List<Match>
}

/** A month's matches, and when the season they belong to started (null: ESPN did not say). */
data class MonthBoard(val matches: List<Match>, val seasonStartMs: Long?)

/** A non-2xx answer. [code] 403 and 429 mean "slow down". */
class SportsHttpException(val code: Int) : IOException("HTTP $code")

/**
 * ESPN's public endpoints, called straight from the device: no key, no Worker in between.
 * Rides the app's shared OkHttp client — `newBuilder()` keeps its connection pool, proxy, DNS and
 * gzip — with a 10 s ceiling per call. No retries here; [SportsRefreshPolicy] decides when to try again.
 */
class EspnSportsSource(client: OkHttpClient) : SportsSource {

    private val http = client.newBuilder().callTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS).build()

    override suspend fun scoreboard(league: League, day: LocalDate?): List<Match> {
        val date = day?.format(DateTimeFormatter.BASIC_ISO_DATE)
        return when (league.feed) {
            LeagueFeed.ESPN -> if (league.sport == Sport.CRICKET) {
                // Cricket series change every few weeks, so ESPN's per-league scoreboards are no use to a
                // follow list; the header feed carries every series' matches of the day in one call.
                EspnParser.cricketHeader(league, get("$WEB/apis/v2/scoreboard/header?sport=cricket" + date?.let { "&dates=$it" }.orEmpty()))
            } else {
                EspnParser.scoreboard(league, get(scoreboardUrl(league, date)))
            }
            LeagueFeed.THESPORTSDB -> {
                val id = league.feedRef ?: throw IllegalArgumentException("TheSportsDB league id missing")
                val d = (day ?: LocalDate.now()).format(DateTimeFormatter.ISO_LOCAL_DATE)
                TheSportsDbParser.scoreboard(league, get("$TSDB/eventsday.php?d=$d&l=$id"))
            }
            LeagueFeed.JSON -> CustomFeedParser.parse(league, get(league.feedRef ?: throw IllegalArgumentException("feed URL missing"))).matches
            LeagueFeed.NONE -> emptyList()
        }
    }

    override suspend fun month(league: League, month: YearMonth): MonthBoard {
        require(league.sport != Sport.CRICKET) { "cricket has no month feed" }
        return when (league.feed) {
            LeagueFeed.ESPN -> {
                val body = get("$SITE/apis/site/v2/sports/${league.sport.path}/${league.slug}/scoreboard?dates=${month.format(MONTH)}&limit=$MONTH_LIMIT")
                MonthBoard(EspnParser.scoreboard(league, body), EspnParser.seasonStart(body))
            }
            LeagueFeed.THESPORTSDB -> {
                val id = league.feedRef ?: throw IllegalArgumentException("TheSportsDB league id missing")
                val season = TheSportsDbParser.seasonFor(month.atDay(1))
                val body = get("$TSDB/eventsseason.php?id=$id&s=$season")
                MonthBoard(TheSportsDbParser.matches(league, body, month), TheSportsDbParser.seasonStartMs(season))
            }
            LeagueFeed.JSON -> {
                val feed = CustomFeedParser.parse(league, get(league.feedRef ?: throw IllegalArgumentException("feed URL missing")))
                MonthBoard(CustomFeedParser.matchesInMonth(feed, month), feed.seasonStartMs ?: CustomFeedParser.matchesInMonth(feed, month).minOfOrNull { it.startMs })
            }
            LeagueFeed.NONE -> MonthBoard(emptyList(), null)
        }
    }

    override suspend fun rankings(league: League): Ranking = when (league.feed) {
        LeagueFeed.ESPN -> when (league.sport) {
            Sport.RACING -> EspnParser.racingStandings(league, get("$SITE/apis/v2/sports/racing/${league.slug}/standings"))
            Sport.TENNIS -> EspnParser.tennisRankings(league, get("$SITE/apis/site/v2/sports/tennis/${league.slug}/rankings"))
            else -> throw IllegalArgumentException("no ranking")
        }
        else -> throw IllegalArgumentException("no ranking")
    }

    override suspend fun teamSchedule(league: League, teamId: String, fixtures: Boolean): List<Match> {
        return when (league.feed) {
            LeagueFeed.ESPN -> {
                // Only football answers for every competition at once (`soccer/all`): league, cups, Europe.
                val slug = if (league.sport == Sport.SOCCER) "all" else league.slug
                val url = "$SITE/apis/site/v2/sports/${league.sport.path}/$slug/teams/$teamId/schedule" + if (fixtures) "?fixture=true" else ""
                EspnParser.teamSchedule(league, get(url))
            }
            LeagueFeed.THESPORTSDB -> {
                val id = league.feedRef ?: throw IllegalArgumentException("TheSportsDB league id missing")
                val season = TheSportsDbParser.seasonFor(LocalDate.now())
                val body = runCatching { get("$TSDB/eventsseason.php?id=$id&s=$season") }.getOrDefault("{}")
                TheSportsDbParser.matches(league, body)
                    .filter { m -> m.competitors.any { it.team.id == teamId } }
                    .filter { m -> if (fixtures) m.state != MatchState.POST else m.state == MatchState.POST }
                    .sortedBy { it.startMs }
            }
            LeagueFeed.JSON -> {
                val feed = CustomFeedParser.parse(league, get(league.feedRef ?: throw IllegalArgumentException("feed URL missing")))
                feed.matches.filter { m -> m.competitors.any { it.team.id == teamId } }
                    .filter { m -> if (fixtures) m.state != MatchState.POST else m.state == MatchState.POST }
                    .sortedBy { it.startMs }
            }
            LeagueFeed.NONE -> emptyList()
        }
    }

    override suspend fun summary(match: Match): MatchSummary {
        val league = SportsCatalog.league(match.feed) ?: SportsCatalog.league(League.keyOf(match.sport, match.leagueSlug))
        if (league != null && league.feed != LeagueFeed.ESPN) return CustomFeedParser.summary(match)
        return EspnParser.summary(match, get("$SITE/apis/site/v2/sports/${match.sport.path}/${match.leagueSlug}/summary?event=${match.id}"))
    }

    override suspend fun standings(league: League): StandingsTable = when (league.feed) {
        LeagueFeed.ESPN -> EspnParser.standings(league, get("$SITE/apis/v2/sports/${league.sport.path}/${league.slug}/standings"))
        LeagueFeed.THESPORTSDB -> {
            val id = league.feedRef ?: throw IllegalArgumentException("TheSportsDB league id missing")
            val season = TheSportsDbParser.seasonFor(LocalDate.now())
            runCatching { TheSportsDbParser.standings(league, get("$TSDB/lookuptable.php?l=$id&s=$season")) }
                .getOrElse { StandingsTable(league.key, emptyList()) }
        }
        LeagueFeed.JSON -> {
            val feed = CustomFeedParser.parse(league, get(league.feedRef ?: throw IllegalArgumentException("feed URL missing")))
            feed.standings ?: StandingsTable(league.key, emptyList())
        }
        LeagueFeed.NONE -> StandingsTable(league.key, emptyList())
    }

    override suspend fun teams(league: League): List<Team> = when (league.feed) {
        LeagueFeed.ESPN -> EspnParser.teams(get(teamsUrl(league)))
        LeagueFeed.THESPORTSDB -> {
            val id = league.feedRef
            if (id == "4753") TheSportsDbParser.algerianLigue1Teams
            else TheSportsDbParser.teams(get("$TSDB/search_all_teams.php?l=${URLEncoder.encode(league.name, "UTF-8")}"))
        }
        LeagueFeed.JSON -> {
            val feed = CustomFeedParser.parse(league, get(league.feedRef ?: throw IllegalArgumentException("feed URL missing")))
            feed.teams
        }
        LeagueFeed.NONE -> emptyList()
    }

    private suspend fun get(url: String): String = withContext(Dispatchers.IO) {
        val call = http.newCall(Request.Builder().url(url).build())
        call.cancelledWithCaller {
            call.execute().use { response ->
                if (!response.isSuccessful) throw SportsHttpException(response.code)
                response.body.string()
            }
        }
    }

    internal companion object {
        private const val SITE = "https://site.api.espn.com"
        private const val WEB = "https://site.web.api.espn.com"
        // TheSportsDB's public test key; only used by leagues whose feed is THESPORTSDB.
        private const val TSDB = "https://www.thesportsdb.com/api/v1/json/123"
        private const val TIMEOUT_SECONDS = 10L

        /**
         * ESPN pages a scoreboard at 100 events by default; an NBA month is over 200, and a college
         * Saturday with its whole division over 70. Also the team list's page: it gives 50 by default,
         * and college basketball alone has 365.
         */
        private const val MONTH_LIMIT = 1000
        private val MONTH: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMM")

        /**
         * A day's scoreboard. Without [League.group] a college league answers only its ranked and
         * televised games, about one in eight. The month feed keeps that default: with the whole
         * division a college basketball month is over 1,000 games and 1.3 MB compressed, cut off anyway.
         */
        internal fun scoreboardUrl(league: League, date: String?): String =
            "$SITE/apis/site/v2/sports/${league.sport.path}/${league.slug}/scoreboard?" +
                listOfNotNull(date?.let { "dates=$it" }, league.group?.let { "groups=$it" }, "limit=$MONTH_LIMIT").joinToString("&")

        internal fun teamsUrl(league: League): String =
            "$SITE/apis/site/v2/sports/${league.sport.path}/${league.slug}/teams?limit=$MONTH_LIMIT"
    }
}
