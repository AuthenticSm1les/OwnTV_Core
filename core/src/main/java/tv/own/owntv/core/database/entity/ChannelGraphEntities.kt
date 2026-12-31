package tv.own.owntv.core.database.entity

import androidx.compose.runtime.Immutable
import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Logical channel ↔ provider category membership (v60).
 *
 * Provider `categories` stay source-owned (stable ids referenced by backups/DataStore). A logical
 * channel shows the union of its active sources' categories, materialized here by the assigner's
 * category materializer; custom categories point at logical channel ids through
 * `custom_category_members` as before. Deleting a category removes its links.
 */
@Entity(
    tableName = "channel_categories",
    primaryKeys = ["channelId", "categoryId"],
    foreignKeys = [
        ForeignKey(entity = LogicalChannelEntity::class, parentColumns = ["id"], childColumns = ["channelId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = CategoryEntity::class, parentColumns = ["id"], childColumns = ["categoryId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index("categoryId")],
)
@Immutable
data class ChannelCategoryEntity(
    val channelId: Long,
    val categoryId: Long,
)

/**
 * Alternate/normalized names remembered for identity matching (v60).
 *
 * [alias] is either the canonical name alias from `ChannelIdentity.aliasKey` (`n:<normalized
 * tokens>`) or a trimmed raw provider name; [sourceId] records which playlist introduced it (null
 * for user-added aliases). On provider rename the old and new names both stay here so the channel
 * is found again on the next sync.
 */
@Entity(
    tableName = "channel_aliases",
    foreignKeys = [
        ForeignKey(entity = LogicalChannelEntity::class, parentColumns = ["id"], childColumns = ["channelId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [
        Index("channelId"),
        // SQLite treats NULLs as distinct in a unique index; the assigner/store dedupes user aliases
        // (sourceId = null) explicitly. The study's `IFNULL(source_id,-1)` expression index is not
        // expressible in Room's @Index.
        Index(value = ["alias", "sourceId"], unique = true),
    ],
)
@Immutable
data class ChannelAliasEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val channelId: Long,
    val alias: String,
    val sourceId: Long? = null,
    @ColumnInfo(defaultValue = "0") val createdAt: Long = 0,
)

/**
 * User pin/split override for a source inside the logical-channel model (v60).
 *
 * - [MODE_PIN]: "Always use" / preferred source for [channelId]; the source is attached to that
 *   channel even when identity alone would put it elsewhere.
 * - [MODE_SPLIT]: a source the user detached into its own logical channel. Matching is by
 *   [sourceRowId] when the row still exists, else by ([sourceId], [identityKey]) so a provider
 *   re-sync that replaces the source row keeps the split.
 *
 * The composite unique index mirrors the study; nullable columns still allow duplicate rows at the
 * SQLite level, so the coordinator resolves pins by explicit queries and replaces rather than
 * blindly inserting.
 */
@Entity(
    tableName = "channel_source_pins",
    foreignKeys = [
        ForeignKey(entity = LogicalChannelEntity::class, parentColumns = ["id"], childColumns = ["channelId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [
        Index("channelId"),
        Index(value = ["channelId", "sourceRowId", "identityKey", "mode"], unique = true),
    ],
)
@Immutable
data class ChannelSourcePinEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val channelId: Long,
    /** `channel_sources.id`; null for a SPLIT record remembered only by provider/identity. */
    val sourceRowId: Long? = null,
    /** Provider/playlist id — lets the pin be re-resolved after a source row is replaced. */
    val sourceId: Long? = null,
    /** Source identity key (see `ChannelIdentity`), used when the row id is gone. */
    val identityKey: String? = null,
    /** [MODE_PIN] or [MODE_SPLIT]. */
    val mode: String,
    val rank: Int = 0,
    @ColumnInfo(defaultValue = "0") val createdAt: Long = 0,
) {
    companion object {
        const val MODE_PIN = "PIN"
        const val MODE_SPLIT = "SPLIT"
    }
}

/**
 * Per-logical-channel playback memory (v60): the last source that actually played, set on
 * successful tune by the player's planner, plus the provider id so it survives a row replacement.
 * Shared across profiles like playback quirks; UI/profile scoped reads are a later phase.
 */
@Entity(
    tableName = "channel_source_state",
    foreignKeys = [
        ForeignKey(entity = LogicalChannelEntity::class, parentColumns = ["id"], childColumns = ["channelId"], onDelete = ForeignKey.CASCADE),
    ],
)
@Immutable
data class ChannelSourceStateEntity(
    @PrimaryKey val channelId: Long,
    val lastGoodSourceRowId: Long? = null,
    val lastGoodSourceId: Long? = null,
    @ColumnInfo(defaultValue = "0") val lastGoodAt: Long = 0,
    @ColumnInfo(defaultValue = "0") val updatedAt: Long = 0,
)
