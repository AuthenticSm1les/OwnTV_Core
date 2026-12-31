package tv.own.owntv.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.setValue
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.live.OpenStreamRegistry
import tv.own.owntv.core.live.StreamGrant
import tv.own.owntv.core.live.StreamPurpose
import tv.own.owntv.core.live.connectionBudget
import tv.own.owntv.core.model.LiveChannelRef
import tv.own.owntv.core.model.ResolvedLiveSource
import tv.own.owntv.core.model.TunePlan

/** One tile of the grid: empty, playing a channel, or explaining why it could not start. */
data class MultiviewTile(
    /** Legacy source-row identity (kept for pre-migration App callers). */
    val channel: ChannelEntity? = null,
    /** Full-split logical channel identity; the user-facing tile row when set. */
    val channelRef: LiveChannelRef? = null,
    /** Full-split per-tile tune plan (ordered source candidates for [channelRef]). */
    val tunePlan: TunePlan? = null,
    /** Set when the playlist had no connection to spare — the tile shows this instead of a picture. */
    val refusal: StreamGrant.Refused? = null,
    /**
     * Set when the *device* could not carry this tile: the provider had already allowed it, the video
     * arrived, and there was still no picture. Four simultaneous 4K streams is the real-world case.
     */
    val deviceLimit: Boolean = false,
) {
    val isEmpty: Boolean get() = channel == null && channelRef == null && refusal == null && !deviceLimit
    /** The chosen/primary concrete source row this tile plays. */
    val selectedSource: ResolvedLiveSource? get() = tunePlan?.chosen ?: tunePlan?.candidates?.firstOrNull()
}

/**
 * How many tiles a grid opens with: two, or the ceiling when the user set it lower.
 *
 * Two because Multiview is for watching more than one thing — opening at one would be
 * indistinguishable from full screen — and because the second tile is the invitation: it says
 * "+ Add channel" and is one press away. Everything beyond the second is asked for.
 */
private fun openingTileCount(maxTiles: Int): Int = minOf(2, maxTiles).coerceAtLeast(1)

/**
 * What the Multiview grid is showing, and the rules for changing it — for both apps, which only draw it.
 *
 * Held for as long as the grid is open and thrown away with it, through [releaseAll]. Everything a tile
 * does — looking up its playlist, tuning, being watched — runs in one job per tile, so changing or
 * emptying a tile leaves nothing behind that could still start the channel that was in it.
 *
 * Main thread only, like the engines.
 */
