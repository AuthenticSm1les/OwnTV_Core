package tv.own.owntv.core.live

import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.customize.seals
import tv.own.owntv.core.database.entity.ChannelSourceEntity
import tv.own.owntv.core.database.entity.LogicalChannelEntity

/**
 * Pure visibility rules for the logical-channel read model (Phase 1.2), mirroring the legacy
 * `isChannelVisible` semantics over a logical channel with the union of its sources' categories:
 *
 * - item hidden if its logical `ch:<identityKey>` key or any legacy source key is in `hiddenItems`;
 * - sealed category (PIN lock) hides it in every list, including Favorites/History/custom categories;
 * - an ordinary hidden category hides it unless the list is Favorites/History/custom-category
 *   ([hiddenCategoryApplies]), or the channel is also in a still-visible category (union rule), or its
 *   category is a linked folder the list follows (`hiddenCategoryIds` already excludes shown links);
 * - a hidden/sealed list key ([LiveKey]) hides everything (caller normally doesn't ask it).
 */
fun isLogicalChannelVisible(
    channel: LogicalChannelEntity,
    categoryIds: Set<Long>,
    sourceKeys: Set<String>,
    cust: SectionCustomizations,
    hiddenCategoryIds: Set<Long>,
    key: LiveKey? = null,
): Boolean {
    if (CustomizeKeys.logicalChannel(channel) in cust.hiddenItems) return false
    if (sourceKeys.any { it in cust.hiddenItems }) return false
    if (categoryIds.any { it in cust.sealedCategoryIds }) return false
    if (cust.seals(key)) return false
    if (hiddenCategoryApplies(key) && categoryIds.isNotEmpty() && categoryIds.all { it in hiddenCategoryIds }) return false
    return true
}

/** Source keys (`v:<sourceId>:<remote>` plus legacy `<sourceId>:<remote>` since Phase 5 lazily migrates). */
fun ChannelSourceEntity.legacyItemKeys(): List<String> = listOfNotNull(
    CustomizeKeys.source(this),
    CustomizeKeys.channel(this),
)

/** Display name: logical `ch:<identityKey>` rename wins, then any legacy source rename, then DB name. */
fun SectionCustomizations.logicalDisplayName(
    channel: LogicalChannelEntity,
    sourceKeys: Set<String>,
): String = itemNames[CustomizeKeys.logicalChannel(channel)]
    ?: sourceKeys.firstNotNullOfOrNull { itemNames[it] }
    ?: channel.name

/**
 * EPG binding for a logical channel: explicit manual channel override (`epgOverride`) is final;
 * otherwise a DataStore manual match (`epgMatches` on logical or legacy keys) wins, then the
 * auto-bound `epgChannelId` (kept on the logical row by the assigner), then any source's own id.
 */
fun SectionCustomizations.logicalEpgChannelId(
    channel: LogicalChannelEntity,
    sources: List<ChannelSourceEntity>,
): String? {
    if (channel.epgOverride) return channel.epgChannelId
    val keys = buildList {
        add(CustomizeKeys.logicalChannel(channel))
        sources.forEach { addAll(it.legacyItemKeys()) }
    }
    keys.firstNotNullOfOrNull { epgMatches[it] }?.let { return it }
    channel.epgChannelId?.takeIf { it.isNotBlank() }?.let { return it }
    return sources.sortedWith(compareBy({ it.sortOrder }, { it.id }))
        .firstNotNullOfOrNull { it.epgChannelId?.takeIf { id -> id.isNotBlank() } }
}
