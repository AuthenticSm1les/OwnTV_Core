package tv.own.owntv.core.sports

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.sports.model.Competitor
import tv.own.owntv.core.sports.model.League
import tv.own.owntv.core.sports.model.LeagueFeed
import tv.own.owntv.core.sports.model.Match
import tv.own.owntv.core.sports.model.MatchState
import tv.own.owntv.core.sports.model.Sport
import tv.own.owntv.core.sports.model.Team
import java.time.LocalDate
import java.time.YearMonth

/** Configurable leagues (#441), built-in Algerian coverage (#442) and the Find channels window (#443). */
class CustomLeaguesTest {

    @After fun cleanCatalog() = SportsCatalog.setCustomLeagues(emptyList())

    private val custom = League(
        sport = Sport.SOCCER,
        slug = "dz.2",
        name = "Ligue 2 LNFA",
        abbreviation = "Ligue 2",
        country = "DZ",
        hasTable = true,
        aliases = listOf("Algerian League 2", "الرابطة الجزائرية الثانية"),
        feed = LeagueFeed.JSON,
        feedRef = "https://example.org/dz2.json",
    )

    @Test fun `custom league survives config json and keeps its followed league key`() {
        val c = SportsConfig(leagues = listOf(custom.key, "soccer/ger.1"), customLeagues = listOf(custom))
        val back = SportsConfig.fromJson(c.toJson().toString())
        assertEquals(listOf(custom), back.customLeagues)
        assertEquals(listOf(custom.key, "soccer/ger.1"), back.leagues)
        assertTrue(back.followedLeagues().contains(custom.key))
    }

    @Test fun `invalid custom league entries are dropped and stale league keys are pruned`() {
        val bad = JSONArray()
            .put(JSONObject().put("sport", "quidditch").put("slug", "x").put("name", "X"))
            .put(JSONObject().put("sport", "soccer").put("slug", "bad slug").put("name", "Bad"))
            .put(JSONObject().put("sport", "soccer").put("slug", "nodef").put("name", "No feed").put("feed", "JSON"))
            .put(JSONObject().put("sport", "soccer").put("slug", "ok").put("name", "OK").put("feed", "NONE"))
        val raw = JSONObject()
            .put("customLeagues", bad)
            .put("leagues", JSONArray(listOf("soccer/ok", "soccer/nodef", "soccer/ger.1")))
        val c = SportsConfig.fromJson(raw.toString())
        assertEquals(listOf("soccer/ok"), c.customLeagues.map { it.key })
        assertEquals(listOf("soccer/ok", "soccer/ger.1"), c.leagues)
    }

    @Test fun `a custom league with the same key overrides the built-in in the live catalogue`() {
        val override = SportsCatalog.league("soccer/dz.cup")!!.copy(
            aliases = listOf("Coupe d'Algérie", "My Cup"),
            feed = LeagueFeed.JSON,
            feedRef = "https://example.org/cup.json",
        )
        SportsCatalog.setCustomLeagues(listOf(override))
        val resolved = SportsCatalog.league("soccer/dz.cup")
        assertEquals(override, resolved)
        assertTrue(SportsCatalog.allCompetitionNames.contains("My Cup"))
        assertEquals(1, SportsCatalog.leagues.count { it.key == "soccer/dz.cup" })
        SportsCatalog.setCustomLeagues(emptyList())
        assertEquals(LeagueFeed.NONE, SportsCatalog.league("soccer/dz.cup")!!.feed)
    }

    @Test fun `export and import catalogue round-trip and reject bad input`() {
        val json = CustomLeagueCodec.exportJson(listOf(custom))
        assertEquals(listOf(custom), CustomLeagueCodec.importJson(json))
        assertEquals(listOf(custom), CustomLeagueCodec.importJson(JSONArray().put(CustomLeagueCodec.toJson(custom)).toString()))
        assertTrue(runCatching { CustomLeagueCodec.importJson("not json") }.isFailure)
        assertTrue(runCatching { CustomLeagueCodec.importJson("[]") }.isFailure)
    }

    @Test fun `algerian built-ins ship in the catalogue with feeds and aliases`() {
        val ligue1 = SportsCatalog.league("soccer/dz.1")!!
        assertEquals(LeagueFeed.THESPORTSDB, ligue1.feed)
        assertEquals("4753", ligue1.feedRef)
        assertEquals("DZ", ligue1.country)
        assertTrue(ligue1.aliases.any { it.contains("المحترفة") })
        assertEquals(LeagueFeed.NONE, SportsCatalog.league("soccer/dz.cup")!!.feed)
        assertFalse(SportsCatalog.league("soccer/dz.cup")!!.hasTable)
        assertTrue(SportsCatalog.league("soccer/dz.super_cup")!!.aliases.any { it.contains("السوبر") })
        assertTrue(SportsCatalog.leaguesOf(Sport.SOCCER).any { it.key == "soccer/dz.1" })
    }