@UnstableApi
class MultiviewGrid(
    val pool: LiveEnginePool,
    private val registry: OpenStreamRegistry,
    /** The **most** tiles this grid may have, from Settings — not how many it opens with. */
    private val maxTiles: Int,
    /** Legacy playlist lookup; optional when the grid is used with full-split logical callbacks only. */
    private val sourceOf: suspend (ChannelEntity) -> SourceEntity? = { null },
    /** Legacy tile tune callback; optional when [logicalTune] is provided. */
    private val tune: suspend (engine: LivePreviewEngine, channel: ChannelEntity, muted: () -> Boolean) -> Unit = { _, _, _ -> },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    /** Full-split tile tune hook ([LiveTuneController.playTile] logical overload); null adapts via [tune]. */
    private val logicalTune: (suspend (LivePreviewEngine, LiveChannelRef, TunePlan, () -> Boolean) -> Unit)? = null,
    /** Full-split playlist lookup for connection budget; falls back to [sourceOf] on a synthetic row. */
    private val logicalSourceOf: (suspend (ResolvedLiveSource) -> SourceEntity?)? = null,
) {
    /**
     * The tiles on screen now. Grows and shrinks from the end only, which is what keeps a tile's
     * index — and therefore its engine in [LiveEnginePool] — the same for as long as it exists.
     */
    val tiles = mutableStateListOf<MultiviewTile>().apply {
        repeat(openingTileCount(maxTiles)) { add(MultiviewTile()) }
    }

    /** Room for one more? */
    val canAddTile: Boolean get() = tiles.size < maxTiles

    /** One more empty tile for the user to fill. */
    fun addTile() {
        if (canAddTile) tiles.add(MultiviewTile())
    }

    /** Which tile the D-pad is on. */
    var focused by mutableIntStateOf(0)
        private set

    /** Which tile has the sound. Kept here as well as in the pool so the badge can be drawn. */
    var audible by mutableIntStateOf(0)
        private set

    /**
     * Tiles playing sound with no picture — watch one channel while another's commentary plays behind
     * it. It costs a provider connection exactly as a picture does, because dropping the video track
     * does not close the stream, so the tile says so instead of looking free.
     */
    val soundOnly = mutableStateListOf<Int>()

    private val claims = HashMap<Int, OpenStreamRegistry.Claim>()
    private val jobs = HashMap<Int, Job>()

    /** One tile asks for its connection at a time, in the order they were filled. */
    private val asking = Mutex()
    private var released = false

    fun focus(tile: Int) {
        if (tile in tiles.indices) focused = tile
    }

    fun setSoundOnly(tile: Int, value: Boolean) {
        if (!hasChannel(tile)) return
        pool.setSoundOnly(tile, value)
        if (value) {
            if (tile !in soundOnly) soundOnly.add(tile)
            audible = tile
        } else {
            soundOnly.remove(tile)
        }
    }

    /** Give the sound to a filled tile. An empty one keeps whatever had it — there is nothing to hear. */
    fun giveSoundTo(tile: Int) {
        if (!hasChannel(tile)) return
        // A failed tile has no sound to give, so handing it the sound would only un-mute the audio of
        // a channel that is not on screen.
        if (failed(tile)) return
        audible = tile
        pool.giveSoundTo(tile)
    }

    private fun hasChannel(tile: Int): Boolean = tiles.getOrNull(tile)?.let { it.channel != null || it.channelRef != null } == true

    private fun failed(tile: Int): Boolean = pool.peek(tile)?.state?.value == LivePreviewEngine.State.ERROR

    /** The sound leaves [tile] for the first other one that still plays something. */
    private fun passSoundOnFrom(tile: Int) {
        if (audible != tile) return
        val next = tiles.indices.firstOrNull { it != tile && hasChannel(it) && !failed(it) }
        if (next != null) giveSoundTo(next) else pool.giveSoundTo(null)
    }

    /**
     * Put [channel] in [tile], if that playlist has a connection to spare.
     *
     * Tiles and recordings count against one budget, per playlist, and a tile that loses is told why
     * instead of being left to fail into a spinner. What the tile played before is stopped and its
     * connection handed back first, so swapping a channel never counts as two.
     */
    fun fill(tile: Int, channel: ChannelEntity) {
        if (released || tile !in tiles.indices) return
        jobs.remove(tile)?.cancel()
        releaseClaim(tile)
        pool.peek(tile)?.stop()
        // The first channel to arrive takes the sound; after that the user decides. Settled here, not in
        // the job: several tiles filled at once would each find an empty grid and each take it.
        if (tiles.none { it.channel != null || it.channelRef != null }) audible = tile
        tiles[tile] = MultiviewTile(channel = channel)
        jobs[tile] = scope.launch {
            asking.withLock {
                val source = sourceOf(channel)
                val grant = connectionBudget(source, registry.openOn(channel.sourceId), StreamPurpose.WATCHING)
                if (grant is StreamGrant.Refused) {
                    end(tile, MultiviewTile(refusal = grant))
                    return@launch
                }
                claims[tile] = registry.claim(channel.sourceId, StreamPurpose.WATCHING)
            }
            // Out of sight the pool has stopped every engine; back in front the tile is tuned from the
            // start again, at the live edge and with a link minted now.
            pool.visible.collectLatest { visible ->
                if (!visible) return@collectLatest
                val engine = pool.engineFor(tile)
                if (audible == tile) pool.giveSoundTo(tile)
                tune(engine, channel) { audible != tile }
                watch(tile, engine)
            }
        }
    }

    /**
     * Full-split fill: [channel] logical identity + its per-tile [plan] (ordered source candidates).
     * Connection budget and registry claims use the plan's chosen concrete source's playlist id;
     * the tile keeps [MultiviewTile.channelRef]/[MultiviewTile.tunePlan] and tunes via [logicalTune]
     * (or the legacy [tune] adapter on a synthetic source-row channel).
     */
    fun fill(tile: Int, channel: LiveChannelRef, plan: TunePlan) {
        if (released || tile !in tiles.indices) return
        val candidate = plan.chosen ?: plan.candidates.firstOrNull() ?: return
        val synthetic = logicalChannelEntity(channel, candidate)
        jobs.remove(tile)?.cancel()
        releaseClaim(tile)
        pool.peek(tile)?.stop()
        if (tiles.none { it.channel != null || it.channelRef != null }) audible = tile
        tiles[tile] = MultiviewTile(channel = synthetic, channelRef = channel, tunePlan = plan)
        jobs[tile] = scope.launch {
            asking.withLock {
                val source = logicalSourceOf?.invoke(candidate) ?: sourceOf(synthetic)
                val grant = connectionBudget(source, registry.openOn(candidate.sourceId), StreamPurpose.WATCHING)
                if (grant is StreamGrant.Refused) {
                    end(tile, MultiviewTile(channelRef = channel, tunePlan = plan, refusal = grant))
                    return@launch
                }
                claims[tile] = registry.claim(candidate.sourceId, StreamPurpose.WATCHING)
            }
            pool.visible.collectLatest { visible ->
                if (!visible) return@collectLatest
                val engine = pool.engineFor(tile)
                if (audible == tile) pool.giveSoundTo(tile)
                val hook = logicalTune
                if (hook != null) hook(engine, channel, plan) { audible != tile }
                else tune(engine, synthetic) { audible != tile }
                watch(tile, engine)
            }
        }
    }

    private fun logicalChannelEntity(channel: LiveChannelRef, source: ResolvedLiveSource): ChannelEntity =
        ChannelEntity(
            id = source.sourceRowId,
            channelId = channel.channelId,
            sourceId = source.sourceId,
            name = channel.name,
            logoUrl = channel.logoUrl,
            streamUrl = source.url,
            epgChannelId = channel.epgChannelId,
            httpHeaders = source.httpHeaders,
            drmConfig = source.drmConfig,
            manifestType = source.manifestType,
            directSource = source.directSource,
            catchup = source.catchup || channel.catchup,
            catchupDays = if (source.catchup) source.catchupDays else channel.catchupDays,
            catchupSource = source.catchupSource,
            catchupType = source.catchupType,
            catchupCorrectionMin = source.catchupCorrectionMin,
            providerName = source.providerName,
            enabled = true,
        )

    /** Follows a tuned tile until it is changed, emptied or found to be more than this device can show. */
    private suspend fun watch(tile: Int, engine: LivePreviewEngine) = coroutineScope {
        launch {
            engine.state.collect { state ->
                when {
                    // The picture failing does not stop the audio track, so a tile showing its failure
                    // went on making a noise from a channel nobody could see.
                    state == LivePreviewEngine.State.ERROR -> {
                        engine.setMuted(true)
                        passSoundOnFrom(tile)
                    }
                    // Every tile had failed — the network was gone — and this one is back.
                    state == LivePreviewEngine.State.PLAYING && !pool.hasSound -> giveSoundTo(tile)
                }
            }
        }
        val starved = StarvedTile()
        while (true) {
            delay(WATCH_STEP_MS)
            if (starved.after(WATCH_STEP_MS, engine.state.value == LivePreviewEngine.State.LOADING, engine.bufferedToPlay)) {
                refuseDeviceLimit(tile)
            }
        }
    }

    /**
     * The video keeps arriving in [tile] and there is no picture, while other tiles play on.
     *
     * The provider allowed this many streams and is sending this one, so what is missing is the
     * device's: decoders or video planes. The tile says that, instead of the minutes of black the
     * engine's own reconnects would take to give up.
     */
    fun refuseDeviceLimit(tile: Int) {
        if (!hasChannel(tile)) return
        end(tile, MultiviewTile(deviceLimit = true))
    }

    /** Stop what [tile] plays, free everything it holds, and show [after] in its place. */
    private fun end(tile: Int, after: MultiviewTile) {
        jobs.remove(tile)?.cancel()
        releaseClaim(tile)
        pool.release(tile)
        soundOnly.remove(tile)
        tiles[tile] = after
        passSoundOnFrom(tile)
    }

    /**
     * Empty a tile: stop its engine, hand the connection back, and forget the refusal it was showing.
     *
     * Emptying the *last* tile also removes it, so "Remove tile" shrinks a grid the user has finished
     * with instead of leaving a permanent hole. Only ever from the end, so no surviving tile changes
     * index and no engine is silently handed to a different channel.
     */
    fun clear(tile: Int) {
        if (tile !in tiles.indices) return
        end(tile, MultiviewTile())
        while (tiles.size > openingTileCount(maxTiles) && tiles.last().isEmpty) {
            tiles.removeAt(tiles.lastIndex)
        }
        if (focused > tiles.lastIndex) focused = tiles.lastIndex
        if (audible > tiles.lastIndex) audible = tiles.lastIndex
    }

    /** Leaving the grid. Every job, engine and claim goes, or the next tile is refused for a ghost. */
    fun releaseAll() {
        if (released) return
        released = true
        scope.cancel()
        jobs.clear()
        claims.values.forEach { registry.release(it) }
        claims.clear()
        pool.releaseAll()
    }

    private fun releaseClaim(tile: Int) {
        claims.remove(tile)?.let { registry.release(it) }
    }

    private companion object {
        const val WATCH_STEP_MS = 1_000L
    }
}

/**
 * When a tile is more than the device can show: it is loading, enough video for a picture has arrived,
 * and that has gone on for [LIMIT_MS] in all.
 *
 * Time without that much video does not count: with the network gone or slow the tile is waiting for
 * the network, and the engine reconnects and says so itself. It is not forgotten either — the engine's
 * reconnects empty the buffer in between, and a decoder that shows nothing after each of them is still
 * the same fault. A picture, a pause or an error ends the count.
 */
internal class StarvedTile {
    private var starvedMs = 0L

    /** [stepMs] have passed; true once the tile has starved for too long. */
    fun after(stepMs: Long, loading: Boolean, bufferedToPlay: Boolean): Boolean {
        if (!loading) starvedMs = 0L else if (bufferedToPlay) starvedMs += stepMs
        return starvedMs >= LIMIT_MS
    }

    companion object {
        /** Well past the slowest tile open measured on a television (2.9 s). */
        const val LIMIT_MS = 12_000L
    }
}
