package tv.own.owntv.core.sync

import tv.own.owntv.core.database.dao.ChannelAssignmentDao
import tv.own.owntv.core.database.entity.ChannelAliasEntity
import tv.own.owntv.core.database.entity.ChannelCategoryEntity
import tv.own.owntv.core.database.entity.ChannelSourceEntity
import tv.own.owntv.core.database.entity.ChannelSourcePinEntity
import tv.own.owntv.core.database.entity.LogicalChannelEntity
import tv.own.owntv.core.database.entity.matchName
import tv.own.owntv.core.live.identity.ChannelIdentity
import tv.own.owntv.core.sports.ChannelFacets

/** How a source row was matched to its logical channel during [ChannelAssigner.assign]. */
enum class AssignmentReason {
    SPLIT_PIN,
    PIN,
    ALIAS,
    EXISTING,
    IDENTITY_BASE,
    IDENTITY_KEY,
    NEW,
}

/** Outcome of one source assignment. */
data class AssignmentResult(
    val sourceRowId: Long,
    val channelId: Long,
    val reason: AssignmentReason,
    val createdChannel: Boolean,
    val revivedDormant: Boolean,
)

/**
 * Storage seam for [ChannelAssigner]: implemented over Room by [RoomChannelAssignmentStore] and by
 * an in-memory fake in unit tests. Every operation is expected to run inside one transaction when
 * called from [ChannelAssignmentCoordinator].
 */
interface ChannelAssignmentStore {
    suspend fun channel(id: Long): LogicalChannelEntity?
    suspend fun channelByIdentityKey(key: String): LogicalChannelEntity?
    suspend fun channelsByIdentityBase(base: String): List<LogicalChannelEntity>
    suspend fun channelsByAlias(alias: String): List<LogicalChannelEntity>
    suspend fun insertChannel(channel: LogicalChannelEntity): Long
    suspend fun updateChannel(channel: LogicalChannelEntity)
    suspend fun deleteChannel(channel: LogicalChannelEntity)

    suspend fun source(id: Long): ChannelSourceEntity?
    suspend fun sourcesForChannel(channelId: Long): List<ChannelSourceEntity>
    suspend fun pendingSources(): List<ChannelSourceEntity>
    suspend fun pendingSourcesForSource(sourceId: Long): List<ChannelSourceEntity> = pendingSources().filter { it.sourceId == sourceId }
    suspend fun upsertSource(source: ChannelSourceEntity): Long
    suspend fun updateSource(source: ChannelSourceEntity)
    suspend fun setSourceChannel(id: Long, channelId: Long?)
    suspend fun deleteSource(id: Long)

    suspend fun pinsForChannel(channelId: Long): List<ChannelSourcePinEntity>
    suspend fun pinsForSource(mode: String, sourceRowId: Long, sourceId: Long, identityKeys: List<String>): List<ChannelSourcePinEntity>
    suspend fun insertPin(pin: ChannelSourcePinEntity): Long
    suspend fun updatePin(pin: ChannelSourcePinEntity)
    suspend fun deletePin(id: Long)
    suspend fun deletePinsForSourceRow(sourceRowId: Long)

    suspend fun aliasesFor(channelId: Long): List<ChannelAliasEntity>
    suspend fun insertAlias(alias: ChannelAliasEntity): Long
    suspend fun deleteAlias(id: Long)

    suspend fun sourcePlaylistSortOrder(sourceId: Long): Int?

    /** Rebuild the `channel_categories` join from the channel's current sources (MIN sortOrder applies to channel order). */
    suspend fun replaceCategories(channelId: Long)
    suspend fun categoryIdsForChannel(channelId: Long): List<Long>

    /** Merge user-data rows from [fromChannelId] onto [toChannelId]; a no-op in Phase 1.1. */
    suspend fun moveUserData(fromChannelId: Long, toChannelId: Long) {}
}

