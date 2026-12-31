package tv.own.owntv.core.sync

import tv.own.owntv.core.database.OwnTVDatabase
import tv.own.owntv.core.database.dao.ChannelAssignmentDao
import tv.own.owntv.core.database.entity.LogicalChannelEntity
import tv.own.owntv.core.database.transaction

/**
 * Transactional entry point for [ChannelAssigner] (full split Phase 1.1).
 *
 * Every call runs inside one write transaction (`RoomDatabase.transaction`), so a failed sync never
 * leaves a source attached without its channel metadata/categories or a half-moved merge. Callers
 * pass a sync timestamp token so all assignments in one sync stamp the same `lastSeenAt`.
 */
class ChannelAssignmentCoordinator(
    private val db: OwnTVDatabase,
    private val dao: ChannelAssignmentDao,
) {
    private fun assigner() = ChannelAssigner(RoomChannelAssignmentStore(dao))

    suspend fun assignPending(now: Long = System.currentTimeMillis()): List<AssignmentResult> =
        db.transaction { assigner().assignPending(now) }

    suspend fun assignSource(sourceRowId: Long, now: Long = System.currentTimeMillis()): AssignmentResult? =
        db.transaction { assigner().assignSource(sourceRowId, now) }

    suspend fun refreshChannel(channelId: Long, now: Long = System.currentTimeMillis()): LogicalChannelEntity? =
        db.transaction { assigner().refreshChannel(channelId, now) }

    suspend fun removeSource(sourceRowId: Long, now: Long = System.currentTimeMillis()): LogicalChannelEntity? =
        db.transaction { assigner().removeSource(sourceRowId, now) }

    suspend fun splitSource(sourceRowId: Long, now: Long = System.currentTimeMillis()): LogicalChannelEntity? =
        db.transaction { assigner().splitSource(sourceRowId, now) }

    suspend fun mergeChannels(targetChannelId: Long, fromChannelId: Long, now: Long = System.currentTimeMillis()): LogicalChannelEntity? =
        db.transaction { assigner().mergeChannels(targetChannelId, fromChannelId, now) }

    suspend fun pinSource(channelId: Long, sourceRowId: Long, rank: Int = 0, now: Long = System.currentTimeMillis()): LogicalChannelEntity? =
        db.transaction { assigner().pinSource(channelId, sourceRowId, rank, now) }

    suspend fun clearPin(channelId: Long, now: Long = System.currentTimeMillis()): LogicalChannelEntity? =
        db.transaction { assigner().clearPin(channelId, now) }

    suspend fun rememberGoodSource(channelId: Long, sourceRowId: Long, now: Long = System.currentTimeMillis()) =
        db.transaction { assigner().rememberGoodSource(channelId, sourceRowId, now) }

    /**
     * Phase 1.2 sync reconcile: run the assigner over every source row of [sourceId] (new rows are
     * assigned; existing rows keep their logical id through the EXISTING step, remember renamed
     * aliases, and refresh their logical channel's primary/categories/number/catch-up/EPG), all in
     * one transaction after a successful live parse. Unseen rows were already handled by
     * [removeSourcesByRemoteIds], so a partial/failed pass never reaches this.
     */
    suspend fun reconcileSource(
        sourceId: Long,
        now: Long = System.currentTimeMillis(),
    ): List<AssignmentResult> = db.transaction {
        val assigner = assigner()
        val results = dao.allSourcesForSource(sourceId).map { assigner.assign(it, now) }
        dao.deleteOrphanPins()
        results
    }

    /** Remove live source rows by provider remoteId (the sync prune path), refreshing/dormanting channels atomically. */
    suspend fun removeSourcesByRemoteIds(
        sourceId: Long,
        remoteIds: List<String>,
        now: Long = System.currentTimeMillis(),
    ): Int = db.transaction {
        if (remoteIds.isEmpty()) return@transaction 0
        val rows = remoteIds.chunked(500).flatMap { dao.sourcesByRemoteIds(sourceId, it) }
        if (rows.isEmpty()) return@transaction 0
        removeRows(rows, now)
        dao.deleteOrphanPins()
        rows.size
    }

    /** Remove the legacy null-remoteId live rows; same coordinator semantics as any source deletion. */
    suspend fun removeNullRemoteIdSources(
        sourceId: Long,
        now: Long = System.currentTimeMillis(),
    ): Int = db.transaction {
        val rows = dao.sourcesWithNullRemoteId(sourceId)
        if (rows.isEmpty()) return@transaction 0
        removeRows(rows, now)
        dao.deleteOrphanPins()
        rows.size
    }

    /**
     * Remove every source row of a playlist before the playlist itself is deleted (or its content
     * cleared): pins for the playlist are dropped, each affected logical channel promotes its next
     * primary or stays dormant — never deleted — and categories/EPG/catch-up are rebuilt.
     */
    suspend fun removeSourcesForSource(
        sourceId: Long,
        now: Long = System.currentTimeMillis(),
    ): Int = db.transaction {
        val rows = dao.allSourcesForSource(sourceId)
        dao.deletePinsForSource(sourceId)
        if (rows.isEmpty()) return@transaction 0
        val ids = rows.map { it.id }
        val channelIds = rows.mapNotNull { it.channelId }.distinct()
        ids.chunked(500).forEach { dao.deletePinsForSourceRows(it) }
        ids.chunked(500).forEach { dao.deleteSourcesByIds(it) }
        val assigner = assigner()
        channelIds.forEach { assigner.refreshChannel(it, now) }
        dao.deleteOrphanPins()
        rows.size
    }

    private suspend fun removeRows(rows: List<tv.own.owntv.core.database.entity.ChannelSourceEntity>, now: Long) {
        val ids = rows.map { it.id }
        val channelIds = rows.mapNotNull { it.channelId }.distinct()
        ids.chunked(500).forEach { dao.deletePinsForSourceRows(it) }
        ids.chunked(500).forEach { dao.deleteSourcesByIds(it) }
        val assigner = assigner()
        channelIds.forEach { assigner.refreshChannel(it, now) }
    }

    /** Prepared for Phase 1.2's two-phase sync staging: upsert one source row in a transaction. */
    suspend fun stageSource(source: tv.own.owntv.core.database.entity.ChannelSourceEntity, now: Long = System.currentTimeMillis()): Long =
        db.transaction {
            val stored = if (source.id == 0L) {
                val id = dao.insertSource(source.copy(updatedAt = now, lastSeenAt = if (source.lastSeenAt == 0L) now else source.lastSeenAt))
                source.copy(id = id)
            } else {
                dao.updateSource(source.copy(updatedAt = now, lastSeenAt = if (source.lastSeenAt == 0L) now else source.lastSeenAt))
                source
            }
            stored.id
        }
}
