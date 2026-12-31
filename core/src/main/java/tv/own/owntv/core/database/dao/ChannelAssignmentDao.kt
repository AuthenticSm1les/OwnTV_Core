package tv.own.owntv.core.database.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import tv.own.owntv.core.database.entity.ChannelAliasEntity
import tv.own.owntv.core.database.entity.ChannelCategoryEntity
import tv.own.owntv.core.database.entity.ChannelSourceEntity
import tv.own.owntv.core.database.entity.ChannelSourcePinEntity
import tv.own.owntv.core.database.entity.ChannelSourceStateEntity
import tv.own.owntv.core.database.entity.LogicalChannelEntity

/**
 * Transaction-support DAO for the pure [tv.own.owntv.core.sync.ChannelAssigner] (v60).
 * The coordinator wraps a call in one `RoomDatabase.transaction` so assignment, alias/pin updates,
 * primary promotion and category materialization are atomic.
 */
@Dao
interface ChannelAssignmentDao {
    // --- logical channels ---
    @Query("SELECT * FROM channels WHERE id = :id")
    suspend fun channel(id: Long): LogicalChannelEntity?

    @Query("SELECT * FROM channels WHERE identityKey = :key LIMIT 1")
    suspend fun channelByIdentityKey(key: String): LogicalChannelEntity?

    @Query("SELECT * FROM channels WHERE identityBase = :base ORDER BY id ASC")
    suspend fun channelsByIdentityBase(base: String): List<LogicalChannelEntity>

    @Query("SELECT c.* FROM channels c INNER JOIN channel_aliases a ON a.channelId = c.id WHERE a.alias = :alias ORDER BY c.id ASC")
    suspend fun channelsByAlias(alias: String): List<LogicalChannelEntity>

    @Insert
    suspend fun insertChannel(channel: LogicalChannelEntity): Long

    @Update
    suspend fun updateChannel(channel: LogicalChannelEntity)

    @Delete
    suspend fun deleteChannel(channel: LogicalChannelEntity)

    // --- source rows ---
    @Query("SELECT * FROM channel_sources WHERE id = :id")
    suspend fun source(id: Long): ChannelSourceEntity?

    @Query("SELECT * FROM channel_sources WHERE channelId = :channelId ORDER BY sortOrder ASC, id ASC")
    suspend fun sourcesForChannel(channelId: Long): List<ChannelSourceEntity>

    @Query("SELECT * FROM channel_sources WHERE channelId IN (:channelIds) ORDER BY channelId ASC, sortOrder ASC, id ASC")
    suspend fun sourcesForChannels(channelIds: List<Long>): List<ChannelSourceEntity>

    @Query("SELECT * FROM channel_sources WHERE channelId IS NULL ORDER BY id ASC")
    suspend fun pendingSources(): List<ChannelSourceEntity>

    @Query("SELECT * FROM channel_sources WHERE channelId IS NULL AND sourceId = :sourceId ORDER BY id ASC")
    suspend fun pendingSourcesForSource(sourceId: Long): List<ChannelSourceEntity>

    @Query("SELECT * FROM channel_sources WHERE sourceId = :sourceId ORDER BY id ASC")
    suspend fun allSourcesForSource(sourceId: Long): List<ChannelSourceEntity>

    @Query("SELECT DISTINCT channelId FROM channel_sources WHERE sourceId = :sourceId AND channelId IS NOT NULL")
    suspend fun channelIdsForSource(sourceId: Long): List<Long>

    @Query("SELECT * FROM channel_sources WHERE sourceId = :sourceId AND remoteId IN (:remoteIds)")
    suspend fun sourcesByRemoteIds(sourceId: Long, remoteIds: List<String>): List<ChannelSourceEntity>

    @Query("SELECT * FROM channel_sources WHERE sourceId = :sourceId AND remoteId IS NULL")
    suspend fun sourcesWithNullRemoteId(sourceId: Long): List<ChannelSourceEntity>

    @Query("DELETE FROM channel_sources WHERE id IN (:ids)")
    suspend fun deleteSourcesByIds(ids: List<Long>)

    @Query("DELETE FROM channel_sources WHERE sourceId = :sourceId")
    suspend fun deleteSourcesForSource(sourceId: Long)

    @Query("SELECT * FROM channel_sources WHERE sourceId = :sourceId AND remoteId = :remoteId LIMIT 1")
    suspend fun sourceByRemote(sourceId: Long, remoteId: String): ChannelSourceEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSource(source: ChannelSourceEntity): Long

