package tv.own.owntv.core.live

import tv.own.owntv.core.database.dao.ChannelAssignmentDao
import tv.own.owntv.core.database.dao.LogicalChannelDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.ChannelSourceEntity
import tv.own.owntv.core.database.entity.ChannelSourcePinEntity
import tv.own.owntv.core.database.entity.LogicalChannelEntity
import tv.own.owntv.core.model.LiveSource
import tv.own.owntv.core.model.LiveSourcePreferences

/**
 * Read-only source list + selection-memory access for one logical channel (Phase 1.2). This is the
 * only Core API UI/player should use for a channel's streams; URLs, headers, DRM, catch-up and
 * quality never live on the logical row.
 */
class ChannelSourceReader(
    private val logicalChannelDao: LogicalChannelDao,
    private val assignmentDao: ChannelAssignmentDao,
    private val sourceDao: SourceDao,
) {
    suspend fun preferences(channelId: Long): LiveSourcePreferences? {
        val channel = logicalChannelDao.getById(channelId) ?: return null
        return preferencesFrom(channel, assignmentDao.pinsForChannel(channelId), assignmentDao.stateForChannel(channelId))
    }

    suspend fun sourcesForChannel(channelId: Long): List<LiveSource> {
        val channel = logicalChannelDao.getById(channelId) ?: return emptyList()
        val prefs = preferences(channelId)
        return sourcesForChannel(channel, prefs, assignmentDao.sourcesForChannel(channelId), assignmentDao.pinsForChannel(channelId))
    }

    /** Bulk variant for read models: returns LiveSources grouped by logical channel id (one query per batch). */
    suspend fun sourcesForChannels(channelIds: List<Long>): Map<Long, List<LiveSource>> {
        if (channelIds.isEmpty()) return emptyMap()
        val channels = channelIds.chunked(500).flatMap { logicalChannelDao.findByIds(it) }.associateBy { it.id }
        val sources = channelIds.chunked(500).flatMap { assignmentDao.sourcesForChannels(it) }.groupBy { it.channelId }
        val pins = channelIds.chunked(500).flatMap { assignmentDao.pinsForChannels(it) }.groupBy { it.channelId }
        val states = channelIds.chunked(500).flatMap { assignmentDao.statesForChannels(it) }.associateBy { it.channelId }
        val playlistNames = sources.values.flatten().map { it.sourceId }.distinct()
            .mapNotNull { id -> sourceDao.getById(id)?.let { id to it.name } }
            .toMap()
        val result = LinkedHashMap<Long, List<LiveSource>>(channelIds.size)
        for (id in channelIds) {
            val channel = channels[id] ?: continue
            val channelPins = pins[id].orEmpty()
            val state = states[id]
            val prefs = preferencesFrom(channel, channelPins, state)
            result[id] = sourcesForChannel(channel, prefs, sources[id].orEmpty(), channelPins, playlistNames)
        }
        return result
    }

    private suspend fun preferencesFrom(
        channel: LogicalChannelEntity,
        pins: List<ChannelSourcePinEntity>,
        state: tv.own.owntv.core.database.entity.ChannelSourceStateEntity?,
    ): LiveSourcePreferences {
        val pin = pins.firstOrNull { it.mode == ChannelSourcePinEntity.MODE_PIN }
        val pinnedRow = pin?.sourceRowId ?: pin?.let { p ->
            p.sourceId?.let { sid -> assignmentDao.sourcesForChannel(channel.id).firstOrNull { it.sourceId == sid && (p.identityKey == null || it.identityKey == p.identityKey) }?.id }
        }
        // After backup import/restore the remembered row id is cleared (source rows are rebuilt), while
        // the portable provider sourceId survives: resolve it back to a current row when available.
        val rememberedRow = state?.lastGoodSourceRowId ?: state?.lastGoodSourceId?.let { sid ->
            val rows = assignmentDao.sourcesForChannel(channel.id)
            (rows.firstOrNull { it.sourceId == sid && it.enabled } ?: rows.firstOrNull { it.sourceId == sid })?.id
        }
        return LiveSourcePreferences(
            channelId = channel.id,
            primarySourceRowId = channel.primarySourceId,
            preferredSourceRowId = channel.preferredSourceId ?: pinnedRow,
            pinnedSourceRowId = pinnedRow,
            rememberedSourceRowId = rememberedRow,
            rememberedProviderSourceId = state?.lastGoodSourceId,
            rememberedAt = state?.lastGoodAt ?: 0L,
        )
    }

    private suspend fun sourcesForChannel(
        channel: LogicalChannelEntity,
        prefs: LiveSourcePreferences?,
        sources: List<tv.own.owntv.core.database.entity.ChannelSourceEntity>,
        pins: List<ChannelSourcePinEntity>,
        playlistNames: Map<Long, String>? = null,
    ): List<LiveSource> {
        val pinnedIds = pins.filter { it.mode == ChannelSourcePinEntity.MODE_PIN }.mapNotNull { it.sourceRowId }.toSet()
        val names = playlistNames ?: sources.map { it.sourceId }.distinct()
            .mapNotNull { id -> sourceDao.getById(id)?.let { id to it.name } }
            .toMap()
        return sources.map { s ->
            val isPinned = s.id in pinnedIds || prefs?.pinnedSourceRowId == s.id
            LiveSource(
                sourceRowId = s.id,
                channelId = channel.id,
                sourceId = s.sourceId,
                playlistName = names[s.sourceId],
                name = s.name,
                providerName = s.providerName,
                logoUrl = s.logoUrl,
                streamUrl = s.streamUrl,
                remoteId = s.remoteId,
                epgChannelId = s.epgChannelId,
                number = s.number,
                sortOrder = s.sortOrder,
                categoryId = s.categoryId,
                catchup = s.catchup,
                catchupDays = s.catchupDays,
                catchupSource = s.catchupSource,
                catchupType = s.catchupType,
                catchupCorrectionMin = s.catchupCorrectionMin,
                httpHeaders = s.httpHeaders,
                drmConfig = s.drmConfig,
                manifestType = s.manifestType,
                directSource = s.directSource,
                enabled = s.enabled,
                identityKey = s.identityKey,
                isPrimary = channel.primarySourceId == s.id,
                isPreferred = (channel.preferredSourceId ?: prefs?.pinnedSourceRowId) == s.id,
                isPinned = isPinned,
                isRememberedGood = prefs?.rememberedSourceRowId == s.id,
            )
        }
    }
}

/** Adapter from the read-model source DTO back to a source entity for legacy URL/recording helpers. */
fun LiveSource.toChannelSourceEntity(): ChannelSourceEntity = ChannelSourceEntity(
    id = sourceRowId,
    channelId = channelId,
    sourceId = sourceId,
    remoteId = remoteId,
    name = name,
    logoUrl = logoUrl,
    streamUrl = streamUrl,
    epgChannelId = epgChannelId,
    number = number,
    sortOrder = sortOrder,
    categoryId = categoryId,
    catchup = catchup,
    catchupDays = catchupDays,
    catchupSource = catchupSource,
    catchupType = catchupType,
    catchupCorrectionMin = catchupCorrectionMin,
    httpHeaders = httpHeaders,
    drmConfig = drmConfig,
    manifestType = manifestType,
    directSource = directSource,
    providerName = providerName,
    enabled = enabled,
    identityKey = identityKey,
)