/**
 * Pure, store-driven channel assignment (full split Phase 1.1).
 *
 * Deterministic resolution order for a source row:
 *  1. **SPLIT pin** → attach to the pinned logical channel (forced own channel).
 *  2. **PIN** → attach to the pinned logical channel and mark it preferred (`preferredSourceId`).
 *  3. **Alias match** → a channel_aliases row remembers a previous provider name; different
 *     explicit guide ids and incompatible countries still block a merge.
 *  4. **Existing assignment** → keep `source.channelId` across provider renames/edits.
 *  5. **Identity base compatible** → match an existing logical channel (including dormant ones with
 *     zero sources) by the canonical [ChannelIdentity] rule; a dormant channel is revived.
 *  6. **New logical channel** → create one with a fresh local id.
 *
 * After attaching, [refreshChannel] recomputes primary/preferred source, auto EPG binding, catch-up
 * union, `sortOrder = MIN(source.sortOrder)` and the category union. Primary selection comparator:
 * has explicit guide data → best quality rank → playlist `sources.sortOrder` → source `sortOrder` →
 * source id. Removing the last source never deletes the logical channel: it stays dormant with its
 * id, aliases, pins and user data, ready to revive when the identity/alias returns.
 */
class ChannelAssigner(
    private val store: ChannelAssignmentStore,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    suspend fun assignPending(now: Long = clock()): List<AssignmentResult> =
        store.pendingSources().map { assign(it, now) }

    suspend fun assignSource(sourceRowId: Long, now: Long = clock()): AssignmentResult? =
        store.source(sourceRowId)?.let { assign(it, now) }

    suspend fun assign(source: ChannelSourceEntity, now: Long = clock()): AssignmentResult {
        val identity = identityOf(source)
        val aliasKeys = ChannelIdentity.aliasKeys(source.name, source.providerName)
        val pinKeys = (listOf(identity.identityKey, identity.identityBase, identity.nameKey) + aliasKeys).distinct()
        val previousChannelId = source.channelId

        // 1. SPLIT pin
        val splitPin = store.pinsForSource(ChannelSourcePinEntity.MODE_SPLIT, source.id, source.sourceId, pinKeys)
            .firstOrNull { store.channel(it.channelId) != null }
        if (splitPin != null) {
            val result = attach(splitPin.channelId, source, identity, aliasKeys, previousChannelId, now, AssignmentReason.SPLIT_PIN)
            return result
        }
        // 2. PIN
        val pin = store.pinsForSource(ChannelSourcePinEntity.MODE_PIN, source.id, source.sourceId, pinKeys)
            .firstOrNull { store.channel(it.channelId) != null }
        if (pin != null) {
            val result = attach(
                pin.channelId, source, identity, aliasKeys, previousChannelId, now, AssignmentReason.PIN,
                preferred = source.id,
            )
            return result
        }
        // 3. Alias
        val aliasMatch = aliasMatch(source, identity, aliasKeys)
        if (aliasMatch != null) {
            return attach(aliasMatch.id, source, identity, aliasKeys, previousChannelId, now, AssignmentReason.ALIAS)
        }
        // 4. Existing assignment (kept across provider rename/clean-name changes)
        val existing = previousChannelId?.let { store.channel(it) }
        if (existing != null) {
            return attach(existing.id, source, identity, aliasKeys, previousChannelId, now, AssignmentReason.EXISTING)
        }
        // 5. Identity base compatible (exact base, plus normalized-name base for guided channels)
        val candidates = (store.channelsByIdentityBase(identity.identityBase) +
            store.channelsByIdentityBase(identity.nameKey))
            .distinctBy { it.id }
            .filter { compatibleStored(it, identity) }
            .sortedBy { it.id }
        if (candidates.isNotEmpty()) {
            val target = candidates.first()
            return attach(target.id, source, identity, aliasKeys, previousChannelId, now, AssignmentReason.IDENTITY_BASE)
        }
        // A colliding unique key can only come from the same identity; attach if present.
        val byKey = store.channelByIdentityKey(identity.identityKey)
        if (byKey != null) {
            return attach(byKey.id, source, identity, aliasKeys, previousChannelId, now, AssignmentReason.IDENTITY_KEY)
        }
        // 6. New logical channel
        val draft = LogicalChannelEntity(
            identityKey = identity.identityKey,
            identityBase = identity.identityBase,
            identityCountry = identity.identityCountry,
            name = source.name,
            originalName = source.providerName ?: source.name,
            providerName = source.providerName,
            logoUrl = source.logoUrl,
            epgChannelId = source.epgChannelId,
            number = source.number,
            sortOrder = source.sortOrder,
            primarySourceId = source.id,
            preferredSourceId = null,
            catchup = source.catchup,
            catchupDays = source.catchupDays,
            lastSeenAt = now,
            createdAt = now,
            updatedAt = now,
        )
        val id = store.insertChannel(draft)
        return attach(id, source, identity, aliasKeys, previousChannelId, now, AssignmentReason.NEW, created = true)
    }

    private suspend fun aliasMatch(
        source: ChannelSourceEntity,
        identity: ChannelIdentity,
        aliasKeys: List<String>,
    ): LogicalChannelEntity? {
        for (alias in aliasKeys) {
            val candidates = store.channelsByAlias(alias)
                .filter { aliasCompatible(it, identity) }
                .sortedWith(
                    compareByDescending<LogicalChannelEntity> { it.identityCountry != null && it.identityCountry.equals(identity.identityCountry, ignoreCase = true) }
                        .thenBy { it.id },
                )
            if (candidates.isNotEmpty()) return candidates.first()
        }
        // Provider name rename: also try the other spelling's normalized key.
        val extra = ChannelIdentity.aliasKey(source.providerName ?: "")?.takeIf { it !in aliasKeys }
        if (extra != null) {
            return store.channelsByAlias(extra).filter { aliasCompatible(it, identity) }.minByOrNull { it.id }
        }
        return null
    }

    /** Alias matching remembers renames, but never merges different explicit guide ids or countries. */
    private fun aliasCompatible(channel: LogicalChannelEntity, identity: ChannelIdentity): Boolean {
        if (!ChannelIdentity.countriesCompatible(channel.identityCountry, identity.identityCountry)) return false
        val stored = ChannelIdentity.fromStored(channel.identityBase, channel.identityKey, channel.identityCountry)
        if (stored.guideId != null && identity.guideId != null && stored.guideId != identity.guideId) return false
        return true
    }

    private suspend fun attach(
        channelId: Long,
        source: ChannelSourceEntity,
        identity: ChannelIdentity,
        aliasKeys: List<String>,
        previousChannelId: Long?,
        now: Long,
        reason: AssignmentReason,
        preferred: Long? = null,
        created: Boolean = false,
    ): AssignmentResult {
        val channel = store.channel(channelId) ?: error("Channel $channelId missing for source ${source.id}")
        val revived = !created && store.sourcesForChannel(channelId).isEmpty()
        store.updateSource(
            source.copy(
                channelId = channelId,
                identityKey = identity.identityKey,
                lastSeenAt = now,
                updatedAt = now,
            ),
        )
        rememberAliases(channelId, source, identity, aliasKeys, now)
        val refreshed = refreshChannel(
            channelId,
            now,
            preferredOverride = preferred,
            overridePreferred = preferred != null,
            setLastSeen = true,
        )
        // If this source moved out of another logical channel, that channel may now be dormant or need a new primary.
        if (previousChannelId != null && previousChannelId != channelId) {
            refreshChannel(previousChannelId, now)
        }
        return AssignmentResult(
            sourceRowId = source.id,
            channelId = refreshed?.id ?: channelId,
            reason = reason,
            createdChannel = created,
            revivedDormant = revived,
        )
    }

    private suspend fun rememberAliases(
        channelId: Long,
        source: ChannelSourceEntity,
        identity: ChannelIdentity,
        aliasKeys: List<String>,
        now: Long,
    ) {
        val existing = store.aliasesFor(channelId)
        val keys = (aliasKeys + identity.nameKey).distinct().filter { it.isNotBlank() }
        for (key in keys) {
            if (existing.any { it.alias == key && (it.sourceId == null || it.sourceId == source.sourceId) }) continue
            store.insertAlias(ChannelAliasEntity(channelId = channelId, alias = key, sourceId = source.sourceId, createdAt = now))
        }
        for (raw in listOfNotNull(ChannelIdentity.rawAlias(source.name), source.providerName?.let(ChannelIdentity::rawAlias)).filter { it.isNotBlank() }) {
            if (existing.any { it.alias == raw && (it.sourceId == null || it.sourceId == source.sourceId) }) continue
            // Raw spelling is only for search recall / alias memory; identity matching looks up normalized keys.
            if (raw !in keys) store.insertAlias(ChannelAliasEntity(channelId = channelId, alias = raw, sourceId = source.sourceId, createdAt = now))
        }
    }

    /**
     * Recompute a logical channel from its current source rows. Never deletes the channel: with no
     * sources it becomes dormant (primary/preferred/categories/catch-up cleared, id/aliases kept).
     */
    suspend fun refreshChannel(
        channelId: Long,
        now: Long = clock(),
        preferredOverride: Long? = null,
        overridePreferred: Boolean = false,
        setLastSeen: Boolean = false,
    ): LogicalChannelEntity? {
        val channel = store.channel(channelId) ?: return null
        val sources = store.sourcesForChannel(channelId)
        store.replaceCategories(channelId)
        if (sources.isEmpty()) {
            val dormant = channel.copy(
                primarySourceId = null,
                preferredSourceId = null,
                catchup = false,
                catchupDays = 0,
                updatedAt = now,
            )
            store.updateChannel(dormant)
            return dormant
        }
        val order = sources.map { it.sourceId }.distinct().associateWith { store.sourcePlaylistSortOrder(it) ?: Int.MAX_VALUE }
        val active = sources.filter { it.enabled }.ifEmpty { sources }
        val sortedActive = active.sortedWith(primaryComparator(order))
        val sortedAll = sources.sortedWith(primaryComparator(order))
        val primary = sortedActive.first()
        val epg = if (channel.epgOverride) {
            channel.epgChannelId
        } else {
            primary.epgChannelId?.takeIf { it.isNotBlank() }
                ?: sortedAll.firstNotNullOfOrNull { src -> src.epgChannelId?.takeIf { it.isNotBlank() } }
        }
        val preferred = when {
            overridePreferred -> preferredOverride
            channel.preferredSourceId != null && sources.any { it.id == channel.preferredSourceId } -> channel.preferredSourceId
            else -> null
        }
        val updated = channel.copy(
            name = if (channel.isCustom) channel.name else primary.name,
            originalName = if (channel.isCustom) channel.originalName else (primary.providerName ?: primary.name),
            providerName = if (channel.isCustom) channel.providerName else primary.providerName,
            logoUrl = if (channel.isCustom) channel.logoUrl else primary.logoUrl,
            epgChannelId = epg,
            number = if (channel.isCustom) channel.number else primary.number,
            sortOrder = sources.minOf { it.sortOrder },
            primarySourceId = primary.id,
            preferredSourceId = preferred,
            catchup = sources.any { it.catchup },
            catchupDays = sources.maxOfOrNull { it.catchupDays } ?: 0,
            lastSeenAt = if (setLastSeen) maxOf(channel.lastSeenAt, now) else channel.lastSeenAt,
            updatedAt = now,
        )
        store.updateChannel(updated)
        return updated
    }

    private fun primaryComparator(order: Map<Long, Int>): Comparator<ChannelSourceEntity> =
        compareByDescending<ChannelSourceEntity> { !it.epgChannelId.isNullOrBlank() }
            .thenByDescending { ChannelFacets.of(it.matchName).qualityRank }
            .thenBy { order[it.sourceId] ?: Int.MAX_VALUE }
            .thenBy { it.sortOrder }
            .thenBy { it.id }

    /**
     * Source deletion coordinator: remove the source row, its pin rows, promote the next primary by
     * the comparator, rebuild categories and leave the logical channel dormant if it has no sources
     * left (never delete it). User data stays on the logical id.
     */
    suspend fun removeSource(sourceRowId: Long, now: Long = clock()): LogicalChannelEntity? {
        val source = store.source(sourceRowId) ?: return null
        val channelId = source.channelId
        store.deletePinsForSourceRow(sourceRowId)
        store.deleteSource(sourceRowId)
        return channelId?.let { refreshChannel(it, now) }
    }

    /** User "Split source into its own channel": creates a fresh logical channel + SPLIT pin. */
    suspend fun splitSource(sourceRowId: Long, now: Long = clock()): LogicalChannelEntity? {
        val source = store.source(sourceRowId) ?: return null
        val identity = identityOf(source)
        val aliasKeys = ChannelIdentity.aliasKeys(source.name, source.providerName)
        val pinKeys = (listOf(identity.identityKey, identity.identityBase, identity.nameKey) + aliasKeys).distinct()
        val oldChannelId = source.channelId
        val existingPin = store.pinsForSource(ChannelSourcePinEntity.MODE_SPLIT, source.id, source.sourceId, pinKeys)
            .firstOrNull { it.channelId != oldChannelId && store.channel(it.channelId) != null }
        if (existingPin != null || (oldChannelId != null && store.channel(oldChannelId)?.identityKey?.contains("#split:") == true)) {
            // Already split: re-attach idempotently.
            val targetId = existingPin?.channelId ?: oldChannelId!!
            store.updateSource(source.copy(channelId = targetId, identityKey = identity.identityKey, updatedAt = now))
            return refreshChannel(targetId, now, setLastSeen = true)
        }
        val draft = LogicalChannelEntity(
            identityKey = ChannelIdentity.splitKey(identity, source.id),
            identityBase = identity.identityBase,
            identityCountry = identity.identityCountry,
            name = source.name,
            originalName = source.providerName ?: source.name,
            providerName = source.providerName,
            logoUrl = source.logoUrl,
            epgChannelId = source.epgChannelId,
            number = source.number,
            sortOrder = source.sortOrder,
            primarySourceId = source.id,
            catchup = source.catchup,
            catchupDays = source.catchupDays,
            lastSeenAt = now,
            createdAt = now,
            updatedAt = now,
        )
        val newId = store.insertChannel(draft)
        store.updateSource(source.copy(channelId = newId, identityKey = identity.identityKey, lastSeenAt = now, updatedAt = now))
        rememberAliases(newId, source, identity, aliasKeys, now)
        // Replace any older SPLIT pin for this row with one pointing at the new channel.
        store.pinsForSource(ChannelSourcePinEntity.MODE_SPLIT, source.id, source.sourceId, pinKeys)
            .forEach { store.deletePin(it.id) }
        store.insertPin(
            ChannelSourcePinEntity(
                channelId = newId,
                sourceRowId = source.id,
                sourceId = source.sourceId,
                identityKey = identity.identityKey,
                mode = ChannelSourcePinEntity.MODE_SPLIT,
                rank = 0,
                createdAt = now,
            ),
        )
        refreshChannel(newId, now, setLastSeen = true)
        if (oldChannelId != null && oldChannelId != newId) refreshChannel(oldChannelId, now)
        return store.channel(newId)
    }

    /**
     * User "Merge channel into target": moves sources, aliases, pins and (via the store) user data to
     * [targetChannelId], deletes the merged-away logical row and refreshes the target. The target's id
     * and identity stay; its aliases remember the merged channel's names.
     */
    suspend fun mergeChannels(targetChannelId: Long, fromChannelId: Long, now: Long = clock()): LogicalChannelEntity? {
        if (targetChannelId == fromChannelId) return store.channel(targetChannelId)
        val target = store.channel(targetChannelId) ?: return null
        val from = store.channel(fromChannelId) ?: return null

        for (source in store.sourcesForChannel(fromChannelId)) {
            store.updateSource(source.copy(channelId = targetChannelId, updatedAt = now))
        }
        // Aliases: move rows, skip duplicates.
        val existingAliases = store.aliasesFor(targetChannelId).map { it.alias to it.sourceId }.toMutableSet()
        for (alias in store.aliasesFor(fromChannelId)) {
            val key = alias.alias to alias.sourceId
            if (key !in existingAliases) {
                store.insertAlias(alias.copy(id = 0, channelId = targetChannelId))
                existingAliases.add(key)
            }
            store.deleteAlias(alias.id)
        }
        val fromStored = ChannelIdentity.fromStored(from.identityBase, from.identityKey, from.identityCountry)
        for (key in listOf(from.identityBase, fromStored.nameKey, ChannelIdentity.rawAlias(from.name)).filter { it.isNotBlank() }) {
            if (existingAliases.none { it.first == key && it.second == null }) {
                store.insertAlias(ChannelAliasEntity(channelId = targetChannelId, alias = key, sourceId = null, createdAt = now))
                existingAliases.add(key to null)
            }
        }
        // Pins: move to target, drop exact duplicates.
        val targetPins = store.pinsForChannel(targetChannelId).toMutableList()
        for (pin in store.pinsForChannel(fromChannelId)) {
            val duplicate = targetPins.any {
                it.mode == pin.mode && it.sourceRowId == pin.sourceRowId &&
                    it.sourceId == pin.sourceId && it.identityKey == pin.identityKey
            }
            if (duplicate) {
                store.deletePin(pin.id)
            } else {
                val moved = pin.copy(channelId = targetChannelId)
                store.updatePin(moved)
                targetPins.add(moved)
            }
        }
        store.moveUserData(fromChannelId, targetChannelId)
        store.deleteChannel(from)
        return refreshChannel(targetChannelId, now, preferredOverride = target.preferredSourceId, overridePreferred = target.preferredSourceId != null)
    }

    /** "Always use" for a source: attach it to [channelId] and mark it preferred (PIN). */
    suspend fun pinSource(channelId: Long, sourceRowId: Long, rank: Int = 0, now: Long = clock()): LogicalChannelEntity? {
        val channel = store.channel(channelId) ?: return null
        val source = store.source(sourceRowId) ?: return null
        val identity = identityOf(source)
        val oldChannelId = source.channelId
        if (oldChannelId != channelId) {
            store.updateSource(source.copy(channelId = channelId, identityKey = identity.identityKey, updatedAt = now))
        }
        val pins = store.pinsForChannel(channelId).filter {
            it.mode == ChannelSourcePinEntity.MODE_PIN && (it.sourceRowId == sourceRowId || (it.sourceId == source.sourceId && it.sourceRowId == null))
        }
        if (pins.isEmpty()) {
            store.insertPin(
                ChannelSourcePinEntity(
                    channelId = channelId,
                    sourceRowId = source.id,
                    sourceId = source.sourceId,
                    identityKey = identity.identityKey,
                    mode = ChannelSourcePinEntity.MODE_PIN,
                    rank = rank,
                    createdAt = now,
                ),
            )
        } else {
            pins.first().let { first ->
                if (first.rank != rank || first.identityKey != identity.identityKey) {
                    store.updatePin(first.copy(rank = rank, identityKey = identity.identityKey))
                }
            }
        }
        refreshChannel(channelId, now, preferredOverride = sourceRowId, overridePreferred = true, setLastSeen = true)
        if (oldChannelId != null && oldChannelId != channelId) refreshChannel(oldChannelId, now)
        return store.channel(channel.id)
    }

    /** "Automatic": clear the PIN override and go back to the comparator's primary. */
    suspend fun clearPin(channelId: Long, now: Long = clock()): LogicalChannelEntity? {
        store.pinsForChannel(channelId)
            .filter { it.mode == ChannelSourcePinEntity.MODE_PIN }
            .forEach { store.deletePin(it.id) }
        return refreshChannel(channelId, now, preferredOverride = null, overridePreferred = true)
    }

    /** Remember the last successful source for a logical channel (player planner writes this). */
    suspend fun rememberGoodSource(channelId: Long, sourceRowId: Long, now: Long = clock()) {
        val source = store.source(sourceRowId) ?: return
        if (source.channelId != channelId) return
        // The state table is written by RoomChannelAssignmentStore through an optional hook below.
        (store as? RemembersSourceState)?.rememberSourceState(channelId, source.id, source.sourceId, now)
    }

    private fun identityOf(source: ChannelSourceEntity): ChannelIdentity =
        ChannelIdentity.of(
            name = source.name,
            epgChannelId = source.epgChannelId,
            providerName = source.providerName,
        )

    private fun compatibleStored(channel: LogicalChannelEntity, source: ChannelIdentity): Boolean =
        ChannelIdentity.compatible(
            ChannelIdentity.fromStored(channel.identityBase, channel.identityKey, channel.identityCountry),
            source,
        )
}

