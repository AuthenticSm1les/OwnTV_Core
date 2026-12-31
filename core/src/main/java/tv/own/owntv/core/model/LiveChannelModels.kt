package tv.own.owntv.core.model

import androidx.compose.runtime.Immutable
import tv.own.owntv.core.database.entity.ChannelEntity

/**
 * Full-split read/tuning DTOs (v60 / Phase 1.2).
 *
 * A [LiveChannelRef] is the only user-facing Live TV channel shape; its streams are [LiveSource]
 * rows and are resolved into [ResolvedLiveSource] only at tune time. `TuneRequest`/`TunePlan` are
 * the seam player-core's LiveTunePlanner (Phase 2) consumes.
 */
@Immutable
data class LiveChannelRef(
    val channelId: Long,
    val identityKey: String,
    val name: String,
    val originalName: String? = null,
    val number: Int? = null,
    val logoUrl: String? = null,
    val epgChannelId: String? = null,
    val sortOrder: Int = 0,
    val sourceCount: Int = 0,
    val primarySourceId: Long? = null,
    val preferredSourceId: Long? = null,
    val catchup: Boolean = false,
    val catchupDays: Int = 0,
)

/**
 * A visible logical-channel row for lists: the channel ref plus its sources, the source selected for
 * preview/next action, resolved guide key, catch-up indicator and compact source badges. Built by
 * LogicalChannelRepository; the UI never sees source rows as list identity.
 */
@Immutable
data class LiveChannelRow(
    val channel: LiveChannelRef,
    val sources: List<LiveSource> = emptyList(),
    val selectedPreviewSource: LiveSource? = null,
    val epgChannelId: String? = null,
    val catchUpAvailable: Boolean = false,
    val catchUpDays: Int = 0,
    val badges: List<String> = emptyList(),
    val categories: Set<Long> = emptySet(),
) {
    val sourceCount: Int get() = channel.sourceCount
    val selectedSource: LiveSource? get() = selectedPreviewSource
}

/** One playable source row of a logical channel, with the selection flags the Sources UI/planner read. */
@Immutable
data class LiveSource(
    val sourceRowId: Long,
    val channelId: Long,
    val sourceId: Long,
    val playlistName: String? = null,
    val name: String,
    val providerName: String? = null,
    val logoUrl: String? = null,
    val streamUrl: String,
    /** Provider stream/channel id (Xtream stream_id / Stalker ch_id) — needed for catch-up/Stalker resolve. */
    val remoteId: String? = null,
    val epgChannelId: String? = null,
    val number: Int? = null,
    val sortOrder: Int = 0,
    val categoryId: Long? = null,
    val catchup: Boolean = false,
    val catchupDays: Int = 0,
    val catchupSource: String? = null,
    val catchupType: String? = null,
    val catchupCorrectionMin: Int = 0,
    val httpHeaders: String? = null,
    val drmConfig: String? = null,
    val manifestType: String? = null,
    val directSource: String? = null,
    val enabled: Boolean = true,
    val identityKey: String? = null,
    val isPrimary: Boolean = false,
    val isPreferred: Boolean = false,
    val isPinned: Boolean = false,
    val isRememberedGood: Boolean = false,
)

/** Explicit source-selection memory for one logical channel (pin > automatic/comparator, last-good remembered). */
@Immutable
data class LiveSourcePreferences(
    val channelId: Long,
    val primarySourceRowId: Long? = null,
    val preferredSourceRowId: Long? = null,
    val pinnedSourceRowId: Long? = null,
    val rememberedSourceRowId: Long? = null,
    val rememberedProviderSourceId: Long? = null,
    val rememberedAt: Long = 0,
)

/** A concrete source chosen for playback/catch-up, carrying everything the engine needs to open it. */
@Immutable
data class ResolvedLiveSource(
    val channelId: Long,
    val sourceRowId: Long,
    val sourceId: Long,
    val providerName: String? = null,
    val url: String,
    val httpHeaders: String? = null,
    val drmConfig: String? = null,
    val manifestType: String? = null,
    val directSource: String? = null,
    val catchup: Boolean = false,
    val catchupDays: Int = 0,
    val catchupSource: String? = null,
    val catchupType: String? = null,
    val catchupCorrectionMin: Int = 0,
    val rank: Int = 0,
    /** Provider stream/channel id (Xtream stream_id / Stalker ch_id), for pins/reconnect. */
    val remoteId: String? = null,
    /** Original command before resolver minting (Stalker) for reconnect re-resolution. */
    val rawUrl: String? = null,
)

/** UI/player intent: a logical channel plus optional explicit source/catch-up hint. Never a stream id. */
@Immutable
data class TuneRequest(
    val channelId: Long,
    val requestedSourceRowId: Long? = null,
    val requestedSourceId: Long? = null,
    val preferCatchUp: Boolean = false,
    val catchupProgrammeStartMs: Long? = null,
)

/** Planner output (Phase 2): ordered candidates for a request, chosen source + optional catch-up plan. */
@Immutable
data class TunePlan(
    val channelId: Long,
    val candidates: List<ResolvedLiveSource>,
    val chosen: ResolvedLiveSource? = null,
    val requestedCatchUp: Boolean = false,
)


/**
 * Adapter for legacy consumer APIs (e.g. `LiveTimeshift` callbacks / shared App screens) while they
 * still accept a [ChannelEntity]: builds a synthetic row from the logical channel and its selected
 * concrete source. New logical code should use [LiveChannelRef] + [LiveSource]/[ResolvedLiveSource]
 * directly and never persist this row.
 */
fun LiveChannelRef.toLegacyChannel(
    source: LiveSource? = null,
    resolved: ResolvedLiveSource? = null,
): ChannelEntity = ChannelEntity(
    id = channelId,
    channelId = channelId,
    sourceId = resolved?.sourceId ?: source?.sourceId ?: primarySourceId ?: 0L,
    name = name,
    logoUrl = logoUrl,
    streamUrl = resolved?.url ?: source?.streamUrl.orEmpty(),
    epgChannelId = epgChannelId,
    remoteId = resolved?.remoteId ?: source?.remoteId,
    catchup = resolved?.catchup ?: source?.catchup ?: catchup,
    catchupDays = (resolved?.catchup ?: source?.catchup)?.let { (resolved?.catchupDays ?: source?.catchupDays ?: catchupDays) } ?: catchupDays,
    catchupSource = resolved?.catchupSource ?: source?.catchupSource,
    catchupType = resolved?.catchupType ?: source?.catchupType,
    catchupCorrectionMin = resolved?.catchupCorrectionMin ?: source?.catchupCorrectionMin ?: 0,
    httpHeaders = resolved?.httpHeaders ?: source?.httpHeaders,
    drmConfig = resolved?.drmConfig ?: source?.drmConfig,
    manifestType = resolved?.manifestType ?: source?.manifestType,
    directSource = resolved?.directSource ?: source?.directSource,
    providerName = resolved?.providerName ?: source?.providerName,
    enabled = true,
)
