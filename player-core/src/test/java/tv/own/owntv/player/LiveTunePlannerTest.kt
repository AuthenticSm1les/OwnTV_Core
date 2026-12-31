package tv.own.owntv.player

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.model.LiveSource
import tv.own.owntv.core.model.LiveSourcePreferences
import tv.own.owntv.core.model.ResolvedLiveSource
import tv.own.owntv.core.model.TuneRequest

class LiveTunePlannerTest {
    private val day = 24L * 60 * 60 * 1000
    private val now = 1_700_000_000_000L

    private fun src(
        rowId: Long,
        sourceId: Long = rowId,
        channelId: Long = 7,
        name: String = "News",
        sortOrder: Int = 0,
        epg: String? = null,
        catchup: Boolean = false,
        days: Int = 0,
        enabled: Boolean = true,
    ) = LiveSource(
        sourceRowId = rowId,
        channelId = channelId,
        sourceId = sourceId,
        playlistName = "P$sourceId",
        name = name,
        streamUrl = "http://x/$rowId",
        remoteId = "r$rowId",
        epgChannelId = epg,
        sortOrder = sortOrder,
        catchup = catchup,
        catchupDays = days,
        enabled = enabled,
    )

    private fun planner(resolve: suspend (LiveSource) -> ResolvedLiveSource? = { s ->
        ResolvedLiveSource(channelId = s.channelId, sourceRowId = s.sourceRowId, sourceId = s.sourceId, url = s.streamUrl)
    }) = LiveTunePlanner(resolver = resolve, nowMs = { now })

    @Test
    fun `order is requested then pin then preferred then remembered then quality guide playlist provider order`() = runBlocking {
        val low = src(1, sourceId = 1, name = "News", sortOrder = 0)
        val hd = src(2, sourceId = 2, name = "News ᴴᴰ", sortOrder = 5)
        val hdGuide = src(3, sourceId = 3, name = "News ᴴᴰ", sortOrder = 9, epg = "news.id")
        val sources = listOf(low, hd, hdGuide)
        val p = planner()

        // Quality first: HD beats plain.
        assertEquals(2L, p.plan(TuneRequest(7), listOf(low, hd)).chosen?.sourceRowId)

        // Guide presence breaks equal-quality ties.
        val twoHd = listOf(hd, hdGuide)
        assertEquals(3L, p.plan(TuneRequest(7), twoHd).chosen?.sourceRowId)

        // Playlist order beats provider sortOrder when quality and guide presence tie.
        val sameGuide = listOf(hd.copy(epgChannelId = "news.id"), hdGuide)
        val playlist = mapOf(2L to 0, 3L to 1)
        assertEquals(2L, p.plan(TuneRequest(7), sameGuide, playlistOrder = playlist).chosen?.sourceRowId)

        // Then provider sortOrder, then row id.
        val same = listOf(src(2, sourceId = 2, name = "News ᴴᴰ", sortOrder = 1), src(1, sourceId = 1, name = "News ᴴᴰ", sortOrder = 9))
        assertEquals(2L, p.plan(TuneRequest(7), same).chosen?.sourceRowId)
        val sameOrder = listOf(src(2, sourceId = 2, name = "News ᴴᴰ", sortOrder = 0), src(1, sourceId = 1, name = "News ᴴᴰ", sortOrder = 0))
        assertEquals(1L, p.plan(TuneRequest(7), sameOrder).chosen?.sourceRowId)

        // Explicit request beats pin; pin beats preferred/remembered; remembered beats ranking.
        val prefs = LiveSourcePreferences(channelId = 7, pinnedSourceRowId = 1, preferredSourceRowId = 1, rememberedSourceRowId = 2)
        assertEquals(2L, p.plan(TuneRequest(7, requestedSourceRowId = 2), listOf(low, hd), prefs).chosen?.sourceRowId)
        assertEquals(1L, p.plan(TuneRequest(7), listOf(low, hd), prefs).chosen?.sourceRowId)
        assertEquals(2L, p.plan(TuneRequest(7), listOf(low, hd), LiveSourcePreferences(7, preferredSourceRowId = 2)).chosen?.sourceRowId)
        assertEquals(2L, p.plan(TuneRequest(7), listOf(low, hd), LiveSourcePreferences(7, rememberedSourceRowId = 2)).chosen?.sourceRowId)

        // Requested source id selects a source when row id is not given; disabled/missing sources are skipped.
        assertEquals(1L, p.plan(TuneRequest(7, requestedSourceId = 1), sources).chosen?.sourceRowId)
        assertEquals(2L, p.plan(TuneRequest(7, requestedSourceRowId = 99), listOf(low, hd, src(4, enabled = false))).chosen?.sourceRowId)
    }

