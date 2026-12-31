package tv.own.owntv.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tv.own.owntv.core.database.entity.ChannelEntity

/**
 * "Previous channel": the channel watched before the one on screen.
 *
 * Fed by every full-screen tune ([LiveTuneController.start]); a browse preview is not watching and
 * never reaches it. Tuning the previous channel makes the two swap, so the key flips between them the
 * way a TV remote's "last channel" button does. A re-tune of the same channel (retry, reconnect, a
 * catch-up returning to live) changes nothing.
 *
 * Full-split logical identity: [onWatched] with a `Long` channel id (or [onWatchedChannel]) tracks
 * the logical channel and ignores source switches entirely — failing over from one source row to
 * another of the same logical channel is still the same channel. [previousChannelId] is the logical
 * id; the legacy entity flow stays for pre-migration App callers.
 */
class ChannelRecall {
    private var current: ChannelEntity? = null
    private val _previous = MutableStateFlow<ChannelEntity?>(null)

    /** The channel to go back to (legacy source-row shape), or null before a second channel has been watched. */
    val previous: StateFlow<ChannelEntity?> = _previous.asStateFlow()

    private var currentChannelId: Long? = null
    private val _previousChannelId = MutableStateFlow<Long?>(null)

    /** The logical channel id to go back to, or null before a second channel has been watched. */
    val previousChannelId: StateFlow<Long?> = _previousChannelId.asStateFlow()

    /** Legacy entity overload: updates both the entity flow and the logical-id flow. */
    fun onWatched(channel: ChannelEntity) {
        onWatchedId(channel.id)
        val was = current
        current = channel
        if (was != null && was.id != channel.id) _previous.value = was
    }

    /** Logical overload: source switches within the same channel id are ignored. */
    fun onWatched(channelId: Long) = onWatchedId(channelId)

    fun onWatchedChannel(channelId: Long) = onWatchedId(channelId)

    private fun onWatchedId(channelId: Long) {
        val was = currentChannelId
        currentChannelId = channelId
        if (was != null && was != channelId) _previousChannelId.value = was
    }
}
