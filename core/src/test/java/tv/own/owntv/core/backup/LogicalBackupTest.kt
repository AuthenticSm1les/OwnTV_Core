package tv.own.owntv.core.backup

import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.customize.CategoryLockView
import tv.own.owntv.core.customize.CategoryUnlockSession
import tv.own.owntv.core.customize.ChannelKeyResolver
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.database.entity.ChannelAliasEntity
import tv.own.owntv.core.database.entity.ChannelSourceEntity
import tv.own.owntv.core.database.entity.ChannelSourcePinEntity
import tv.own.owntv.core.database.entity.ChannelSourceStateEntity
import tv.own.owntv.core.database.entity.FavoriteEntity
import tv.own.owntv.core.database.entity.LogicalChannelEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.epg.EpgSourceStore
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.metadata.MetadataOverrideStore
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.player.ForceMpvStore
import tv.own.owntv.core.player.VodEngineStore
import tv.own.owntv.core.profile.ProfileAvatarStore
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.settings.StartupChannelRef
import tv.own.owntv.core.setup.SourceImporter
import tv.own.owntv.core.setup.displayText
import tv.own.owntv.core.subtitles.OpenSubtitlesAuthStore

/** Phase 1.4/1.5 logical user data identity, customization keys and backup v32 channelGroups. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LogicalBackupTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: tv.own.owntv.core.database.OwnTVDatabase
    private lateinit var settings: SettingsRepository
    private lateinit var feeds: EpgSourceStore
    private lateinit var userData: UserDataResolver
    private lateinit var customize: CustomizationStore
    private lateinit var backup: BackupManager
    private lateinit var folder: File
    private var channelId = 0L
    private var sourceRowId = 0L

    @Before
    fun open() {
        db = jvmTestDatabase()
        settings = SettingsRepository(context, LocaleStore.from(context))
        feeds = EpgSourceStore(context)
        folder = File(context.cacheDir, "backup-logical").apply { deleteRecursively(); mkdirs() }
        userData = UserDataResolver(
            context, db.channelDao(), db.movieDao(), db.seriesDao(), db.profileDao(), db.favoriteDao(), db.historyDao(),
            db.progressDao(), db.contentOrderDao(), db.customCategoryDao(), db.seriesSortOrderDao(), db.tombstoneDao(), db,
            logicalChannels = db.logicalChannelDao(),
        )
        customize = CustomizationStore(context, CategoryLockView(settings, CategoryUnlockSession(), db.categoryDao(), db.profileDao()))
        backup = BackupManager(
            db.profileDao(), db.sourceDao(), settings, customize, userData, feeds,
            ForceMpvStore(context, db.playbackQuirkDao()), VodEngineStore(context, db.playbackQuirkDao()), db,
            MetadataOverrideStore(context), db.metadataDao(), OpenSubtitlesAuthStore(context),
            File(context.filesDir, "backgrounds"), File(context.filesDir, "subtitles"), ProfileAvatarStore(context),
            logicalChannels = db.logicalChannelDao(), channelAssignmentDao = db.channelAssignmentDao(),
        )
        runBlocking {
            feeds.importJson("[]")
            settings.setMetadataServerUrl("")
            db.profileDao().insert(ProfileEntity(id = 1, name = "Me", avatarColor = 0))
            db.sourceDao().insert(SourceEntity(id = 1, name = "P1", type = SourceType.M3U, url = "http://x/1", sortOrder = 0))
            db.sourceDao().link(tv.own.owntv.core.database.entity.ProfileSourceCrossRef(1, 1))
            channelId = db.logicalChannelDao().insertAll(
                listOf(LogicalChannelEntity(identityKey = "n:news one", identityBase = "n:news one", name = "News One", epgChannelId = "news.epg")),
            ).single()
            sourceRowId = db.channelAssignmentDao().insertSource(ChannelSourceEntity(channelId = channelId, sourceId = 1, remoteId = "r1", name = "News One", streamUrl = "http://x/1.ts", epgChannelId = "news.epg"))
            db.logicalChannelDao().updateAll(listOf(db.logicalChannelDao().getById(channelId)!!.copy(primarySourceId = sourceRowId)))
            db.channelAssignmentDao().insertAlias(ChannelAliasEntity(channelId = channelId, alias = "n:old news", sourceId = 1, createdAt = 1))
            db.channelAssignmentDao().insertPin(ChannelSourcePinEntity(channelId = channelId, sourceRowId = sourceRowId, sourceId = 1, identityKey = "n:news one", mode = ChannelSourcePinEntity.MODE_PIN, rank = 0, createdAt = 1))
            db.channelAssignmentDao().upsertState(ChannelSourceStateEntity(channelId = channelId, lastGoodSourceRowId = sourceRowId, lastGoodSourceId = 1, lastGoodAt = 5, updatedAt = 5))
            customize.importAll(emptyMap())
        }
    }

    @After
    fun close() { db.close(); folder.deleteRecursively() }

    @Test
    fun `logical LIVE user data exports ck identity and legacy source records resolve to logical ids`() = runBlocking {
        db.favoriteDao().add(FavoriteEntity(profileId = 1, mediaType = MediaType.LIVE, itemId = channelId, addedAt = 10))
        db.historyDao().insertIfAbsent(tv.own.owntv.core.database.entity.WatchHistoryEntity(profileId = 1, mediaType = MediaType.LIVE, itemId = channelId, watchedAt = 11))
        val exported = userData.exportAll(setOf("fav", "his"))
        assertEquals(2, exported.length())
        val fav = (0 until exported.length()).map { exported.getJSONObject(it) }.single { it.getString("kind") == "fav" }
        assertEquals("ch:n:news one", fav.getString("ck"))
        assertFalse(fav.has("src"))
        // Clear and re-import: resolved by logical identity, not by volatile source row.
        db.favoriteDao().remove(1, MediaType.LIVE, channelId)
        db.historyDao().remove(1, MediaType.LIVE, channelId)
        assertEquals(0, userData.importAll(exported))
        assertEquals(channelId, db.favoriteDao().getAllOnce().single().itemId)
        assertEquals(channelId, db.historyDao().getAllOnce().single().itemId)

        // Legacy v31-style record (src + rid) resolves through the source row's logical channelId.
        val legacy = org.json.JSONArray().put(
            JSONObject().put("t", "LIVE").put("src", 1).put("rid", "r1").put("name", "News One")
                .put("p", 1).put("kind", "fav").put("at", 20),
        )
        assertEquals(0, userData.importAll(legacy))
        assertEquals(channelId, db.favoriteDao().getAllOnce().single { it.profileId == 1L }.itemId)
        // Tombstone identity includes ck for logical records.
        val identity = userData.canonicalIdentity(fav)
        assertTrue(identity.contains("ch:n:news one"))
        // Per-source sync snapshot also exports logical LIVE rows by ck.
        val snapshot = userData.exportForSource(1, setOf("fav"))
        assertTrue((0 until snapshot.length()).any { snapshot.getJSONObject(it).optString("ck") == "ch:n:news one" })
    }

    @Test
    fun `backup v32 carries channelGroups aliases pins state and restores them on import`() = runBlocking {
        db.favoriteDao().add(FavoriteEntity(profileId = 1, mediaType = MediaType.LIVE, itemId = channelId, addedAt = 10))
        val path = backup.export(folder).getOrThrow()
        val json = JSONObject(BackupContainer.open(File(path)).json)
        assertEquals(32, json.getInt("version"))
        val groups = json.getJSONObject("channelGroups")
        val channels = groups.getJSONArray("channels")
        assertEquals(1, channels.length())
        assertEquals("n:news one", channels.getJSONObject(0).getString("identityKey"))
        assertEquals(1, groups.getJSONArray("aliases").length())
        assertEquals(1, groups.getJSONArray("pins").length())
        assertEquals(1, groups.getJSONArray("states").length())

        // Remove logical group + user data then restore from the file: v32 block rebuilds all of it.
        db.channelAssignmentDao().deleteChannel(db.logicalChannelDao().getById(channelId)!!)
        db.favoriteDao().remove(1, MediaType.LIVE, channelId)
        assertEquals(null, db.logicalChannelDao().findByIdentityKey("n:news one"))
        backup.import(File(path)).getOrThrow()
        val restored = db.logicalChannelDao().findByIdentityKey("n:news one")
        assertNotNull(restored)
        assertEquals("News One", restored!!.name)
        val aliases = db.channelAssignmentDao().aliasesFor(restored.id).map { it.alias }
        assertTrue("n:old news" in aliases)
        val pins = db.channelAssignmentDao().pinsForChannel(restored.id)
        assertEquals(ChannelSourcePinEntity.MODE_PIN, pins.single().mode)
        assertEquals(1L, pins.single().sourceId)
        val state = db.channelAssignmentDao().stateForChannel(restored.id)!!
        assertEquals(5L, state.lastGoodAt)
        assertEquals(restored.id, db.favoriteDao().getAllOnce().single().itemId)
    }

    @Test
    fun `backup newer than supported is rejected with a typed signal`() = runBlocking {
        val file = File(folder, "newer.json")
        file.writeText("""{"version":33,"profiles":[]}""")
        val ex = backup.previewImport(file).exceptionOrNull()
        assertTrue("expected BackupTooNewException, got $ex", ex is BackupManager.BackupTooNewException)
        assertEquals(33, (ex as BackupManager.BackupTooNewException).fileVersion)
        val importEx = backup.import(file).exceptionOrNull()
        assertTrue(importEx is BackupManager.BackupTooNewException)
    }

    @Test
    fun `per-source snapshot dedupes logical and legacy LIVE rows and logical-only fallback locates by name`() = runBlocking {
        db.favoriteDao().add(FavoriteEntity(profileId = 1, mediaType = MediaType.LIVE, itemId = sourceRowId, addedAt = 5))
        db.favoriteDao().add(FavoriteEntity(profileId = 1, mediaType = MediaType.LIVE, itemId = channelId, addedAt = 10))
        val snapshot = userData.exportForSource(1, setOf("fav"))
        val favs = (0 until snapshot.length()).map { snapshot.getJSONObject(it) }.filter { it.optString("kind") == "fav" }
        assertEquals(1, favs.size)
        assertEquals("ch:n:news one", favs.single().getString("ck"))
        // Legacy record with a missing source row still attaches via logical name key.
        val legacy = org.json.JSONArray().put(
            JSONObject().put("t", "LIVE").put("src", 999).put("name", "News One")
                .put("p", 1).put("kind", "fav").put("at", 30),
        )
        assertEquals(0, userData.importAll(legacy))
        assertTrue(db.favoriteDao().getAllOnce().any { it.itemId == channelId })
    }

    @Test
    fun `logical startup channel and remembered source row remap through backup`() = runBlocking {
        settings.setStartupChannel(1, StartupChannelRef(1, "r1", "News One", -1, channelId, "n:news one"))
        val path = backup.export(folder, sections = setOf(BackupManager.Section.SOURCES, BackupManager.Section.CUSTOMIZE, BackupManager.Section.SETTINGS)).getOrThrow()
        val json = JSONObject(BackupContainer.open(File(path)).json)
        val startup = json.getJSONObject("startupChannels").getJSONObject("1")
        assertEquals(channelId, startup.getLong("channelId"))
        assertEquals("n:news one", startup.getString("identityKey"))
        db.channelAssignmentDao().deleteSource(sourceRowId)
        db.channelAssignmentDao().deleteChannel(db.logicalChannelDao().getById(channelId)!!)
        backup.import(File(path)).getOrThrow()
        val restored = db.logicalChannelDao().findByIdentityKey("n:news one")!!
        val restoredStartup = settings.startupChannel(1).first()!!
        assertEquals(restored.id, restoredStartup.channelId)
        assertEquals("n:news one", restoredStartup.identityKey)
        assertEquals(1L, restoredStartup.sourceId)
        val state = db.channelAssignmentDao().stateForChannel(restored.id)!!
        assertEquals(1L, state.lastGoodSourceId)
    }

    @Test
    fun `startup channel ref survives a removed legacy source via identityKey`() = runBlocking {
        val ref = StartupChannelRef(sourceId = 77, remoteId = "r1", name = "News One", itemId = -1, channelId = 500, identityKey = "n:news one")
        val obj = JSONObject().put("1", ref.toJson())
        settings.importStartupChannels(obj, setOf(1), sourceIdMap = emptyMap(), logicalChannelIdMap = mapOf(500L to channelId))
        val restored = settings.startupChannel(1).first()!!
        assertEquals(0L, restored.sourceId)
        assertEquals(channelId, restored.channelId)
        assertEquals("n:news one", restored.identityKey)
    }

    @Test
    fun `EpgAutoMatcher supports logical-only construction`() = runBlocking {
        val matcher = tv.own.owntv.core.epg.EpgAutoMatcher(
            guideCandidates = tv.own.owntv.core.epg.GuideCandidates(db.epgDao()),
            logicalChannels = db.logicalChannelDao(),
            channelAssignmentDao = db.channelAssignmentDao(),
        )
        val outcome = matcher.runLogical(tv.own.owntv.core.customize.SectionCustomizations(), listOf(1L))
        assertFalse(outcome.hadCandidates)
        assertTrue(outcome.applied.isEmpty())
    }

    @Test
    fun `ChannelKeyResolver prefers ch keys and falls back to legacy source keys`() = runBlocking {
        val channel = db.logicalChannelDao().getById(channelId)!!
        val source = db.channelAssignmentDao().source(sourceRowId)!!
        assertEquals("ch:n:news one", ChannelKeyResolver.logicalKey(channel))
        assertEquals("v:1:r1", ChannelKeyResolver.variantKey(source))
        val keys = ChannelKeyResolver.keysFor(channel, listOf(source))
        assertEquals(listOf("ch:n:news one", "v:1:r1", "1:r1"), keys)
        assertEquals("Old", ChannelKeyResolver.lookup(mapOf("1:r1" to "Old"), channel, listOf(source)))
        assertEquals("New", ChannelKeyResolver.lookup(mapOf("1:r1" to "Old", "ch:n:news one" to "New"), channel, listOf(source)))
        assertEquals("ch:n:news one", ChannelKeyResolver.migrateKey("1:r1", channel, listOf(source)))
        assertTrue(ChannelKeyResolver.isLogicalKey("ch:x"))
        assertFalse(ChannelKeyResolver.isLogicalKey("1:r1"))
    }
}
