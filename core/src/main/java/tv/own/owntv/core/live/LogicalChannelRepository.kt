package tv.own.owntv.core.live

import androidx.paging.PagingSource
import androidx.paging.PagingState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import tv.own.owntv.core.content.AdultCategoryClassifier
import tv.own.owntv.core.content.SearchReader
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.customize.seals
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.ChannelAssignmentDao
import tv.own.owntv.core.database.dao.LogicalChannelDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.entity.ChannelSourceEntity
import tv.own.owntv.core.database.entity.ContentOrderEntity
import tv.own.owntv.core.database.entity.LogicalChannelEntity
import tv.own.owntv.core.database.entity.nameKeyOf
import tv.own.owntv.core.model.LiveChannelRef
import tv.own.owntv.core.model.LiveChannelRow
import tv.own.owntv.core.model.LiveSource
import tv.own.owntv.core.model.LiveSourcePreferences
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.repository.ActiveProfileSources

/** One row of the logical Customize snapshot, including hidden state, linked folders and order slots. */
data class LogicalCustomizeRow(
    val row: LiveChannelRow,
    /** Item-level hide only (hiddenItems keys). Category hiding/sealing is reported separately below. */
    val hidden: Boolean,
    val hiddenKeys: List<String> = emptyList(),
    val manualPosition: Int? = null,
    val memberPosition: Int? = null,
    /** Union of linked folders (legacy convenience); prefer [linkedFoldersByCustom]/[isLinkedInCustom]. */
    val linkedFolderIds: Set<Long> = emptySet(),
    val linkedFoldersByCustom: Map<String, Set<Long>> = emptyMap(),
    /** Base (provider/original) name even when the logical entity has no originalName stored. */
    val baseName: String = row.channel.originalName ?: row.channel.name,
    val displayName: String = row.channel.name,
    val renamed: Boolean = displayName != baseName,
    /** True when every category of the row is hidden (kids/adult or customized hidden folder). */
    val categoryHidden: Boolean = false,
    /** True when any category is behind a PIN lock (sealed) in the current session. */
    val sealed: Boolean = false,
) {
    fun isLinkedInCustom(customId: String): Boolean = linkedFoldersByCustom[customId]?.isNotEmpty() == true
}

/** Logical LIVE customize snapshot for Customize/locks/folders without App-side assembly. */
data class LogicalCustomizeSnapshot(
    val rows: List<LogicalCustomizeRow>,
    val hiddenKeys: Set<String> = emptySet(),
    val linkedFolders: Map<String, List<Long>> = emptyMap(),
    val manualOrder: Map<Long, Int> = emptyMap(),
    val memberPositions: Map<Long, Int> = emptyMap(),
)

