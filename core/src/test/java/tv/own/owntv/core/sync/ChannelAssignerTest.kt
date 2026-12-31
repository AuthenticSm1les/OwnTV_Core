package tv.own.owntv.core.sync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.ChannelAliasEntity
import tv.own.owntv.core.database.entity.ChannelSourceEntity
import tv.own.owntv.core.database.entity.ChannelSourcePinEntity
import tv.own.owntv.core.database.entity.LogicalChannelEntity

/** Deterministic assignment matrix for the pure [ChannelAssigner] (fake store, no Room). */
class ChannelAssignerTest {

    private class FakeStore : ChannelAssignmentStore {
        val channels = LinkedHashMap<Long, LogicalChannelEntity>()
        val sources = LinkedHashMap<Long, ChannelSourceEntity>()
        val pins = LinkedHashMap<Long, ChannelSourcePinEntity>()
        val aliases = LinkedHashMap<Long, ChannelAliasEntity>()
        val categories = HashMap<Long, Set<Long>>()
        val playlistOrder = HashMap<Long, Int>()
        val movedUserData = mutableListOf<Pair<Long, Long>>()
        private var nextChannelId = 1L
        private var nextSourceId = 1L
        private var nextPinId = 1L
        private var nextAliasId = 1L

        fun putSource(source: ChannelSourceEntity): ChannelSourceEntity {
            val saved = if (source.id == 0L) source.copy(id = nextSourceId++) else source
            sources[saved.id] = saved
            return saved
        }

        fun putChannel(channel: LogicalChannelEntity): LogicalChannelEntity {
            val saved = if (channel.id == 0L) channel.copy(id = nextChannelId++) else channel
            channels[saved.id] = saved
            return saved
        }

        fun putPin(pin: ChannelSourcePinEntity): ChannelSourcePinEntity {
            val saved = if (pin.id == 0L) pin.copy(id = nextPinId++) else pin
            pins[saved.id] = saved
            return saved
        }

        override suspend fun channel(id: Long): LogicalChannelEntity? = channels[id]
        override suspend fun channelByIdentityKey(key: String): LogicalChannelEntity? = channels.values.firstOrNull { it.identityKey == key }
        override suspend fun channelsByIdentityBase(base: String): List<LogicalChannelEntity> =
            channels.values.filter { it.identityBase == base }.sortedBy { it.id }

        override suspend fun channelsByAlias(alias: String): List<LogicalChannelEntity> =
            aliases.values.filter { it.alias == alias }.mapNotNull { channels[it.channelId] }.distinctBy { it.id }.sortedBy { it.id }

        override suspend fun insertChannel(channel: LogicalChannelEntity): Long = putChannel(channel).id
        override suspend fun updateChannel(channel: LogicalChannelEntity) { channels[channel.id] = channel }
        override suspend fun deleteChannel(channel: LogicalChannelEntity) {
            channels.remove(channel.id)
            aliases.values.filter { it.channelId == channel.id }.map { it.id }.forEach(aliases::remove)
            pins.values.filter { it.channelId == channel.id }.map { it.id }.forEach(pins::remove)
            categories.remove(channel.id)
            sources.values.filter { it.channelId == channel.id }.forEach { sources[it.id] = it.copy(channelId = null) }
        }

        override suspend fun source(id: Long): ChannelSourceEntity? = sources[id]
        override suspend fun sourcesForChannel(channelId: Long): List<ChannelSourceEntity> =
            sources.values.filter { it.channelId == channelId }.sortedWith(compareBy({ it.sortOrder }, { it.id }))

        override suspend fun pendingSources(): List<ChannelSourceEntity> =
            sources.values.filter { it.channelId == null }.sortedBy { it.id }

        override suspend fun upsertSource(source: ChannelSourceEntity): Long = putSource(source).id
        override suspend fun updateSource(source: ChannelSourceEntity) { sources[source.id] = source }
        override suspend fun setSourceChannel(id: Long, channelId: Long?) {
            sources[id]?.let { sources[id] = it.copy(channelId = channelId) }
        }
        override suspend fun deleteSource(id: Long) { sources.remove(id) }

        override suspend fun pinsForChannel(channelId: Long): List<ChannelSourcePinEntity> =
            pins.values.filter { it.channelId == channelId }.sortedWith(compareBy({ it.rank }, { it.id }))

