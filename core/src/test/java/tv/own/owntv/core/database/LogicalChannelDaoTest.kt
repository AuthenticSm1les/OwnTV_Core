package tv.own.owntv.core.database

import androidx.paging.PagingSource
import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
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
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelAliasEntity
import tv.own.owntv.core.database.entity.ChannelCategoryEntity
import tv.own.owntv.core.database.entity.ChannelSourceEntity
import tv.own.owntv.core.database.entity.FavoriteEntity
import tv.own.owntv.core.database.entity.LogicalChannelEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.entity.WatchHistoryEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType

/** Basic Room round-trip of the v60 logical-channel schema and LogicalChannelDao queries. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LogicalChannelDaoTest {

    private lateinit var db: OwnTVDatabase
    private var cat1 = 0L
    private var cat2 = 0L

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), OwnTVDatabase::class.java)
            .setDriver(BundledSQLiteDriver())
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun close() { db.close() }

    private suspend fun seed(): Pair<Long, Long> {
        db.profileDao().insert(ProfileEntity(id = 1, name = "Main", avatarColor = 0))
        db.sourceDao().insert(SourceEntity(id = 1, name = "Playlist", type = SourceType.M3U, url = "http://x", sortOrder = 0))
        db.sourceDao().insert(SourceEntity(id = 2, name = "Other", type = SourceType.M3U, url = "http://y", sortOrder = 1))
        cat1 = db.categoryDao().insertAll(listOf(CategoryEntity(sourceId = 1, mediaType = MediaType.LIVE, name = "News", remoteId = "11"))).single()
        cat2 = db.categoryDao().insertAll(listOf(CategoryEntity(sourceId = 2, mediaType = MediaType.LIVE, name = "News", remoteId = "22"))).single()

        val one = db.logicalChannelDao().insertAll(
            listOf(
                LogicalChannelEntity(
                    identityKey = "n:news one@DE",
                    identityBase = "n:news one",
                    identityCountry = "DE",
                    name = "News One",
                    originalName = "DE| News One HD",
                    providerName = "DE| News One HD",
                    epgChannelId = "news.one",
                    number = 10,
                    sortOrder = 2,
                    catchup = true,
                    catchupDays = 3,
                ),
            ),
        ).single()
        val two = db.logicalChannelDao().insertAll(
            listOf(
                LogicalChannelEntity(
                    identityKey = "n:sport two",
                    identityBase = "n:sport two",
                    name = "Sport Two",
                    number = 20,
                    sortOrder = 5,
                ),
            ),
        ).single()
        db.channelAssignmentDao().upsertSource(
            ChannelSourceEntity(id = 100, channelId = one, sourceId = 1, categoryId = cat1, name = "News One", streamUrl = "u1", epgChannelId = "news.one", number = 10, remoteId = "r1", sortOrder = 2),
        )
        db.channelAssignmentDao().upsertSource(
            ChannelSourceEntity(id = 101, channelId = one, sourceId = 2, categoryId = cat2, name = "News One", streamUrl = "u2", epgChannelId = "news.one", number = 10, remoteId = "r2", sortOrder = 4),
        )
        db.channelAssignmentDao().upsertSource(
            ChannelSourceEntity(id = 200, channelId = two, sourceId = 2, categoryId = cat2, name = "Sport Two", streamUrl = "u3", remoteId = "r3", sortOrder = 5),
        )
        db.channelAssignmentDao().upsertSource(
            ChannelSourceEntity(id = 300, channelId = null, sourceId = 1, name = "Pending", streamUrl = "u4", remoteId = "r4"),
        )
        db.channelAssignmentDao().insertCategories(
            listOf(ChannelCategoryEntity(one, cat1), ChannelCategoryEntity(one, cat2), ChannelCategoryEntity(two, cat2)),
        )
        db.channelAssignmentDao().insertAlias(ChannelAliasEntity(channelId = one, alias = "n:old news name", sourceId = 1, createdAt = 1))
        db.channelAssignmentDao().insertAlias(ChannelAliasEntity(channelId = one, alias = "de| news one hd", sourceId = 1, createdAt = 1))
        db.favoriteDao().add(FavoriteEntity(profileId = 1, mediaType = MediaType.LIVE, itemId = one, addedAt = 5))
        db.historyDao().record(WatchHistoryEntity(profileId = 1, mediaType = MediaType.LIVE, itemId = one, watchedAt = 6))
        db.historyDao().record(WatchHistoryEntity(profileId = 1, mediaType = MediaType.LIVE, itemId = two, watchedAt = 7))
        return one to two
    }

    private suspend fun <T : Any> PagingSource<Int, T>.page(): List<T> =
        (load(PagingSource.LoadParams.Refresh(0, 10, false)) as PagingSource.LoadResult.Page<Int, T>).data

    @Test
    fun `logical lists counts and lookups are one-row-per-channel with source EXISTS filters`() = runBlocking {
        val (one, two) = seed()
        val dao = db.logicalChannelDao()

        assertEquals(2, dao.countAll(listOf(1, 2)).first())
        assertEquals(1, dao.countAll(listOf(1)).first())
        assertEquals(2, dao.countByCategory(cat2).first())
        assertEquals(1, dao.countByCategory(cat1).first())

        assertEquals(listOf(one, two), dao.pagingByCategoryAlpha(cat2).page().map { it.id })

        val numbers = dao.findByNumber(listOf(1, 2), 10)
        assertEquals(listOf(one), numbers.map { it.id })
        assertTrue(dao.findByNumber(listOf(1), 20).isEmpty())

        val epg = dao.byEpgKeys(listOf(1, 2), listOf("news.one"))
        assertEquals(listOf(one), epg.map { it.id })
        assertEquals(listOf("news.one"), dao.allEpgChannelIds())

        val guide = dao.channelsForGuide(listOf(1, 2), 10)
        assertEquals(listOf(one), guide.map { it.id })
        assertFalse(guide.any { it.id == two })
        assertTrue(dao.sourceIdsForChannel(one).containsAll(listOf(1L, 2L)))
        assertEquals(2, dao.withSourceCounts(listOf(one, two)).first { it.channel.id == one }.sourceCount)
    }

    @Test
    fun `favorites history and catchup counts use logical ids`() = runBlocking {
        val (one, two) = seed()
        val dao = db.logicalChannelDao()

        assertEquals(listOf(one), dao.pagingFavorites(1, listOf(1, 2)).page().map { it.id })
        assertEquals(listOf(two, one), dao.pagingHistory(1, listOf(1, 2)).page().map { it.id })
        assertEquals(1, dao.countFavorites(1, listOf(1, 2)).first())
        assertEquals(2, dao.countHistory(1, listOf(1, 2)).first())
        assertEquals(1, dao.observeCatchupCount(listOf(1, 2)).first())
        assertEquals(1, dao.observeCatchupCount(listOf(2)).first())
    }

    @Test
    fun `search uses logical FTS plus aliases and never returns source rows`() = runBlocking {
        val (one, _) = seed()
        val dao = db.logicalChannelDao()

        val byName = dao.searchList("news*", "news", listOf(1, 2), 10)
        assertEquals(listOf(one), byName.map { it.id })
        assertTrue(byName.single().originalName == "DE| News One HD")

        val byAlias = dao.searchList("old* news*", "old news", listOf(1, 2), 10)
        assertEquals(listOf(one), byAlias.map { it.id })

        val detailed = dao.searchListDetailed("news*", "news", listOf(1, 2), 10)
        assertEquals("News", detailed.single().categoryName)

        val paging = dao.search("sport*", "sport", listOf(1, 2)).page()
        assertEquals(listOf("Sport Two"), paging.map { it.name })
    }

    @Test
    fun `pending sources are the ones with no channelId and deleting a logical channel cascades links`() = runBlocking {
        val (one, two) = seed()
        val dao = db.logicalChannelDao()
        val pending = db.channelAssignmentDao().pendingSources()
        assertEquals(listOf(300L), pending.map { it.id })

        val ch = dao.getById(one)!!
        db.channelAssignmentDao().deleteChannel(ch)

        assertFalse(db.channelAssignmentDao().aliasesFor(one).isNotEmpty())
        assertTrue(db.channelAssignmentDao().categoryIdsForChannel(one).isEmpty())
        assertNull(db.channelAssignmentDao().source(100)!!.channelId)
        assertNotNull(dao.getById(two))
    }
}
