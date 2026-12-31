package tv.own.owntv.core.epg

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.ChannelSourceEntity
import tv.own.owntv.core.database.entity.LogicalChannelEntity
import tv.own.owntv.core.live.LogicalChannelRepository
import tv.own.owntv.core.repository.EpgRepository

/**
 * Fills the guide's past days for the catch-up channels a guide shows, from each provider's own
 * schedule of the channel ([EpgRepository.fillArchiveGuide]). Both apps' guides call [request] for a
 * row that stays on screen and re-read that one channel when [added] names it.
 *
 * One request at a time, with a pause after each real one, so a page of rows is never a burst of
 * calls to the provider; the row seen last goes first ([ArchiveGuideQueue]). A guide that closes calls
 * [forgetPending], so rows nobody is looking at any more are not asked for.
 */
class ArchiveGuideFiller(
    private val epg: EpgRepository,
    /** Full-split repository: logical request lookups without App source-row adapters. */
    private val logicalRepo: LogicalChannelRepository? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = ArchiveGuideQueue<suspend () -> Int?>(QUEUE_MAX)

    // Guarded by [queue]; null once the queue ran dry.
    private var worker: Job? = null

    /** Ids of channels whose past programmes just changed. */
    val added: SharedFlow<Long> get() = epg.archiveGuideAdded

    fun request(channel: ChannelEntity, cust: SectionCustomizations) {
        if (!channel.catchup) return
        enqueue(channel.id) { epg.fillArchiveGuide(channel, cust) }
    }

    /** Full-split overload: fills the archive for a logical channel's chosen catch-up source. */
    fun request(channel: LogicalChannelEntity, source: ChannelSourceEntity, cust: SectionCustomizations) {
        if (!source.catchup && !channel.catchup) return
        enqueue(channel.id) { epg.fillArchiveGuideLogical(channel, source, cust) }
    }

    /** Full-split request by logical channel entity: repository picks the preferred catch-up source. */
    fun request(channel: LogicalChannelEntity, cust: SectionCustomizations) {
        enqueue(channel.id) { fillLogical(channel, cust) }
    }

    /** Full-split request by logical channel id: no App source-row adapter needed. */
    fun request(channelId: Long, cust: SectionCustomizations) {
        enqueue(channelId) {
            val channel = logicalRepo?.logicalEntity(channelId) ?: return@enqueue null
            fillLogical(channel, cust)
        }
    }

    private suspend fun fillLogical(channel: LogicalChannelEntity, cust: SectionCustomizations): Int? {
        val repo = logicalRepo ?: return null
        val sources = repo.sourceEntities(channel.id).filter { it.enabled && (it.catchup || channel.catchup) }
        if (sources.isEmpty()) return null
        val pref = repo.sourcePreferences(channel.id)
        val chosen = sources.sortedWith(
            compareBy<ChannelSourceEntity> { it.id != pref?.pinnedSourceRowId }
                .thenBy { it.id != pref?.preferredSourceRowId }
                .thenBy { it.id != pref?.rememberedSourceRowId }
                .thenBy { it.id != channel.primarySourceId }
                .thenBy { it.sortOrder }
                .thenBy { it.id },
        ).first()
        return epg.fillArchiveGuideLogical(channel, chosen, cust)
    }

    private fun enqueue(id: Long, fill: suspend () -> Int?) {
        synchronized(queue) {
            queue.add(id, fill)
            if (worker == null) worker = scope.launch { drain() }
        }
    }

    fun forgetPending() {
        synchronized(queue) { queue.clear() }
    }

    private suspend fun drain() {
        while (true) {
            val fill = synchronized(queue) {
                queue.next() ?: run { worker = null; return }
            }
            // Null = the provider was not asked (asked recently, or not an Xtream channel): no pause.
            if (fill() != null) delay(SPACING_MS)
        }
    }

    private companion object {
        // A pause after each request, and the rows remembered (more than a screen or two scrolled
        // past is dropped).
        const val SPACING_MS = 300L
        const val QUEUE_MAX = 24
    }
}

/**
 * The newest-first queue behind [ArchiveGuideFiller]. An item queued again moves to the front rather
 * than waiting twice, and past [max] the oldest entries are forgotten. Not thread-safe.
 */
internal class ArchiveGuideQueue<T>(private val max: Int) {
    // Insertion order, newest last.
    private val pending = LinkedHashMap<Long, T>()

    val size: Int get() = pending.size

    fun add(id: Long, item: T) {
        pending.remove(id)
        pending[id] = item
        while (pending.size > max) pending.remove(pending.keys.first())
    }

    /** The newest item, removed from the queue; null when it is empty. */
    fun next(): T? = pending.keys.lastOrNull()?.let { pending.remove(it) }

    fun clear() = pending.clear()
}