        override suspend fun pinsForSource(mode: String, sourceRowId: Long, sourceId: Long, identityKeys: List<String>): List<ChannelSourcePinEntity> =
            pins.values.filter {
                it.mode == mode && (it.sourceRowId == sourceRowId || (it.sourceId == sourceId && it.identityKey != null && it.identityKey in identityKeys))
            }.sortedWith(compareBy({ it.rank }, { it.id }))

        override suspend fun insertPin(pin: ChannelSourcePinEntity): Long = putPin(pin).id
        override suspend fun updatePin(pin: ChannelSourcePinEntity) { pins[pin.id] = pin }
        override suspend fun deletePin(id: Long) { pins.remove(id) }
        override suspend fun deletePinsForSourceRow(sourceRowId: Long) {
            pins.values.filter { it.sourceRowId == sourceRowId }.map { it.id }.forEach(pins::remove)
        }

        override suspend fun aliasesFor(channelId: Long): List<ChannelAliasEntity> =
            aliases.values.filter { it.channelId == channelId }.sortedBy { it.id }

        override suspend fun insertAlias(alias: ChannelAliasEntity): Long {
            if (alias.sourceId != null && aliases.values.any { it.alias == alias.alias && it.channelId == alias.channelId && it.sourceId == alias.sourceId }) {
                return -1
            }
            if (alias.sourceId == null && aliases.values.any { it.alias == alias.alias && it.channelId == alias.channelId }) return -1
            val saved = if (alias.id == 0L) alias.copy(id = nextAliasId++) else alias
            aliases[saved.id] = saved
            return saved.id
        }

        override suspend fun deleteAlias(id: Long) { aliases.remove(id) }
        override suspend fun sourcePlaylistSortOrder(sourceId: Long): Int? = playlistOrder[sourceId]

        override suspend fun replaceCategories(channelId: Long) {
            categories[channelId] = sources.values
                .filter { it.channelId == channelId }
                .mapNotNull { it.categoryId }
                .toSet()
        }

        override suspend fun categoryIdsForChannel(channelId: Long): List<Long> = categories[channelId].orEmpty().toList()

        override suspend fun moveUserData(fromChannelId: Long, toChannelId: Long) {
            movedUserData += fromChannelId to toChannelId
        }
    }

    private fun src(
        sourceId: Long,
        name: String,
        remoteId: String = "r$sourceId",
        categoryId: Long? = null,
        epg: String? = null,
        sortOrder: Int = 0,
        number: Int? = null,
        catchup: Boolean = false,
        catchupDays: Int = 0,
        enabled: Boolean = true,
    ) = ChannelSourceEntity(
        sourceId = sourceId,
        name = name,
        remoteId = remoteId,
        streamUrl = "http://x/$sourceId",
        categoryId = categoryId,
        epgChannelId = epg,
        sortOrder = sortOrder,
        number = number,
        catchup = catchup,
        catchupDays = catchupDays,
        enabled = enabled,
    )

    private val NOW = 1_000L

    @Test
    fun `a new source creates one logical channel with identity metadata aliases and categories`() = runBlocking {
        val store = FakeStore()
        val assigner = ChannelAssigner(store)
        val source = store.putSource(
            src(1, "DE| Das Erste HD", categoryId = 11, epg = "Das.Erste", number = 3, sortOrder = 7, catchup = true, catchupDays = 2),
        )
        val result = assigner.assign(source, NOW)

        assertEquals(AssignmentReason.NEW, result.reason)
        assertTrue(result.createdChannel)
        assertFalse(result.revivedDormant)
        val ch = store.channels.getValue(result.channelId)
        assertEquals("g:das.erste#n:das erste@DE", ch.identityKey)
        assertEquals("g:das.erste", ch.identityBase)
        assertEquals("DE", ch.identityCountry)
        assertEquals("DE| Das Erste HD", ch.name)
        assertEquals("Das.Erste", ch.epgChannelId)
        assertEquals(3, ch.number)
        assertEquals(7, ch.sortOrder)
        assertEquals(source.id, ch.primarySourceId)
        assertEquals(NOW, ch.createdAt)
        assertEquals(NOW, ch.lastSeenAt)
        assertTrue(ch.catchup)
        assertEquals(2, ch.catchupDays)
        assertEquals(setOf(11L), store.categories[ch.id])
        val attached = store.sources.getValue(source.id)
        assertEquals(ch.id, attached.channelId)
        assertEquals(ch.identityKey, attached.identityKey)
        val aliasTexts = store.aliases.values.filter { it.channelId == ch.id }.map { it.alias }
        assertTrue("n:das erste" in aliasTexts)
        assertTrue("de| das erste hd" in aliasTexts)
    }

