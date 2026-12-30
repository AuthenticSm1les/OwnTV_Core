package tv.own.owntv.core.live

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.customize.CategoryLockView
import tv.own.owntv.core.customize.CategoryUnlockSession
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.ProfileSourceCrossRef
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.settings.SettingsRepository

/** Turning grouping on must not change the variants the player's Sources menu can reach. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChannelVersionsGroupingTest {

    @Test
    fun `grouping leaves every channel variant in ChannelVersions`() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val db = jvmTestDatabase()
        try {
            val settings = SettingsRepository(app, LocaleStore.from(app))
            val store = CustomizationStore(app, CategoryLockView(settings, CategoryUnlockSession(), db.categoryDao(), db.profileDao()))
            store.importAll(emptyMap())
            db.profileDao().insert(ProfileEntity(id = 1, name = "Me", avatarColor = 0))
            db.sourceDao().insert(SourceEntity(id = 1, name = "P1", type = SourceType.M3U, url = "http://h/1", createdAt = 1, sortOrder = 1))
            db.sourceDao().link(ProfileSourceCrossRef(1, 1))
            db.categoryDao().insertAll(listOf(CategoryEntity(id = 10, sourceId = 1, mediaType = MediaType.LIVE, name = "Sport", remoteId = "10", sortOrder = 1)))
            settings.setActiveProfile(1)
            val first = ChannelEntity(id = 1, sourceId = 1, categoryId = 10, name = "ES| DAZN LaLiga FHD", streamUrl = "http://x/1", remoteId = "1", sortOrder = 1)
            val list = listOf(
                first,
                first.copy(id = 2, name = "DAZN LaLiga HD", streamUrl = "http://x/2", remoteId = "2", sortOrder = 2),
                first.copy(id = 3, name = "ES| DAZN LaLiga 4K", streamUrl = "http://x/3", remoteId = "3", sortOrder = 3),
            )
            db.channelDao().insertAll(list)
            settings.setGroupDuplicateChannels(true)
            assertEquals(true, settings.groupDuplicateChannels.first())

            val versions = ChannelVersions(db.channelDao(), db.categoryDao(), db.sourceDao(), db.profileDao(), store, settings)
            assertEquals(setOf(1L, 2L, 3L), versions.of(first).map { it.channel.id }.toSet())

            val collapsed = ChannelGrouping.collapse(list, sourceOrder = listOf(1L))
            assertEquals(1, collapsed.size)
            assertEquals(
                setOf("http://x/1", "http://x/2", "http://x/3"),
                ChannelGrouping.variantsOf(collapsed.single(), list, sourceOrder = listOf(1L)).map { it.streamUrl }.toSet(),
            )
            settings.setGroupDuplicateChannels(false)
        } finally {
            db.close()
        }
    }
}