    @Test fun `TheSportsDB events parse into matches with team ids and states`() {
        val body = """
            {"events":[
              {"idEvent":"2558951","strEvent":"CR Belouizdad vs CS Constantine","strHomeTeam":"CR Belouizdad","strAwayTeam":"CS Constantine",
               "idHomeTeam":"139278","idAwayTeam":"139282","intHomeScore":null,"intAwayScore":null,"strTimestamp":"2026-12-30T19:00:00",
               "strStatus":"NS","strVenue":"Stade 5 Juillet 1962"},
              {"idEvent":"2301167","strEvent":"MC Oran vs ES Ben Aknoun","strHomeTeam":"MC Oran","strAwayTeam":"ES Ben Aknoun",
               "idHomeTeam":"139279","idAwayTeam":"147483","intHomeScore":"2","intAwayScore":"1","strTimestamp":"2025-08-21T17:00:00",
               "strStatus":"FT"}
            ]}
        """.trimIndent()
        val league = SportsCatalog.league("soccer/dz.1")!!
        val matches = TheSportsDbParser.scoreboard(league, body)
        assertEquals(2, matches.size)
        val first = matches[0]
        assertEquals(league.key, first.feed)
        assertEquals("139278", first.home!!.team.id)
        assertEquals(MatchState.PRE, first.state)
        assertEquals(MatchState.POST, matches[1].state)
        assertEquals("2", matches[1].home!!.score!!.text)
        assertTrue(matches[1].home!!.winner == true)
        assertEquals(YearMonth.of(2026, 12), YearMonth.from(java.time.Instant.ofEpochMilli(first.startMs).atOffset(java.time.ZoneOffset.UTC)))
        assertEquals(16, TheSportsDbParser.algerianLigue1Teams.size)
    }

    @Test fun `TheSportsDB table and teams parse`() {
        val table = """
            {"table":[{"intRank":"1","idTeam":"139283","strTeam":"MC Alger","intPlayed":"30","intWin":"20","intLoss":"5","intDraw":"5",
              "intGoalsFor":"41","intGoalsAgainst":"18","intGoalDifference":"23","intPoints":"65"}]}
        """.trimIndent()
        val league = SportsCatalog.league("soccer/dz.1")!!
        val standings = TheSportsDbParser.standings(league, table)
        val row = standings.groups.single().rows.single()
        assertEquals("MC Alger", row.team.name)
        assertEquals(65, row.points)
        assertEquals("+23", row.difference)
        val teams = TheSportsDbParser.teams("""{"teams":[{"idTeam":"1","strTeam":"USM Alger","strTeamShort":"USMA"}]}""")
        assertEquals("USM Alger", teams.single().name)
    }

    @Test fun `custom JSON feed parses matches standings teams and filters months`() {
        val body = """
            {"seasonStart":"2026-08-01T00:00:00Z",
             "matches":[
               {"id":"m1","home":{"id":"1","name":"CR Belouizdad"},"away":{"id":"2","name":"CS Constantine"},
                "start":"2026-12-30T19:00:00Z","state":"PRE","venue":"Stade 5 Juillet 1962"},
               {"id":"m2","home":{"id":"3","name":"MC Alger"},"away":{"id":"4","name":"USM Alger"},
                "start":"2026-11-01T15:00:00Z","state":"POST","score":{"home":2,"away":0}},
               {"id":"bad","home":{"name":"Only home"},"start":"nope"}
             ],
             "standings":[{"rank":1,"team":{"id":"3","name":"MC Alger"},"played":5,"won":4,"drawn":1,"lost":0,"goalsFor":10,"goalsAgainst":2,"points":13}],
             "teams":[{"id":"3","name":"MC Alger","shortName":"MCA"}]
            }
        """.trimIndent()
        val feed = CustomFeedParser.parse(League(Sport.SOCCER, "cup", "Coupe d'Algérie", feed = LeagueFeed.JSON, feedRef = "https://example.org/cup.json"), body)
        assertEquals(2, feed.matches.size)
        assertEquals("CR Belouizdad", feed.matches[0].home!!.team.name)
        assertEquals(MatchState.POST, feed.matches[1].state)
        assertEquals(2, feed.matches[1].home!!.score!!.value)
        assertEquals(13, feed.standings!!.groups.single().rows.single().points)
        assertEquals("MCA", feed.teams.single().shortName)
        assertEquals(listOf("m1"), CustomFeedParser.matchesInMonth(feed, YearMonth.of(2026, 12)).map { it.id })
        assertNotNull(feed.seasonStartMs)
    }

