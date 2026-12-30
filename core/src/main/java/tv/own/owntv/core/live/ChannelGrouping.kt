package tv.own.owntv.core.live

import androidx.paging.PagingSource
import androidx.paging.PagingSource.LoadParams
import androidx.paging.PagingSource.LoadResult
import androidx.paging.PagingState
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.matchName
import tv.own.owntv.core.epg.EpgMatcher
import tv.own.owntv.core.sports.ChannelFacets

/** One logical channel: [key] identifies its group, [primary] is the row lists show, [variants] all rows including it. */
data class ChannelGroup(
    val key: String?,
    val primary: ChannelEntity,
    val variants: List<ChannelEntity>,
)

/**
 * Logical-channel grouping: quality/source variants of one channel collapse to a single list row,
 * while [ChannelVersions] keeps every variant available in the player's Sources menu.
 *
 * Identity is the quality-tag/country-normalised name the player already uses
 * ([ChannelVersionRules.same]): "ES| DAZN LaLiga FHD" and "DAZN LaLiga HD" share a base key, while
 * "ES| DAZN 1" and "AR| DAZN 1" stay two feeds because both name a different country. A name too
 * short to be distinctive falls back to the guide id + name, so "TV" channels with no guide id never
 * merge.
 *
 * The chosen primary is the user's preferred source if [prefer] says so (for example a variant with
 * guide data, or a favourited one), else the best picture ([ChannelFacets.qualityRank]), then the
 * user's playlist order ([sourceOrder]), then provider order and database id. Pure, unit-tested.
 */
object ChannelGrouping {

    /**
     * The cheap half of [ChannelFacets] grouping needs: provider tags stripped and the portable name
     * normalized (cached by [EpgMatcher.normalizeForEpg]). Computing full [ChannelFacets] parses the
     * title several times for language/quality and was the main grouping cost on a 4k-channel list;
     * quality is only needed to order the members of a group that actually has variants.
     */
    private data class NameIdentity(val portableKey: String, val country: String?)