    @Insert
    suspend fun insertSource(source: ChannelSourceEntity): Long

    @Update
    suspend fun updateSource(source: ChannelSourceEntity)

    @Query("UPDATE channel_sources SET channelId = :channelId WHERE id = :id")
    suspend fun setSourceChannel(id: Long, channelId: Long?)

    @Query("DELETE FROM channel_sources WHERE id = :id")
    suspend fun deleteSource(id: Long)

    @Query("SELECT sortOrder FROM sources WHERE id = :sourceId")
    suspend fun sourcePlaylistSortOrder(sourceId: Long): Int?

    // --- pins ---
    @Query("SELECT * FROM channel_source_pins WHERE channelId = :channelId ORDER BY rank ASC, id ASC")
    suspend fun pinsForChannel(channelId: Long): List<ChannelSourcePinEntity>

    @Query("SELECT * FROM channel_source_pins WHERE channelId IN (:channelIds) ORDER BY channelId ASC, rank ASC, id ASC")
    suspend fun pinsForChannels(channelIds: List<Long>): List<ChannelSourcePinEntity>

    @Query(
        "SELECT * FROM channel_source_pins WHERE mode = :mode AND (" +
            "sourceRowId = :sourceRowId OR (sourceId = :sourceId AND identityKey IN (:identityKeys))) " +
            "ORDER BY rank ASC, id ASC",
    )
    suspend fun pinsForSource(mode: String, sourceRowId: Long, sourceId: Long, identityKeys: List<String>): List<ChannelSourcePinEntity>

    @Query("SELECT * FROM channel_source_pins ORDER BY id ASC")
    suspend fun allPins(): List<ChannelSourcePinEntity>

    @Insert
    suspend fun insertPin(pin: ChannelSourcePinEntity): Long

    @Update
    suspend fun updatePin(pin: ChannelSourcePinEntity)

    @Query("DELETE FROM channel_source_pins WHERE id = :id")
    suspend fun deletePin(id: Long)

    @Query("DELETE FROM channel_source_pins WHERE sourceRowId = :sourceRowId")
    suspend fun deletePinsForSourceRow(sourceRowId: Long)

    @Query("DELETE FROM channel_source_pins WHERE sourceRowId IN (:sourceRowIds)")
    suspend fun deletePinsForSourceRows(sourceRowIds: List<Long>)

    @Query("DELETE FROM channel_source_pins WHERE sourceId = :sourceId")
    suspend fun deletePinsForSource(sourceId: Long)

    @Query(
        "DELETE FROM channel_source_pins WHERE sourceRowId IN " +
            "(SELECT id FROM channel_sources WHERE sourceId = :sourceId)",
    )
    suspend fun deletePinsForSourcesOf(sourceId: Long)

    /**
     * Source deletion coordinator cleanup: row-keyed pins whose source row no longer exists are
     * removed. Identity-keyed SPLIT records with no rowId (or already cleaned) stay for re-resolve.
     */
    @Query(
        "DELETE FROM channel_source_pins WHERE sourceRowId IS NOT NULL " +
            "AND NOT EXISTS (SELECT 1 FROM channel_sources s WHERE s.id = channel_source_pins.sourceRowId)",
    )
    suspend fun deleteOrphanPins()

    // --- aliases ---
    @Query("SELECT * FROM channel_aliases WHERE channelId = :channelId ORDER BY id ASC")
    suspend fun aliasesFor(channelId: Long): List<ChannelAliasEntity>

    @Query("SELECT * FROM channel_aliases ORDER BY id ASC")
    suspend fun allAliases(): List<ChannelAliasEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAlias(alias: ChannelAliasEntity): Long

    @Query("DELETE FROM channel_aliases WHERE id = :id")
    suspend fun deleteAlias(id: Long)

    // --- categories ---
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertCategories(rows: List<ChannelCategoryEntity>)

    @Query("DELETE FROM channel_categories WHERE channelId = :channelId")
    suspend fun clearCategories(channelId: Long)

    @Query("SELECT DISTINCT categoryId FROM channel_sources WHERE channelId = :channelId AND categoryId IS NOT NULL")
    suspend fun categoryIdsForChannel(channelId: Long): List<Long>

    // --- remembered source state ---
    @Query("SELECT * FROM channel_source_state WHERE channelId = :channelId")
    suspend fun stateForChannel(channelId: Long): ChannelSourceStateEntity?

    @Query("SELECT * FROM channel_source_state ORDER BY channelId ASC")
    suspend fun allStates(): List<ChannelSourceStateEntity>