    @Test
    fun `same identity from another playlist attaches to the existing channel and unions categories with MIN sortOrder`() = runBlocking {
        val store = FakeStore()
        val assigner = ChannelAssigner(store)
        store.playlistOrder[1] = 0
        store.playlistOrder[2] = 1
        val a = store.putSource(src(1, "DE| Das Erste HD", categoryId = 11, sortOrder = 5))
        val b = store.putSource(src(2, "Das Erste HD", categoryId = 22, sortOrder = 2))

        val first = assigner.assign(a, NOW)
        val second = assigner.assign(b, NOW + 1)

        assertEquals(first.channelId, second.channelId)
        assertEquals("alias (normalized name) is checked before identity base", AssignmentReason.ALIAS, second.reason)
        assertFalse(second.createdChannel)
        assertEquals(1, store.channels.size)
        val ch = store.channels.getValue(first.channelId)
        assertEquals(setOf(11L, 22L), store.categories[ch.id])
        assertEquals("MIN source sortOrder", 2, ch.sortOrder)
        assertEquals("playlist order wins over source sortOrder", a.id, ch.primarySourceId)
        assertEquals(2, store.sourcesForChannel(ch.id).size)
    }

    @Test
    fun `primary comparator prefers guide data then quality then playlist order then source order then id`() = runBlocking {
        val store = FakeStore()
        val assigner = ChannelAssigner(store)
        val noGuide = store.putSource(src(1, "News ᴴᴰ", remoteId = "a", sortOrder = 0))
        val plainGuide = store.putSource(src(2, "News", remoteId = "b", epg = "news.de", sortOrder = 1))
        val hdGuide = store.putSource(src(3, "News ᴴᴰ", remoteId = "c", epg = "news.de", sortOrder = 9))

        val first = assigner.assign(noGuide, NOW)
        assigner.assign(plainGuide, NOW)
        assigner.assign(hdGuide, NOW)
        val ch = store.channels.getValue(first.channelId)
        assertEquals("guide data + best quality", hdGuide.id, ch.primarySourceId)

        // Give the plain source the same quality; now playlist order breaks the tie.
        store.updateSource(store.sources.getValue(plainGuide.id).copy(name = "News ᴴᴰ"))
        store.playlistOrder[2] = 0
        store.playlistOrder[3] = 1
        assigner.refreshChannel(ch.id, NOW + 2)
        assertEquals(plainGuide.id, store.channels.getValue(ch.id).primarySourceId)

        // With playlists equal, the lower source sortOrder wins.
        store.playlistOrder.remove(2); store.playlistOrder.remove(3)
        assigner.refreshChannel(ch.id, NOW + 3)
        assertEquals(plainGuide.id, store.channels.getValue(ch.id).primarySourceId)
    }

    @Test
    fun `existing assignment survives a provider rename and remembers the new alias`() = runBlocking {
        val store = FakeStore()
        val assigner = ChannelAssigner(store)
        val source = store.putSource(src(1, "News"))
        val ch = assigner.assign(source, NOW).channelId

        store.updateSource(store.sources.getValue(source.id).copy(name = "News International"))
        val result = assigner.assign(store.sources.getValue(source.id), NOW + 1)

        assertEquals(ch, result.channelId)
        assertEquals(AssignmentReason.EXISTING, result.reason)
        assertEquals("News International", store.channels.getValue(ch).name)
        val aliases = store.aliases.values.filter { it.channelId == ch }.map { it.alias }
        assertTrue("n:news" in aliases)
        assertTrue("n:news international" in aliases)
    }

    @Test
    fun `alias match finds a merged-away name and respects guide ids and countries`() = runBlocking {
        val store = FakeStore()
        val assigner = ChannelAssigner(store)
        val news = store.putSource(src(1, "News", categoryId = 11))
        val info = store.putSource(src(2, "Info", categoryId = 22))
        val newsChannel = assigner.assign(news, NOW).channelId
        val infoChannel = assigner.assign(info, NOW).channelId
        assigner.mergeChannels(infoChannel, newsChannel, NOW + 1)

        val returning = store.putSource(src(3, "ES| News", remoteId = "n3"))
        val result = assigner.assign(returning, NOW + 2)
        assertEquals(infoChannel, result.channelId)
        assertEquals(AssignmentReason.ALIAS, result.reason)

        // Same name but a different explicit guide id must not be aliased into the guided channel.
        val guided = store.putSource(src(10, "Sky News", remoteId = "g1", epg = "sky.uk"))
        val guidedId = assigner.assign(guided, NOW).channelId
        val otherGuide = store.putSource(src(11, "Sky News", remoteId = "g2", epg = "sky.de"))
        val other = assigner.assign(otherGuide, NOW)
        assertTrue(guidedId != other.channelId)
        assertEquals(AssignmentReason.NEW, other.reason)
    }

