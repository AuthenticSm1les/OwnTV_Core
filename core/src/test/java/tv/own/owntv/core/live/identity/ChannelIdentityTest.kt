package tv.own.owntv.core.live.identity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Canonical full-split identity rule (provider tags + EpgMatcher normalization + guide precedence). */
class ChannelIdentityTest {

    @Test
    fun `normalizes quality country separators and number words`() {
        val hd = ChannelIdentity.of("DE| Das Erste HD")
        val plain = ChannelIdentity.of("Das Erste")
        assertEquals("n:das erste", hd.identityBase)
        assertEquals("DE", hd.identityCountry)
        assertEquals("n:das erste", plain.identityBase)
        assertEquals("n:das erste@DE", hd.identityKey)
        assertTrue(ChannelIdentity.compatible(hd, plain))

        val one = ChannelIdentity.of("BBC One HD")
        val oneDigit = ChannelIdentity.of("BBC 1")
        assertEquals("n:bbc 1", one.identityBase)
        assertEquals("n:bbc 1", oneDigit.identityBase)
        assertTrue(ChannelIdentity.compatible(one, oneDigit))

        assertEquals("n:fuss tv 3", ChannelIdentity.of("DE| FUSS-TV 3 [HD]").identityBase)
    }

    @Test
    fun `keeps numeric tokens so MTV 2 and MTV 3 stay separate`() {
        val two = ChannelIdentity.of("MTV 2")
        val three = ChannelIdentity.of("MTV 3")
        assertNotEquals(two.identityKey, three.identityKey)
        assertFalse(ChannelIdentity.compatible(two, three))
    }

    @Test
    fun `countries must be compatible`() {
        val es = ChannelIdentity.of("ES| DAZN 1")
        val ar = ChannelIdentity.of("AR| DAZN 1")
        val unknown = ChannelIdentity.of("DAZN 1")
        assertFalse(ChannelIdentity.compatible(es, ar))
        assertTrue(ChannelIdentity.compatible(es, unknown))
        assertTrue(ChannelIdentity.compatible(ar, unknown))
    }

    @Test
    fun `different explicit guide ids never merge even with the same name`() {
        val a = ChannelIdentity.of("Sky News", epgChannelId = "sky.news.uk")
        val b = ChannelIdentity.of("Sky News", epgChannelId = "skynews.de")
        assertEquals("g:sky.news.uk", a.identityBase)
        assertEquals("g:sky.news.uk#n:sky news", a.identityKey)
        assertFalse(ChannelIdentity.compatible(a, b))
        assertNotEquals(a.identityKey, b.identityKey)
    }

    @Test
    fun `same guide id matches only when the normalized words are shared`() {
        val news = ChannelIdentity.of("Sky Sports News HEVC", epgChannelId = "ssn.uk")
        val newsHq = ChannelIdentity.of("Sky Sports News HQ", epgChannelId = "SSN.UK ")
        val main = ChannelIdentity.of("Sky Sports Main Events HEVC HD", epgChannelId = "ssn.uk")
        assertTrue(ChannelIdentity.compatible(news, newsHq))
        assertFalse(ChannelIdentity.compatible(news, main))
        assertNotEquals(newsHq.identityKey, main.identityKey)
    }

    @Test
    fun `a guided channel and an unguided one match by normalized name`() {
        val guided = ChannelIdentity.of("Sky Sports News", epgChannelId = "ssn.uk")
        val plain = ChannelIdentity.of("Sky Sports News")
        assertTrue(ChannelIdentity.compatible(guided, plain))
    }

    @Test
    fun `short names only merge by guide id`() {
        val a = ChannelIdentity.of("TV")
        val b = ChannelIdentity.of("TV")
        assertFalse(ChannelIdentity.compatible(a, b))
        val guided = ChannelIdentity.of("TV", epgChannelId = "tv.uk")
        val guided2 = ChannelIdentity.of("TV", epgChannelId = "tv.uk")
        assertTrue(ChannelIdentity.compatible(guided, guided2))
    }

    @Test
    fun `providerName overrides a cleaned display name for identity`() {
        val cleaned = ChannelIdentity.of(
            name = "Das Erste",
            providerName = "DE| Das Erste ᴴᴰ",
        )
        val raw = ChannelIdentity.of("DE| Das Erste HD")
        assertEquals(cleaned.identityKey, raw.identityKey)
        assertEquals("DE", cleaned.identityCountry)
    }

    @Test
    fun `alias keys ignore quality country and separators`() {
        val key = ChannelIdentity.aliasKey("ES| DAZN LaLiga FHD")
        assertEquals("n:dazn laliga", key)
        assertEquals(key, ChannelIdentity.aliasKey("DAZN LaLiga"))
        assertEquals(listOf("n:dazn laliga"), ChannelIdentity.aliasKeys("ES| DAZN LaLiga FHD"))
        assertEquals(listOf("n:das erste"), ChannelIdentity.aliasKeys("Das Erste", "DE| Das Erste HD"))
    }

    @Test
    fun `stored identity round-trips for compatibility`() {
        val original = ChannelIdentity.of("DE| Das Erste HD")
        val stored = ChannelIdentity.fromStored(original.identityBase, original.identityKey, original.identityCountry)
        assertEquals(original.nameKey, stored.nameKey)
        assertTrue(ChannelIdentity.compatible(stored, ChannelIdentity.of("Das Erste")))
        assertEquals("DE", stored.identityCountry)

        val guided = ChannelIdentity.of("Sky Sports News", epgChannelId = "ssn.uk")
        val guidedStored = ChannelIdentity.fromStored(guided.identityBase, guided.identityKey, guided.identityCountry)
        assertEquals("ssn.uk", guidedStored.guideId)
        assertTrue(ChannelIdentity.compatible(guidedStored, ChannelIdentity.of("Sky Sports News HQ")))
    }

    @Test
    fun `split key is unique to the source row`() {
        val identity = ChannelIdentity.of("News")
        assertNotEquals(identity.identityKey, ChannelIdentity.splitKey(identity, 5))
        assertNotEquals(ChannelIdentity.splitKey(identity, 5), ChannelIdentity.splitKey(identity, 6))
    }
}
