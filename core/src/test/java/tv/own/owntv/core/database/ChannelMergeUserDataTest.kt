package tv.own.owntv.core.database

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.database.entity.ContentOrderEntity
import tv.own.owntv.core.database.entity.CustomCategoryMemberEntity
import tv.own.owntv.core.database.entity.FavoriteEntity
import tv.own.owntv.core.database.entity.LogicalChannelEntity
import tv.own.owntv.core.database.entity.PlaybackProgressEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.RecordingEntity
import tv.own.owntv.core.database.entity.RecordingRuleEntity
import tv.own.owntv.core.database.entity.ReminderEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.entity.WatchHistoryEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.RecordingStatus
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.sync.ChannelAssignmentCoordinator

/** Phase 1.2 mergeChannels dedupe matrix for all logical user data tables. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChannelMergeUserDataTest {
    private lateinit var db: OwnTVDatabase
    private lateinit var coordinator: ChannelAssignmentCoordinator

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), OwnTVDatabase::class.java)
            .setDriver(BundledSQLiteDriver())
            .allowMainThreadQueries()
            .build()
        coordinator = ChannelAssignmentCoordinator(db, db.channelAssignmentDao())
    }

    @After
    fun close() { db.close() }

    private suspend fun channel(key: String, name: String): Long =
        db.logicalChannelDao().insertAll(
            listOf(LogicalChannelEntity(identityKey = key, identityBase = "n:${key.removePrefix("n:")}", name = name)),
        ).single()

    @Test
    fun `merge moves and dedupes all logical user data onto the target`() = runBlocking {
        db.profileDao().insert(ProfileEntity(id = 1, name = "Main", avatarColor = 0))
        db.profileDao().insert(ProfileEntity(id = 2, name = "Other", avatarColor = 0))
        db.sourceDao().insert(SourceEntity(id = 1, name = "P1", type = SourceType.M3U, url = "http://x"))
        val target = channel("n:target", "Target")
        val from = channel("n:from", "From")

        // Favorites: duplicate on profile1 dedupes; profile2's favorite moves.
        db.favoriteDao().add(FavoriteEntity(profileId = 1, mediaType = MediaType.LIVE, itemId = target, addedAt = 10))
        db.favoriteDao().add(FavoriteEntity(profileId = 1, mediaType = MediaType.LIVE, itemId = from, addedAt = 5))
        db.favoriteDao().add(FavoriteEntity(profileId = 2, mediaType = MediaType.LIVE, itemId = from, addedAt = 7))

        // History: duplicate keeps the later watchedAt; profile2 moves.
        db.historyDao().insertIfAbsent(WatchHistoryEntity(profileId = 1, mediaType = MediaType.LIVE, itemId = target, watchedAt = 10))
        db.historyDao().insertIfAbsent(WatchHistoryEntity(profileId = 1, mediaType = MediaType.LIVE, itemId = from, watchedAt = 20))
        db.historyDao().insertIfAbsent(WatchHistoryEntity(profileId = 2, mediaType = MediaType.LIVE, itemId = from, watchedAt = 15))

        // Progress: newest updatedAt wins; older from row does not overwrite target.
        db.progressDao().save(PlaybackProgressEntity(profileId = 1, mediaType = MediaType.LIVE, itemId = target, positionMs = 100, durationMs = 900, updatedAt = 10))
        db.progressDao().save(PlaybackProgressEntity(profileId = 1, mediaType = MediaType.LIVE, itemId = from, positionMs = 200, durationMs = 800, updatedAt = 20))
        db.progressDao().save(PlaybackProgressEntity(profileId = 2, mediaType = MediaType.LIVE, itemId = target, positionMs = 300, durationMs = 700, updatedAt = 50))
        db.progressDao().save(PlaybackProgressEntity(profileId = 2, mediaType = MediaType.LIVE, itemId = from, positionMs = 400, durationMs = 600, updatedAt = 40))

        // Order and custom memberships: MIN position kept.
        db.contentOrderDao().insertAll(
            listOf(
                ContentOrderEntity(profileId = 1, mediaType = MediaType.LIVE, contextKey = "k", itemId = target, position = 5),
                ContentOrderEntity(profileId = 1, mediaType = MediaType.LIVE, contextKey = "k", itemId = from, position = 2),
                ContentOrderEntity(profileId = 1, mediaType = MediaType.LIVE, contextKey = "other", itemId = from, position = 4),
            ),
        )
        db.customCategoryDao().insertAll(
            listOf(
                CustomCategoryMemberEntity(profileId = 1, mediaType = MediaType.LIVE, contextKey = "custom:a", itemId = target, position = 6),
                CustomCategoryMemberEntity(profileId = 1, mediaType = MediaType.LIVE, contextKey = "custom:a", itemId = from, position = 1),
                CustomCategoryMemberEntity(profileId = 1, mediaType = MediaType.LIVE, contextKey = "custom:b", itemId = from, position = 3),
            ),
        )

        // Recordings: duplicate where target has no file and from has one keeps the recorded file;
        // duplicate where both have files keeps the target; non-duplicate moves.
        db.recordingDao().upsert(
            RecordingEntity(profileId = 1, sourceId = 1, channelId = target, channelSourceId = 99, channelName = "T", streamUrl = "u", title = "Same", programmeStartMs = 100, programmeStopMs = 200, startMs = 90, stopMs = 210, status = RecordingStatus.SCHEDULED),
        )
        db.recordingDao().upsert(
            RecordingEntity(profileId = 1, sourceId = 1, channelId = from, channelSourceId = 98, channelName = "F", streamUrl = "u", title = "Same", programmeStartMs = 100, programmeStopMs = 200, startMs = 90, stopMs = 210, status = RecordingStatus.COMPLETED, filePath = "/rec/f.ts", bytes = 55),
        )
        db.recordingDao().upsert(
            RecordingEntity(profileId = 1, sourceId = 1, channelId = target, channelName = "T", streamUrl = "u", title = "Both", programmeStartMs = 200, programmeStopMs = 300, startMs = 190, stopMs = 310, status = RecordingStatus.COMPLETED, filePath = "/rec/t.ts"),
        )
        db.recordingDao().upsert(
            RecordingEntity(profileId = 1, sourceId = 1, channelId = from, channelName = "F", streamUrl = "u", title = "Both", programmeStartMs = 200, programmeStopMs = 300, startMs = 190, stopMs = 310, status = RecordingStatus.COMPLETED, filePath = "/rec/f2.ts"),
        )
        db.recordingDao().upsert(
            RecordingEntity(profileId = 1, sourceId = 1, channelId = from, channelName = "F", streamUrl = "u", title = "OnlyFrom", programmeStartMs = 300, programmeStopMs = 400, startMs = 290, stopMs = 410, status = RecordingStatus.SCHEDULED),
        )

        // Rules: duplicate on target should become enabled if either rule was enabled; non-duplicate moves.
        db.recordingDao().upsertRule(RecordingRuleEntity(profileId = 1, sourceId = 1, channelId = target, channelName = "T", title = "News", titleKey = "news", enabled = false))
        db.recordingDao().upsertRule(RecordingRuleEntity(profileId = 1, sourceId = 1, channelId = from, channelName = "F", title = "News", titleKey = "news", enabled = true))
        db.recordingDao().upsertRule(RecordingRuleEntity(profileId = 1, sourceId = 1, channelId = from, channelName = "F", title = "Sport", titleKey = "sport", enabled = true))

        // Reminders: duplicate startMs dedupes; non-duplicate moves.
        db.reminderDao().upsert(ReminderEntity(profileId = 1, channelId = target, channelName = "T", title = "Dup", startMs = 500, stopMs = 600, leadMinutes = 5, createdAt = 1))
        db.reminderDao().upsert(ReminderEntity(profileId = 1, channelId = from, channelName = "F", title = "Dup", startMs = 500, stopMs = 600, leadMinutes = 5, createdAt = 1))
        db.reminderDao().upsert(ReminderEntity(profileId = 1, channelId = from, channelName = "F", title = "Only", startMs = 700, stopMs = 800, leadMinutes = 5, createdAt = 1))

        // Tombstones are source-keyed JSON identities (Phase 5 rewrites keys); merge preserves them.
        db.tombstoneDao().record(1, "fav", "{\"t\":\"LIVE\",\"src\":1}", 5)

        coordinator.mergeChannels(target, from, now = 1_000)
        assertNull(db.logicalChannelDao().getById(from))
        assertTrue(db.logicalChannelDao().getById(target) != null)

        // favorites
        assertEquals(listOf(1L to target, 2L to target), db.favoriteDao().getAllOnce().map { it.profileId to it.itemId }.sortedBy { it.first })
        // history
        val hist = db.historyDao().getAllOnce().associate { it.profileId to it.watchedAt }
        assertEquals(mapOf(1L to 20L, 2L to 15L), hist)
        assertTrue(db.historyDao().getAllOnce().all { it.itemId == target })
        // progress
        val p1 = db.progressDao().get(1, MediaType.LIVE, target)!!
        assertEquals(200L, p1.positionMs)
        assertEquals(800L, p1.durationMs)
        assertEquals(20L, p1.updatedAt)
        val p2 = db.progressDao().get(2, MediaType.LIVE, target)!!
        assertEquals(300L, p2.positionMs)
        assertEquals(50L, p2.updatedAt)
        assertTrue(db.progressDao().getAllOnce().all { it.itemId == target })
        // order
        val orders = db.contentOrderDao().getAllOnce().associate { it.contextKey to it.position }
        assertEquals(mapOf("k" to 2, "other" to 4), orders)
        assertTrue(db.contentOrderDao().getAllOnce().all { it.itemId == target })
        // memberships
        val members = db.customCategoryDao().getAllOnce().associate { it.contextKey to it.position }
        assertEquals(mapOf("custom:a" to 1, "custom:b" to 3), members)
        assertTrue(db.customCategoryDao().getAllOnce().all { it.itemId == target })
        // recordings
        val recs = db.recordingDao().observeForProfile(1).first()
        assertEquals(3, recs.size)
        assertTrue(recs.all { it.channelId == target })
        val same = recs.single { it.title == "Same" }
        assertEquals("/rec/f.ts", same.filePath)
        assertEquals(98L, same.channelSourceId)
        assertEquals("/rec/t.ts", recs.single { it.title == "Both" }.filePath)
        assertTrue(recs.any { it.title == "OnlyFrom" })
        // rules
        val rules = db.recordingDao().observeRules(1).first()
        assertEquals(2, rules.size)
        assertTrue(rules.all { it.channelId == target })
        assertTrue(rules.single { it.titleKey == "news" }.enabled)
        assertTrue(rules.any { it.titleKey == "sport" })
        // reminders
        val reminders = db.reminderDao().all()
        assertEquals(2, reminders.size)
        assertTrue(reminders.all { it.channelId == target })
        // tombstone untouched
        assertEquals(1, db.tombstoneDao().count())
    }
}
