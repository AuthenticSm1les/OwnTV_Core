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