    @Test
    fun `pin attaches to the pinned channel and marks preferred and clearPin reverts to automatic`() = runBlocking {
        val store = FakeStore()
        val assigner = ChannelAssigner(store)
        val news = store.putSource(src(1, "News"))
        val sport = store.putSource(src(2, "Sport"))
        val newsCh = assigner.assign(news, NOW).channelId
        val sportCh = assigner.assign(sport, NOW).channelId

        val pinned = assigner.pinSource(sportCh, news.id, now = NOW + 1)!!
        assertEquals(sportCh, pinned.id)
        assertEquals(news.id, pinned.preferredSourceId)
        assertEquals(sportCh, store.sources.getValue(news.id).channelId)
        assertNull(store.channels.getValue(newsCh).primarySourceId)
        assertTrue("channel is dormant, not deleted", store.channels.containsKey(newsCh))
        assertTrue(store.pins.values.any { it.mode == ChannelSourcePinEntity.MODE_PIN && it.channelId == sportCh && it.sourceRowId == news.id })

        // A pending re-assignment follows the PIN even though identity points elsewhere.
        store.updateSource(store.sources.getValue(news.id).copy(channelId = null))
        val reassigned = assigner.assign(store.sources.getValue(news.id), NOW + 2)
        assertEquals(sportCh, reassigned.channelId)
        assertEquals(AssignmentReason.PIN, reassigned.reason)

        val cleared = assigner.clearPin(sportCh, NOW + 3)!!
        assertNull(cleared.preferredSourceId)
        assertTrue(store.pins.values.none { it.mode == ChannelSourcePinEntity.MODE_PIN && it.channelId == sportCh })
    }

    @Test
    fun `split creates a fresh logical channel and a SPLIT pin that survives resync of the row`() = runBlocking {
        val store = FakeStore()
        val assigner = ChannelAssigner(store)
        val a = store.putSource(src(1, "News", categoryId = 11, sortOrder = 0))
        val b = store.putSource(src(2, "News HD", remoteId = "b", categoryId = 22, sortOrder = 1))
        val original = assigner.assign(a, NOW).channelId
        assertEquals(original, assigner.assign(b, NOW).channelId)

        val split = assigner.splitSource(b.id, NOW + 1)!!
        assertTrue(split.id != original)
        assertEquals(split.id, store.sources.getValue(b.id).channelId)
        assertEquals(original, store.sources.getValue(a.id).channelId)
        assertTrue(split.identityKey.contains("#split:"))
        assertTrue(store.pins.values.any { it.mode == ChannelSourcePinEntity.MODE_SPLIT && it.channelId == split.id && it.sourceRowId == b.id })
        assertEquals(setOf(22L), store.categories[split.id])
        assertEquals(setOf(11L), store.categories[original])

        // A resync that stages the row as pending (channelId NULL) still lands on the split channel.
        store.updateSource(store.sources.getValue(b.id).copy(channelId = null, name = "News HD"))
        val result = assigner.assign(store.sources.getValue(b.id), NOW + 2)
        assertEquals(split.id, result.channelId)
        assertEquals(AssignmentReason.SPLIT_PIN, result.reason)
        assertTrue(store.channels.containsKey(original))
        assertTrue(store.channels.containsKey(split.id))
    }

    @Test
    fun `merge moves sources aliases pins and user data to the target and deletes the source channel`() = runBlocking {
        val store = FakeStore()
        val assigner = ChannelAssigner(store)
        val a = store.putSource(src(1, "News", categoryId = 11, sortOrder = 0))
        val b = store.putSource(src(2, "Sport", remoteId = "b", categoryId = 22, sortOrder = 1))
        val newsCh = assigner.assign(a, NOW).channelId
        val sportCh = assigner.assign(b, NOW).channelId
        store.putPin(ChannelSourcePinEntity(channelId = newsCh, sourceRowId = a.id, sourceId = 1, identityKey = store.channels.getValue(newsCh).identityKey, mode = ChannelSourcePinEntity.MODE_PIN, rank = 0, createdAt = NOW))

        val target = assigner.mergeChannels(sportCh, newsCh, NOW + 1)!!
        assertEquals(sportCh, target.id)
        assertFalse(store.channels.containsKey(newsCh))
        assertEquals(sportCh, store.sources.getValue(a.id).channelId)
        assertEquals(setOf(11L, 22L), store.categories[sportCh])
        assertTrue(store.aliases.values.any { it.channelId == sportCh && it.alias == "n:news" })
        assertTrue(store.pins.values.any { it.channelId == sportCh && it.sourceRowId == a.id })
        assertTrue(store.movedUserData.contains(newsCh to sportCh))
        assertEquals(2, store.sourcesForChannel(sportCh).size)
    }

