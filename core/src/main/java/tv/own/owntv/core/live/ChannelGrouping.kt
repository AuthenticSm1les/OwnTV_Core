package tv.own.owntv.core.live

import androidx.paging.PagingSource
import androidx.paging.PagingSource.LoadParams
import androidx.paging.PagingSource.LoadResult
import androidx.paging.PagingState
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.matchName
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

    /** The base identity of [channel] before country disambiguation, or null when it cannot group. */
    fun baseKey(channel: ChannelEntity): String? {
        val facets = ChannelFacets.of(channel.matchName)
        val name = facets.portableKey
        if (name.isEmpty()) return null
        return if (name.length >= MIN_KEY_LENGTH) {
            "n:$name"
        } else {
            val guide = channel.epgChannelId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
            "g:$guide|$name"
        }
    }

    /** The country prefix the provider gave [channel], if any. */
    fun countryOf(channel: ChannelEntity): String? =
        ChannelFacets.of(channel.matchName).country?.trim()?.takeIf { it.isNotEmpty() }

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
            val base = baseKey(ch)
            if (base == null) {
                entries += ch
                continue
            }
            val country = countryOf(ch)
            val candidates = byBase.getOrPut(base) { ArrayList() }
            val group = candidates.firstOrNull { it.accepts(country) } ?: Group(base, HashSet()).also {
                candidates += it
                entries += it
            }
            group.add(ch, country)
        }
        return entries.map { entry ->
            if (entry is Group) {
                val key = entry.base + entry.countries.filterNotNull().sorted().joinToString("") { "|$it" }
                val ordered = entry.members.sortedWith(primaryOrder(sourceOrder, prefer))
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
        val base = baseKey(channel) ?: return listOf(channel)
        val members = channels.filter { baseKey(it) == base && compatible(countryOf(channel), countryOf(it)) }
        return if (members.isEmpty()) listOf(channel) else members.sortedWith(primaryOrder(sourceOrder, prefer))
    }

    private fun compatible(a: String?, b: String?): Boolean = a == null || b == null || a == b

    fun pickPrimary(
        members: List<ChannelEntity>,
        sourceOrder: List<Long> = emptyList(),
        prefer: (ChannelEntity) -> Boolean = { false },
    ): ChannelEntity = members.minWithOrNull(primaryOrder(sourceOrder, prefer)) ?: members.first()

    /** Number grouped rows 1..N so collapsed variants leave no gaps in channel numbering. */
    fun numberSequentially(channels: List<ChannelEntity>): List<ChannelEntity> =
        channels.mapIndexed { index, channel -> channel.copy(number = index + 1) }

    private fun primaryOrder(sourceOrder: List<Long>, prefer: (ChannelEntity) -> Boolean): Comparator<ChannelEntity> {
        val sourcePlace = sourceOrder.withIndex().associate { (i, id) -> id to i }
        return compareByDescending<ChannelEntity> { prefer(it) }
            .thenByDescending { ChannelFacets.of(it.matchName).qualityRank }
            .thenBy { sourcePlace[it.sourceId] ?: Int.MAX_VALUE }
            .thenBy { it.sortOrder }
            .thenBy { it.id }
    }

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
    private val seen = ArrayList<SeenGroup>()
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
            seen.clear()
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
        val entries = ArrayList<Any>()
        val fresh = ArrayList<SeenGroup>()
        val freshMembers = ArrayList<MutableList<ChannelEntity>>()
        for (ch in rows) {
            val base = ChannelGrouping.baseKey(ch)
            if (base == null) {
                entries += ch
                continue
            }
            val country = ChannelGrouping.countryOf(ch)
            if (seen.any { it.base == base && it.accepts(country) }) continue
            val idx = fresh.indexOfFirst { it.base == base && it.accepts(country) }
            if (idx < 0) {
                fresh += SeenGroup(base, hashSetOf(country))
                freshMembers += ArrayList<ChannelEntity>().also { it += ch }
                entries += freshMembers.lastIndex
            } else {
                freshMembers[idx] += ch
                fresh[idx].countries += country
            }
        }
        seen += fresh
        return entries.map { entry ->
            val primary = if (entry is Int) ChannelGrouping.pickPrimary(freshMembers[entry], sourceOrder, prefer) else entry as ChannelEntity
            primary.copy(number = nextNumber++)
        }
    }
}
