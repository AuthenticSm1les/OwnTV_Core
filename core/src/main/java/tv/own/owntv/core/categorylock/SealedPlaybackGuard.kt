package tv.own.owntv.core.categorylock

/**
 * The categories of what is on screen when a relock happens. [live] is the Live channel in the preview
 * pane or the player: [liveInPlayer] when the player shows it live, [liveArchive] when the player is on
 * that channel's archive (a catch-up programme or a rewind). [vod] is the film or episode the player is
 * on, and [tiles] the channel of each Multiview tile by tile index. Null: nothing there, or an item
 * with no category.
 */
data class PlayingCategories(
    val live: Long?,
    val liveInPlayer: Boolean,
    val vod: Long?,
    val liveArchive: Boolean = false,
    val tiles: List<Long?> = emptyList(),
    /** Full-split multi-category children (a channel/film can be filed in several categories). */
    val liveCategories: Set<Long> = emptySet(),
    val vodCategories: Set<Long> = emptySet(),
    /** Per-tile multi-category sets (tile index -> categories); merges with [tiles]. */
    val tileCategories: Map<Int, Set<Long>> = emptyMap(),
) {
    val liveCategoryIds: Set<Long> get() = liveCategories + listOfNotNull(live)
    val vodCategoryIds: Set<Long> get() = vodCategories + listOfNotNull(vod)
    val tileCategoryIds: Set<Long> get() = tiles.filterNotNull().toSet() + tileCategories.values.flatten()
}

/**
 * Stops what a relock (leaving the app, a profile change) has just sealed, so nothing from a locked
 * category plays on, resumes on return, or stays in the preview pane. The shell sets one up while it is
 * on screen. [playing] is read before the relock, while the engines still hold their streams; going to
 * the background frees them, and the player no longer knows which item it had.
 */
class SealedPlaybackGuard(
    private val playing: () -> PlayingCategories,
    private val stopLive: (inPlayer: Boolean, archive: Boolean) -> Unit,
    private val stopVod: () -> Unit,
    /** Gets the sealed categories the tiles held, to empty each tile still holding one of them. */
    private val stopTiles: (categories: Set<Long>) -> Unit = {},
) {
    fun snapshot(): PlayingCategories = playing()

    /** Stops each part of [now] whose category [seals] says is sealed. */
    suspend fun stopIfSealed(now: PlayingCategories, seals: suspend (categoryId: Long) -> Boolean) {
        if (now.liveCategoryIds.any { seals(it) }) stopLive(now.liveInPlayer, now.liveArchive)
        if (now.vodCategoryIds.any { seals(it) }) stopVod()
        val sealedTileCategories = now.tileCategoryIds.filterTo(mutableSetOf()) { seals(it) }
        if (sealedTileCategories.isNotEmpty()) stopTiles(sealedTileCategories)
    }
}

/**
 * The tiles to empty for [sealed] categories, by what each tile in [tiles] holds now rather than when
 * the relock looked: a tile can be retuned or move while the locks are checked. Last first, so emptying
 * one never moves the index of one still to empty.
 */
fun sealedTileIndices(tiles: List<Long?>, sealed: Set<Long>): List<Int> =
    tiles.indices.filter { tiles[it] in sealed }.sortedDescending()


/** Multi-category variant of [sealedTileIndices]: a tile is empty when any of its categories is sealed. */
fun sealedTileIndicesMulti(tiles: List<Set<Long>>, sealed: Set<Long>): List<Int> =
    tiles.indices.filter { tiles[it].any { it in sealed } }.sortedDescending()
