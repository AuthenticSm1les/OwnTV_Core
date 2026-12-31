package tv.own.owntv.core.sync

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.database.OwnTVDatabase
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelSourceEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType

/** Phase 1.2 sync reconcile on the real Room schema: add/rename/prune/dormant/revive, stable ids, no unseen prune. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChannelSyncReconcileTest {
    private lateinit var db: OwnTVDatabase
    private lateinit var coordinator: ChannelAssignmentCoordinator
    private val now = 1_000L

    @Before
    fun open() {
        db = jvmTestDatabase()
        coordinator = ChannelAssignmentCoordinator(db, db.channelAssignmentDao())
    }

    @After
    fun close() { db.close() }

    private suspend fun seedSources() {
        db.sourceDao().insert(SourceEntity(id = 1, name = "P1", type = SourceType.M3U, url = "http://x/1", sortOrder = 0))
        db.sourceDao().insert(SourceEntity(id = 2, name = "P2", type = SourceType.M3U, url = "http://x/2", sortOrder = 1))
    }

    private suspend fun cat(sourceId: Long, name: String): Long =
        db.categoryDao().insertAll(listOf(CategoryEntity(sourceId = sourceId, mediaType = MediaType.LIVE, name = name))).single()

    private suspend fun addSource(
        sourceId: Long,
        remoteId: String,
        name: String,
        categoryId: Long? = null,
        epg: String? = null,
        number: Int? = null,
        sortOrder: Int = 0,
        createdAt: Long = 0,
    ): ChannelSourceEntity {
        val id = db.channelAssignmentDao().upsertSource(
            ChannelSourceEntity(
                sourceId = sourceId,
                remoteId = remoteId,
                name = name,
                streamUrl = "http://x/$remoteId",
                categoryId = categoryId,
                epgChannelId = epg,
                number = number,
                sortOrder = sortOrder,
                createdAt = createdAt,
            ),
        )
        return db.channelAssignmentDao().source(id)!!
    }

    @Test
    fun `resync through the row rewrite keeps logical id, updates metadata, aliases and categories`() = runBlocking {
        seedSources()
        val c1 = cat(1, "News")
        val c2 = cat(1, "World")
        val source = addSource(1, "r1", "News", categoryId = c1, createdAt = 123)
        val first = coordinator.reconcileSource(1, now).single()
        val channelId = first.channelId
        assertTrue(first.createdChannel)
        assertEquals(channelId, db.channelAssignmentDao().source(source.id)!!.channelId)

        // A second reconcile with an existing assignment returns the same logical id.
        val again = coordinator.reconcileSource(1, now + 1).single()
        assertEquals(channelId, again.channelId)

        // The syncer rebuilds the row from the provider with no channelId (as M3U/Xtream do).
        db.channelDao().updateAll(
            listOf(
                ChannelSourceEntity(
                    id = source.id,
                    sourceId = 1,
                    remoteId = "r1",
                    name = "News HD",
                    streamUrl = "http://x/r1-new",
                    categoryId = c2,
                    epgChannelId = "news.id",
                    number = 5,
                    sortOrder = 3,
                ),
            ),
        )
        val rewritten = db.channelAssignmentDao().source(source.id)!!
        assertEquals("updateAll preserves the logical assignment", channelId, rewritten.channelId)
        assertEquals(source.identityKey ?: rewritten.identityKey, rewritten.identityKey)
        assertEquals(123L, rewritten.createdAt)

        coordinator.reconcileSource(1, now + 2)
        val ch = db.logicalChannelDao().getById(channelId)!!
        assertEquals("News HD", ch.name)
        assertEquals("news.id", ch.epgChannelId)
        assertEquals(5, ch.number)
        assertEquals(3, ch.sortOrder)
        assertEquals(setOf(c2), db.channelAssignmentDao().categoryIdsForChannel(channelId).toSet())
        val aliases = db.channelAssignmentDao().aliasesFor(channelId).map { it.alias }
        assertTrue("n:news" in aliases)
        assertTrue("news hd" in aliases)
        assertEquals(1, db.logicalChannelDao().observeTotalCount().first())
    }

    @Test
    fun `partial reconcile does not prune unseen rows or destroy membership`() = runBlocking {
        seedSources()
        val a = addSource(1, "r1", "Alpha")
        val b = addSource(1, "r2", "Beta")
        val results = coordinator.reconcileSource(1, now)
        assertEquals(2, results.size)
        val alphaId = results.first { it.sourceRowId == a.id }.channelId
        val betaId = results.first { it.sourceRowId == b.id }.channelId
        assertTrue(alphaId != betaId)

        // Simulate a partial parse touching only Alpha: reconcile never deletes rows it did not see.
        db.channelDao().updateAll(
            listOf(ChannelSourceEntity(id = a.id, sourceId = 1, remoteId = "r1", name = "Alpha Renamed", streamUrl = "u")),
        )
        coordinator.reconcileSource(1, now + 1)
        assertNotNull(db.channelAssignmentDao().source(b.id))
        assertEquals(betaId, db.channelAssignmentDao().source(b.id)!!.channelId)
        assertEquals(alphaId, db.channelAssignmentDao().source(a.id)!!.channelId)
    }

    @Test
    fun `pruning a source promotes the next one and removing the last leaves a dormant revivable channel`() = runBlocking {
        seedSources()
        val a = addSource(1, "r1", "News", epg = "news.id", sortOrder = 0)
        val b = addSource(1, "r2", "News", categoryId = cat(1, "News"), sortOrder = 1)
        val assigned = coordinator.reconcileSource(1, now)
        val channelId = assigned.first().channelId
        assertEquals(1, assigned.map { it.channelId }.distinct().size)
        assertEquals(a.id, db.logicalChannelDao().getById(channelId)!!.primarySourceId)

        coordinator.removeSourcesByRemoteIds(1, listOf("r1"), now + 1)
        assertNull(db.channelAssignmentDao().source(a.id))
        val afterPromote = db.logicalChannelDao().getById(channelId)!!
        assertEquals(b.id, afterPromote.primarySourceId)
        assertEquals(setOf(catIdOfSource(b)), db.channelAssignmentDao().categoryIdsForChannel(channelId).toSet())

        coordinator.removeSourcesByRemoteIds(1, listOf("r2"), now + 2)
        val dormant = db.logicalChannelDao().getById(channelId)!!
        assertNull(dormant.primarySourceId)
        assertTrue(db.channelAssignmentDao().categoryIdsForChannel(channelId).isEmpty())

        // Same identity returns from the provider: the assigner revives the SAME logical channel id.
        val returning = addSource(1, "r3", "News")
        val revived = coordinator.reconcileSource(1, now + 3).single()
        assertEquals(channelId, revived.channelId)
        assertTrue(revived.revivedDormant)
        assertFalse(revived.createdChannel)
        assertEquals(returning.id, db.logicalChannelDao().getById(channelId)!!.primarySourceId)
    }

    private suspend fun catIdOfSource(source: ChannelSourceEntity): Long =
        db.channelAssignmentDao().categoryIdsForChannel(
            db.channelAssignmentDao().source(source.id)!!.channelId!!,
        ).single()
}
