package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import tv.own.owntv.core.database.entity.ChannelEntity

class ChannelRecallTest {

    private fun channel(id: Long) = ChannelEntity(id = id, sourceId = 1, name = "ch$id", streamUrl = "http://recall.invalid/$id.ts")

    @Test
    fun `nothing to go back to before a second channel`() {
        val recall = ChannelRecall()
        assertNull(recall.previous.value)
        recall.onWatched(channel(1))
        assertNull(recall.previous.value)
    }

    @Test
    fun `previous is the channel watched before`() {
        val recall = ChannelRecall()
        recall.onWatched(channel(1))
        recall.onWatched(channel(2))
        recall.onWatched(channel(3))
        assertEquals(2L, recall.previous.value?.id)
    }

    @Test
    fun `tuning the previous channel swaps the two`() {
        val recall = ChannelRecall()
        recall.onWatched(channel(1))
        recall.onWatched(channel(2))
        recall.onWatched(recall.previous.value!!)
        assertEquals(2L, recall.previous.value?.id)
        recall.onWatched(recall.previous.value!!)
        assertEquals(1L, recall.previous.value?.id)
    }

    @Test
    fun `logical channel id ignores source switches and tracks logical previous id`() {
        val recall = ChannelRecall()
        recall.onWatched(10L)
        recall.onWatched(20L)
        recall.onWatched(20L) // failover to another source row of the same logical channel
        assertEquals(10L, recall.previousChannelId.value)
        recall.onWatched(recall.previousChannelId.value!!)
        assertEquals(20L, recall.previousChannelId.value)
    }

    @Test
    fun `a re-tune of the same channel changes nothing`() {
        val recall = ChannelRecall()
        recall.onWatched(channel(1))
        recall.onWatched(channel(2))
        recall.onWatched(channel(2))
        assertEquals(1L, recall.previous.value?.id)
    }
}
