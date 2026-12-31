package tv.own.owntv.core.database.dao

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import tv.own.owntv.core.database.entity.ChannelCategoryEntity
import tv.own.owntv.core.database.entity.LogicalChannelEntity

/** A logical channel with its source count — the UI list/source badge row (Phase 1.4 read model). */
data class LogicalChannelWithSourceCount(
    @Embedded val channel: LogicalChannelEntity,
    val sourceCount: Int,
)

/** A logical channel plus when it was last watched — Home's recent/continue rows. */
data class LogicalChannelWithWatchedAt(
    @Embedded val channel: LogicalChannelEntity,
    val watchedAt: Long,
)

/** A logical item's manual position in one list (`content_order`, logical ids). */
data class ItemPosition(val itemId: Long, val position: Int)

/** A logical channel plus one category name, for global-search result subtitles. */
data class LogicalChannelSearchResult(
    @Embedded val channel: LogicalChannelEntity,
    val categoryName: String?,
)

/**
 * The user-facing logical channel read/write surface (v60 full split).
 *
 * Every list, count, guide read, direct-tune lookup and search here is keyed on `channels.id`, never
 * on a source row. Active-playlist filtering is an EXISTS over `channel_sources` (a channel belongs
 * to the playlists that hold at least one enabled source) — no duplicate rows per source.
 * Favorites/history/content-order/custom-category rows reference the same logical id.
 */
