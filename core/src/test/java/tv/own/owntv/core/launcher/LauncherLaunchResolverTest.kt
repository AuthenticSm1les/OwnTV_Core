package tv.own.owntv.core.launcher

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
import tv.own.owntv.core.database.entity.ChannelCategoryEntity
import tv.own.owntv.core.database.entity.ChannelSourceEntity
import tv.own.owntv.core.database.entity.EpisodeEntity
import tv.own.owntv.core.database.entity.LogicalChannelEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.ProfileSourceCrossRef
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.settings.SettingsRepository

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LauncherLaunchResolverTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val db = jvmTestDatabase()

    @After
    fun close() = db.close()

    @Test
    fun `logical live launch resolves identityKey and enforces hidden item visibility`() = runBlocking {
        val settings = SettingsRepository(context, LocaleStore(context.getSharedPreferences("locale", 0), null))
        val customize = CustomizationStore(context, CategoryLockView(settings, CategoryUnlockSession(), db.categoryDao(), db.profileDao()))
        customize.importAll(emptyMap())
        db.profileDao().insert(ProfileEntity(id = 1, name = "Me", avatarColor = 0))
        db.sourceDao().insert(SourceEntity(id = 1, name = "List", type = SourceType.M3U, url = "http://x/1"))
        db.sourceDao().link(ProfileSourceCrossRef(1, 1))
        val cat = db.categoryDao().insertAll(listOf(CategoryEntity(sourceId = 1, mediaType = MediaType.LIVE, name = "News", remoteId = "n"))).single()
        val chId = db.logicalChannelDao().insertAll(listOf(LogicalChannelEntity(identityKey = "n:news", identityBase = "n:news", name = "News"))).single()
        val rowId = db.channelAssignmentDao().insertSource(ChannelSourceEntity(channelId = chId, sourceId = 1, remoteId = "r1", name = "News", streamUrl = "http://x/1.ts"))
        db.channelAssignmentDao().insertCategories(listOf(ChannelCategoryEntity(chId, cat)))
        val resolver = LauncherLaunchResolver(
            db.sourceDao(), db.channelDao(), db.movieDao(), db.seriesDao(), db.progressDao(), db.categoryDao(), db.profileDao(),
            customize, logicalChannels = db.logicalChannelDao(), channelAssignments = db.channelAssignmentDao(),
        )
        assertEquals(chId, resolver.resolveLiveLogical(1, LauncherDeepLink.Live(identityKey = "n:news"))?.channelId)
        assertEquals(chId, resolver.resolveLiveLogical(1, LauncherDeepLink.Live(itemId = rowId))?.channelId)
        customize.setItemHidden(1, MediaType.LIVE, CustomizeKeys.logicalChannel(db.logicalChannelDao().getById(chId)!!), "News", true)
        assertNull(resolver.resolveLiveLogical(1, LauncherDeepLink.Live(identityKey = "n:news")))
    }

    @Test
    fun `an episode opened from the launcher brings the whole show`() = runBlocking {
        val settings = SettingsRepository(context, LocaleStore(context.getSharedPreferences("locale", 0), null))
        db.profileDao().insert(ProfileEntity(id = 1, name = "Me", avatarColor = 0))
        db.sourceDao().insert(SourceEntity(id = 1, name = "List", type = SourceType.STALKER, url = "http://portal.example"))
        db.sourceDao().link(ProfileSourceCrossRef(1, 1))
        db.seriesDao().insertSeries(listOf(SeriesEntity(id = 5, sourceId = 1, name = "Show", remoteId = "s")))
        fun episode(id: Long, season: Int, number: Int) = EpisodeEntity(
            id = id, seriesId = 5, seasonNumber = season, episodeNumber = number, name = "", streamUrl = "season-$season", remoteId = "e$id",
        )
        db.seriesDao().upsertEpisodes(listOf(episode(1, 0, 1), episode(2, 1, 1), episode(3, 1, 2), episode(4, 2, 1)))
        val resolver = LauncherLaunchResolver(
            db.sourceDao(), db.channelDao(), db.movieDao(), db.seriesDao(), db.progressDao(), db.categoryDao(), db.profileDao(),
            CustomizationStore(context, CategoryLockView(settings, CategoryUnlockSession(), db.categoryDao(), db.profileDao())),
        )

        val launch = resolver.resolveLaunch(1, LauncherDeepLink.Episode(seriesItemId = 5, episodeItemId = 3)) as LauncherLaunch.Episode

        assertEquals(3L, launch.episode.id)
        assertEquals("the seasons in turn, the Specials last", listOf(2L, 3L, 4L, 1L), launch.queue.map { it.id })
    }
}