    @Test fun `Arabic and French aliases match guides and likely channels`() {
        val league = SportsCatalog.league("soccer/dz.1")!!
        val match = Match(
            id = "1", sport = Sport.SOCCER, feed = league.key, leagueSlug = league.slug, leagueName = league.name,
            startMs = 0, state = MatchState.PRE, statusText = "", title = "شباب بلوزداد vs وفاق سطيف",
            competitors = listOf(
                Competitor(Team("139278", "CR Belouizdad"), home = true, winner = null, score = null),
                Competitor(Team("139104", "ES Sétif"), home = false, winner = null, score = null),
            ),
        )
        val keys = WatchMatcher.Keys(match)
        val title = "الرابطة المحترفة الأولى: شباب بلوزداد - وفاق سطيف"
        assertEquals(WatchMatcher.Hit.CONFIRMED, WatchMatcher.hit(keys, TeamNames.tokens(title).toSet(), CompetitionNames.words(title)))
        assertTrue(WatchMatcher.isLikely(keys, "DZ| LIGUE 1 MOBILIS"))
        assertTrue(TeamNames.variantsOf(Team("139096", "USM Alger")).any { set -> set.containsAll(TeamNames.tokens("اتحاد الجزائر")) })
        val cup = WatchMatcher.Keys(
            Match(
                id = "2", sport = Sport.SOCCER, feed = "soccer/dz.cup", leagueSlug = "dz.cup", leagueName = "Coupe d'Algérie",
                startMs = 0, state = MatchState.PRE, statusText = "", title = "Coupe",
                competitors = listOf(
                    Competitor(Team("1", "MC Alger"), home = true, winner = null, score = null),
                    Competitor(Team("2", "JS Kabylie"), home = false, winner = null, score = null),
                ),
            ),
        )
        assertTrue(CompetitionNames.keyOf(SportsCatalog.competitionNames(cup.match)).foundIn(CompetitionNames.words("كأس الجزائر: مولودية الجزائر - شبيبة القبائل")))
    }

    @Test fun `watch window honours configured lookahead and after window while keeping special states`() {
        val min = 60_000L
        val kickoff = 1_000_000 * min
        val m = Match("1", Sport.SOCCER, "soccer/ger.1", "ger.1", "Bundesliga", kickoff, MatchState.PRE, "", "A v B")
        val threeHours = 3 * 60 * min
        assertEquals(WatchWindow.TooEarly(kickoff - threeHours), WatchWindow.of(m, null, kickoff - threeHours - 1, beforeMs = threeHours))
        assertEquals(WatchWindow.Open, WatchWindow.of(m, null, kickoff - threeHours, beforeMs = threeHours))
        assertEquals(WatchWindow.Open, WatchWindow.of(m, null, kickoff - 365 * 24 * 60 * min, beforeMs = null))
        val post = m.copy(state = MatchState.POST)
        assertEquals(WatchWindow.Open, WatchWindow.of(post, kickoff + 120 * min, kickoff + 120 * min + 6 * 60 * min - 1, afterMs = 6 * 60 * min))
        assertEquals(WatchWindow.Ended, WatchWindow.of(post, kickoff + 120 * min, kickoff + 120 * min + 6 * 60 * min, afterMs = 6 * 60 * min))
        assertEquals(WatchWindow.Open, WatchWindow.of(post, kickoff + 120 * min, kickoff + 9999 * min, afterMs = null))
        assertEquals(WatchWindow.Ended, WatchWindow.of(m.copy(state = MatchState.POSTPONED), null, kickoff, beforeMs = null, afterMs = null))
        assertEquals(WatchWindow.Ended, WatchWindow.of(m.copy(state = MatchState.CANCELLED), null, kickoff, beforeMs = null, afterMs = null))
        assertEquals(WatchWindow.Open, WatchWindow.of(m.copy(state = MatchState.IN), null, kickoff + 999 * min, beforeMs = 30 * min, afterMs = 30 * min))
    }

    @Test fun `watch window setting validates choices and round-trips`() {
        val c = SportsConfig(watchWindowMinutes = SportsConfig.WATCH_ALWAYS)
        assertEquals(c, SportsConfig.fromJson(c.toJson().toString()))
        assertNull(c.watchBeforeMs())
        assertNull(c.watchAfterMs())
        assertEquals(3 * 60 * 60_000L, SportsConfig(watchWindowMinutes = 180).watchBeforeMs())
        assertEquals(30, SportsConfig.fromJson(JSONObject().put("watchWindow", 5).toString()).watchWindowMinutes)
        assertEquals(-1, SportsConfig.fromJson(JSONObject().put("watchWindow", -1).toString()).watchWindowMinutes)
        assertEquals(30, SportsConfig().watchWindowMinutes)
    }
}
