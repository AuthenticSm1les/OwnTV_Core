package tv.own.owntv.player

import tv.own.owntv.core.live.CatchupWindow
import tv.own.owntv.core.model.LiveSource
import tv.own.owntv.core.model.LiveSourcePreferences
import tv.own.owntv.core.model.ResolvedLiveSource
import tv.own.owntv.core.model.TunePlan
import tv.own.owntv.core.model.TuneRequest
import tv.own.owntv.core.sports.ChannelFacets

/**
 * Pure Live tune planner (full split Phase 2 seam).
 *
 * Request identity is always the logical channel id. Given that channel's [LiveSource] rows and
 * selection memory, it produces an ordered [TunePlan] of resolved candidates:
 *
 *  1. explicit requested source (`requestedSourceRowId` / `requestedSourceId`, e.g. "Use now");
 *  2. pinned/preferred source (`LiveSourcePreferences.pinnedSourceRowId` / `preferredSourceRowId`);
 *  3. remembered last-good source (`rememberedSourceRowId`, updated on successful playback);
 *  4. remaining enabled sources by quality rank, guide availability, playlist order, provider
 *     `sortOrder`, then source row id.
 *
 * Failure demotion: [failedSourceRowIds] are moved behind all still-untried candidates (preserving
 * their relative order), so failover tries the next source first and the failed one stays as a last
 * resort without being permanently pinned down. Catch-up requests ([TuneRequest.preferCatchUp] or a
 * [TuneRequest.catchupProgrammeStartMs]) filter to sources whose archive capability/window covers
 * the programme start; when none qualifies the plan has zero candidates and `chosen = null` rather
 * than tuning live by mistake. Resolution is an injected suspend hook so Stalker per-play links and
 * tests stay outside this pure class. player-core imports no Room/DB types.
 */
class LiveTunePlanner(
    private val resolver: suspend (LiveSource) -> ResolvedLiveSource?,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    suspend fun plan(
        request: TuneRequest,
        sources: List<LiveSource>,
        preferences: LiveSourcePreferences? = null,
        playlistOrder: Map<Long, Int> = emptyMap(),
        failedSourceRowIds: Set<Long> = emptySet(),
    ): TunePlan {
        val archiveStart = request.catchupProgrammeStartMs
        val catchUpRequested = request.preferCatchUp || archiveStart != null
        val now = nowMs()
        val eligible = sources.filter { src ->
            src.enabled && src.channelId == request.channelId && (!catchUpRequested || archiveCovers(src, archiveStart, now))
        }
        if (eligible.isEmpty()) {
            return TunePlan(channelId = request.channelId, candidates = emptyList(), chosen = null, requestedCatchUp = catchUpRequested)
        }
        val byRow = eligible.associateBy { it.sourceRowId }
        val ordered = LinkedHashMap<Long, LiveSource>()
        fun add(rowId: Long?) {
            if (rowId == null) return
            byRow[rowId]?.let { ordered.putIfAbsent(it.sourceRowId, it) }
        }
        add(request.requestedSourceRowId)
        if (request.requestedSourceRowId == null) {
            eligible.firstOrNull { it.sourceId == request.requestedSourceId }?.let { ordered.putIfAbsent(it.sourceRowId, it) }
        }
        add(preferences?.pinnedSourceRowId)
        add(preferences?.preferredSourceRowId)
        add(preferences?.rememberedSourceRowId)
        eligible.sortedWith(
            compareByDescending<LiveSource> { ChannelFacets.of(it.providerName ?: it.name).qualityRank }
                .thenByDescending { !it.epgChannelId.isNullOrBlank() }
                .thenBy { playlistOrder[it.sourceId] ?: Int.MAX_VALUE }
                .thenBy { it.sortOrder }
                .thenBy { it.sourceRowId },
        ).forEach { ordered.putIfAbsent(it.sourceRowId, it) }

        // Failure demotion: still-untried candidates first, failed ones last (relative order kept).
        val nonFailed = ordered.values.filter { it.sourceRowId !in failedSourceRowIds }
        val failed = ordered.values.filter { it.sourceRowId in failedSourceRowIds }
        val candidates = ArrayList<ResolvedLiveSource>(ordered.size)
        for (source in nonFailed + failed) {
            val resolved = runCatching { resolver(source) }.getOrNull() ?: continue
            candidates += resolved.copy(rank = candidates.size)
        }
        return TunePlan(
            channelId = request.channelId,
            candidates = candidates,
            chosen = candidates.firstOrNull(),
            requestedCatchUp = catchUpRequested,
        )
    }

    private fun archiveCovers(source: LiveSource, startMs: Long?, now: Long): Boolean {
        if (!source.catchup) return false
        if (startMs == null) return true
        val days = CatchupWindow.days(source.catchupDays)
        val dayMs = 24L * 60 * 60 * 1000
        if (startMs > now) return false
        return startMs in (now - days * dayMs)..now
    }
}
