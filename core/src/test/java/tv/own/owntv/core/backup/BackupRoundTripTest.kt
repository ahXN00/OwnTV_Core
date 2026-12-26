package tv.own.owntv.core.backup

import java.io.File
import java.util.zip.ZipFile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.customize.CategoryUnlockSession
import tv.own.owntv.core.customize.CategoryLockView
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.database.OwnTVDatabase
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.FavoriteEntity
import tv.own.owntv.core.database.entity.PlaybackProgressEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.ProfileSourceCrossRef
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.entity.WatchHistoryEntity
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
import tv.own.owntv.core.subtitles.OpenSubtitlesAuthStore

/** Whole backups, written and restored through the real manager, database and settings store. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BackupRoundTripTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: OwnTVDatabase
    private lateinit var settings: SettingsRepository
    private lateinit var feeds: EpgSourceStore
    private lateinit var userData: UserDataResolver
    private lateinit var backup: BackupManager
    private lateinit var folder: File

    @Before
    fun open() {
        db = jvmTestDatabase()
        settings = SettingsRepository(context, LocaleStore(context.getSharedPreferences("locale", 0), null))
        feeds = EpgSourceStore(context)
        folder = File(context.cacheDir, "backup").apply { mkdirs() }
        userData = UserDataResolver(
            context, db.channelDao(), db.movieDao(), db.seriesDao(), db.profileDao(), db.favoriteDao(), db.historyDao(),
            db.progressDao(), db.contentOrderDao(), db.customCategoryDao(), db.seriesSortOrderDao(), db.tombstoneDao(), db,
        )
        backup = BackupManager(
            db.profileDao(), db.sourceDao(), settings, CustomizationStore(context, CategoryLockView(settings, CategoryUnlockSession(), db.categoryDao())),
            userData,
            feeds, ForceMpvStore(context, db.playbackQuirkDao()), VodEngineStore(context, db.playbackQuirkDao()), db,
            MetadataOverrideStore(context), db.metadataDao(), OpenSubtitlesAuthStore(context),
            File(context.filesDir, "backgrounds"), File(context.filesDir, "subtitles"), ProfileAvatarStore(context),
        )
        runBlocking {
            feeds.importJson("[]")
            settings.setMetadataServerUrl("")
        }
    }

    @After
    fun close() {
        db.close()
        folder.deleteRecursively()
    }

    private fun source(id: Long, name: String, type: SourceType, url: String, user: String? = null, pass: String? = null, epg: String? = null) =
        SourceEntity(
            id = id, name = name, type = type, url = url, username = user, password = pass, epgUrl = epg,
            createdAt = id * 1000, sortOrder = id.toInt(),
        )

    private suspend fun seed(vararg sources: SourceEntity) {
        if (db.profileDao().getAllOnce().isEmpty()) db.profileDao().insert(ProfileEntity(id = 1, name = "Me", avatarColor = 0))
        sources.forEach {
            db.sourceDao().insert(it)
            db.sourceDao().link(ProfileSourceCrossRef(1, it.id))
        }
    }

    private suspend fun account() {
        seed(
            source(1, "Panel", SourceType.XTREAM, "http://panel.example:8080", "bobby", "s3cr3t", epg = "http://panel.example:8080/xmltv.php?username=bobby&password=s3cr3t"),
            source(2, "List", SourceType.M3U, "http://list.example/get.php?username=carla&password=hunter2&type=m3u_plus"),
        )
        feeds.add("Panel guide", "http://panel.example:8080/xmltv.php?username=bobby&password=s3cr3t&days=3", null)
        feeds.add("Free guide", "https://guides.example/de.xml.gz", null)
        settings.setMetadataServerUrl("https://bobby:s3cr3t@meta.example/tmdb")
    }

    /** A device without any of it, as after a reinstall. */
    private suspend fun forgetEverything() {
        db.sourceDao().getAllOnce().forEach { db.sourceDao().delete(it) }
        feeds.importJson("[]")
        settings.setMetadataServerUrl("https://here.example")
    }

    private suspend fun sources() = db.sourceDao().getAllOnce()

    private fun text(path: String): String = ZipFile(path).use { zip ->
        zip.entries().asSequence().joinToString("\n") { zip.getInputStream(it).readBytes().toString(Charsets.UTF_8) }
    }

    @Test
    fun `a backup without a password holds no password and says where a login is missing`() = runBlocking {
        // The user name in a playlist's own field stays: a restore recognises the playlist by it.
        account()
        val path = backup.export(folder).getOrThrow()
        val text = text(path)
        listOf("s3cr3t", "carla", "hunter2").forEach { assertFalse("$it is in the file", it in text) }

        forgetEverything()
        backup.import(File(path)).getOrThrow()

        val (panel, list) = sources()
        assertEquals("http://panel.example:8080", panel.url)
        assertEquals("http://panel.example:8080/xmltv.php?username=***&password=***", panel.epgUrl)
        assertNull(panel.password)
        assertEquals("http://list.example/get.php?username=***&password=***&type=m3u_plus", list.url)
        assertEquals(
            listOf("http://panel.example:8080/xmltv.php?username=***&password=***&days=3", "https://guides.example/de.xml.gz"),
            feeds.getAll().map { it.url },
        )
        assertEquals("this device's server is kept", "https://here.example", settings.metadataServerUrl.first())
    }

    @Test
    fun `restored where the playlists still are, a backup without a password changes no address`() = runBlocking {
        account()
        val before = sources()
        val path = backup.export(folder).getOrThrow()
        backup.import(File(path)).getOrThrow()
        assertEquals(before.map { it.copy(sortOrder = 0) }, sources().map { it.copy(sortOrder = 0) })
        assertEquals(
            listOf("http://panel.example:8080/xmltv.php?username=bobby&password=s3cr3t&days=3", "https://guides.example/de.xml.gz"),
            feeds.getAll().map { it.url },
        )
        assertEquals("https://bobby:s3cr3t@meta.example/tmdb", settings.metadataServerUrl.first())
    }

    @Test
    fun `a full backup completes what one without a password left open`() = runBlocking {
        account()
        val before = sources()
        val full = File(backup.export(folder, backupPassword = "pw").getOrThrow()).copyTo(File(folder, "full.own"))
        val open = File(backup.export(folder).getOrThrow())
        forgetEverything()
        backup.import(open).getOrThrow()
        backup.import(full, backupPassword = "pw").getOrThrow()
        assertEquals(before.map { listOf(it.url, it.epgUrl, it.password) }, sources().map { listOf(it.url, it.epgUrl, it.password) })
        assertEquals(2, feeds.getAll().size)
        assertTrue(feeds.getAll().none { AddressSecrets.isMasked(it.url) })
    }

    @Test
    fun `with a password every address and the order come back`() = runBlocking {
        account()
        db.sourceDao().setSortOrder(1, 5)
        val path = backup.export(folder, backupPassword = "pw").getOrThrow()
        forgetEverything()
        backup.import(File(path), backupPassword = "pw").getOrThrow()
        assertEquals(listOf("List", "Panel"), sources().map { it.name })
        assertEquals("http://list.example/get.php?username=carla&password=hunter2&type=m3u_plus", sources()[0].url)
        assertEquals("s3cr3t", sources()[1].password)
        assertEquals("https://bobby:s3cr3t@meta.example/tmdb", settings.metadataServerUrl.first())
    }

    @Test
    fun `an older file restores its addresses as they are and its playlists by age`() = runBlocking {
        fun entry(id: Int, url: String, createdAt: Long) =
            """{"id":$id,"name":"L$id","type":"M3U","url":"$url","username":null,"password":null,"createdAt":$createdAt}"""
        val file = File(folder, "old.json").apply {
            writeText(
                """{"version":30,"sections":["SOURCES"],
                "profiles":[{"id":1,"name":"Me","avatarColor":0,"avatarId":0,"isKids":false,"createdAt":1}],
                "sources":[${entry(1, "http://h/get.php?username=a&password=b", 300)},${entry(2, "http://h/get.php?username=c&password=d", 100)}],
                "links":[{"profileId":1,"sourceId":1},{"profileId":1,"sourceId":2}],
                "epgSources":"[{\"id\":-1,\"name\":\"G\",\"url\":\"http://h/xmltv.php?username=a&password=b\"}]"}""",
            )
        }
        backup.import(file).getOrThrow()
        assertEquals(listOf("http://h/get.php?username=c&password=d", "http://h/get.php?username=a&password=b"), sources().map { it.url })
        assertEquals(listOf("http://h/xmltv.php?username=a&password=b"), feeds.getAll().map { it.url })
    }

    @Test
    fun `what waits for a deleted playlist's items is forgotten, the rest still waits`() = runBlocking {
        fun waiting(source: Long) = JSONObject("""{"t":"MOVIE","src":$source,"rid":"r","name":"F$source","p":1,"kind":"fav","at":1}""")
        userData.importAll(JSONArray().put(waiting(1)).put(waiting(2)))
        userData.dropPending(1)
        val left = context.pendingStore.data.first().asMap().values.single().toString()
        assertTrue("F2" in left)
        assertFalse("F1" in left)
        userData.dropPending(2)
        assertTrue(context.pendingStore.data.first().asMap().isEmpty())
    }

    /** What another device hands over in a local sync: its profile "Ann" with a PIN, a playlist and one item of each kind. */
    private suspend fun otherDevicesFile(sections: Set<BackupManager.Section> = BackupManager.Section.entries.toSet()): File {
        db.profileDao().insert(ProfileEntity(id = 7, name = "Ann", avatarColor = 3, pinHash = "hash"))
        db.sourceDao().insert(source(1, "List", SourceType.M3U, "http://list.example/a.m3u"))
        db.sourceDao().link(ProfileSourceCrossRef(7, 1))
        db.channelDao().insertAll(listOf(ChannelEntity(id = 5, sourceId = 1, name = "One", streamUrl = "http://s/1", remoteId = "r1")))
        db.favoriteDao().add(FavoriteEntity(profileId = 7, mediaType = MediaType.LIVE, itemId = 5))
        db.historyDao().insertIfAbsent(WatchHistoryEntity(profileId = 7, mediaType = MediaType.LIVE, itemId = 5))
        db.progressDao().insertIfAbsent(PlaybackProgressEntity(profileId = 7, mediaType = MediaType.LIVE, itemId = 5, positionMs = 60_000, durationMs = 600_000))
        settings.setActiveProfile(7)
        val file = File(
            backup.export(folder, sections, "key", setOf(7L), recordAsBackup = false, profileSettings = true).getOrThrow(),
        ).copyTo(File(folder, "sync.own"), overwrite = true)
        db.sourceDao().getAllOnce().forEach { db.sourceDao().delete(it) }
        db.profileDao().getAllOnce().forEach { db.profileDao().delete(it) }
        settings.setActiveProfile(-1)
        return file
    }

    private suspend fun waiting() = context.pendingStore.data.first().asMap().values.joinToString()

    private suspend fun sync(file: File, into: Long?, sections: Set<BackupManager.Section> = BackupManager.Section.entries.toSet()) =
        backup.import(file, sections, "key", BackupManager.ImportMode.MERGE, intoProfile = into)

    @Test
    fun `a sync onto a device with no profile brings the other device's profile and opens it`() = runBlocking {
        val file = otherDevicesFile()
        val preview = backup.previewImport(file, backupPassword = "key").getOrThrow()
        assertEquals(listOf(1, 1, 1, 1, 1), listOf(preview.newProfiles, preview.newSources, preview.newFavorites, preview.newHistory, preview.newResume))

        sync(file, into = null).getOrThrow()

        val ann = db.profileDao().getAllOnce().single()
        assertEquals("Ann", ann.name)
        assertEquals("its PIN comes along", "hash", ann.pinHash)
        assertEquals(ann.id, settings.activeProfileId.first())
        assertEquals(listOf(sources().single().id), db.sourceDao().sourceIdsForProfile(ann.id))
        val left = waiting()
        listOf("fav", "his", "prog").forEach { assertTrue("$it waits for the playlist", "\"$it\"" in left) }
    }

    @Test
    fun `without playlists ticked a new device still gets the profile`() = runBlocking {
        val sections = BackupManager.Section.entries.toSet() - BackupManager.Section.SOURCES
        val file = otherDevicesFile(sections)
        sync(file, into = null, sections).getOrThrow()
        val ann = db.profileDao().getAllOnce().single()
        assertEquals("Ann", ann.name)
        assertEquals(ann.id, settings.activeProfileId.first())
        assertTrue(sources().isEmpty())
        assertTrue("\"fav\"" in waiting())
    }

    @Test
    fun `trying a first sync again takes the profile that is already there`() = runBlocking {
        val file = otherDevicesFile()
        sync(file, into = null).getOrThrow()
        settings.setActiveProfile(-1)
        sync(file, into = null).getOrThrow()
        val ann = db.profileDao().getAllOnce().single()
        assertEquals(ann.id, settings.activeProfileId.first())
        assertEquals(1, sources().size)
    }

    @Test
    fun `a sync into the profile in use adds no profile and changes neither its name nor its PIN`() = runBlocking {
        val file = otherDevicesFile()
        db.profileDao().insert(ProfileEntity(id = 2, name = "Me", avatarColor = 0))
        settings.setActiveProfile(2)
        sync(file, into = 2).getOrThrow()
        val me = db.profileDao().getAllOnce().single()
        assertEquals("Me", me.name)
        assertNull(me.pinHash)
        assertEquals(2L, settings.activeProfileId.first())
        assertEquals(listOf(sources().single().id), db.sourceDao().sourceIdsForProfile(2))
    }

    @Test
    fun `a sync into a profile that is not here changes nothing`() = runBlocking {
        val file = otherDevicesFile()
        assertTrue(sync(file, into = -1).isFailure)
        assertTrue(db.profileDao().getAllOnce().isEmpty())
        assertTrue(sources().isEmpty())
        assertNull("it does not count as an interrupted restore", restoreMarker())
    }

    /** The marker as a fresh start of the app reads it. */
    private suspend fun restoreMarker() =
        SettingsRepository(context, LocaleStore(context.getSharedPreferences("locale", 0), null)).restoreMarkerAtLaunch()
}
