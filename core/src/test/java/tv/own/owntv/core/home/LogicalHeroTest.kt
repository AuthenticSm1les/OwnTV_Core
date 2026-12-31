package tv.own.owntv.core.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import tv.own.owntv.core.model.LiveChannelRef
import tv.own.owntv.core.model.LiveSource
import tv.own.owntv.core.model.toLegacyChannel

class LogicalHeroTest {
    @Test
    fun `logical live hero carries ref selected source logo and guide binding`() {
        val ref = LiveChannelRef(channelId = 12, identityKey = "n:news", name = "News", logoUrl = "http://logo/ref.png", epgChannelId = "news.epg")
        val source = LiveSource(sourceRowId = 31, channelId = 12, sourceId = 2, name = "News HD", streamUrl = "http://stream/31.ts", logoUrl = "http://logo/src.png", httpHeaders = "Referer: http://r", epgChannelId = "src.epg")
        val hero = HeroItem.LiveHero(
            channel = ref.toLegacyChannel(source = source),
            watchedAt = 99L,
            logicalChannel = ref,
            selectedSource = source,
            resolvedLogoUrl = source.logoUrl,
            resolvedEpgChannelId = ref.epgChannelId,
        )
        assertEquals("live:12", hero.homeKey)
        assertEquals(12L, hero.logicalChannel?.channelId)
        assertEquals(31L, hero.selectedSource?.sourceRowId)
        assertEquals(2L, hero.sourceId)
        assertEquals("http://stream/31.ts", hero.streamUrl)
        assertEquals("Referer: http://r", hero.httpHeaders)
        assertEquals("http://logo/src.png", hero.resolvedLogoUrl)
        assertEquals("news.epg", hero.resolvedEpgChannelId)
        assertNotNull(hero.channel)
    }
}
