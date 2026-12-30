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
            db.sourceDao().insert(SourceEntity(id = 2, name = "P2", type = SourceType.M3U, url = "http://h/2", createdAt = 2, sortOrder = 2))
            db.sourceDao().link(ProfileSourceCrossRef(1, 1))
            db.sourceDao().link(ProfileSourceCrossRef(1, 2))
            db.categoryDao().insertAll(listOf(
                CategoryEntity(id = 10, sourceId = 1, mediaType = MediaType.LIVE, name = "Sport", remoteId = "10", sortOrder = 1),
                CategoryEntity(id = 20, sourceId = 2, mediaType = MediaType.LIVE, name = "Sport", remoteId = "20", sortOrder = 2),
            ))
            settings.setActiveProfile(1)
            val first = ChannelEntity(id = 1, sourceId = 1, categoryId = 10, name = "ES| DAZN LaLiga FHD", streamUrl = "http://x/1", remoteId = "1", sortOrder = 1)
            val list = listOf(
                first,
                first.copy(id = 2, sourceId = 2, categoryId = 20, name = "DAZN LaLiga HD", streamUrl = "http://x/2", remoteId = "2", sortOrder = 2),
                first.copy(id = 3, name = "ES| DAZN LaLiga 4K", streamUrl = "http://x/3", remoteId = "3", sortOrder = 3),
            )
            db.channelDao().insertAll(list)
            settings.setGroupDuplicateChannels(true)
            assertEquals(true, settings.groupDuplicateChannels.first())

            val versions = ChannelVersions(db.channelDao(), db.categoryDao(), db.sourceDao(), db.profileDao(), store, settings)
            val found = versions.of(first).map { it.channel }
            assertEquals(setOf(1L, 2L, 3L), found.map { it.id }.toSet())
            // Each Sources row keeps its own playlist and stream URL, so picking one tunes that variant.
            assertEquals(
                mapOf(1L to (1L to "http://x/1"), 2L to (2L to "http://x/2"), 3L to (1L to "http://x/3")),
                found.associate { it.id to (it.sourceId to it.streamUrl) },
            )
            assertEquals(listOf(1L, 2L), found.map { it.sourceId }.distinct())

            val collapsed = ChannelGrouping.collapse(list, sourceOrder = listOf(1L, 2L))
            assertEquals(1, collapsed.size)
            assertEquals(
                setOf("http://x/1", "http://x/2", "http://x/3"),
                ChannelGrouping.variantsOf(collapsed.single(), list, sourceOrder = listOf(1L, 2L)).map { it.streamUrl }.toSet(),
            )
            settings.setGroupDuplicateChannels(false)
        } finally {
            db.close()
        }
    }
}
