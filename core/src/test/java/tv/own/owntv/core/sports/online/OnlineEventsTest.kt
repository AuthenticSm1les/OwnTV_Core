package tv.own.owntv.core.sports.online

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.sports.SportsConfig
import tv.own.owntv.core.sports.model.Competitor
import tv.own.owntv.core.sports.model.Match
import tv.own.owntv.core.sports.model.MatchState
import tv.own.owntv.core.sports.model.Sport
import tv.own.owntv.core.sports.model.Team

class OnlineEventsTest {

    private val provider = OnlineProviderConfig("local", "Local", "http://127.0.0.1:8765")

    @Test
    fun `provider config persists in SportsConfig and import export round-trips`() {
        val cfg = SportsConfig(onlineEventProviders = listOf(provider, OnlineProviderConfig("other", "Other", "https://events.example")))
        assertEquals(cfg, SportsConfig.fromJson(cfg.toJson().toString()))
        assertEquals(OnlineEventProviders.defaults, SportsConfig.fromJson(JSONObject().put("minQuality", "HD").toString()).onlineEventProviders)
        assertTrue(SportsConfig.fromJson(JSONObject().put("onlineEventProviders", JSONArray()).toString()).onlineEventProviders.isEmpty())

        assertEquals(cfg.onlineEventProviders.map { it.id }, OnlineEventProviders.fromJson(OnlineEventProviders.exportJson(cfg.onlineEventProviders)).getOrThrow().map { it.id })
        val parsed = OnlineEventProviders.fromJson("""[{"id":"ok","name":"OK","baseUrl":"http://host:1/"},{"id":"bad","baseUrl":"ftp://x"}]""").getOrThrow()
        assertEquals("http://host:1", parsed.single().baseUrl)
        assertTrue(OnlineEventProviders.fromJson("not json").isFailure)
    }

    @Test
    fun `merge matches ESPN by teams and kickoff and hides ended events`() {
        val kickoff = 2_000_000L
        val match = Match(
            id = "e1", sport = Sport.SOCCER, feed = "soccer/ger.1", leagueSlug = "ger.1", leagueName = "Bundesliga",
            startMs = kickoff, state = MatchState.PRE, statusText = "", title = "FC Köln vs Bayern Munich",
            competitors = listOf(
                Competitor(Team("1", "FC Köln"), home = true, winner = null, score = null),
                Competitor(Team("2", "Bayern Munich"), home = false, winner = null, score = null),
            ),
        )
        val src = listOf(OnlineStreamSource("s1", "local", "Local", url = "https://cdn/a.m3u8"))
        val events = listOf(
            OnlineEvent("p1", "local", "Local", "Koln", "Bayern Munich", "Bundesliga", kickoff, OnlineEventStatus.UPCOMING, sources = src),
            OnlineEvent("p2", "local", "Local", "Koln", "Bayern Munich", "Bundesliga", kickoff + 4 * 60 * 60_000L, OnlineEventStatus.UPCOMING, sources = src),
            OnlineEvent("p3", "local", "Local", "A", "B", status = OnlineEventStatus.ENDED, sources = src),
        )
        val board = OnlineEventMerger.merge(events, listOf(match))
        assertEquals(listOf("p1"), board.forMatch("soccer/ger.1#e1").map { it.id })
        assertTrue(board.forMatch("x").isEmpty())
    }

    @Test
    fun `schema parsing reads events and resolve and URL helpers derive endpoints`() {
        val events = OnlineEventJson.parseEvents(
            """{"schema":1,"events":[{"id":"e1","home":"Al Wahda","away":"Hatta","league":"UAE","kickoff":1000,"status":"live","sources":[{"id":"s1","kind":"hls","resolve":true,"quality":"720p","language":"ar"}]}]}""",
            provider,
        )
        assertEquals(1, events.size)
        assertEquals(OnlineEventStatus.LIVE, events[0].status)
        assertEquals("s1", events[0].sources.single().id)

        val resolved = OnlineEventJson.parseResolve("""{"ok":true,"url":"https://cdn/x.m3u8","headers":{"Referer":"http://r/"},"expiryNote":"10 min"}""")
        assertEquals("https://cdn/x.m3u8", resolved?.url)
        assertEquals("http://r/", resolved?.headers?.get("Referer"))
        assertFalse(OnlineEventJson.parseResolve("""{"ok":false}""") != null)
        assertEquals("http://h/api/v1/events", OnlineEventRepository.eventsUrl("http://h/"))
        assertEquals("http://h/custom/resolve?eventId=e1&sourceId=s1", OnlineEventRepository.resolveUrl("http://h/custom/events", "e1", "s1"))
    }
}
