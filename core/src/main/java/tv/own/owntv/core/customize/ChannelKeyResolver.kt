package tv.own.owntv.core.customize

import tv.own.owntv.core.database.entity.ChannelSourceEntity
import tv.own.owntv.core.database.entity.LogicalChannelEntity

/**
 * Full-split customization key helpers (Phase 1.3/1.4): logical channels use
 * `ch:<identityKey>` and source variants use `v:<sourceId>:<remoteId|name>`. Existing stored
 * DataStore customizations remain under legacy `<sourceId>:<remoteId|name>` keys; readers check the
 * new key first and fall back lazily to the legacy keys via [lookup] (no blocking rewrite).
 */
object ChannelKeyResolver {
    const val LOGICAL_PREFIX = "ch:"
    const val VARIANT_PREFIX = "v:"

    fun logicalKey(channel: LogicalChannelEntity): String = CustomizeKeys.logicalChannel(channel)
    fun variantKey(source: ChannelSourceEntity): String = CustomizeKeys.source(source)
    fun legacyKey(source: ChannelSourceEntity): String = CustomizeKeys.channel(source)

    /** All keys for a logical channel in precedence order: new logical key, variant keys, legacy keys. */
    fun keysFor(channel: LogicalChannelEntity, sources: List<ChannelSourceEntity>): List<String> = buildList {
        add(logicalKey(channel))
        sources.forEach { s ->
            add(variantKey(s))
            add(legacyKey(s))
        }
    }.distinct()

    /** New key first, then any legacy fallback key; null when the map has none of them. */
    fun <T> lookup(map: Map<String, T>, channel: LogicalChannelEntity, sources: List<ChannelSourceEntity>): T? =
        keysFor(channel, sources).firstNotNullOfOrNull { map[it] }

    /** Resolve an imported/legacy key to its logical `ch:` key when it names one of [sources]. */
    fun migrateKey(storedKey: String, channel: LogicalChannelEntity, sources: List<ChannelSourceEntity>): String? = when {
        storedKey == logicalKey(channel) -> logicalKey(channel)
        sources.any { storedKey == variantKey(it) || storedKey == legacyKey(it) } -> logicalKey(channel)
        else -> null
    }

    /** Whether a stored customization key already uses the full-split namespace. */
    fun isLogicalKey(key: String): Boolean = key.startsWith(LOGICAL_PREFIX) || key.startsWith(VARIANT_PREFIX)

    /**
     * Lazy DataStore rewrite helper: given stored keys and logical channels (+ their source rows),
     * return oldKey → logicalKey for only the keys that can be upgraded now. Callers rewrite these
     * maps (hiddenItems/epgMatches/epgShifts/movedFromOrigin/itemNames/categoryPositions) and drop
     * them once migrated; unknown/removed keys stay untouched.
     */
    fun migrateStoredKeys(
        storedKeys: Collection<String>,
        channels: List<Pair<LogicalChannelEntity, List<ChannelSourceEntity>>>,
    ): Map<String, String> {
        val byKey = HashMap<String, String>()
        channels.forEach { (channel, sources) ->
            val logical = logicalKey(channel)
            keysFor(channel, sources).forEach { byKey[it] = logical }
        }
        return storedKeys.mapNotNull { key ->
            val migrated = byKey[key]
            if (migrated != null && migrated != key) key to migrated else null
        }.toMap()
    }
}
