package tv.own.owntv.core.live

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.ChannelSourceEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.LogicalChannelEntity
import tv.own.owntv.core.model.LiveChannelRow
import tv.own.owntv.core.model.LiveSource
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.player.ExternalPlayerLauncher
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.settings.SourceOverrides

/**
 * How far back a channel's archive goes: the one answer for the programme pages, "Watch from start",
 * rewind and recording from catch-up. With an answer each, a day page listed a week of programmes whose
 * buttons worked only for the last day.
 */
object CatchupWindow {
    private const val DAY_MS = 24L * 60 * 60 * 1000

    /** Days of archive for a playlist's own number: [DEFAULT_CATCHUP_DAYS] when it gives none, and never
     *  more than [MAX_CATCHUP_DAYS]. */
    fun days(catchupDays: Int): Int =
        (catchupDays.takeIf { it > 0 } ?: DEFAULT_CATCHUP_DAYS).coerceAtMost(MAX_CATCHUP_DAYS)

    /** Whether a programme that began at [startMs] can be replayed on [ch]: it keeps an archive, the
     *  programme has begun, and its beginning is still held. */
    fun canReplay(ch: ChannelEntity, startMs: Long, nowMs: Long): Boolean =
        ch.catchup && startMs in (nowMs - days(ch.catchupDays) * DAY_MS)..nowMs

    /** Archive-capable active sources of a logical channel (source-level catch-up, not the logical union blindly). */
    fun archiveSources(sources: List<ChannelSourceEntity>): List<ChannelSourceEntity> =
        sources.filter { it.enabled && it.catchup }

    /** Widest archive (days) among archive-capable active sources, or null when none has an archive. */
    fun archiveDays(sources: List<ChannelSourceEntity>): Int? {
        val archive = archiveSources(sources)
        if (archive.isEmpty()) return null
        return days(archive.maxOf { it.catchupDays })
    }

    /** Logical-channel replay check: at least one archive-capable active source covers [startMs]. */
    fun canReplay(
        channel: LogicalChannelEntity,
        sources: List<ChannelSourceEntity>,
        startMs: Long,
        nowMs: Long,
    ): Boolean {
        val archive = archiveSources(sources)
        if (archive.isEmpty()) return false
        val maxDays = archiveDays(sources) ?: return false
        return startMs in (nowMs - maxDays * DAY_MS)..nowMs
    }

    /** Logical-ID variant: replay check from the channel's current source rows only. */
    fun canReplay(
        channelId: Long,
        sources: List<ChannelSourceEntity>,
        startMs: Long,
        nowMs: Long,
    ): Boolean {
        val maxDays = archiveDays(sources) ?: return false
        return startMs in (nowMs - maxDays * DAY_MS)..nowMs
    }

    /** Logical read-model row variant: uses the row's catch-up capability/window (sources carried inside). */
    fun canReplay(row: LiveChannelRow, startMs: Long, nowMs: Long): Boolean =
        row.catchUpAvailable && startMs in (nowMs - days(row.catchUpDays) * DAY_MS)..nowMs
}

/**
 * Where a catch-up programme plays ("Play catch-up in…"), and the hand-over to another app. Every place
 * that starts one asks [playerFor] first, so the same programme never behaves differently by where it was
 * picked. Playing it inside the app stays with the app; the profile and lock checks do too.
 */
class CatchupPlayback(
    private val settings: SettingsRepository,
    private val sourceDao: SourceDao,
    private val archiveUrls: LiveArchiveUrls,
    private val launcher: ExternalPlayerLauncher,
) {
    enum class External {
        OPENED,

        /** The provider cannot serve this programme: the app has to say so. */
        NO_ARCHIVE,

        /** No app took it; [ExternalPlayerLauncher] has already said so. */
        NOT_OPENED,
    }

    /** ASK: put the question, then play it in the app or call [openExternal]. */
    suspend fun playerFor(ch: ChannelEntity): SettingsRepository.CatchupPlayer =
        choose(settings.catchupPlayer.first(), drmProtected = ch.drmConfig != null)

    /** Logical overload: the chosen archive source decides DRM protection. */
    suspend fun playerFor(channel: LogicalChannelEntity, source: LiveSource?): SettingsRepository.CatchupPlayer =
        choose(settings.catchupPlayer.first(), drmProtected = source?.drmConfig != null)

    /** Logical overload: opens the chosen archive source's programme in another app. */
    suspend fun openExternal(channel: LogicalChannelEntity, source: LiveSource, programme: EpgProgrammeEntity): External {
        if (!source.enabled || !source.catchup) return External.NO_ARCHIVE
        val url = archiveUrls.forProgramme(channel, source, programme) ?: return External.NO_ARCHIVE
        val sourceEntity = withContext(Dispatchers.IO) { sourceDao.getById(source.sourceId) }
        val opened = launcher.launch(
            url = url,
            title = channel.name,
            subtitle = programme.title,
            userAgent = sourceEntity?.userAgent,
            httpHeaders = SourceOverrides.headersWithReferer(source.httpHeaders, sourceEntity),
        )
        return if (opened) External.OPENED else External.NOT_OPENED
    }

    /** Opens [programme]'s archive in another app, with the identity the app's own player would use. */
    suspend fun openExternal(ch: ChannelEntity, programme: EpgProgrammeEntity): External {
        val url = archiveUrls.forProgramme(ch, programme) ?: return External.NO_ARCHIVE
        val source = withContext(Dispatchers.IO) { sourceDao.getById(ch.sourceId) }
        val opened = launcher.launch(
            url = url,
            title = ch.name,
            subtitle = programme.title,
            userAgent = source?.userAgent,
            httpHeaders = SourceOverrides.headersWithReferer(ch.httpHeaders, source),
        )
        return if (opened) External.OPENED else External.NOT_OPENED
    }

    internal companion object {
        /** A protected channel always plays in the app: no intent carries its licence to another player. */
        fun choose(setting: SettingsRepository.CatchupPlayer, drmProtected: Boolean): SettingsRepository.CatchupPlayer =
            if (drmProtected) SettingsRepository.CatchupPlayer.INTERNAL else setting
    }
}