    @Test
    fun `failure demotes failed sources to the end and resolution failure skips to the next`() = runBlocking {
        val a = src(1, sourceId = 1, name = "News ᴴᴰ")
        val b = src(2, sourceId = 2, name = "News ᴴᴰ")
        val c = src(3, sourceId = 3, name = "News ᴴᴰ")
        val p = planner()
        val prefs = LiveSourcePreferences(channelId = 7, pinnedSourceRowId = 1)

        val failed = p.plan(TuneRequest(7), listOf(a, b, c), prefs, failedSourceRowIds = setOf(1L))
        assertEquals(2L, failed.chosen?.sourceRowId)
        assertEquals(listOf(2L, 3L, 1L), failed.candidates.map { it.sourceRowId })
        assertEquals(listOf(0, 1, 2), failed.candidates.map { it.rank })

        val allFailed = p.plan(TuneRequest(7), listOf(a, b, c), prefs, failedSourceRowIds = setOf(1L, 2L, 3L))
        assertEquals(1L, allFailed.chosen?.sourceRowId)
        assertEquals(3, allFailed.candidates.size)

        val skipOne = planner { s -> if (s.sourceRowId == 1L) null else ResolvedLiveSource(7, s.sourceRowId, s.sourceId, url = s.streamUrl) }
        val skipped = skipOne.plan(TuneRequest(7), listOf(a, b, c), prefs)
        assertEquals(2L, skipped.chosen?.sourceRowId)
        assertEquals(listOf(2L, 3L), skipped.candidates.map { it.sourceRowId })
    }

    @Test
    fun `catch-up request filters to archive-capable sources whose window covers the programme start`() = runBlocking {
        val live = src(1, sourceId = 1, name = "News ᴴᴰ", catchup = false)
        val twoDays = src(2, sourceId = 2, name = "News ᴴᴰ", catchup = true, days = 2)
        val sevenDays = src(3, sourceId = 3, name = "News", catchup = true, days = 7)
        val p = planner()
        val prefs = LiveSourcePreferences(channelId = 7, pinnedSourceRowId = 1)

        val anyCatchup = p.plan(TuneRequest(7, preferCatchUp = true), listOf(live, twoDays, sevenDays), prefs)
        assertTrue(anyCatchup.requestedCatchUp)
        assertEquals(listOf(2L, 3L), anyCatchup.candidates.map { it.sourceRowId })
        assertEquals(2L, anyCatchup.chosen?.sourceRowId)

        val threeDaysAgo = p.plan(TuneRequest(7, catchupProgrammeStartMs = now - 3 * day), listOf(live, twoDays, sevenDays), prefs)
        assertEquals(listOf(3L), threeDaysAgo.candidates.map { it.sourceRowId })
        assertTrue(threeDaysAgo.requestedCatchUp)

        val none = p.plan(TuneRequest(7, catchupProgrammeStartMs = now - 3 * day), listOf(live, twoDays), prefs)
        assertTrue(none.candidates.isEmpty())
        assertNull(none.chosen)

        val future = p.plan(TuneRequest(7, catchupProgrammeStartMs = now + 60_000L), listOf(twoDays, sevenDays), prefs)
        assertTrue(future.candidates.isEmpty())
    }

    @Test
    fun `source changes update the plan and preserve logical channel identity`() = runBlocking {
        val a = src(1, sourceId = 1, channelId = 7, name = "News")
        val b = src(2, sourceId = 2, channelId = 7, name = "News ᴴᴰ")
        val p = planner()
        val prefs = LiveSourcePreferences(channelId = 7, pinnedSourceRowId = 1)

        assertEquals(1L, p.plan(TuneRequest(7), listOf(a, b), prefs).chosen?.sourceRowId)
        // The pinned source disappears from the provider; plan falls back to the remaining source.
        val afterRemoval = p.plan(TuneRequest(7), listOf(b), prefs)
        assertEquals(7L, afterRemoval.chosen?.channelId)
        assertEquals(2L, afterRemoval.chosen?.sourceRowId)
        // A new better source arrives and becomes automatic top when nothing is pinned.
        val c = src(3, sourceId = 3, channelId = 7, name = "News ᴴᴰ", epg = "guide", sortOrder = 0)
        val auto = p.plan(TuneRequest(7), listOf(b, c), LiveSourcePreferences(7))
        assertEquals(3L, auto.chosen?.sourceRowId)
        assertEquals(7L, auto.chosen?.channelId)
    }
}
