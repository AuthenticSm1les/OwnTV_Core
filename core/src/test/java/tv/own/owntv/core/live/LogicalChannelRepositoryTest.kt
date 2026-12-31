package tv.own.owntv.core.live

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
import tv.own.owntv.core.customize.CategoryLockView
import tv.own.owntv.core.customize.CategoryUnlockSession
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelAliasEntity
import tv.own.owntv.core.database.entity.ChannelCategoryEntity
import tv.own.owntv.core.database.entity.ChannelSourceEntity
import tv.own.owntv.core.database.entity.ContentOrderEntity
import tv.own.owntv.core.database.entity.CustomCategoryMemberEntity
import tv.own.owntv.core.database.entity.FavoriteEntity
import tv.own.owntv.core.database.entity.LogicalChannelEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.repository.ActiveProfileSources
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.sync.ChannelAssignmentCoordinator

/** Logical read model: visibility matrix, sources/preferences, EPG override, lookup and logical FTS. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LogicalChannelRepositoryTest {
    private val app = RuntimeEnvironment.getApplication()
    private val db = jvmTestDatabase()
    private val settings = SettingsRepository(app, LocaleStore.from(app))
    private val session = CategoryUnlockSession()
    private val customize = CustomizationStore(app, CategoryLockView(settings, session, db.categoryDao(), db.profileDao()))
    private val reader = ChannelSourceReader(db.logicalChannelDao(), db.channelAssignmentDao(), db.sourceDao())
    private val repo = LogicalChannelRepository(
        db.logicalChannelDao(), db.channelAssignmentDao(), db.categoryDao(), db.profileDao(), customize, reader,
    )
    private val coordinator = ChannelAssignmentCoordinator(db, db.channelAssignmentDao())
    private val playlists = listOf(
        SourceEntity(id = 1, name = "P1", type = SourceType.M3U, url = "http://x/1", sortOrder = 0),
        SourceEntity(id = 2, name = "P2", type = SourceType.M3U, url = "http://x/2", sortOrder = 1),
    )
    private val sourceIds = listOf(1L, 2L)
    private fun activeFor(profile: Long = 1) = ActiveProfileSources(profile, playlists)

    private var sportId = 0L
    private var newsId = 0L
    private var adultId = 0L
    private var sSport = 0L
    private var sNews = 0L
    private var sAdult = 0L

    @Before
    fun seed() = runBlocking {
        customize.importAll(emptyMap())
        db.profileDao().insert(ProfileEntity(id = 1, name = "Main", avatarColor = 0))
        db.profileDao().insert(ProfileEntity(id = 2, name = "Kid", avatarColor = 0, isKids = true))
        db.sourceDao().insert(SourceEntity(id = 1, name = "P1", type = SourceType.M3U, url = "http://x/1", sortOrder = 0))
        db.sourceDao().insert(SourceEntity(id = 2, name = "P2", type = SourceType.M3U, url = "http://x/2", sortOrder = 1))
        sportId = db.categoryDao().insertAll(listOf(CategoryEntity(sourceId = 1, mediaType = MediaType.LIVE, name = "Sport", remoteId = "11"))).single()
        newsId = db.categoryDao().insertAll(listOf(CategoryEntity(sourceId = 1, mediaType = MediaType.LIVE, name = "News", remoteId = "12"))).single()
        adultId = db.categoryDao().insertAll(listOf(CategoryEntity(sourceId = 2, mediaType = MediaType.LIVE, name = "XXX Adults", remoteId = "21"))).single()

        val sport = db.logicalChannelDao().insertAll(
            listOf(LogicalChannelEntity(identityKey = "n:sport one", identityBase = "n:sport one", name = "Sport One", number = 10, epgChannelId = "sport.epg")),
        ).single()
        val news = db.logicalChannelDao().insertAll(
            listOf(LogicalChannelEntity(identityKey = "n:news one", identityBase = "n:news one", name = "News One", number = 20)),
        ).single()
        val adult = db.logicalChannelDao().insertAll(
            listOf(LogicalChannelEntity(identityKey = "n:adult", identityBase = "n:adult", name = "Adult", number = 30)),
        ).single()
        val union = db.logicalChannelDao().insertAll(
            listOf(LogicalChannelEntity(identityKey = "n:union", identityBase = "n:union", name = "Union")),
        ).single()

        sSport = db.channelAssignmentDao().insertSource(ChannelSourceEntity(channelId = sport, sourceId = 1, remoteId = "r1", name = "Sport One", streamUrl = "u1", epgChannelId = "sport.epg", number = 10, sortOrder = 1))
        sNews = db.channelAssignmentDao().insertSource(ChannelSourceEntity(channelId = news, sourceId = 2, remoteId = "r2", name = "News One", streamUrl = "u2", epgChannelId = "news.epg", number = 20, sortOrder = 2, catchup = true, catchupDays = 2))
        sAdult = db.channelAssignmentDao().insertSource(ChannelSourceEntity(channelId = adult, sourceId = 2, remoteId = "r3", name = "Adult", streamUrl = "u3", number = 30))
        db.channelAssignmentDao().insertSource(ChannelSourceEntity(channelId = union, sourceId = 2, remoteId = "r4", name = "Union", streamUrl = "u4", sortOrder = 3))
        db.channelAssignmentDao().insertCategories(
            listOf(
                ChannelCategoryEntity(sport, sportId),
                ChannelCategoryEntity(news, newsId),
                ChannelCategoryEntity(adult, adultId),
                ChannelCategoryEntity(union, newsId),
                ChannelCategoryEntity(union, adultId),
            ),
        )
        db.channelAssignmentDao().insertAlias(ChannelAliasEntity(channelId = news, alias = "n:old news", sourceId = 2, createdAt = 1))
        db.favoriteDao().add(FavoriteEntity(profileId = 1, mediaType = MediaType.LIVE, itemId = news, addedAt = 5))
    }

    @After
    fun close() { db.close() }

    private suspend fun visibleIds(profile: Long = 1, key: LiveKey? = null, query: String? = null, alpha: Boolean = false): List<Long> =
        repo.visibleChannels(profile, activeFor(profile), key = key, query = query, alpha = alpha).map { it.channelId }

    @Test
    fun `lists are one logical row per channel and visibility combines hidden sealed kids and category union`() = runBlocking {
        assertEquals(4, visibleIds().size)
        val byName = repo.visibleChannels(1, activeFor(), alpha = true).map { it.name }
        assertEquals(listOf("Adult", "News One", "Sport One", "Union"), byName)

        // Hidden category: hides channels whose whole category union is hidden, not a channel with another visible category.
        customize.setCategoryHidden(1, MediaType.LIVE, "1:12", true)
        val afterHide = visibleIds()
        assertTrue(newsId > 0)
        assertEquals(setOf("Adult", "Sport One", "Union"), afterHide.map { id ->
            db.logicalChannelDao().getById(id)!!.name
        }.toSet())
        // Ordinary hidden category does not remove a channel from Favorites.
        assertEquals(listOf(db.logicalChannelDao().findByIdentityKey("n:news one")!!.id), visibleIds(key = LiveKey.Favorites))

        // Legacy source-key hide removes a logical channel through its source key too.
        customize.setItemHidden(1, MediaType.LIVE, CustomizeKeys.channel(db.channelAssignmentDao().source(sSport)!!), "Sport One", true)
        assertFalse(visibleIds().any { db.logicalChannelDao().getById(it)!!.name == "Sport One" })
        customize.setItemHidden(1, MediaType.LIVE, CustomizeKeys.channel(db.channelAssignmentDao().source(sSport)!!), "Sport One", false)

        // Logical rename and EPG override/matches win.
        customize.renameItem(1, MediaType.LIVE, "ch:n:union", "My Union")
        assertEquals("My Union", repo.visibleChannels(1, activeFor()).single { it.channelId == db.logicalChannelDao().findByIdentityKey("n:union")!!.id }.name)
        val unionId = db.logicalChannelDao().findByIdentityKey("n:union")!!.id
        assertNull(repo.epgChannelIdFor(1, unionId))
        customize.setEpgMatch(1, MediaType.LIVE, "ch:n:union", "manual.union")
        assertEquals("manual.union", repo.epgChannelIdFor(1, unionId))

        // Sealed category (PIN lock) hides even from Favorites until unlocked.
        customize.setCategoryHidden(1, MediaType.LIVE, "1:12", false)
        settings.setCustomizePin(1, "1234")
        customize.setCategoryLocked(1, MediaType.LIVE, "1:12", true)
        val newsCh = db.logicalChannelDao().findByIdentityKey("n:news one")!!.id
        assertFalse(visibleIds().contains(newsCh))
        assertFalse(visibleIds(key = LiveKey.Favorites).contains(newsCh))
        session.unlock(1, MediaType.LIVE, "1:12")
        assertTrue(visibleIds().contains(newsCh))

        // Kids profile hides the adult category; a union channel with another visible category stays.
        val kidVisible = visibleIds(profile = 2).map { db.logicalChannelDao().getById(it)!!.name }.toSet()
        assertFalse("Adult" in kidVisible)
        assertEquals("Adult channel has only the adult category", setOf("News One", "Sport One", "Union"), kidVisible)
    }

    @Test
    fun `source reader exposes source flags and remember-last-good preferences`() = runBlocking {
        val newsCh = db.logicalChannelDao().findByIdentityKey("n:news one")!!.id
        db.logicalChannelDao().updateAll(listOf(db.logicalChannelDao().getById(newsCh)!!.copy(primarySourceId = sNews)))
        assertEquals(1, repo.sources(newsCh).size)
        assertTrue(repo.sources(newsCh).single().isPrimary)
        assertFalse(repo.sources(newsCh).single().isPinned)

        coordinator.pinSource(newsCh, sNews, now = 100)
        coordinator.rememberGoodSource(newsCh, sNews, now = 200)
        val pref = repo.sourcePreferences(newsCh)!!
        assertEquals(sNews, pref.pinnedSourceRowId)
        assertEquals(sNews, pref.rememberedSourceRowId)
        assertEquals(2L, pref.rememberedProviderSourceId)
        assertEquals(200L, pref.rememberedAt)
        val source = repo.sources(newsCh).single()
        assertTrue(source.isPreferred)
        assertTrue(source.isPinned)
        assertTrue(source.isRememberedGood)

        // Channel with two sources: preferred/remembered flags differ.
        val sportCh = db.logicalChannelDao().findByIdentityKey("n:sport one")!!.id
        val second = db.channelAssignmentDao().insertSource(ChannelSourceEntity(channelId = sportCh, sourceId = 2, remoteId = "alt", name = "Sport One Alt", streamUrl = "alt", sortOrder = 9))
        coordinator.refreshChannel(sportCh, now = 300)
        val both = repo.sources(sportCh)
        assertEquals(2, both.size)
        assertEquals(1, both.count { it.isPrimary })
    }

    @Test
    fun `custom category lists logical members plus linked folders with manual order`() = runBlocking {
        val custom = customize.createCustomCategory(1, MediaType.LIVE, "Mine").id
        val sportCh = db.logicalChannelDao().findByIdentityKey("n:sport one")!!.id
        val newsCh = db.logicalChannelDao().findByIdentityKey("n:news one")!!.id
        val unionCh = db.logicalChannelDao().findByIdentityKey("n:union")!!.id
        // Linked provider folder Sport contains sportCh; direct membership adds newsCh.
        customize.setFolderLinked(1, MediaType.LIVE, custom, "1:11", linked = true)
        db.customCategoryDao().insertAll(
            listOf(
                CustomCategoryMemberEntity(profileId = 1, mediaType = MediaType.LIVE, contextKey = custom, itemId = newsCh, position = 0),
                CustomCategoryMemberEntity(profileId = 1, mediaType = MediaType.LIVE, contextKey = custom, itemId = unionCh, position = 1),
            ),
        )
        val rows = repo.visibleRows(1, activeFor(), key = LiveKey.Custom(custom), alpha = false)
        assertEquals(setOf(sportCh, newsCh, unionCh), rows.map { it.channel.channelId }.toSet())

        // Manual order (logical content_order) on the custom list: union first, news second, sport last.
        db.contentOrderDao().insertAll(
            listOf(
                ContentOrderEntity(profileId = 1, mediaType = MediaType.LIVE, contextKey = custom, itemId = unionCh, position = 0),
                ContentOrderEntity(profileId = 1, mediaType = MediaType.LIVE, contextKey = custom, itemId = newsCh, position = 1),
            ),
        )
        val ordered = repo.visibleRows(1, activeFor(), key = LiveKey.Custom(custom), alpha = false).map { it.channel.channelId }
        assertEquals(listOf(unionCh, newsCh, sportCh), ordered)

        // Folder key with manual order follows saved slots.
        val catKey = CustomizeKeys.category(db.categoryDao().getById(newsId)!!)
        db.contentOrderDao().insertAll(
            listOf(
                ContentOrderEntity(profileId = 1, mediaType = MediaType.LIVE, contextKey = catKey, itemId = unionCh, position = 0),
                ContentOrderEntity(profileId = 1, mediaType = MediaType.LIVE, contextKey = catKey, itemId = newsCh, position = 1),
            ),
        )
        assertEquals(listOf(unionCh, newsCh), repo.visibleRows(1, activeFor(), key = LiveKey.Folder(newsId), alpha = false).map { it.channel.channelId })
        // Custom list FTS search stays inside the custom category.
        assertEquals(listOf(newsCh), repo.visibleRows(1, activeFor(), key = LiveKey.Custom(custom), query = "news").map { it.channel.channelId })
    }

    @Test
    fun `customize snapshot includes hidden rows linked folders manual order member positions and alias keys`() = runBlocking {
        val sportCh = db.logicalChannelDao().findByIdentityKey("n:sport one")!!.id
        val newsCh = db.logicalChannelDao().findByIdentityKey("n:news one")!!.id
        val unionCh = db.logicalChannelDao().findByIdentityKey("n:union")!!.id
        customize.setItemHidden(1, MediaType.LIVE, CustomizeKeys.logicalChannel(db.logicalChannelDao().getById(sportCh)!!), "Sport One", true)
        val custom = "custom:snap"
        val newsCatKey = CustomizeKeys.category(db.categoryDao().getById(newsId)!!)
        customize.update(1, MediaType.LIVE) {
            it.copy(customCategories = listOf(tv.own.owntv.core.customize.CustomCategory(custom, "Snap", folders = setOf(newsCatKey))))
        }
        db.customCategoryDao().replaceContext(1, MediaType.LIVE, custom, listOf(
            CustomCategoryMemberEntity(profileId = 1, mediaType = MediaType.LIVE, contextKey = custom, itemId = newsCh, position = 0),
            CustomCategoryMemberEntity(profileId = 1, mediaType = MediaType.LIVE, contextKey = custom, itemId = unionCh, position = 1),
            CustomCategoryMemberEntity(profileId = 1, mediaType = MediaType.LIVE, contextKey = custom, itemId = sportCh, position = 2),
        ))
        // Membership order is the fallback when content_order has no rows.
        val rows = repo.visibleRows(1, activeFor(), key = LiveKey.Custom(custom), alpha = false)
        assertEquals(listOf(newsCh, unionCh), rows.map { it.channel.channelId })
        // Snapshot includes hidden Sport One and reports hidden flags/order/positions.
        val snap = repo.customizeSnapshot(1, activeFor(), LiveKey.Custom(custom))
        val hiddenSport = snap.rows.single { it.row.channel.channelId == sportCh }
        assertTrue(hiddenSport.hidden)
        assertFalse("category-hide state is separate from item hide", hiddenSport.categoryHidden)
        assertFalse(hiddenSport.sealed)
        assertEquals("Sport One", hiddenSport.baseName)
        assertEquals("Sport One", hiddenSport.displayName)
        assertFalse(hiddenSport.renamed)
        val newsRow = snap.rows.single { it.row.channel.channelId == newsCh }
        assertTrue("custom:snap" in newsRow.linkedFoldersByCustom)
        assertTrue(newsRow.isLinkedInCustom("custom:snap"))
        assertTrue(newsId in newsRow.linkedFoldersByCustom.getValue("custom:snap"))
        assertEquals(newsCh, repo.findByIdentityKey("n:news one")?.channelId)
        db.historyDao().insertIfAbsent(tv.own.owntv.core.database.entity.WatchHistoryEntity(profileId = 1, mediaType = MediaType.LIVE, itemId = newsCh, watchedAt = 123))
        assertEquals(newsCh, repo.recentlyWatchedRows(1, activeFor()).first().first.channel.channelId)
        assertEquals(3, snap.rows.size)
        assertEquals(mapOf(newsCh to 0, unionCh to 1, sportCh to 2), snap.memberPositions)
        assertEquals(0, snap.rows.single { it.row.channel.channelId == newsCh }.memberPosition)
        // Member keys include logical ch:, variant v:, legacy source and channel aliases.
        val keys = repo.customCategoryMemberKeysWithAliases(1, custom)
        assertTrue("ch:n:news one" in keys)
        assertTrue("v:2:r2" in keys)
        assertTrue("2:r2" in keys)
        assertTrue("n:old news" in keys)
        assertTrue(newsCh > 0 && unionCh > 0)
    }

    @Test
    fun `row model exposes source count preview source badges guide and catch-up and paging slices logical rows`() = runBlocking {
        val newsCh = db.logicalChannelDao().findByIdentityKey("n:news one")!!.id
        val row = repo.visibleRows(1, activeFor(), alpha = false).single { it.channel.channelId == newsCh }
        assertEquals(1, row.sourceCount)
        assertEquals(sNews, row.selectedPreviewSource?.sourceRowId)
        assertEquals("news.epg", row.epgChannelId)
        assertTrue(row.catchUpAvailable)
        assertEquals(2, row.catchUpDays)
        assertTrue(row.sources.single().isPrimary || row.sources.single().isPreferred || row.sources.single().enabled)
        assertTrue("P2" in row.badges)

        val paging = repo.paging(1, activeFor(), alpha = true)
        val first = paging.load(androidx.paging.PagingSource.LoadParams.Refresh(null, 2, false)) as androidx.paging.PagingSource.LoadResult.Page
        assertEquals(2, first.data.size)
        assertNotNull(first.nextKey)
        val second = paging.load(androidx.paging.PagingSource.LoadParams.Append(first.nextKey!!, 2, false)) as androidx.paging.PagingSource.LoadResult.Page
        assertEquals(4, first.data.size + second.data.size)

        assertEquals(4, repo.countVisible(1, activeFor()))
        assertEquals(1, repo.favoriteCount(1, sourceIds).first())
        assertEquals(0, repo.historyCount(1, sourceIds).first())
        assertEquals(1, repo.catchupCount(sourceIds).first())
        assertEquals(1, repo.lookupRowsByNumber(sourceIds, 10).single().sourceCount)
        assertNotNull(repo.channelRow(1, newsCh))
    }

    @Test
    fun `lookup by number epg and logical FTS returns logical refs`() = runBlocking {
        val newsCh = db.logicalChannelDao().findByIdentityKey("n:news one")!!.id
        assertEquals(listOf(newsCh), repo.lookupByNumber(sourceIds, 20).map { it.channelId })
        assertEquals(listOf(newsCh), repo.lookupByEpg(sourceIds, listOf("news.epg")).map { it.channelId })
        assertEquals(listOf(newsCh), repo.visibleChannels(1, activeFor(), query = "old news").map { it.channelId })
        assertEquals(listOf(newsCh), repo.visibleChannels(1, activeFor(), query = "news*").map { it.channelId })
    }
}
