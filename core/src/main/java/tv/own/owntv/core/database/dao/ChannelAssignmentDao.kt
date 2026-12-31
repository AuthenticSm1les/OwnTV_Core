package tv.own.owntv.core.database.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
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

    @Query("SELECT * FROM channel_sources WHERE channelId IS NULL ORDER BY id ASC")
    suspend fun pendingSources(): List<ChannelSourceEntity>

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

    // --- aliases ---
    @Query("SELECT * FROM channel_aliases WHERE channelId = :channelId ORDER BY id ASC")
    suspend fun aliasesFor(channelId: Long): List<ChannelAliasEntity>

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

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertState(state: ChannelSourceStateEntity)
}
