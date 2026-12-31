package tv.own.owntv.core.live

import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.resolveStreamUrl
import tv.own.owntv.core.model.LiveSource
import tv.own.owntv.core.model.ResolvedLiveSource
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.stalker.StreamUrlResolver

/**
 * Resolves one logical channel's [LiveSource] into a concrete playable [ResolvedLiveSource] at tune
 * time (full split Phase 1.2/2). Pure string/M3U/Xtream URLs come from the stored row; Stalker's
 * per-play `create_link` (and any provider-specific dynamic URL hook) is resolved here rather than
 * persisted. The logical channel id stays the identity; nothing about the source overrides it.
 */
class LiveSourceResolver(
    private val sourceDao: SourceDao,
    private val streamUrls: StreamUrlResolver,
) {
    suspend fun resolve(
        channelId: Long,
        source: LiveSource,
        dynamic: (suspend (LiveSource) -> String?)? = null,
    ): ResolvedLiveSource? {
        if (!source.enabled || source.channelId != channelId) return null
        val sourceEntity = sourceDao.getById(source.sourceId)
        val url = dynamic?.invoke(source)?.takeIf { it.isNotBlank() } ?: when (sourceEntity?.type) {
            SourceType.STALKER -> runCatching {
                streamUrls.resolve(sourceEntity, source.remoteId ?: source.streamUrl)
            }.getOrNull()
            SourceType.M3U, SourceType.XTREAM -> resolveStreamUrl(source.streamUrl, sourceEntity)
            else -> source.streamUrl
        }
        if (url.isNullOrBlank()) return null
        return ResolvedLiveSource(
            channelId = channelId,
            sourceRowId = source.sourceRowId,
            sourceId = source.sourceId,
            providerName = source.playlistName ?: source.providerName,
            url = url,
            httpHeaders = source.httpHeaders,
            drmConfig = source.drmConfig,
            manifestType = source.manifestType,
            directSource = source.directSource,
            catchup = source.catchup,
            catchupDays = source.catchupDays,
            catchupSource = source.catchupSource,
            catchupType = source.catchupType,
            catchupCorrectionMin = source.catchupCorrectionMin,
            remoteId = source.remoteId,
            rawUrl = source.streamUrl,
        )
    }
}