    @Query("SELECT * FROM channel_source_state WHERE channelId IN (:channelIds)")
    suspend fun statesForChannels(channelIds: List<Long>): List<ChannelSourceStateEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertState(state: ChannelSourceStateEntity)

    // --- Logical-channel merge: move/dedupe user data from a merged-away channel onto the target (v60 Phase 1.2) ---
    // Study rules: favorites keep one row; history keeps latest watchedAt; progress keeps the newest
    // updatedAt row; order/membership keep the MIN position; recordings/rules/reminders dedupe on their
    // unique logical keys (keeping a recording with a file over one without, and enabled rule over off).

    @Query(
        "INSERT OR IGNORE INTO favorites (profileId, mediaType, itemId, addedAt) " +
            "SELECT profileId, mediaType, :toChannelId, addedAt FROM favorites WHERE mediaType = 'LIVE' AND itemId = :fromChannelId",
    )
    suspend fun copyFavoritesForMerge(fromChannelId: Long, toChannelId: Long)

    @Query("DELETE FROM favorites WHERE mediaType = 'LIVE' AND itemId = :fromChannelId")
    suspend fun deleteFavoritesForMerge(fromChannelId: Long)

    @Query(
        "INSERT INTO watch_history (profileId, mediaType, itemId, watchedAt) " +
            "SELECT profileId, mediaType, :toChannelId, watchedAt FROM watch_history WHERE mediaType = 'LIVE' AND itemId = :fromChannelId " +
            "ON CONFLICT(profileId, mediaType, itemId) DO UPDATE SET watchedAt = MAX(watch_history.watchedAt, excluded.watchedAt)",
    )
    suspend fun mergeHistoryForMerge(fromChannelId: Long, toChannelId: Long)

    @Query("DELETE FROM watch_history WHERE mediaType = 'LIVE' AND itemId = :fromChannelId")
    suspend fun deleteHistoryForMerge(fromChannelId: Long)

    @Query(
        "INSERT INTO playback_progress (profileId, mediaType, itemId, positionMs, durationMs, updatedAt) " +
            "SELECT profileId, mediaType, :toChannelId, positionMs, durationMs, updatedAt FROM playback_progress WHERE mediaType = 'LIVE' AND itemId = :fromChannelId " +
            "ON CONFLICT(profileId, mediaType, itemId) DO UPDATE SET " +
            "positionMs = CASE WHEN excluded.updatedAt >= playback_progress.updatedAt THEN excluded.positionMs ELSE playback_progress.positionMs END, " +
            "durationMs = CASE WHEN excluded.updatedAt >= playback_progress.updatedAt THEN excluded.durationMs ELSE playback_progress.durationMs END, " +
            "updatedAt = MAX(playback_progress.updatedAt, excluded.updatedAt)",
    )
    suspend fun mergeProgressForMerge(fromChannelId: Long, toChannelId: Long)

    @Query("DELETE FROM playback_progress WHERE mediaType = 'LIVE' AND itemId = :fromChannelId")
    suspend fun deleteProgressForMerge(fromChannelId: Long)

    @Query(
        "INSERT INTO content_order (profileId, mediaType, contextKey, itemId, position) " +
            "SELECT profileId, mediaType, contextKey, :toChannelId, position FROM content_order WHERE mediaType = 'LIVE' AND itemId = :fromChannelId " +
            "ON CONFLICT(profileId, mediaType, contextKey, itemId) DO UPDATE SET position = MIN(content_order.position, excluded.position)",
    )
    suspend fun mergeContentOrderForMerge(fromChannelId: Long, toChannelId: Long)

    @Query("DELETE FROM content_order WHERE mediaType = 'LIVE' AND itemId = :fromChannelId")
    suspend fun deleteContentOrderForMerge(fromChannelId: Long)

    @Query(
        "INSERT INTO custom_category_members (profileId, mediaType, contextKey, itemId, position) " +
            "SELECT profileId, mediaType, contextKey, :toChannelId, position FROM custom_category_members WHERE mediaType = 'LIVE' AND itemId = :fromChannelId " +
            "ON CONFLICT(profileId, mediaType, contextKey, itemId) DO UPDATE SET position = MIN(custom_category_members.position, excluded.position)",
    )
    suspend fun mergeCustomMembersForMerge(fromChannelId: Long, toChannelId: Long)

    @Query("DELETE FROM custom_category_members WHERE mediaType = 'LIVE' AND itemId = :fromChannelId")
    suspend fun deleteCustomMembersForMerge(fromChannelId: Long)

