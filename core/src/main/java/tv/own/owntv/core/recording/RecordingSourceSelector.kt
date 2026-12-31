package tv.own.owntv.core.recording

import tv.own.owntv.core.database.dao.LogicalChannelDao
import tv.own.owntv.core.database.dao.RecordingDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.ChannelSourceEntity
import tv.own.owntv.core.database.entity.LogicalChannelEntity
import tv.own.owntv.core.database.entity.RecordingEntity
import tv.own.owntv.core.live.CatchupWindow
import tv.own.owntv.core.live.ChannelSourceReader
import tv.own.owntv.core.live.toChannelSourceEntity
import tv.own.owntv.core.model.LiveSource
import tv.own.owntv.core.sports.ChannelFacets

/** The concrete logical channel + source row chosen for a recording schedule/start. */
data class SelectedRecordingSource(
    val channel: LogicalChannelEntity,
    val source: LiveSource,
    val playlistSortOrder: Int,
)

/**
 * Picks the source row a recording uses for a logical channel (full split Phase 1.3/1.4).
 *
 * Order matches LiveTunePlanner: explicit requested source (when re-selecting on a retry/schedule),
 * PIN, preferred, remembered last-good, primary, then quality/guide/playlist order/provider order/row
 * id. Catch-up recordings filter to archive-capable enabled sources whose archive window covers the
 * programme start. Selection happens at schedule and once at recording start; the chosen row id is
 * persisted on the recording and never switched mid-recording.
 */
class RecordingSourceSelector(
    private val logicalChannels: LogicalChannelDao,
    private val sourceReader: ChannelSourceReader,
    private val sourceDao: SourceDao,
) {
    suspend fun select(
        channelId: Long,
        archiveProgrammeStartMs: Long? = null,
        requestedSourceRowId: Long? = null,
        failedSourceRowIds: Set<Long> = emptySet(),
        nowMs: Long = System.currentTimeMillis(),
    ): SelectedRecordingSource? {
        val channel = logicalChannels.getById(channelId) ?: return null
        val all = sourceReader.sourcesForChannel(channelId)
        val eligible = all.filter { src ->
            src.enabled && (archiveProgrammeStartMs == null || archiveCovers(src, archiveProgrammeStartMs, nowMs))
        }
        if (eligible.isEmpty()) return null
        val prefs = sourceReader.preferences(channelId)
        val byRow = eligible.associateBy { it.sourceRowId }
        val ordered = LinkedHashMap<Long, LiveSource>()
        fun add(rowId: Long?) {
            if (rowId != null) byRow[rowId]?.let { ordered.putIfAbsent(it.sourceRowId, it) }
        }
        add(requestedSourceRowId)
        add(prefs?.pinnedSourceRowId)
        add(prefs?.preferredSourceRowId)
        add(prefs?.rememberedSourceRowId)
        add(channel.primarySourceId)
        val playlistOrder = eligible.map { it.sourceId }.distinct().associateWith {
            sourceDao.getById(it)?.sortOrder ?: Int.MAX_VALUE
        }
        eligible.sortedWith(
            compareByDescending<LiveSource> { ChannelFacets.of(it.providerName ?: it.name).qualityRank }
                .thenByDescending { !it.epgChannelId.isNullOrBlank() }
                .thenBy { playlistOrder[it.sourceId] ?: Int.MAX_VALUE }
                .thenBy { it.sortOrder }
                .thenBy { it.sourceRowId },
        ).forEach { ordered.putIfAbsent(it.sourceRowId, it) }
        val nonFailed = ordered.values.filter { it.sourceRowId !in failedSourceRowIds }
        val failed = ordered.values.filter { it.sourceRowId in failedSourceRowIds }
        val pick = (nonFailed + failed).first()
        return SelectedRecordingSource(
            channel = channel,
            source = pick,
            playlistSortOrder = playlistOrder[pick.sourceId] ?: Int.MAX_VALUE,
        )
    }

    private fun archiveCovers(source: LiveSource, startMs: Long, now: Long): Boolean {
        if (!source.catchup) return false
        if (startMs > now) return false
        val days = CatchupWindow.days(source.catchupDays)
        val dayMs = 24L * 60 * 60 * 1000
        return startMs in (now - days * dayMs)..now
    }
}

/**
 * Recording-start source binding rules (pure over DAOs): resolve once, persist, keep for retries.
 * Shared by [RecordingEngine] and unit tests.
 */
internal object RecordingLogicalBinding {
    /**
     * Fix the concrete source row before the first attempt: keep the scheduled binding when its row
     * still exists/enabled; otherwise select and persist a fallback once. Never switches an existing
     * binding mid-recording.
     */
    suspend fun prepare(
        row: RecordingEntity,
        logicalChannels: LogicalChannelDao?,
        channelSources: ChannelSourceReader?,
        selector: RecordingSourceSelector?,
        recordingDao: RecordingDao,
        now: Long,
    ): RecordingEntity {
        val logical = logicalChannels?.getById(row.channelId) ?: return row
        val sources = channelSources?.sourcesForChannel(logical.id).orEmpty()
        val scheduled = row.channelSourceId.takeIf { it > 0 }?.let { id ->
            sources.firstOrNull { it.sourceRowId == id && it.enabled }
        }
        val pick = scheduled ?: selector?.select(
            logical.id,
            archiveProgrammeStartMs = if (RecordingSchedule.isCatchUp(row)) row.programmeStartMs else null,
        )?.source ?: return row
        if (pick.sourceRowId == row.channelSourceId && pick.sourceId == row.sourceId) return row
        val catchUp = RecordingSchedule.isCatchUp(row)
        val updated = row.copy(
            channelSourceId = pick.sourceRowId,
            sourceId = pick.sourceId,
            streamUrl = if (catchUp) row.streamUrl else pick.streamUrl,
            httpHeaders = if (catchUp) row.httpHeaders else pick.httpHeaders,
        )
        recordingDao.updateChannelBinding(updated.id, updated.sourceId, updated.channelSourceId, updated.streamUrl, updated.httpHeaders, now)
        return updated
    }

    /**
     * The source row [row] records from (`channelSourceId` only — no mid-recording switch); null when
     * the logical channel/source row is gone. Legacy source-row recordings fall back to channelDao.
     */
    suspend fun source(
        row: RecordingEntity,
        logicalChannels: LogicalChannelDao?,
        channelSources: ChannelSourceReader?,
        channelDao: tv.own.owntv.core.database.dao.ChannelDao,
    ): ChannelSourceEntity? {
        if (logicalChannels?.getById(row.channelId) != null) {
            val sourceRowId = row.channelSourceId.takeIf { it > 0 } ?: return null
            val picked = channelSources?.sourcesForChannel(row.channelId).orEmpty()
                .firstOrNull { it.sourceRowId == sourceRowId }
                ?: return null
            return picked.toChannelSourceEntity()
        }
        return channelDao.getById(row.channelId)?.takeIf { it.sourceId == row.sourceId }
    }
}
