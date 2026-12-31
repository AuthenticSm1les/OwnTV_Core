package tv.own.owntv.core.live

import tv.own.owntv.core.database.dao.ChannelAssignmentDao
import tv.own.owntv.core.database.dao.LogicalChannelDao
import tv.own.owntv.core.database.dao.SourceDao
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
        val pin = assignmentDao.pinsForChannel(channelId)
            .firstOrNull { it.mode == ChannelSourcePinEntity.MODE_PIN }
        val state = assignmentDao.stateForChannel(channelId)
        val pinnedRow = pin?.sourceRowId ?: pin?.let { p ->
            p.sourceId?.let { sid -> assignmentDao.sourcesForChannel(channelId).firstOrNull { it.sourceId == sid && (p.identityKey == null || it.identityKey == p.identityKey) }?.id }
        }
        return LiveSourcePreferences(
            channelId = channelId,
            primarySourceRowId = channel.primarySourceId,
            preferredSourceRowId = channel.preferredSourceId ?: pinnedRow,
            pinnedSourceRowId = pinnedRow,
            rememberedSourceRowId = state?.lastGoodSourceRowId,
            rememberedProviderSourceId = state?.lastGoodSourceId,
            rememberedAt = state?.lastGoodAt ?: 0L,
        )
    }

    suspend fun sourcesForChannel(channelId: Long): List<LiveSource> {
        val channel = logicalChannelDao.getById(channelId) ?: return emptyList()
        val prefs = preferences(channelId)
        return sourcesForChannel(channel, prefs, assignmentDao.sourcesForChannel(channelId), assignmentDao.pinsForChannel(channelId))
    }

    /** Bulk variant for read models: returns LiveSources grouped by logical channel id. */
    suspend fun sourcesForChannels(channelIds: List<Long>): Map<Long, List<LiveSource>> {
        if (channelIds.isEmpty()) return emptyMap()
        val channels = logicalChannelDao.findByIds(channelIds).associateBy { it.id }
        val sources = channelIds.chunked(500).flatMap { assignmentDao.sourcesForChannels(it) }.groupBy { it.channelId }
        val result = LinkedHashMap<Long, List<LiveSource>>(channelIds.size)
        for (id in channelIds) {
            val channel = channels[id] ?: continue
            val prefs = preferences(id)
            result[id] = sourcesForChannel(channel, prefs, sources[id].orEmpty(), assignmentDao.pinsForChannel(id))
        }
        return result
    }

    private suspend fun sourcesForChannel(
        channel: LogicalChannelEntity,
        prefs: LiveSourcePreferences?,
        sources: List<tv.own.owntv.core.database.entity.ChannelSourceEntity>,
        pins: List<ChannelSourcePinEntity>,
    ): List<LiveSource> {
        val pinnedIds = pins.filter { it.mode == ChannelSourcePinEntity.MODE_PIN }.mapNotNull { it.sourceRowId }.toSet()
        val playlistNames = sources.map { it.sourceId }.distinct()
            .mapNotNull { id -> sourceDao.getById(id)?.let { id to it.name } }
            .toMap()
        return sources.map { s ->
            val isPinned = s.id in pinnedIds || prefs?.pinnedSourceRowId == s.id
            LiveSource(
                sourceRowId = s.id,
                channelId = channel.id,
                sourceId = s.sourceId,
                playlistName = playlistNames[s.sourceId],
                name = s.name,
                providerName = s.providerName,
                logoUrl = s.logoUrl,
                streamUrl = s.streamUrl,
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
