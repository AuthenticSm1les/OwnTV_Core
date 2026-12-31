package tv.own.owntv.core.live

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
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
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.entity.ChannelSourceEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.database.entity.LogicalChannelEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.epg.EpgSourceStore
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.model.LiveSource
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.parser.XtreamClient
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.stalker.StalkerAuthManager
import tv.own.owntv.core.stalker.StalkerClient
import tv.own.owntv.core.stalker.StreamUrlResolver

/** Logical guide/EPG readers: binding precedence, per-channel logical shift, catch-up source filtering. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LogicalGuideReaderTest {
    private val app = RuntimeEnvironment.getApplication()
    private val db = jvmTestDatabase()
    private val minute = 60_000L
    private val hour = 60 * minute

    private lateinit var guide: GuideReader
    private lateinit var epgReader: LiveEpgReader
    private lateinit var archiveUrls: LiveArchiveUrls
    private lateinit var epgStore: EpgSourceStore
    private lateinit var settings: SettingsRepository

    private val now = System.currentTimeMillis()

    @Before
    fun setUp() = runBlocking {
        val http = OkHttpClient()
        val client = XtreamClient(HttpClient(http))
        val stalker = StalkerClient(http)
        val resolver = StreamUrlResolver(StalkerAuthManager(stalker), stalker)
        epgStore = EpgSourceStore(app)
        epgReader = LiveEpgReader(db.epgDao(), epgStore, db.sourceDao(), client, resolver, db.logicalChannelDao(), db.channelAssignmentDao())
        guide = GuideReader(db.epgDao(), epgStore, db.sourceDao(), epgReader, db.logicalChannelDao(), db.channelAssignmentDao())
        settings = SettingsRepository(app, LocaleStore.from(app))
        archiveUrls = LiveArchiveUrls(db.sourceDao(), client, resolver, settings)

        db.sourceDao().insert(SourceEntity(id = 1, name = "P1", type = SourceType.M3U, url = "http://x/1.ts", sortOrder = 0))
        val t0 = now - 20 * minute
        db.epgDao().upsertProgrammes(
            listOf(
                EpgProgrammeEntity(sourceId = -1, epgChannelId = "auto.epg", startMs = t0, stopMs = t0 + hour, title = "Auto Now"),
                EpgProgrammeEntity(sourceId = -1, epgChannelId = "manual.epg", startMs = t0, stopMs = t0 + hour, title = "Manual Now"),
                EpgProgrammeEntity(sourceId = -1, epgChannelId = "reader.epg", startMs = t0, stopMs = t0 + hour, title = "Reader Now"),
                EpgProgrammeEntity(sourceId = -1, epgChannelId = "auto.epg", startMs = now - 24 * hour, stopMs = now - 23 * hour, title = "Yesterday"),
                EpgProgrammeEntity(sourceId = -1, epgChannelId = "auto.epg", startMs = now - 3 * 24 * hour, stopMs = now - 3 * 24 * hour + hour, title = "TooOld"),
            ),
        )
    }

    @After
    fun close() { db.close() }

    private suspend fun channel(): LogicalChannelEntity =
        db.logicalChannelDao().insertAll(
            listOf(LogicalChannelEntity(identityKey = "n:news", identityBase = "n:news", name = "News", epgChannelId = "auto.epg")),
        ).let { db.logicalChannelDao().getById(it.single())!! }

    private fun sourceRow(channel: LogicalChannelEntity, id: Long = 0, sourceId: Long = 1, epg: String? = "reader.epg", catchup: Boolean = false, days: Int = 0, catchupType: String? = null, remote: String = "r$sourceId"): ChannelSourceEntity =
        ChannelSourceEntity(
            id = id, channelId = channel.id, sourceId = sourceId, remoteId = remote, name = "News $sourceId",
            streamUrl = "http://x/$sourceId.ts", epgChannelId = epg, catchup = catchup, catchupDays = days,
            catchupType = catchupType, catchupSource = null, sortOrder = sourceId.toInt(), enabled = true,
        )

    @Test
    fun `logical ID overloads resolve logical channel and its sources from DAOs`() = runBlocking {
        val ch = channel()
        val id = db.channelAssignmentDao().insertSource(sourceRow(ch, id = 0, sourceId = 1))
        val cust = SectionCustomizations()
        assertEquals("Auto Now", guide.row(ch.id, cust, 0, now - hour, now + hour).single().title)
        assertEquals("Auto Now", guide.slice(listOf(ch.id), cust, 0, now - hour, now + hour).getValue(ch.id).single().title)
        assertEquals("Auto Now", epgReader.nowPlayingFor(listOf(ch.id), cust, 0).getValue(ch.id))
        assertEquals("Auto Now", epgReader.nowNext(ch.id, cust, 0)?.now?.title)
        assertTrue(id > 0)
    }

    @Test
    fun `manual EPG override wins over per-channel match over auto logical and source ids`() = runBlocking {
        val ch = channel()
        val source = sourceRow(ch, id = db.channelAssignmentDao().insertSource(sourceRow(ch)))
        val cust = SectionCustomizations()
        assertEquals("auto.epg", logicalEpgKeyOf(ch, listOf(source), cust))
        assertEquals("Auto Now", guide.row(ch, listOf(source), cust, 0, now - hour, now + hour).single().title)

        // Legacy source-key match also resolves through logicalEpgChannelId.
        val sourceMatch = SectionCustomizations(epgMatches = mapOf(CustomizeKeys.channel(source) to "manual.epg"))
        assertEquals("manual.epg", logicalEpgKeyOf(ch, listOf(source), sourceMatch))
        assertEquals("Manual Now", guide.row(ch, listOf(source), sourceMatch, 0, now - hour, now + hour).single().title)

        // Logical-key match wins over auto/source ids.
        val logicalMatch = SectionCustomizations(epgMatches = mapOf(CustomizeKeys.logicalChannel(ch) to "manual.epg"))
        assertEquals("manual.epg", logicalEpgKeyOf(ch, listOf(source), logicalMatch))
        assertEquals("Manual Now", guide.row(ch, listOf(source), logicalMatch, 0, now - hour, now + hour).single().title)

        // Explicit channel epgOverride=true is final even if a DataStore match exists.
        db.logicalChannelDao().updateAll(listOf(ch.copy(epgChannelId = "forced.epg", epgOverride = true)))
        val overridden = db.logicalChannelDao().getById(ch.id)!!
        assertEquals("forced.epg", logicalEpgKeyOf(overridden, listOf(source), logicalMatch))
    }

    @Test
    fun `logical per-channel shift moves stored rows on the display clock`() = runBlocking {
        val ch = channel()
        val source = sourceRow(ch, id = db.channelAssignmentDao().insertSource(sourceRow(ch)))
        val cust = SectionCustomizations(epgShifts = mapOf(CustomizeKeys.logicalChannel(ch) to "60"))
        val row = guide.row(ch, listOf(source), cust, globalShiftMinutes = 0, from = now - hour, to = now + 3 * hour).single()
        assertEquals("Auto Now", row.title)
        assertEquals(now - 20 * minute + hour, row.startMs)
        assertEquals("Auto Now", guide.onNow(listOf(ch), mapOf(ch.id to listOf(source)), cust, 0, now + hour, hour).getValue(ch.id).now?.title)
    }

    @Test
    fun `logical nowNext and batch nowProgrammes use logical binding and cache by logical id`() = runBlocking {
        val ch = channel()
        val source = sourceRow(ch, id = db.channelAssignmentDao().insertSource(sourceRow(ch)))
        val cust = SectionCustomizations()
        val nowNext = epgReader.nowNext(ch, listOf(source), cust, 0)!!
        assertEquals("Auto Now", nowNext.now?.title)
        assertEquals("Auto Now", epgReader.nowPlayingFor(listOf(ch), mapOf(ch.id to listOf(source)), cust, 0)[ch.id])
        assertEquals("Auto Now", epgReader.nowProgrammesFor(listOf(ch), mapOf(ch.id to listOf(source)), cust, 0).getValue(ch.id).title)
        assertNotNull(epgReader.nowNextAt(ch, listOf(source), now, cust, 0))
    }

    @Test
    fun `logical catch-up filters to archive-capable sources and their widest window`() = runBlocking {
        val ch = channel()
        val noArchive = db.channelAssignmentDao().source(db.channelAssignmentDao().insertSource(sourceRow(ch, catchup = false, remote = "noarchive")))!!
        val archive2 = db.channelAssignmentDao().source(db.channelAssignmentDao().insertSource(sourceRow(ch, sourceId = 1, catchup = true, days = 2, remote = "archive2")))!!
        val allSources = listOf(noArchive, archive2)
        val cust = SectionCustomizations()
        val list = epgReader.catchupProgrammes(ch, allSources, cust, 0, liveSourceIds = listOf(1))
        assertTrue(list.any { it.title == "Yesterday" })
        assertFalse("2-day source cannot replay a 3-day-old programme", list.any { it.title == "TooOld" })
        // Only the non-archive source is active: no catch-up candidate at all.
        assertTrue(epgReader.catchupProgrammes(ch, allSources, cust, 0, liveSourceIds = listOf(99)).isEmpty())
        // A 7-day archive source widens the window again.
        val archive7 = db.channelAssignmentDao().source(db.channelAssignmentDao().insertSource(sourceRow(ch, catchup = true, days = 7, remote = "archive7")))!!
        val list7 = epgReader.catchupProgrammes(ch, allSources + archive7, cust, 0, liveSourceIds = listOf(1))
        assertTrue(list7.any { it.title == "TooOld" })

        val day = 24 * hour
        assertTrue(CatchupWindow.canReplay(ch, allSources, now - day, now))
        assertFalse(CatchupWindow.canReplay(ch, listOf(noArchive), now - day, now))
        assertFalse(CatchupWindow.canReplay(ch, allSources, now - 3 * day, now))
        assertTrue(CatchupWindow.canReplay(ch, allSources + archive7, now - 3 * day, now))
        assertEquals(7, CatchupWindow.archiveDays(allSources + archive7))
        assertNull(CatchupWindow.archiveDays(listOf(noArchive)))

        // Null-reminder: start of on-air programme is offered through the logical overload.
        val start = CatchupProgrammeStart.lookUp(epgReader, ch, allSources, cust, 0, windowSec = 3600)
        assertEquals("Auto Now", start?.title)
    }

    @Test
    fun `logical archive URL requires an archive-capable chosen source and builds from its fields`() = runBlocking {
        val ch = channel()
        val archiveSource = sourceRow(ch, id = 100, catchup = true, days = 2, catchupType = "default")
        val liveSource = LiveSource(
            sourceRowId = 100, channelId = ch.id, sourceId = 1, name = archiveSource.name, providerName = archiveSource.providerName,
            streamUrl = archiveSource.streamUrl, remoteId = archiveSource.remoteId, epgChannelId = archiveSource.epgChannelId,
            sortOrder = 0, catchup = true, catchupDays = 2, catchupType = "default", enabled = true,
        )
        val programme = EpgProgrammeEntity(sourceId = -1, epgChannelId = "auto.epg", startMs = now - hour, stopMs = now, title = "P")
        val url = archiveUrls.forProgramme(ch, liveSource, programme)
        assertNotNull(url)
        assertTrue(url!!.contains("utc="))
        assertNull(archiveUrls.forProgramme(ch, liveSource.copy(catchup = false), programme))
        assertNotNull(archiveUrls.forTimeshift(ch, liveSource, now - hour, 3600, java.util.TimeZone.getTimeZone("UTC")))
    }
}