    private const val NAME_CACHE_LIMIT = 16_384
    private val nameCache = object : LinkedHashMap<String, NameIdentity>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, NameIdentity>?): Boolean =
            size > NAME_CACHE_LIMIT
    }

    private fun nameIdentity(channel: ChannelEntity): NameIdentity {
        val raw = channel.matchName
        synchronized(nameCache) { nameCache[raw]?.let { return it } }
        val parsed = ProviderTags.parse(raw)
        val identity = NameIdentity(
            portableKey = EpgMatcher.normalizeForEpg(parsed.name),
            country = parsed.country?.trim()?.takeIf { it.isNotEmpty() },
        )
        synchronized(nameCache) { nameCache[raw] = identity }
        return identity
    }

    /** The base identity of [channel] before country disambiguation, or null when it cannot group. */
    fun baseKey(channel: ChannelEntity): String? = baseKeyOf(nameIdentity(channel), channel)

    private fun baseKeyOf(identity: NameIdentity, channel: ChannelEntity): String? {
        val name = identity.portableKey
        if (name.isEmpty()) return null
        return if (name.length >= MIN_KEY_LENGTH) {
            "n:$name"
        } else {
            val guide = channel.epgChannelId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
            "g:$guide|$name"
        }
    }

    /** The country prefix the provider gave [channel], if any. */
    fun countryOf(channel: ChannelEntity): String? = nameIdentity(channel).country

    /** A display/identity key including the country when present; null for ungroupable channels. */
    fun groupKey(channel: ChannelEntity): String? {
        val base = baseKey(channel) ?: return null
        val country = countryOf(channel) ?: return base
        return "$base|$country"
    }

    private class Group(val base: String, val countries: MutableSet<String?>) {
        val members = ArrayList<ChannelEntity>()

        /** A missing country joins any group; a named country only joins groups that do not name another. */
        fun accepts(country: String?): Boolean =
            country == null || countries.all { it == null || it == country }

        fun add(channel: ChannelEntity, country: String?) {
            members += channel
            countries += country
        }
    }

    /**
     * Groups [channels] by identity, in the order each group first appears. A null identity stays
     * ungrouped; two differently named countries never merge, while a variant with no country joins
     * the first compatible group.
     */
    fun groups(
        channels: List<ChannelEntity>,
        sourceOrder: List<Long> = emptyList(),
        prefer: (ChannelEntity) -> Boolean = { false },
    ): List<ChannelGroup> {
        if (channels.isEmpty()) return emptyList()
        val entries = ArrayList<Any>()
        val byBase = HashMap<String, MutableList<Group>>()
        for (ch in channels) {
            val identity = nameIdentity(ch)
            val base = baseKeyOf(identity, ch)
            if (base == null) {
                entries += ch
                continue
            }
            val country = identity.country
            val candidates = byBase.getOrPut(base) { ArrayList() }
            val group = candidates.firstOrNull { it.accepts(country) } ?: Group(base, HashSet()).also {
                candidates += it
                entries += it
            }
            group.add(ch, country)
        }
        val sourcePlace = sourcePlace(sourceOrder)
        return entries.map { entry ->
            if (entry is Group) {
                val key = entry.base + entry.countries.filterNotNull().sorted().joinToString("") { "|$it" }
                val ordered = if (entry.members.size == 1) entry.members else {
                    val ranks = HashMap<Long, Int>(entry.members.size * 2)
                    for (member in entry.members) ranks[member.id] = ChannelFacets.of(member.matchName).qualityRank
                    entry.members.sortedWith(primaryOrder(sourcePlace, prefer) { ranks[it.id] ?: 0 })
                }
                ChannelGroup(key, ordered.first(), ordered)
            } else {
                val ch = entry as ChannelEntity
                ChannelGroup(null, ch, listOf(ch))
            }
        }
    }

    /** One representative row per group, keeping the list's original group order. */
    fun collapse(
        channels: List<ChannelEntity>,
        sourceOrder: List<Long> = emptyList(),
        prefer: (ChannelEntity) -> Boolean = { false },
    ): List<ChannelEntity> = groups(channels, sourceOrder, prefer).map { it.primary }

    /** All variants of [channel] among [channels] using the same compatible-country rule as [groups]. */
    fun variantsOf(
        channel: ChannelEntity,
        channels: List<ChannelEntity>,
        sourceOrder: List<Long> = emptyList(),
        prefer: (ChannelEntity) -> Boolean = { false },
    ): List<ChannelEntity> {
        val identity = nameIdentity(channel)
        val base = baseKeyOf(identity, channel) ?: return listOf(channel)
        val country = identity.country
        val members = channels.filter {
            val other = nameIdentity(it)
            baseKeyOf(other, it) == base && compatible(country, other.country)
        }
        if (members.isEmpty()) return listOf(channel)
        val ranks = HashMap<Long, Int>(members.size * 2)
        for (member in members) ranks[member.id] = ChannelFacets.of(member.matchName).qualityRank
        return members.sortedWith(primaryOrder(sourcePlace(sourceOrder), prefer) { ranks[it.id] ?: 0 })
    }

    private fun compatible(a: String?, b: String?): Boolean = a == null || b == null || a == b

    fun pickPrimary(
        members: List<ChannelEntity>,
        sourceOrder: List<Long> = emptyList(),
        prefer: (ChannelEntity) -> Boolean = { false },
    ): ChannelEntity = pickPrimary(members, sourcePlace(sourceOrder), prefer)

    internal fun pickPrimary(
        members: List<ChannelEntity>,
        sourcePlace: Map<Long, Int>,
        prefer: (ChannelEntity) -> Boolean = { false },
    ): ChannelEntity {
        if (members.size <= 1) return members.firstOrNull() ?: throw NoSuchElementException()
        val ranks = HashMap<Long, Int>(members.size * 2)
        for (member in members) ranks[member.id] = ChannelFacets.of(member.matchName).qualityRank
        return members.minWithOrNull(primaryOrder(sourcePlace, prefer) { ranks[it.id] ?: 0 }) ?: members.first()
    }

    /** Number grouped rows 1..N so collapsed variants leave no gaps in channel numbering. */
    fun numberSequentially(channels: List<ChannelEntity>): List<ChannelEntity> =
        channels.mapIndexed { index, channel -> channel.copy(number = index + 1) }

    internal fun sourcePlace(sourceOrder: List<Long>): Map<Long, Int> =
        sourceOrder.withIndex().associate { (i, id) -> id to i }

    private fun primaryOrder(
        sourcePlace: Map<Long, Int>,
        prefer: (ChannelEntity) -> Boolean,
        qualityRank: (ChannelEntity) -> Int = { ChannelFacets.of(it.matchName).qualityRank },
    ): Comparator<ChannelEntity> =
        compareByDescending<ChannelEntity> { prefer(it) }
            .thenByDescending { qualityRank(it) }
            .thenBy { sourcePlace[it.sourceId] ?: Int.MAX_VALUE }
            .thenBy { it.sortOrder }
            .thenBy { it.id }

    private const val MIN_KEY_LENGTH = 3
}