    @Query(
        "DELETE FROM recordings WHERE channelId = :toChannelId AND filePath IS NULL AND EXISTS (" +
            "SELECT 1 FROM recordings f WHERE f.channelId = :fromChannelId AND f.profileId = recordings.profileId " +
            "AND f.programmeStartMs = recordings.programmeStartMs AND f.filePath IS NOT NULL)",
    )
    suspend fun discardFilelessRecordingDuplicatesForMerge(fromChannelId: Long, toChannelId: Long)

    @Query(
        "DELETE FROM recordings WHERE channelId = :fromChannelId AND EXISTS (" +
            "SELECT 1 FROM recordings t WHERE t.channelId = :toChannelId AND t.profileId = recordings.profileId " +
            "AND t.programmeStartMs = recordings.programmeStartMs)",
    )
    suspend fun deleteRecordingDuplicatesForMerge(fromChannelId: Long, toChannelId: Long)

    @Query("UPDATE recordings SET channelId = :toChannelId WHERE channelId = :fromChannelId")
    suspend fun moveRecordingsForMerge(fromChannelId: Long, toChannelId: Long)

    @Query(
        "UPDATE recording_rules SET enabled = MAX(enabled, (" +
            "SELECT MAX(f.enabled) FROM recording_rules f WHERE f.profileId = recording_rules.profileId " +
            "AND f.channelId = :fromChannelId AND f.titleKey = recording_rules.titleKey)) " +
            "WHERE channelId = :toChannelId AND EXISTS (" +
            "SELECT 1 FROM recording_rules f WHERE f.profileId = recording_rules.profileId " +
            "AND f.channelId = :fromChannelId AND f.titleKey = recording_rules.titleKey)",
    )
    suspend fun enableRuleDuplicatesForMerge(fromChannelId: Long, toChannelId: Long)

    @Query(
        "DELETE FROM recording_rules WHERE channelId = :fromChannelId AND EXISTS (" +
            "SELECT 1 FROM recording_rules t WHERE t.profileId = recording_rules.profileId " +
            "AND t.channelId = :toChannelId AND t.titleKey = recording_rules.titleKey)",
    )
    suspend fun deleteRuleDuplicatesForMerge(fromChannelId: Long, toChannelId: Long)

    @Query("UPDATE recording_rules SET channelId = :toChannelId WHERE channelId = :fromChannelId")
    suspend fun moveRulesForMerge(fromChannelId: Long, toChannelId: Long)

    @Query(
        "DELETE FROM programme_reminders WHERE channelId = :fromChannelId AND EXISTS (" +
            "SELECT 1 FROM programme_reminders t WHERE t.profileId = programme_reminders.profileId " +
            "AND t.channelId = :toChannelId AND t.startMs = programme_reminders.startMs)",
    )
    suspend fun deleteReminderDuplicatesForMerge(fromChannelId: Long, toChannelId: Long)

    @Query("UPDATE programme_reminders SET channelId = :toChannelId WHERE channelId = :fromChannelId")
    suspend fun moveRemindersForMerge(fromChannelId: Long, toChannelId: Long)

    @Transaction
    suspend fun mergeLiveUserData(fromChannelId: Long, toChannelId: Long) {
        if (fromChannelId == toChannelId) return
        copyFavoritesForMerge(fromChannelId, toChannelId)
        deleteFavoritesForMerge(fromChannelId)
        mergeHistoryForMerge(fromChannelId, toChannelId)
        deleteHistoryForMerge(fromChannelId)
        mergeProgressForMerge(fromChannelId, toChannelId)
        deleteProgressForMerge(fromChannelId)
        mergeContentOrderForMerge(fromChannelId, toChannelId)
        deleteContentOrderForMerge(fromChannelId)
        mergeCustomMembersForMerge(fromChannelId, toChannelId)
        deleteCustomMembersForMerge(fromChannelId)
        discardFilelessRecordingDuplicatesForMerge(fromChannelId, toChannelId)
        deleteRecordingDuplicatesForMerge(fromChannelId, toChannelId)
        moveRecordingsForMerge(fromChannelId, toChannelId)
        enableRuleDuplicatesForMerge(fromChannelId, toChannelId)
        deleteRuleDuplicatesForMerge(fromChannelId, toChannelId)
        moveRulesForMerge(fromChannelId, toChannelId)
        deleteReminderDuplicatesForMerge(fromChannelId, toChannelId)
        moveRemindersForMerge(fromChannelId, toChannelId)
    }
}
