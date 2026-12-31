package tv.own.owntv.core.live

import androidx.paging.PagingSource
import kotlinx.coroutines.flow.first
import tv.own.owntv.core.content.AdultCategoryClassifier
import tv.own.owntv.core.content.SearchReader
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.ChannelAssignmentDao
import tv.own.owntv.core.database.dao.LogicalChannelDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.entity.ChannelSourceEntity
import tv.own.owntv.core.database.entity.LogicalChannelEntity
import tv.own.owntv.core.database.entity.nameKeyOf
import tv.own.owntv.core.model.LiveChannelRef
import tv.own.owntv.core.model.LiveSource
import tv.own.owntv.core.model.LiveSourcePreferences
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.repository.ActiveProfileSources

/**
 * Logical-channel read model for the app's next phase (Phase 1.2): lists/search/lookups return one
 * [LiveChannelRef] per user-facing channel, with active-playlist visibility and the profile's
 * hidden items/categories, kids filter and PIN-sealed categories applied once here instead of in
 * each screen. Sources and selection memory are exposed separately via [ChannelSourceReader].
 *
 * TODO(fullsplit): custom-category lists still go through legacy CustomCategoryDao until Phase 1.4;
 * `LiveKey.Custom` returns empty here rather than leaking source rows.
 */
class LogicalChannelRepository(
    private val channelDao: LogicalChannelDao,
    private val assignmentDao: ChannelAssignmentDao,
    private val categoryDao: CategoryDao,
    private val profileDao: ProfileDao,
    private val customize: CustomizationStore,
    private val sourceReader: ChannelSourceReader,
) {
    private data class Visibility(
        val cust: SectionCustomizations,
        val hiddenCategoryIds: Set<Long>,
        val sourceIds: List<Long>,
    )

    private suspend fun visibility(profileId: Long, sourceIds: List<Long>): Visibility {
        val cust = customize.observeVisible(profileId, MediaType.LIVE).first()
        val isKids = profileDao.getById(profileId)?.isKids == true
        val categories = if (sourceIds.isEmpty()) emptyList() else categoryDao.observe(sourceIds, MediaType.LIVE).first()
        val hidden = AdultCategoryClassifier.hiddenCategoryIds(categories, cust.hiddenCategories, isKids) - cust.shownLinkedFolderIds
        return Visibility(cust, hidden, sourceIds)
    }

    private suspend fun <T : Any> PagingSource<Int, T>.fetch(limit: Int): List<T> =
        (load(PagingSource.LoadParams.Refresh(0, limit.coerceAtLeast(1), false)) as? PagingSource.LoadResult.Page<Int, T>)?.data.orEmpty()

    /**
     * Visible logical channels for [active]'s active playlists, keyed on [key], optional [query]
     * (logical FTS + aliases + substring), [alpha] order for All/Folder, bounded by [limit].
     */
    suspend fun visibleChannels(
        profileId: Long,
        active: ActiveProfileSources,
        key: LiveKey? = null,
        query: String? = null,
        alpha: Boolean = false,
        limit: Int = 500,
    ): List<LiveChannelRef> {
        val sourceIds = active.liveSourceIds
        if (sourceIds.isEmpty() || profileId < 0) return emptyList()
        val vis = visibility(profileId, sourceIds)
        val q = query?.trim().orEmpty()
        val candidates: List<LogicalChannelEntity> = if (q.isNotEmpty()) {
            val fts = SearchReader.ftsQuery(q)
            if (fts != null) channelDao.searchList(fts, nameKeyOf(q), sourceIds, limit)
            else channelDao.searchList("", nameKeyOf(q), sourceIds, limit)
        } else when (key) {
            is LiveKey.Folder -> if (alpha) channelDao.pagingByCategoryAlpha(key.id).fetch(limit)
            else channelDao.pagingByCategory(key.id).fetch(limit)
            LiveKey.Favorites -> channelDao.pagingFavorites(profileId, sourceIds).fetch(limit)
            LiveKey.History -> channelDao.pagingHistory(profileId, sourceIds).fetch(limit)
            LiveKey.Catchup -> channelDao.pagingCatchup(sourceIds).fetch(limit)
            is LiveKey.Custom -> emptyList()
            LiveKey.All, null -> if (alpha) channelDao.pagingAllAlpha(sourceIds).fetch(limit)
            else channelDao.pagingAllBySort(sourceIds).fetch(limit)
        }
        if (candidates.isEmpty()) return emptyList()
        val ids = candidates.map { it.id }
        val links = channelDao.categoryLinks(ids).groupBy({ it.channelId }, { it.categoryId })
        val sources = ids.chunked(500).flatMap { assignmentDao.sourcesForChannels(it) }.groupBy { it.channelId }
        return candidates.mapNotNull { ch ->
            val channelSources = sources[ch.id].orEmpty()
            val keys = channelSources.flatMap { it.legacyItemKeys() }.toSet()
            val categories = links[ch.id].orEmpty().toSet()
            if (!isLogicalChannelVisible(ch, categories, keys, vis.cust, vis.hiddenCategoryIds, key)) return@mapNotNull null
            ch.toRef(
                displayName = vis.cust.logicalDisplayName(ch, keys),
                epg = vis.cust.logicalEpgChannelId(ch, channelSources),
                sources = channelSources,
            )
        }.take(limit)
    }

    suspend fun channelRef(channelId: Long): LiveChannelRef? {
        val ch = channelDao.getById(channelId) ?: return null
        val sources = assignmentDao.sourcesForChannel(channelId)
        return ch.toRef(
            displayName = ch.name,
            epg = ch.epgChannelId ?: sources.firstNotNullOfOrNull { src -> src.epgChannelId?.takeIf { it.isNotBlank() } },
            sources = sources,
        )
    }

    /** Unfiltered direct-tune lookup by logical channel number across [sourceIds]. */
    suspend fun lookupByNumber(sourceIds: List<Long>, number: Int): List<LiveChannelRef> =
        channelDao.findByNumber(sourceIds, number).mapNotNull { channelRef(it.id) }

    /** EPG lookup by explicit per-source or logical guide ids. */
    suspend fun lookupByEpg(sourceIds: List<Long>, epgKeys: List<String>): List<LiveChannelRef> =
        channelDao.byEpgKeys(sourceIds, epgKeys).mapNotNull { channelRef(it.id) }

    suspend fun sources(channelId: Long): List<LiveSource> = sourceReader.sourcesForChannel(channelId)

    suspend fun sourcePreferences(channelId: Long): LiveSourcePreferences? = sourceReader.preferences(channelId)

    /** The guide id for [channelId] after manual override / per-channel match / auto binding. */
    suspend fun epgChannelIdFor(profileId: Long, channelId: Long): String? {
        val ch = channelDao.getById(channelId) ?: return null
        val cust = customize.observeVisible(profileId, MediaType.LIVE).first()
        return cust.logicalEpgChannelId(ch, assignmentDao.sourcesForChannel(channelId))
    }

    suspend fun displayNameFor(profileId: Long, channelId: Long): String? {
        val ch = channelDao.getById(channelId) ?: return null
        val cust = customize.observeVisible(profileId, MediaType.LIVE).first()
        val keys = assignmentDao.sourcesForChannel(channelId).flatMap { it.legacyItemKeys() }.toSet()
        return cust.logicalDisplayName(ch, keys)
    }

    suspend fun isVisible(
        profileId: Long,
        active: ActiveProfileSources,
        channelId: Long,
        key: LiveKey? = null,
    ): Boolean {
        val sourceIds = active.liveSourceIds
        if (sourceIds.isEmpty()) return false
        val ch = channelDao.getById(channelId) ?: return false
        if (assignmentDao.sourcesForChannel(channelId).none { it.sourceId in sourceIds && it.enabled }) return false
        val vis = visibility(profileId, sourceIds)
        val categories = channelDao.categoryIds(channelId).toSet()
        val keys = assignmentDao.sourcesForChannel(channelId).flatMap { it.legacyItemKeys() }.toSet()
        return isLogicalChannelVisible(ch, categories, keys, vis.cust, vis.hiddenCategoryIds, key)
    }

    private fun LogicalChannelEntity.toRef(
        displayName: String,
        epg: String?,
        sources: List<ChannelSourceEntity>,
    ) = LiveChannelRef(
        channelId = id,
        identityKey = identityKey,
        name = displayName,
        originalName = originalName,
        number = number,
        logoUrl = logoUrl,
        epgChannelId = epg,
        sortOrder = sortOrder,
        sourceCount = sources.count { it.enabled },
        primarySourceId = primarySourceId,
        preferredSourceId = preferredSourceId,
        catchup = catchup,
        catchupDays = catchupDays,
    )
}