@Dao
interface LogicalChannelDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(channels: List<LogicalChannelEntity>): List<Long>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(channels: List<LogicalChannelEntity>): List<Long>

    @Update
    suspend fun updateAll(channels: List<LogicalChannelEntity>)

    @Query("SELECT * FROM channels WHERE id = :id")
    suspend fun getById(id: Long): LogicalChannelEntity?

    @Query("SELECT * FROM channels WHERE identityKey = :key LIMIT 1")
    suspend fun findByIdentityKey(key: String): LogicalChannelEntity?

    @Query("SELECT * FROM channels WHERE identityBase = :base ORDER BY id ASC")
    suspend fun findByBase(base: String): List<LogicalChannelEntity>

    @Query("SELECT * FROM channels WHERE id IN (:ids)")
    suspend fun findByIds(ids: List<Long>): List<LogicalChannelEntity>

    @Query("SELECT * FROM channels WHERE identityKey IN (:keys)")
    suspend fun findByKeys(keys: List<String>): List<LogicalChannelEntity>

    @Query("SELECT channelId, categoryId FROM channel_categories WHERE channelId IN (:channelIds)")
    suspend fun categoryLinks(channelIds: List<Long>): List<ChannelCategoryEntity>

    @Query("SELECT DISTINCT categoryId FROM channel_categories WHERE channelId = :channelId")
    suspend fun categoryIds(channelId: Long): List<Long>

    @Query("SELECT itemId, position FROM content_order WHERE profileId = :profileId AND mediaType = 'LIVE' AND contextKey = :contextKey")
    suspend fun contentOrderPositions(profileId: Long, contextKey: String): List<ItemPosition>

    /** Logical custom-category insertion positions (fallback ordering when content_order has no row). */
    @Query("SELECT itemId, position FROM custom_category_members WHERE profileId = :profileId AND mediaType = 'LIVE' AND contextKey = :contextKey")
    suspend fun customCategoryMemberPositions(profileId: Long, contextKey: String): List<ItemPosition>

    /** Logical custom-category membership: direct members plus channels in the linked provider folders. */
    /** Logical custom-category count: direct members + channels in linked provider folders. */
    @Query(
        "SELECT COUNT(DISTINCT c.id) FROM channels c WHERE " +
            "EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = c.id AND s.sourceId IN (:sourceIds) AND s.enabled = 1) " +
            "AND (EXISTS (SELECT 1 FROM custom_category_members m WHERE m.profileId = :profileId AND m.mediaType = 'LIVE' AND m.contextKey = :contextKey AND m.itemId = c.id) " +
            "OR EXISTS (SELECT 1 FROM channel_categories cc WHERE cc.channelId = c.id AND cc.categoryId IN (:linkedCategoryIds)))",
    )
    fun observeCustomCategoryCount(
        profileId: Long,
        contextKey: String,
        sourceIds: List<Long>,
        linkedCategoryIds: List<Long>,
    ): Flow<Int>

    /** Direct logical LIVE member ids of a custom category (for member-key/Move operations). */
    @Query(
        "SELECT DISTINCT m.itemId FROM custom_category_members m INNER JOIN channels c ON c.id = m.itemId " +
            "WHERE m.profileId = :profileId AND m.mediaType = 'LIVE' AND m.contextKey = :contextKey",
    )
    suspend fun customCategoryMemberIds(profileId: Long, contextKey: String): List<Long>

    /** Stable logical member keys for a custom category (LIVE uses ch:<identityKey>; VOD keeps legacy keys). */
    @Query(
        "SELECT 'ch:' || c.identityKey FROM custom_category_members m INNER JOIN channels c ON c.id = m.itemId " +
            "WHERE m.profileId = :profileId AND m.mediaType = 'LIVE' AND m.contextKey = :contextKey " +
            "UNION ALL " +
            "SELECT CAST(mv.sourceId AS TEXT) || ':' || COALESCE(mv.remoteId, mv.name) " +
            "FROM custom_category_members m INNER JOIN movies mv ON m.mediaType = 'MOVIE' AND m.itemId = mv.id " +
            "WHERE m.profileId = :profileId AND m.mediaType = 'MOVIE' AND m.contextKey = :contextKey " +
            "UNION ALL " +
            "SELECT CAST(s.sourceId AS TEXT) || ':' || COALESCE(s.remoteId, s.name) " +
            "FROM custom_category_members m INNER JOIN series s ON m.mediaType = 'SERIES' AND m.itemId = s.id " +
            "WHERE m.profileId = :profileId AND m.mediaType = 'SERIES' AND m.contextKey = :contextKey",
    )
    suspend fun customCategoryMemberKeys(profileId: Long, contextKey: String): List<String>

    /** Member keys including LEGACY/source aliases and channel aliases (logical ch:, v:source:remote, source:remote, alias, VOD legacy). */
    @Query(
        "SELECT 'ch:' || c.identityKey FROM custom_category_members m INNER JOIN channels c ON c.id = m.itemId " +
            "WHERE m.profileId = :profileId AND m.mediaType = 'LIVE' AND m.contextKey = :contextKey " +
            "UNION ALL " +
            "SELECT 'v:' || cs.sourceId || ':' || COALESCE(cs.remoteId, cs.name) FROM custom_category_members m " +
            "INNER JOIN channel_sources cs ON cs.channelId = m.itemId " +
            "WHERE m.profileId = :profileId AND m.mediaType = 'LIVE' AND m.contextKey = :contextKey " +
            "UNION ALL " +
            "SELECT CAST(cs.sourceId AS TEXT) || ':' || COALESCE(cs.remoteId, cs.name) FROM custom_category_members m " +
            "INNER JOIN channel_sources cs ON cs.channelId = m.itemId " +
            "WHERE m.profileId = :profileId AND m.mediaType = 'LIVE' AND m.contextKey = :contextKey " +
            "UNION ALL " +
            "SELECT ca.alias FROM custom_category_members m INNER JOIN channel_aliases ca ON ca.channelId = m.itemId " +
            "WHERE m.profileId = :profileId AND m.mediaType = 'LIVE' AND m.contextKey = :contextKey " +
            "UNION ALL " +
            "SELECT CAST(mv.sourceId AS TEXT) || ':' || COALESCE(mv.remoteId, mv.name) " +
            "FROM custom_category_members m INNER JOIN movies mv ON m.mediaType = 'MOVIE' AND m.itemId = mv.id " +
            "WHERE m.profileId = :profileId AND m.mediaType = 'MOVIE' AND m.contextKey = :contextKey " +
            "UNION ALL " +
            "SELECT CAST(s.sourceId AS TEXT) || ':' || COALESCE(s.remoteId, s.name) " +
            "FROM custom_category_members m INNER JOIN series s ON m.mediaType = 'SERIES' AND m.itemId = s.id " +
            "WHERE m.profileId = :profileId AND m.mediaType = 'SERIES' AND m.contextKey = :contextKey",
    )
    suspend fun customCategoryMemberKeysWithAliases(profileId: Long, contextKey: String): List<String>

    /** Logical distinct count for one playlist source (one logical channel even with multiple source rows). */
    @Query(
        "SELECT COUNT(DISTINCT c.id) FROM channels c WHERE " +
            "EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = c.id AND s.sourceId = :sourceId AND s.enabled = 1)",
    )
    suspend fun countChannelsForSource(sourceId: Long): Int

    @Query("SELECT * FROM channels WHERE nameKey = :nameKey LIMIT 1")
    suspend fun findByNameKey(nameKey: String): LogicalChannelEntity?

    @Query(
        "SELECT DISTINCT c.* FROM channels c WHERE " +
            "EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = c.id AND s.sourceId IN (:sourceIds) AND s.enabled = 1) " +
            "AND (EXISTS (SELECT 1 FROM custom_category_members m WHERE m.profileId = :profileId AND m.mediaType = 'LIVE' AND m.contextKey = :contextKey AND m.itemId = c.id) " +
            "OR EXISTS (SELECT 1 FROM channel_categories cc WHERE cc.channelId = c.id AND cc.categoryId IN (:linkedCategoryIds)))",
    )
    suspend fun customCategoryChannels(
        profileId: Long,
        contextKey: String,
        sourceIds: List<Long>,
        linkedCategoryIds: List<Long>,
    ): List<LogicalChannelEntity>

    @Query(
        "SELECT DISTINCT c.* FROM channels c WHERE " +
            "EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = c.id AND s.sourceId IN (:sourceIds) AND s.enabled = 1) " +
            "AND (EXISTS (SELECT 1 FROM custom_category_members m WHERE m.profileId = :profileId AND m.mediaType = 'LIVE' AND m.contextKey = :contextKey AND m.itemId = c.id) " +
            "OR EXISTS (SELECT 1 FROM channel_categories cc WHERE cc.channelId = c.id AND cc.categoryId IN (:linkedCategoryIds))) " +
            "AND (c.id IN (SELECT rowid FROM channels_fts WHERE channels_fts MATCH :query) " +
            "  OR c.nameKey LIKE '%' || :key || '%' " +
            "  OR EXISTS (SELECT 1 FROM channel_aliases a WHERE a.channelId = c.id AND a.alias LIKE '%' || :key || '%')) " +
            "ORDER BY c.nameKey ASC, c.name ASC",
    )
    suspend fun searchCustomCategoryChannels(
        profileId: Long,
        contextKey: String,
        sourceIds: List<Long>,
        linkedCategoryIds: List<Long>,
        query: String,
        key: String,
    ): List<LogicalChannelEntity>

    @Query("SELECT COUNT(*) FROM channels")
    fun observeTotalCount(): Flow<Int>

    @Query("SELECT * FROM channels ORDER BY id ASC")
    suspend fun allChannels(): List<LogicalChannelEntity>

    // --- Browsing (logical rows; playlist filter via EXISTS over active sources) ---
    @Query(
        "SELECT c.* FROM channels c " +
            "WHERE EXISTS (SELECT 1 FROM channel_categories cc WHERE cc.channelId = c.id AND cc.categoryId = :categoryId) " +
            "ORDER BY c.sortOrder ASC, c.name ASC",
    )
    fun pagingByCategory(categoryId: Long): PagingSource<Int, LogicalChannelEntity>

    @Query(
        "SELECT c.* FROM channels c " +
            "WHERE EXISTS (SELECT 1 FROM channel_categories cc WHERE cc.channelId = c.id AND cc.categoryId = :categoryId) " +
            "ORDER BY c.nameKey ASC, c.name ASC",
    )
    fun pagingByCategoryAlpha(categoryId: Long): PagingSource<Int, LogicalChannelEntity>

    @Query(
        "SELECT c.* FROM channels c " +
            "WHERE EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = c.id AND s.sourceId IN (:sourceIds) AND s.enabled = 1) " +
            "ORDER BY c.nameKey ASC, c.name ASC",
    )
    fun pagingAllAlpha(sourceIds: List<Long>): PagingSource<Int, LogicalChannelEntity>

    @Query(
        "SELECT c.* FROM channels c " +
            "WHERE EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = c.id AND s.sourceId IN (:sourceIds) AND s.enabled = 1) " +
            "ORDER BY c.sortOrder ASC, c.name ASC",
    )
    fun pagingAllBySort(sourceIds: List<Long>): PagingSource<Int, LogicalChannelEntity>

    @Query(
        "SELECT c.* FROM channels c " +
            "WHERE (c.catchup = 1 OR EXISTS (SELECT 1 FROM channel_sources a WHERE a.channelId = c.id AND a.enabled = 1 AND a.catchup = 1)) " +
            "AND EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = c.id AND s.sourceId IN (:sourceIds) AND s.enabled = 1) " +
            "ORDER BY c.nameKey ASC, c.name ASC",
    )
    fun pagingCatchup(sourceIds: List<Long>): PagingSource<Int, LogicalChannelEntity>

    @Query(
        "SELECT c.* FROM channels c INNER JOIN favorites f ON f.itemId = c.id AND f.mediaType = 'LIVE' " +
            "WHERE f.profileId = :profileId AND EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = c.id AND s.sourceId IN (:sourceIds) AND s.enabled = 1) " +
            "ORDER BY f.addedAt DESC",
    )
    fun pagingFavorites(profileId: Long, sourceIds: List<Long>): PagingSource<Int, LogicalChannelEntity>

    @Query(
        "SELECT c.* FROM channels c INNER JOIN watch_history h ON h.itemId = c.id AND h.mediaType = 'LIVE' " +
            "WHERE h.profileId = :profileId AND EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = c.id AND s.sourceId IN (:sourceIds) AND s.enabled = 1) " +
            "ORDER BY h.watchedAt DESC",
    )
    fun pagingHistory(profileId: Long, sourceIds: List<Long>): PagingSource<Int, LogicalChannelEntity>

    @Query(
        "SELECT c.* FROM channels c INNER JOIN favorites f ON f.itemId = c.id AND f.mediaType = 'LIVE' " +
            "WHERE f.profileId = :profileId ORDER BY c.nameKey ASC, c.id ASC",
    )
    fun favoritesAlpha(profileId: Long): Flow<List<LogicalChannelEntity>>

    @Query(
        "SELECT c.*, h.watchedAt FROM channels c INNER JOIN watch_history h ON h.itemId = c.id AND h.mediaType = 'LIVE' " +
            "WHERE h.profileId = :profileId ORDER BY h.watchedAt DESC LIMIT :limit",
    )
    fun recentlyWatchedWithTimestamp(profileId: Long, limit: Int): Flow<List<LogicalChannelWithWatchedAt>>

    // --- Counts (one row per logical channel, never per source) ---
    @Query(
        "SELECT COUNT(*) FROM channels c " +
            "WHERE EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = c.id AND s.sourceId IN (:sourceIds) AND s.enabled = 1)",
    )
    fun countAll(sourceIds: List<Long>): Flow<Int>

    /** [countAll] without channels filed under [excluded] categories (locked categories). */
    @Query(
        "SELECT COUNT(*) FROM channels c " +
            "WHERE EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = c.id AND s.sourceId IN (:sourceIds) AND s.enabled = 1) " +
            "AND NOT EXISTS (SELECT 1 FROM channel_categories cc WHERE cc.channelId = c.id AND cc.categoryId IN (:excluded))",
    )
    fun countAllExcluding(sourceIds: List<Long>, excluded: List<Long>): Flow<Int>

    @Query("SELECT COUNT(*) FROM channels c WHERE EXISTS (SELECT 1 FROM channel_categories cc WHERE cc.channelId = c.id AND cc.categoryId = :categoryId)")
    fun countByCategory(categoryId: Long): Flow<Int>

    /** Category counts for the rail badges: each channel counts once per category it belongs to. */
    @Query(
        "SELECT cc.categoryId AS categoryId, COUNT(DISTINCT cc.channelId) AS itemCount FROM channel_categories cc " +
            "WHERE EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = cc.channelId AND s.sourceId IN (:sourceIds) AND s.enabled = 1) " +
            "GROUP BY cc.categoryId",
    )
    fun observeCountsByCategory(sourceIds: List<Long>): Flow<List<CategoryItemCount>>

    @Query(
        "SELECT COUNT(*) FROM favorites f INNER JOIN channels c ON c.id = f.itemId " +
            "WHERE f.profileId = :profileId AND f.mediaType = 'LIVE' " +
            "AND EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = c.id AND s.sourceId IN (:sourceIds) AND s.enabled = 1)",
    )
    fun countFavorites(profileId: Long, sourceIds: List<Long>): Flow<Int>

    @Query(
        "SELECT COUNT(*) FROM favorites f INNER JOIN channels c ON c.id = f.itemId " +
            "WHERE f.profileId = :profileId AND f.mediaType = 'LIVE' " +
            "AND EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = c.id AND s.sourceId IN (:sourceIds) AND s.enabled = 1) " +
            "AND NOT EXISTS (SELECT 1 FROM channel_categories cc WHERE cc.channelId = c.id AND cc.categoryId IN (:excluded))",
    )
    fun countFavoritesExcluding(profileId: Long, sourceIds: List<Long>, excluded: List<Long>): Flow<Int>

    @Query(
        "SELECT COUNT(*) FROM watch_history h INNER JOIN channels c ON c.id = h.itemId " +
            "WHERE h.profileId = :profileId AND h.mediaType = 'LIVE' " +
            "AND EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = c.id AND s.sourceId IN (:sourceIds) AND s.enabled = 1)",
    )
    fun countHistory(profileId: Long, sourceIds: List<Long>): Flow<Int>

    @Query(
        "SELECT COUNT(*) FROM watch_history h INNER JOIN channels c ON c.id = h.itemId " +
            "WHERE h.profileId = :profileId AND h.mediaType = 'LIVE' " +
            "AND EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = c.id AND s.sourceId IN (:sourceIds) AND s.enabled = 1) " +
            "AND NOT EXISTS (SELECT 1 FROM channel_categories cc WHERE cc.channelId = c.id AND cc.categoryId IN (:excluded))",
    )
    fun countHistoryExcluding(profileId: Long, sourceIds: List<Long>, excluded: List<Long>): Flow<Int>

    @Query(
        "SELECT COUNT(*) FROM channels c " +
            "WHERE (c.catchup = 1 OR EXISTS (SELECT 1 FROM channel_sources a WHERE a.channelId = c.id AND a.enabled = 1 AND a.catchup = 1)) " +
            "AND EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = c.id AND s.sourceId IN (:sourceIds) AND s.enabled = 1)",
    )
    fun observeCatchupCount(sourceIds: List<Long>): Flow<Int>

    @Query(
        "SELECT COUNT(*) FROM channels c " +
            "WHERE (c.catchup = 1 OR EXISTS (SELECT 1 FROM channel_sources a WHERE a.channelId = c.id AND a.enabled = 1 AND a.catchup = 1)) " +
            "AND EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = c.id AND s.sourceId IN (:sourceIds) AND s.enabled = 1) " +
            "AND NOT EXISTS (SELECT 1 FROM channel_categories cc WHERE cc.channelId = c.id AND cc.categoryId IN (:excluded))",
    )
    fun observeCatchupCountExcluding(sourceIds: List<Long>, excluded: List<Long>): Flow<Int>

    // --- Guide reads ---
    @Query(
        "SELECT * FROM channels c WHERE c.epgChannelId IS NOT NULL AND c.epgChannelId != '' " +
            "AND EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = c.id AND s.sourceId IN (:sourceIds)) " +
            "ORDER BY c.number ASC, c.name ASC LIMIT :limit",
    )
    suspend fun channelsForGuide(sourceIds: List<Long>, limit: Int): List<LogicalChannelEntity>

    @Query(
        "SELECT DISTINCT c.* FROM channels c " +
            "JOIN channel_categories cc ON cc.channelId = c.id " +
            "JOIN channel_sources s ON s.channelId = c.id AND s.categoryId = cc.categoryId " +
            "WHERE c.epgChannelId IS NOT NULL AND c.epgChannelId != '' AND s.sourceId IN (:sourceIds) " +
            "AND (:key = '' OR c.nameKey LIKE '%' || :key || '%') " +
            "ORDER BY c.number ASC, c.name ASC LIMIT :limit",
    )
    suspend fun channelsWithGuide(sourceIds: List<Long>, key: String, limit: Int): List<LogicalChannelEntity>

    @Query(
        "SELECT * FROM channels c WHERE " +
            "EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = c.id AND s.sourceId IN (:sourceIds)) " +
            "AND (:key = '' OR c.nameKey LIKE '%' || :key || '%') ORDER BY c.number ASC, c.name ASC LIMIT :limit",
    )
    suspend fun channelsForGuideAll(sourceIds: List<Long>, key: String, limit: Int): List<LogicalChannelEntity>

    @Query("SELECT DISTINCT LOWER(TRIM(epgChannelId)) FROM channels WHERE epgChannelId IS NOT NULL AND epgChannelId != ''")
    suspend fun allEpgChannelIds(): List<String>

    @Query("SELECT * FROM channels WHERE catchup = 1 AND epgChannelId IS NOT NULL AND epgChannelId != ''")
    suspend fun allCatchupChannels(): List<LogicalChannelEntity>

    @Query("SELECT * FROM channels WHERE epgChannelId IS NOT NULL AND epgChannelId != '' AND TRIM(epgChannelId) != ''")
    suspend fun allWithEpg(): List<LogicalChannelEntity>

    // --- Lookup / direct tune ---
    @Query(
        "SELECT * FROM channels c WHERE c.number = :number " +
            "AND EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = c.id AND s.sourceId IN (:sourceIds) AND s.enabled = 1) " +
            "ORDER BY c.sortOrder ASC, c.name ASC, c.id ASC",
    )
    suspend fun findByNumberUnordered(sourceIds: List<Long>, number: Int): List<LogicalChannelEntity>

    suspend fun findByNumber(sourceIds: List<Long>, number: Int): List<LogicalChannelEntity> =
        findByNumberUnordered(sourceIds, number)

    @Query(
        "SELECT c.* FROM channels c WHERE " +
            "EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = c.id AND s.sourceId IN (:sourceIds) AND " +
            "  (LOWER(TRIM(s.epgChannelId)) IN (:epgKeys) OR LOWER(TRIM(c.epgChannelId)) IN (:epgKeys)))",
    )
    suspend fun byEpgKeys(sourceIds: List<Long>, epgKeys: List<String>): List<LogicalChannelEntity>

    @Query(
        "SELECT DISTINCT s.sourceId FROM channel_sources s WHERE s.channelId = :channelId AND s.enabled = 1",
    )
    suspend fun sourceIdsForChannel(channelId: Long): List<Long>

    @Query(
        "SELECT DISTINCT c.id FROM channels c " +
            "WHERE EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = c.id AND s.sourceId = :sourceId)",
    )
    suspend fun channelIdsForSource(sourceId: Long): List<Long>

    @Query(
        "SELECT c.*, (SELECT COUNT(*) FROM channel_sources s WHERE s.channelId = c.id AND s.enabled = 1) AS sourceCount " +
            "FROM channels c WHERE c.id IN (:ids)",
    )
    suspend fun withSourceCounts(ids: List<Long>): List<LogicalChannelWithSourceCount>

    // --- Search: FTS on logical channels (name/originalName) union alias matches ---
    @Query(
        "SELECT c.* FROM channels c WHERE " +
            "EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = c.id AND s.sourceId IN (:sourceIds) AND s.enabled = 1) " +
            "AND (c.id IN (SELECT rowid FROM channels_fts WHERE channels_fts MATCH :query) " +
            "  OR c.nameKey LIKE '%' || :key || '%' " +
            "  OR EXISTS (SELECT 1 FROM channel_aliases a WHERE a.channelId = c.id AND a.alias LIKE '%' || :key || '%')) " +
            "ORDER BY c.nameKey ASC, c.name ASC",
    )
    fun search(query: String, key: String, sourceIds: List<Long>): PagingSource<Int, LogicalChannelEntity>

    @Query(
        "SELECT c.* FROM channels c WHERE " +
            "EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = c.id AND s.sourceId IN (:sourceIds) AND s.enabled = 1) " +
            "AND (c.id IN (SELECT rowid FROM channels_fts WHERE channels_fts MATCH :query) " +
            "  OR c.nameKey LIKE '%' || :key || '%' " +
            "  OR EXISTS (SELECT 1 FROM channel_aliases a WHERE a.channelId = c.id AND a.alias LIKE '%' || :key || '%')) " +
            "ORDER BY c.nameKey ASC, c.name ASC LIMIT :limit",
    )
    suspend fun searchList(query: String, key: String, sourceIds: List<Long>, limit: Int): List<LogicalChannelEntity>

    @Query(
        "SELECT c.*, (SELECT cat.name FROM channel_categories cc JOIN categories cat ON cat.id = cc.categoryId " +
            "WHERE cc.channelId = c.id ORDER BY cat.sortOrder ASC, cat.id ASC LIMIT 1) AS categoryName " +
            "FROM channels c WHERE " +
            "EXISTS (SELECT 1 FROM channel_sources s WHERE s.channelId = c.id AND s.sourceId IN (:sourceIds) AND s.enabled = 1) " +
            "AND (c.id IN (SELECT rowid FROM channels_fts WHERE channels_fts MATCH :query) " +
            "  OR c.nameKey LIKE '%' || :key || '%' " +
            "  OR EXISTS (SELECT 1 FROM channel_aliases a WHERE a.channelId = c.id AND a.alias LIKE '%' || :key || '%')) " +
            "ORDER BY c.nameKey ASC, c.name ASC LIMIT :limit",
    )
    suspend fun searchListDetailed(query: String, key: String, sourceIds: List<Long>, limit: Int): List<LogicalChannelSearchResult>
}
