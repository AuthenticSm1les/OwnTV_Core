package tv.own.owntv.core.recording

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.entity.ChannelSourceEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.database.entity.LogicalChannelEntity
import tv.own.owntv.core.database.entity.RecordingEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.download.DownloadServer
import tv.own.owntv.core.download.DownloadServerProfileStore
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.live.ChannelSourceReader
import tv.own.owntv.core.network.ConnectivityObserver
import tv.own.owntv.core.live.OpenStreamRegistry
import tv.own.owntv.core.model.LiveSource
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.reminder.ReminderManager
import tv.own.owntv.core.reminder.ReminderScheduler
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.stalker.StalkerAuthManager
import tv.own.owntv.core.stalker.StalkerClient
import tv.own.owntv.core.stalker.StreamUrlResolver
import tv.own.owntv.core.sync.ChannelAssignmentCoordinator
import java.io.File

/** Phase 1.4 logical recording binding, source selection, rules/reminders dedupe and resync stability. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RecordingLogicalTest {
    private val app = RuntimeEnvironment.getApplication()
    private val db = jvmTestDatabase()
    private lateinit var reader: ChannelSourceReader
    private lateinit var selector: RecordingSourceSelector
    private lateinit var coordinator: ChannelAssignmentCoordinator
    private lateinit var channel: LogicalChannelEntity
    private lateinit var lowSource: ChannelSourceEntity
    private lateinit var hdSource: ChannelSourceEntity
    private lateinit var archiveSource: ChannelSourceEntity
    private val now = System.currentTimeMillis()

    @Before
    fun seed() = runBlocking {
        reader = ChannelSourceReader(db.logicalChannelDao(), db.channelAssignmentDao(), db.sourceDao())
        selector = RecordingSourceSelector(db.logicalChannelDao(), reader, db.sourceDao())
        coordinator = ChannelAssignmentCoordinator(db, db.channelAssignmentDao())
        db.profileDao().insert(tv.own.owntv.core.database.entity.ProfileEntity(id = 1, name = "Me", avatarColor = 0))
        db.sourceDao().insert(SourceEntity(id = 1, name = "P1", type = SourceType.M3U, url = "http://x/1", sortOrder = 0))
        db.sourceDao().insert(SourceEntity(id = 2, name = "P2", type = SourceType.M3U, url = "http://x/2", sortOrder = 1))
        val chId = db.logicalChannelDao().insertAll(
            listOf(LogicalChannelEntity(identityKey = "n:news", identityBase = "n:news", name = "News", epgChannelId = "guide.news")),
        ).single()
        channel = db.logicalChannelDao().getById(chId)!!
        lowSource = db.channelAssignmentDao().source(db.channelAssignmentDao().insertSource(ChannelSourceEntity(channelId = chId, sourceId = 1, remoteId = "r1", name = "News", streamUrl = "http://x/1.ts", epgChannelId = "guide.news", sortOrder = 0)))!!
        hdSource = db.channelAssignmentDao().source(db.channelAssignmentDao().insertSource(ChannelSourceEntity(channelId = chId, sourceId = 2, remoteId = "r2", name = "News ᴴᴰ", streamUrl = "http://x/2.ts", epgChannelId = "guide.news", sortOrder = 1)))!!
        archiveSource = db.channelAssignmentDao().source(db.channelAssignmentDao().insertSource(ChannelSourceEntity(channelId = chId, sourceId = 2, remoteId = "r3", name = "News Archive", streamUrl = "http://x/3.ts", epgChannelId = "guide.news", catchup = true, catchupDays = 7, catchupType = "default", sortOrder = 2)))!!
        db.logicalChannelDao().updateAll(listOf(channel.copy(primarySourceId = hdSource.id)))
    }

    @After
    fun close() { db.close() }

    @Test
    fun `source selector prefers pin remembered quality and filters catch-up to archive capable sources`() = runBlocking {
        // Automatic: HD beats plain, guide/playlist/sort/id order.
        assertEquals(hdSource.id, selector.select(channel.id)!!.source.sourceRowId)

        // Requested / pin wins over quality.
        assertEquals(lowSource.id, selector.select(channel.id, requestedSourceRowId = lowSource.id)!!.source.sourceRowId)
        coordinator.pinSource(channel.id, lowSource.id, now = 100)
        assertEquals(lowSource.id, selector.select(channel.id)!!.source.sourceRowId)

        // Clear pin -> remembered last-good wins over automatic quality.
        coordinator.clearPin(channel.id, now = 200)
        coordinator.rememberGoodSource(channel.id, archiveSource.id, now = 300)
        assertEquals(archiveSource.id, selector.select(channel.id)!!.source.sourceRowId)

        // Catch-up: only archive-capable source whose window covers the programme start.
        assertEquals(archiveSource.id, selector.select(channel.id, archiveProgrammeStartMs = now - 3 * 24 * 60 * 60 * 1000L)?.source?.sourceRowId)
        assertNull("no archive source covers 8 days", selector.select(channel.id, archiveProgrammeStartMs = now - 8 * 24 * 60 * 60 * 1000L))
        // Pin to a non-archive source is ignored for catch-up.
        assertTrue(selector.select(channel.id, archiveProgrammeStartMs = now - 60_000L)?.source?.catchup == true)
    }

    @Test
    fun `recording start binds fallback once and never switches source mid-recording`() = runBlocking {
        val base = RecordingEntity(
            id = 1, profileId = 1, sourceId = lowSource.sourceId, channelId = channel.id, channelSourceId = lowSource.id,
            channelName = "News", streamUrl = lowSource.streamUrl, title = "News",
            programmeStartMs = now + 60_000, programmeStopMs = now + 3_600_000, startMs = now + 60_000, stopMs = now + 3_660_000,
            filePath = null,
        )
        db.recordingDao().upsert(base)
        // Scheduled source still exists: untouched.
        val kept = RecordingLogicalBinding.prepare(base, db.logicalChannelDao(), reader, selector, db.recordingDao(), now)
        assertEquals(lowSource.id, kept.channelSourceId)
        assertEquals(lowSource.sourceId, kept.sourceId)

        // Scheduled source disappears before start: fallback chosen + persisted once.
        coordinator.removeSource(lowSource.id, now = 400)
        val fallback = RecordingLogicalBinding.prepare(base, db.logicalChannelDao(), reader, selector, db.recordingDao(), now)
        assertTrue(fallback.channelSourceId != lowSource.id)
        assertEquals(hdSource.id, fallback.channelSourceId)
        assertEquals(2L, fallback.sourceId)
        val persisted = db.recordingDao().getById(1)!!
        assertEquals(hdSource.id, persisted.channelSourceId)
        assertEquals(2L, persisted.sourceId)

        // A better/new source later does not switch the recording mid-flight.
        val newer = db.channelAssignmentDao().source(db.channelAssignmentDao().insertSource(ChannelSourceEntity(channelId = channel.id, sourceId = 2, remoteId = "r4", name = "News 8K", streamUrl = "http://x/4.ts", epgChannelId = "guide.news", sortOrder = 0)))!!
        val again = RecordingLogicalBinding.prepare(persisted, db.logicalChannelDao(), reader, selector, db.recordingDao(), now)
        assertEquals(hdSource.id, again.channelSourceId)
        assertEquals(hdSource.id, RecordingLogicalBinding.source(again, db.logicalChannelDao(), reader, db.channelDao())!!.id)
        // Source deleted mid-recording: no silent switch, recording reports channel gone.
        coordinator.removeSource(hdSource.id, now = 500)
        assertNull(RecordingLogicalBinding.source(again, db.logicalChannelDao(), reader, db.channelDao()))
    }

    @Test
    fun `logical schedule populates channelId and channelSourceId and dedupes on logical channel plus starter`() = runBlocking {
        val client = OkHttpClient()
        val stalker = StalkerClient(client)
        val settings = SettingsRepository(app, LocaleStore.from(app))
        val streams = OpenStreamRegistry()
        val engine = RecordingEngine(
            context = app,
            recordingDao = db.recordingDao(),
            channelDao = db.channelDao(),
            client = client,
            sourceDao = db.sourceDao(),
            streamUrlResolver = StreamUrlResolver(StalkerAuthManager(stalker), stalker),
            streams = streams,
            settings = settings,
            connectivity = ConnectivityObserver(app),
            activityTracker = RecordingActivityTracker(),
            server = DownloadServer(client, DownloadServerProfileStore(app)),
            logicalChannels = db.logicalChannelDao(),
            channelSources = reader,
            recordingSourceSelector = selector,
        )
        val manager = RecordingManager(
            context = app,
            recordingDao = db.recordingDao(),
            sourceDao = db.sourceDao(),
            settings = settings,
            streams = streams,
            engine = engine,
            scheduler = RecordingScheduler(app, db.recordingDao()),
            channelDao = db.channelDao(),
            epgDao = db.epgDao(),
            liveSettings = { SectionCustomizations() },
            logicalChannels = db.logicalChannelDao(),
            channelSources = reader,
            recordingSourceSelector = selector,
        )
        val live = reader.sourcesForChannel(channel.id).first { it.sourceRowId == hdSource.id }
        val start = now + 120_000
        val stop = start + 600_000
        val scheduled = manager.scheduleManual(1, channel, live, start, stop)!!
        assertEquals(channel.id, scheduled.channelId)
        assertEquals(hdSource.id, scheduled.channelSourceId)
        assertEquals(hdSource.sourceId, scheduled.sourceId)
        assertEquals("News", scheduled.channelName)
        assertEquals(live.streamUrl, scheduled.streamUrl)
        // Second press on the same logical channel/time dedupes on the same row.
        val again = manager.scheduleManual(1, channel, live, start, stop)!!
        assertEquals(scheduled.id, again.id)
        assertEquals(1, db.recordingDao().observeForProfile(1).first().count { it.channelId == channel.id })

        // Logical series rule dedupes on (profile, logical channel, titleKey) and schedules a row
        // carrying logical channelId + chosen channelSourceId.
        val showStart = now + 2 * 3_600_000L
        db.epgDao().upsertProgrammes(
            listOf(
                EpgProgrammeEntity(sourceId = -1, epgChannelId = "guide.news", startMs = showStart, stopMs = showStart + 3_600_000, title = "Evening News"),
            ),
        )
        val rule = manager.addSeriesRule(1, channel, "Evening News", live)
        assertEquals(channel.id, rule.channelId)
        val storedRule = db.recordingDao().findRule(1, channel.id, RecordingRuleMatcher.fold("Evening News"))!!
        assertEquals(rule.id, storedRule.id)
        assertEquals(channel.id, storedRule.channelId)
        val rows = db.recordingDao().observeForProfile(1).first()
        assertTrue(rows.any { it.ruleId == rule.id && it.channelId == channel.id && it.channelSourceId == hdSource.id })
        // Applying rules again does not duplicate the showing.
        val before = rows.count { it.ruleId == rule.id }
        manager.applyRules()
        assertEquals(before, db.recordingDao().observeForProfile(1).first().count { it.ruleId == rule.id })
    }

    @Test
    fun `logical reminder dedupe uses logical channel id and source epg binding`() = runBlocking {
        val manager = ReminderManager(db.reminderDao(), ReminderScheduler(app, db.reminderDao()))
        val live = reader.sourcesForChannel(channel.id).first { it.sourceRowId == archiveSource.id }
        val start = now + 10 * 60_000
        assertTrue(manager.add(1, channel, live, "Headlines", start, start + 60_000))
        assertTrue(manager.add(1, channel, live, "Headlines updated", start, start + 60_000))
        val all = db.reminderDao().all()
        assertEquals(1, all.size)
        assertEquals(channel.id, all.single().channelId)
        assertEquals("guide.news", all.single().epgChannelId)
        assertEquals("Headlines updated", all.single().title)
    }
}