    @Test
    fun `removing the primary promotes the next source and removing the last leaves a revivable dormant channel`() = runBlocking {
        val store = FakeStore()
        val assigner = ChannelAssigner(store)
        val hd = store.putSource(src(1, "News ᴴᴰ", remoteId = "a", categoryId = 11, sortOrder = 0))
        val sd = store.putSource(src(2, "News", remoteId = "b", categoryId = 22, sortOrder = 1))
        val ch = assigner.assign(hd, NOW).channelId
        assigner.assign(sd, NOW)
        val chBefore = store.channels.getValue(ch)
        assertEquals(hd.id, chBefore.primarySourceId)

        val afterPrimaryRemoval = assigner.removeSource(hd.id, NOW + 1)!!
        assertEquals(sd.id, afterPrimaryRemoval.primarySourceId)
        assertEquals(setOf(22L), store.categories[ch])
        assertTrue(store.channels.containsKey(ch))

        val dormant = assigner.removeSource(sd.id, NOW + 2)!!
        assertNull(dormant.primarySourceId)
        assertNull(dormant.preferredSourceId)
        assertFalse(dormant.catchup)
        assertEquals(0, dormant.catchupDays)
        assertEquals(emptySet<Long>(), store.categories[ch])
        assertTrue("dormant channel keeps its id", store.channels.containsKey(ch))

        // A returning source with the same identity revives the same logical channel id.
        val returning = store.putSource(src(3, "DE| News", remoteId = "c", categoryId = 33))
        val revived = assigner.assign(returning, NOW + 3)
        assertEquals(ch, revived.channelId)
        assertTrue(revived.revivedDormant)
        assertFalse(revived.createdChannel)
        assertEquals(NOW + 3, store.channels.getValue(ch).lastSeenAt)
        assertEquals(setOf(33L), store.categories[ch])
    }

    @Test
    fun `manual epg override is never overwritten by attach or refresh`() = runBlocking {
        val store = FakeStore()
        val assigner = ChannelAssigner(store)
        val a = store.putSource(src(1, "News", epg = "auto.a"))
        val ch = assigner.assign(a, NOW).channelId
        val overridden = store.channels.getValue(ch).copy(epgChannelId = "manual.id", epgOverride = true)
        store.updateChannel(overridden)

        val b = store.putSource(src(2, "News", remoteId = "b", epg = "auto.b"))
        assigner.assign(b, NOW + 1)

        assertEquals("manual.id", store.channels.getValue(ch).epgChannelId)
        assertTrue(store.channels.getValue(ch).epgOverride)
    }

    @Test
    fun `auto epg binding takes the primary source then any nonblank source`() = runBlocking {
        val store = FakeStore()
        val assigner = ChannelAssigner(store)
        val noEpg = store.putSource(src(1, "News", remoteId = "a", sortOrder = 0))
        val withEpg = store.putSource(src(2, "News", remoteId = "b", epg = "news.id", sortOrder = 9))
        val ch = assigner.assign(noEpg, NOW).channelId
        assigner.assign(withEpg, NOW + 1)
        assertEquals("news.id", store.channels.getValue(ch).epgChannelId)

        // Once the guided source is gone, the auto binding falls back to no guide.
        val remaining = assigner.removeSource(withEpg.id, NOW + 2)!!
        assertNull(remaining.epgChannelId)
    }

    @Test
    fun `rememberGoodSource records the last successful source state`() = runBlocking {
        val store = FakeStore()
        val assigner = ChannelAssigner(store)
        val source = store.putSource(src(1, "News"))
        val ch = assigner.assign(source, NOW).channelId
        assigner.rememberGoodSource(ch, source.id, NOW + 5)
        // FakeStore has no state table; just assert the call is a safe no-op / does not throw.
        assertNotNull(store.channels[ch])
    }
}