/** Optional store capability used by [ChannelAssigner.rememberGoodSource] (Room implements it). */
interface RemembersSourceState {
    suspend fun rememberSourceState(channelId: Long, sourceRowId: Long, sourceId: Long, now: Long)
}

/**
 * Room implementation of [ChannelAssignmentStore]. Call through [ChannelAssignmentCoordinator] so
 * all steps run inside one transaction.
 * `moveUserData` delegates to ChannelAssignmentDao.mergeLiveUserData (favorites/history/progress/
 * content_order/custom members/recordings/rules/reminders deduped onto the merge target; tombstones
 * carry source-keyed JSON identities and stay untouched until the Phase 5 identity rewrite).
 */
class RoomChannelAssignmentStore(
    private val dao: ChannelAssignmentDao,
) : ChannelAssignmentStore, RemembersSourceState {
    override suspend fun channel(id: Long): LogicalChannelEntity? = dao.channel(id)
    override suspend fun channelByIdentityKey(key: String): LogicalChannelEntity? = dao.channelByIdentityKey(key)
    override suspend fun channelsByIdentityBase(base: String): List<LogicalChannelEntity> = dao.channelsByIdentityBase(base)
    override suspend fun channelsByAlias(alias: String): List<LogicalChannelEntity> = dao.channelsByAlias(alias)
    override suspend fun insertChannel(channel: LogicalChannelEntity): Long = dao.insertChannel(channel)
    override suspend fun updateChannel(channel: LogicalChannelEntity) = dao.updateChannel(channel)
    override suspend fun deleteChannel(channel: LogicalChannelEntity) = dao.deleteChannel(channel)

    override suspend fun source(id: Long): ChannelSourceEntity? = dao.source(id)
    override suspend fun sourcesForChannel(channelId: Long): List<ChannelSourceEntity> = dao.sourcesForChannel(channelId)
    override suspend fun pendingSources(): List<ChannelSourceEntity> = dao.pendingSources()
    override suspend fun pendingSourcesForSource(sourceId: Long): List<ChannelSourceEntity> = dao.pendingSourcesForSource(sourceId)
    override suspend fun upsertSource(source: ChannelSourceEntity): Long = dao.upsertSource(source)
    override suspend fun updateSource(source: ChannelSourceEntity) = dao.updateSource(source)
    override suspend fun setSourceChannel(id: Long, channelId: Long?) = dao.setSourceChannel(id, channelId)
    override suspend fun deleteSource(id: Long) = dao.deleteSource(id)

    override suspend fun pinsForChannel(channelId: Long): List<ChannelSourcePinEntity> = dao.pinsForChannel(channelId)
    override suspend fun pinsForSource(mode: String, sourceRowId: Long, sourceId: Long, identityKeys: List<String>): List<ChannelSourcePinEntity> =
        if (identityKeys.isEmpty()) emptyList()
        else dao.pinsForSource(mode, sourceRowId, sourceId, identityKeys)
    override suspend fun insertPin(pin: ChannelSourcePinEntity): Long = dao.insertPin(pin)
    override suspend fun updatePin(pin: ChannelSourcePinEntity) = dao.updatePin(pin)
    override suspend fun deletePin(id: Long) = dao.deletePin(id)
    override suspend fun deletePinsForSourceRow(sourceRowId: Long) = dao.deletePinsForSourceRow(sourceRowId)

    override suspend fun aliasesFor(channelId: Long): List<ChannelAliasEntity> = dao.aliasesFor(channelId)
    override suspend fun insertAlias(alias: ChannelAliasEntity): Long = dao.insertAlias(alias)
    override suspend fun deleteAlias(id: Long) = dao.deleteAlias(id)

    override suspend fun sourcePlaylistSortOrder(sourceId: Long): Int? = dao.sourcePlaylistSortOrder(sourceId)

    override suspend fun replaceCategories(channelId: Long) {
        dao.clearCategories(channelId)
        val ids = dao.categoryIdsForChannel(channelId)
        if (ids.isNotEmpty()) dao.insertCategories(ids.map { ChannelCategoryEntity(channelId, it) })
    }

    override suspend fun categoryIdsForChannel(channelId: Long): List<Long> = dao.categoryIdsForChannel(channelId)

    override suspend fun moveUserData(fromChannelId: Long, toChannelId: Long) =
        dao.mergeLiveUserData(fromChannelId, toChannelId)

    override suspend fun rememberSourceState(channelId: Long, sourceRowId: Long, sourceId: Long, now: Long) {
        dao.upsertState(
            tv.own.owntv.core.database.entity.ChannelSourceStateEntity(
                channelId = channelId,
                lastGoodSourceRowId = sourceRowId,
                lastGoodSourceId = sourceId,
                lastGoodAt = now,
                updatedAt = now,
            ),
        )
    }
}