/**
 * Logical-channel read model (full split Phase 1.2/1.3): lists, paging, counts, search, custom
 * categories/linked folders, manual order, direct-tune/EPG/category lookups and guide row candidates
 * all return one row per logical channel with active-playlist and profile visibility applied once.
 * Sources stay [LiveSource] lists inside [LiveChannelRow]; UI never treats a source row as identity.
 *
 * Ordering notes:
 * - `alpha=false` uses the provider/playlist order stored on the logical channel (`sortOrder,name`);
 *   `alpha=true` uses `nameKey,name`.
 * - A list with manual `content_order` rows (logical ids) keeps moved rows at their saved slot and
 *   lets the rest follow the natural order around them, matching the legacy slot algorithm.
 * - Hidden/sealed/kids category filtering runs after candidate loading and before pagination/slicing.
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

    private suspend fun contextKeyFor(key: LiveKey?): String? = when (key) {
        is LiveKey.Custom -> key.id
        LiveKey.Favorites -> ContentOrderEntity.FAV_CONTEXT
        is LiveKey.Folder -> categoryDao.getById(key.id)?.let { CustomizeKeys.category(it) }
        else -> null
    }

    /**
     * Visible logical rows for [active]'s active playlists. [query] searches logical FTS + aliases +
     * name substring; [key] selects All / Folder / Favorites / History / Catch-up / Custom list.
     */
    suspend fun visibleRows(
        profileId: Long,
        active: ActiveProfileSources,
        key: LiveKey? = null,
        query: String? = null,
        alpha: Boolean = false,
        limit: Int = 500,
    ): List<LiveChannelRow> {
        val sourceIds = active.liveSourceIds
        if (sourceIds.isEmpty() || profileId < 0) return emptyList()
        val vis = visibility(profileId, sourceIds)
        val q = query?.trim().orEmpty()
        val linked = if (key is LiveKey.Custom) vis.cust.foldersOf(key.id) else emptyList()
        val linkedIds = linked.ifEmpty { listOf(-1L) }
        val fetchLimit = if (q.isNotEmpty()) SEARCH_FETCH_LIMIT else ALL_FETCH_LIMIT
        val candidates: List<LogicalChannelEntity> = if (q.isNotEmpty()) {
            val fts = SearchReader.ftsQuery(q) ?: ""
            val nameKey = nameKeyOf(q)
            if (key is LiveKey.Custom) {
                channelDao.searchCustomCategoryChannels(profileId, key.id, sourceIds, linkedIds, fts, nameKey)
            } else {
                channelDao.searchList(fts, nameKey, sourceIds, fetchLimit)
            }
        } else when (key) {
            is LiveKey.Custom -> channelDao.customCategoryChannels(profileId, key.id, sourceIds, linkedIds)
            is LiveKey.Folder -> if (alpha) channelDao.pagingByCategoryAlpha(key.id).fetch(fetchLimit)
            else channelDao.pagingByCategory(key.id).fetch(fetchLimit)
            LiveKey.Favorites -> channelDao.pagingFavorites(profileId, sourceIds).fetch(fetchLimit)
            LiveKey.History -> channelDao.pagingHistory(profileId, sourceIds).fetch(fetchLimit)
            LiveKey.Catchup -> channelDao.pagingCatchup(sourceIds).fetch(fetchLimit)
            LiveKey.All, null -> if (alpha) channelDao.pagingAllAlpha(sourceIds).fetch(fetchLimit)
            else channelDao.pagingAllBySort(sourceIds).fetch(fetchLimit)
        }
        if (candidates.isEmpty()) return emptyList()
        val ids = candidates.map { it.id }.distinct()
        val links = channelDao.categoryLinks(ids).groupBy({ it.channelId }, { it.categoryId })
        val rawSources = ids.chunked(500).flatMap { assignmentDao.sourcesForChannels(it) }.groupBy { it.channelId }
        val liveSources = sourceReader.sourcesForChannels(ids)
        val visible = candidates.mapNotNull { ch ->
            val channelSources = rawSources[ch.id].orEmpty()
            if (channelSources.none { it.enabled && it.sourceId in vis.sourceIds }) return@mapNotNull null
            val keys = channelSources.flatMap { it.legacyItemKeys() }.toSet()
            val categories = links[ch.id].orEmpty().toSet()
            val logicalKey = CustomizeKeys.logicalChannel(ch)
            // movedFromOrigin: a channel moved out of a provider folder leaves only that folder.
            if (key is LiveKey.Folder && vis.cust.movedFromOrigin.isNotEmpty()) {
                val categoryKey = contextKeyFor(key)
                if (categoryKey != null && (keys + logicalKey).any { vis.cust.movedFromOrigin[it] == categoryKey }) return@mapNotNull null
            }
            if (!isLogicalChannelVisible(ch, categories, keys, vis.cust, vis.hiddenCategoryIds, key)) return@mapNotNull null
            val sources = liveSources[ch.id].orEmpty()
            val enabled = sources.filter { it.enabled }.ifEmpty { sources }
            val selected = selectSource(enabled)
            val epg = vis.cust.logicalEpgChannelId(ch, channelSources)
            val catchupSources = sources.filter { it.enabled && it.catchup }
            val displayName = vis.cust.logicalDisplayName(ch, keys)
            LiveChannelRow(
                channel = ch.toRef(displayName, epg, channelSources),
                sources = sources,
                selectedPreviewSource = selected,
                epgChannelId = epg,
                catchUpAvailable = catchupSources.isNotEmpty(),
                catchUpDays = catchupSources.maxOfOrNull { it.catchupDays } ?: 0,
                badges = sourceBadges(sources),
                categories = categories,
            )
        }
        val natural = if (key is LiveKey.Custom) {
            if (alpha) visible.sortedWith(compareBy({ it.channel.name.lowercase() }, { it.channel.channelId }))
            else visible.sortedWith(compareBy({ it.channel.sortOrder }, { it.channel.name.lowercase() }, { it.channel.channelId }))
        } else visible
        val contextKey = contextKeyFor(key)
        val manual = if (contextKey != null) channelDao.contentOrderPositions(profileId, contextKey).associate { it.itemId to it.position } else emptyMap()
        val positions = if (key is LiveKey.Custom) {
            val members = channelDao.customCategoryMemberPositions(profileId, key.id).associate { it.itemId to it.position }
            members + manual
        } else manual
        val ordered = orderWithManualPositions(natural, positions)
        return ordered.take(limit)
    }

    /** Visible logical channels (refs only) for [active]'s active playlists. */
    suspend fun visibleChannels(
        profileId: Long,
        active: ActiveProfileSources,
        key: LiveKey? = null,
        query: String? = null,
        alpha: Boolean = false,
        limit: Int = 500,
    ): List<LiveChannelRef> = visibleRows(profileId, active, key, query, alpha, limit).map { it.channel }

    /** PagingSource of logical rows with visibility/manual-order applied; pages are offset-keyed windows. */
    fun paging(
        profileId: Long,
        active: ActiveProfileSources,
        key: LiveKey? = null,
        query: String? = null,
        alpha: Boolean = false,
    ): PagingSource<Int, LiveChannelRow> = object : PagingSource<Int, LiveChannelRow>() {
        private var cached: List<LiveChannelRow>? = null
        override suspend fun load(params: PagingSource.LoadParams<Int>): PagingSource.LoadResult<Int, LiveChannelRow> {
            val offset = params.key ?: 0
            return try {
                val all = cached ?: visibleRows(profileId, active, key, query, alpha, limit = ALL_FETCH_LIMIT).also { cached = it }
                val page = all.drop(offset).take(params.loadSize)
                PagingSource.LoadResult.Page(
                    data = page,
                    prevKey = if (offset > 0) (offset - params.loadSize).coerceAtLeast(0) else null,
                    nextKey = if (offset + page.size < all.size) offset + page.size else null,
                )
            } catch (e: Exception) {
                PagingSource.LoadResult.Error(e)
            }
        }

        override fun getRefreshKey(state: PagingState<Int, LiveChannelRow>): Int? = null
    }

    /** Visible row count for a key/query (visibility applied, not just raw DAO counts). */
    suspend fun countVisible(
        profileId: Long,
        active: ActiveProfileSources,
        key: LiveKey? = null,
        query: String? = null,
    ): Int = visibleRows(profileId, active, key, query, limit = ALL_FETCH_LIMIT).size

    /** Reactive logical custom-category rows/count: recompute on active sources or customization changes. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeCustomCategoryRows(
        profileId: Long,
        active: Flow<ActiveProfileSources>,
        contextKey: String,
        limit: Int = ALL_FETCH_LIMIT,
    ): Flow<List<LiveChannelRow>> =
        combine(active, customize.observeVisible(profileId, MediaType.LIVE)) { sources, _ -> sources }
            .flatMapLatest { sources -> kotlinx.coroutines.flow.flow { emit(visibleRows(profileId, sources, LiveKey.Custom(contextKey), limit = limit)) } }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeCustomCategoryCount(
        profileId: Long,
        active: Flow<ActiveProfileSources>,
        contextKey: String,
    ): Flow<Int> = observeCustomCategoryRows(profileId, active, contextKey).map { it.size }

    /** Direct logical member ids of one custom category. */
    suspend fun customCategoryMemberIds(profileId: Long, contextKey: String): List<Long> =
        channelDao.customCategoryMemberIds(profileId, contextKey)

    /** Stable logical member keys of one custom category (LIVE: `ch:<identityKey>`). */
    suspend fun customCategoryMemberKeys(profileId: Long, contextKey: String): List<String> =
        channelDao.customCategoryMemberKeys(profileId, contextKey)

    /** Distinct logical channel count for one playlist source (never per source row). */
    suspend fun countForSource(sourceId: Long): Int = channelDao.countChannelsForSource(sourceId)

    /** Ordered logical ids snapshot for manual-order restore/relink of a folder/custom category list. */
    suspend fun orderedChannelIds(
        profileId: Long,
        active: ActiveProfileSources,
        key: LiveKey,
        alpha: Boolean = false,
        limit: Int = ALL_FETCH_LIMIT,
    ): List<Long> = visibleRows(profileId, active, key, alpha = alpha, limit = limit).map { it.channel.channelId }

    /** Member keys including logical, variant, legacy/source aliases and channel aliases. */
    suspend fun customCategoryMemberKeysWithAliases(profileId: Long, contextKey: String): List<String> =
        channelDao.customCategoryMemberKeysWithAliases(profileId, contextKey)

    /** Lock-aware logical custom-category count (hidden/sealed rows already excluded by visibility, plus optional excluded categories). */
    suspend fun customCategoryCount(
        profileId: Long,
        active: ActiveProfileSources,
        contextKey: String,
        excludedCategoryIds: Set<Long> = emptySet(),
    ): Int {
        val rows = visibleRows(profileId, active, LiveKey.Custom(contextKey), limit = ALL_FETCH_LIMIT)
        return if (excludedCategoryIds.isEmpty()) rows.size else rows.count { r -> r.categories.none { it in excludedCategoryIds } }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeCustomCategoryCount(
        profileId: Long,
        active: Flow<ActiveProfileSources>,
        contextKey: String,
        excludedCategoryIds: Flow<Set<Long>>,
    ): Flow<Int> = combine(active, customize.observeVisible(profileId, MediaType.LIVE), excludedCategoryIds) { sources, _, excluded ->
        sources to excluded
    }.flatMapLatest { (sources, excluded) ->
        kotlinx.coroutines.flow.flow { emit(customCategoryCount(profileId, sources, contextKey, excluded)) }
    }

    /**
     * Full-split LIVE customize snapshot: includes hidden rows, hidden keys, linked provider folders,
     * logical manual order (content_order) and custom-category membership positions.
     */
    suspend fun customizeSnapshot(
        profileId: Long,
        active: ActiveProfileSources,
        key: LiveKey? = null,
        query: String? = null,
        alpha: Boolean = false,
        limit: Int = ALL_FETCH_LIMIT,
    ): LogicalCustomizeSnapshot {
        val sourceIds = active.liveSourceIds
        if (sourceIds.isEmpty() || profileId < 0) return LogicalCustomizeSnapshot(emptyList())
        val cust = customize.observeVisible(profileId, MediaType.LIVE).first()
        val isKids = profileDao.getById(profileId)?.isKids == true
        val cats = categoryDao.observe(sourceIds, MediaType.LIVE).first()
        val hiddenCats = AdultCategoryClassifier.hiddenCategoryIds(cats, cust.hiddenCategories, isKids) - cust.shownLinkedFolderIds
        val q = query?.trim().orEmpty()
        val linked = if (key is LiveKey.Custom) cust.foldersOf(key.id) else emptyList()
        val linkedIds = linked.ifEmpty { listOf(-1L) }
        val fetchLimit = if (q.isNotEmpty()) SEARCH_FETCH_LIMIT else ALL_FETCH_LIMIT
        val candidates: List<LogicalChannelEntity> = if (q.isNotEmpty()) {
            val fts = SearchReader.ftsQuery(q) ?: ""
            val nameKey = nameKeyOf(q)
            if (key is LiveKey.Custom) channelDao.searchCustomCategoryChannels(profileId, key.id, sourceIds, linkedIds, fts, nameKey)
            else channelDao.searchList(fts, nameKey, sourceIds, fetchLimit)
        } else when (key) {
            is LiveKey.Custom -> channelDao.customCategoryChannels(profileId, key.id, sourceIds, linkedIds)
            is LiveKey.Folder -> if (alpha) channelDao.pagingByCategoryAlpha(key.id).fetch(fetchLimit)
            else channelDao.pagingByCategory(key.id).fetch(fetchLimit)
            LiveKey.Favorites -> channelDao.pagingFavorites(profileId, sourceIds).fetch(fetchLimit)
            LiveKey.History -> channelDao.pagingHistory(profileId, sourceIds).fetch(fetchLimit)
            LiveKey.Catchup -> channelDao.pagingCatchup(sourceIds).fetch(fetchLimit)
            LiveKey.All, null -> if (alpha) channelDao.pagingAllAlpha(sourceIds).fetch(fetchLimit)
            else channelDao.pagingAllBySort(sourceIds).fetch(fetchLimit)
        }
        val ids = candidates.map { it.id }.distinct()
        val links = if (ids.isEmpty()) emptyMap() else channelDao.categoryLinks(ids).groupBy({ it.channelId }, { it.categoryId })
        val rawSources = ids.chunked(500).flatMap { assignmentDao.sourcesForChannels(it) }.groupBy { it.channelId }
        val liveSources = sourceReader.sourcesForChannels(ids)
        val contextKey = contextKeyFor(key)
        val manual = if (contextKey != null) channelDao.contentOrderPositions(profileId, contextKey).associate { it.itemId to it.position } else emptyMap()
        val memberPositions = if (key is LiveKey.Custom) channelDao.customCategoryMemberPositions(profileId, key.id).associate { it.itemId to it.position } else emptyMap()
        val positions = if (key is LiveKey.Custom) memberPositions + manual else manual
        val rowsByChannel = candidates.mapNotNull { ch ->
            val channelSources = rawSources[ch.id].orEmpty()
            if (channelSources.none { it.enabled && it.sourceId in sourceIds }) return@mapNotNull null
            val keys = channelSources.flatMap { it.legacyItemKeys() }.toSet()
            val categories = links[ch.id].orEmpty().toSet()
            val logicalKey = CustomizeKeys.logicalChannel(ch)
            val hiddenKeys = buildList {
                if (logicalKey in cust.hiddenItems) add(logicalKey)
                keys.filterTo(mutableListOf()) { it in cust.hiddenItems }.forEach { add(it) }
            }
            val itemHidden = hiddenKeys.isNotEmpty()
            val sealedState = categories.any { it in cust.sealedCategoryIds } || (key != null && cust.seals(key))
            val categoryHidden = categories.isNotEmpty() &&
                categories.all { it in hiddenCats && it !in cust.sealedCategoryIds }
            val sources = liveSources[ch.id].orEmpty()
            val enabled = sources.filter { it.enabled }.ifEmpty { sources }
            val selected = selectSource(enabled)
            val epg = cust.logicalEpgChannelId(ch, channelSources)
            val catchupSources = sources.filter { it.enabled && it.catchup }
            val displayName = cust.logicalDisplayName(ch, keys)
            val baseName = ch.originalName ?: ch.name
            val linksByCustom = cust.linkedFolderIds.mapValues { (_, ids) -> ids.toSet() intersect categories }
                .filterValues { it.isNotEmpty() }
            LogicalCustomizeRow(
                row = LiveChannelRow(
                    channel = ch.toRef(displayName, epg, channelSources),
                    sources = sources,
                    selectedPreviewSource = selected,
                    epgChannelId = epg,
                    catchUpAvailable = catchupSources.isNotEmpty(),
                    catchUpDays = catchupSources.maxOfOrNull { it.catchupDays } ?: 0,
                    badges = sourceBadges(sources),
                    categories = categories,
                ),
                hidden = itemHidden,
                hiddenKeys = hiddenKeys,
                manualPosition = positions[ch.id],
                memberPosition = memberPositions[ch.id],
                linkedFolderIds = linksByCustom.values.flatten().toSet(),
                linkedFoldersByCustom = linksByCustom,
                baseName = baseName,
                displayName = displayName,
                renamed = displayName != baseName,
                categoryHidden = categoryHidden,
                sealed = sealedState,
            )
        }
        val natural = if (key is LiveKey.Custom) {
            if (alpha) rowsByChannel.sortedWith(compareBy({ it.row.channel.name.lowercase() }, { it.row.channel.channelId }))
            else rowsByChannel.sortedWith(compareBy({ it.row.channel.sortOrder }, { it.row.channel.name.lowercase() }, { it.row.channel.channelId }))
        } else rowsByChannel
        val ordered = orderWithManualPositions(natural.map { it.row }, positions)
        val byId = rowsByChannel.associateBy { it.row.channel.channelId }
        return LogicalCustomizeSnapshot(
            rows = ordered.mapNotNull { byId[it.channel.channelId] }.take(limit),
            hiddenKeys = cust.hiddenItems.keys,
            linkedFolders = cust.linkedFolderIds,
            manualOrder = positions,
            memberPositions = memberPositions,
        )
    }

    /** PagingSource over [customizeSnapshot] rows (includes hidden rows); cached per PagingSource window. */
    fun customizePaging(
        profileId: Long,
        active: ActiveProfileSources,
        key: LiveKey? = null,
        query: String? = null,
        alpha: Boolean = false,
    ): PagingSource<Int, LogicalCustomizeRow> = object : PagingSource<Int, LogicalCustomizeRow>() {
        private var cached: List<LogicalCustomizeRow>? = null
        override suspend fun load(params: PagingSource.LoadParams<Int>): PagingSource.LoadResult<Int, LogicalCustomizeRow> {
            val offset = params.key ?: 0
            return try {
                val all = cached ?: customizeSnapshot(profileId, active, key, query, alpha, ALL_FETCH_LIMIT)
                    .rows.also { cached = it }
                val page = all.drop(offset).take(params.loadSize)
                PagingSource.LoadResult.Page(
                    data = page,
                    prevKey = if (offset > 0) (offset - params.loadSize).coerceAtLeast(0) else null,
                    nextKey = if (offset + page.size < all.size) offset + page.size else null,
                )
            } catch (e: Exception) {
                PagingSource.LoadResult.Error(e)
            }
        }

        override fun getRefreshKey(state: PagingState<Int, LogicalCustomizeRow>): Int? = null
    }

    fun favoriteCount(profileId: Long, sourceIds: List<Long>): Flow<Int> = channelDao.countFavorites(profileId, sourceIds)
    fun historyCount(profileId: Long, sourceIds: List<Long>): Flow<Int> = channelDao.countHistory(profileId, sourceIds)
    fun catchupCount(sourceIds: List<Long>): Flow<Int> = channelDao.observeCatchupCount(sourceIds)
    fun allCount(sourceIds: List<Long>): Flow<Int> = channelDao.countAll(sourceIds)
    fun categoryCounts(sourceIds: List<Long>) = channelDao.observeCountsByCategory(sourceIds)

    suspend fun logicalEntity(channelId: Long): LogicalChannelEntity? = channelDao.getById(channelId)

    /** Full-split identity lookup returning the user-facing logical ref. */
    suspend fun findByIdentityKey(identityKey: String): LiveChannelRef? =
        channelDao.findByIdentityKey(identityKey)?.let { channelRef(it.id) }

    /** Recently watched logical rows paired with their watchedAt timestamps (in history order). */
    suspend fun recentlyWatchedRows(
        profileId: Long,
        active: ActiveProfileSources,
        limit: Int = ALL_FETCH_LIMIT,
    ): List<Pair<LiveChannelRow, Long>> {
        val history = channelDao.recentlyWatchedWithTimestamp(profileId, limit).first()
        if (history.isEmpty()) return emptyList()
        val rows = visibleRows(profileId, active, LiveKey.History, limit = limit)
            .associateBy { it.channel.channelId }
        return history.mapNotNull { h -> rows[h.channel.id]?.let { it to h.watchedAt } }
    }

    suspend fun sourceEntities(channelId: Long): List<ChannelSourceEntity> = assignmentDao.sourcesForChannel(channelId)

    suspend fun channelRef(channelId: Long): LiveChannelRef? {
        val ch = channelDao.getById(channelId) ?: return null
        val sources = assignmentDao.sourcesForChannel(channelId)
        return ch.toRef(
            displayName = ch.name,
            epg = ch.epgChannelId ?: sources.firstNotNullOfOrNull { src -> src.epgChannelId?.takeIf { it.isNotBlank() } },
            sources = sources,
        )
    }

    suspend fun channelRow(profileId: Long, channelId: Long): LiveChannelRow? {
        val ch = channelDao.getById(channelId) ?: return null
        val cust = customize.observeVisible(profileId, MediaType.LIVE).first()
        val raw = assignmentDao.sourcesForChannel(channelId)
        val live = sourceReader.sourcesForChannel(channelId)
        val keys = raw.flatMap { it.legacyItemKeys() }.toSet()
        val enabled = live.filter { it.enabled }.ifEmpty { live }
        val selected = selectSource(enabled)
        val epg = cust.logicalEpgChannelId(ch, raw)
        val catchup = live.filter { it.enabled && it.catchup }
        return LiveChannelRow(
            channel = ch.toRef(cust.logicalDisplayName(ch, keys), epg, raw),
            sources = live,
            selectedPreviewSource = selected,
            epgChannelId = epg,
            catchUpAvailable = catchup.isNotEmpty(),
            catchUpDays = catchup.maxOfOrNull { it.catchupDays } ?: 0,
            badges = sourceBadges(live),
            categories = channelDao.categoryIds(channelId).toSet(),
        )
    }

    /** Visible guide candidate rows (channels with an EPG binding unless [includeWithoutGuide]). */
    suspend fun guideRows(
        profileId: Long,
        active: ActiveProfileSources,
        includeWithoutGuide: Boolean = false,
        query: String? = null,
        limit: Int = 500,
    ): List<LiveChannelRow> = visibleRows(profileId, active, LiveKey.All, query, alpha = false, limit = limit)
        .filter { includeWithoutGuide || !it.epgChannelId.isNullOrEmpty() }

    /** Unfiltered direct-tune lookup by logical channel number across [sourceIds]. */
    suspend fun lookupByNumber(sourceIds: List<Long>, number: Int): List<LiveChannelRef> =
        channelDao.findByNumber(sourceIds, number).mapNotNull { channelRef(it.id) }

    suspend fun lookupRowsByNumber(sourceIds: List<Long>, number: Int): List<LiveChannelRow> =
        channelDao.findByNumber(sourceIds, number).mapNotNull { ch ->
            val sources = assignmentDao.sourcesForChannel(ch.id)
            val live = sourceReader.sourcesForChannel(ch.id)
            val epg = ch.epgChannelId ?: sources.firstNotNullOfOrNull { src -> src.epgChannelId?.takeIf { it.isNotBlank() } }
            LiveChannelRow(
                channel = ch.toRef(ch.name, epg, sources),
                sources = live,
                selectedPreviewSource = selectSource(live.filter { it.enabled }.ifEmpty { live }),
                epgChannelId = epg,
                catchUpAvailable = live.any { it.enabled && it.catchup },
                catchUpDays = live.filter { it.enabled && it.catchup }.maxOfOrNull { it.catchupDays } ?: 0,
                badges = sourceBadges(live),
                categories = channelDao.categoryIds(ch.id).toSet(),
            )
        }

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

    /** Single source-selection order shared by rows and `channelRow` (matches LiveTunePlanner). */
    private fun selectSource(enabled: List<LiveSource>): LiveSource? =
        enabled.firstOrNull { it.isPinned }
            ?: enabled.firstOrNull { it.isPreferred }
            ?: enabled.firstOrNull { it.isPrimary }
            ?: enabled.firstOrNull { it.isRememberedGood }
            ?: enabled.firstOrNull()

    private fun sourceBadges(sources: List<LiveSource>): List<String> = buildList {
        sources.filter { it.enabled }.forEach { source ->
            source.playlistName?.takeIf { it.isNotBlank() }?.let { if (it !in this) add(it) }
            ProviderTags.parse(source.providerName ?: source.name).tags.forEach { tag ->
                val label = tag.takeIf { it.isNotBlank() } ?: return@forEach
                if (label !in this && size < 4) add(label)
            }
        }
    }.take(4)

    private fun orderWithManualPositions(
        rows: List<LiveChannelRow>,
        positions: Map<Long, Int>,
    ): List<LiveChannelRow> {
        if (positions.isEmpty()) return rows
        data class Slot(val row: LiveChannelRow, val slot: Int, val group: Int, val tie: Int)
        val moved = rows.filter { it.channel.channelId in positions }
            .sortedWith(compareBy({ positions.getValue(it.channel.channelId) }, { it.channel.channelId }))
            .mapIndexed { index, row ->
                val pos = positions.getValue(row.channel.channelId)
                Slot(row, pos - index, group = 0, tie = pos)
            }
        val rest = rows.filter { it.channel.channelId !in positions }
            .mapIndexed { index, row -> Slot(row, index, group = 1, tie = 0) }
        return (moved + rest).sortedWith(compareBy({ it.slot }, { it.group }, { it.tie })).map { it.row }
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

    private companion object {
        const val ALL_FETCH_LIMIT = 10_000
        const val SEARCH_FETCH_LIMIT = 5_000
    }
}