/**
 * Paging wrapper that collapses grouped variants as pages stream in. The first page that carries a
 * group provides its primary (best row within that page); later pages skip the group's duplicates so
 * a large playlist never shows the same channel twice across page boundaries. Keys are passed through
 * to the delegate unchanged.
 */
class GroupingPagingSource(
    private val delegate: PagingSource<Int, ChannelEntity>,
    private val sourceOrder: List<Long> = emptyList(),
    private val prefer: (ChannelEntity) -> Boolean = { false },
) : PagingSource<Int, ChannelEntity>() {
    private val seenByBase = HashMap<String, MutableList<SeenGroup>>()
    private val sourcePlace = ChannelGrouping.sourcePlace(sourceOrder)
    private var nextNumber = 1

    private class SeenGroup(val base: String, val countries: MutableSet<String?>) {
        fun accepts(country: String?): Boolean =
            country == null || countries.all { it == null || it == country }
    }

    init {
        delegate.registerInvalidatedCallback(::invalidate)
    }

    override val jumpingSupported: Boolean get() = delegate.jumpingSupported

    override fun getRefreshKey(state: PagingState<Int, ChannelEntity>): Int? = delegate.getRefreshKey(state)

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, ChannelEntity> {
        if (params is LoadParams.Refresh) {
            seenByBase.clear()
            nextNumber = 1
        }
        return when (val result = delegate.load(params)) {
            is LoadResult.Page -> LoadResult.Page(
                data = collapsePage(result.data),
                prevKey = result.prevKey,
                nextKey = result.nextKey,
                itemsBefore = result.itemsBefore,
                itemsAfter = result.itemsAfter,
            )
            is LoadResult.Error -> result
            is LoadResult.Invalid -> LoadResult.Invalid()
        }
    }

    private fun collapsePage(rows: List<ChannelEntity>): List<ChannelEntity> {
        class FreshGroup(val seen: SeenGroup, val members: MutableList<ChannelEntity>, val entryIndex: Int)
        val entries = ArrayList<Any>()
        val freshByBase = HashMap<String, MutableList<FreshGroup>>()
        val freshMembers = ArrayList<MutableList<ChannelEntity>>()
        for (ch in rows) {
            val base = ChannelGrouping.baseKey(ch)
            if (base == null) {
                entries += ch
                continue
            }
            val country = ChannelGrouping.countryOf(ch)
            if (seenByBase[base]?.any { it.accepts(country) } == true) continue
            val freshCandidates = freshByBase.getOrPut(base) { ArrayList() }
            val group = freshCandidates.firstOrNull { it.seen.accepts(country) }
            if (group == null) {
                val members = ArrayList<ChannelEntity>()
                members += ch
                val entryIndex = freshMembers.size
                freshMembers += members
                freshCandidates += FreshGroup(SeenGroup(base, hashSetOf(country)), members, entryIndex)
                entries += entryIndex
            } else {
                group.members += ch
                group.seen.countries += country
            }
        }
        for ((base, groups) in freshByBase) {
            seenByBase.getOrPut(base) { ArrayList() } += groups.map { it.seen }
        }
        return entries.map { entry ->
            val primary = if (entry is Int) ChannelGrouping.pickPrimary(freshMembers[entry], sourcePlace, prefer) else entry as ChannelEntity
            primary.copy(number = nextNumber++)
        }
    }
}
