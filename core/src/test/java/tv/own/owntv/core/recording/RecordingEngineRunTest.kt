package tv.own.owntv.core.recording

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.RecordingDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.RecordingEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.download.DownloadServer
import tv.own.owntv.core.download.DownloadServerProfileStore
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.live.OpenStreamRegistry
import tv.own.owntv.core.model.RecordingFailure
import tv.own.owntv.core.model.RecordingStatus
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.network.ConnectivityObserver
import tv.own.owntv.core.network.LearnedUserAgent
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.stalker.StalkerAuthManager
import tv.own.owntv.core.stalker.StalkerClient
import tv.own.owntv.core.stalker.StreamUrlResolver
import java.io.File
import java.lang.reflect.Proxy
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Whole recordings against a provider on this machine: who may end one, and what it asks the provider for. */
class RecordingEngineRunTest {

    private val dir = Files.createTempDirectory("engine").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val provider = ServerSocket(0)
    private val requests = CopyOnWriteArrayList<String>()
    /** Holds after its first bytes, as a channel does whose sender has gone quiet. */
    private val holding = CountDownLatch(1)
    @Volatile private var status = "200 OK"

    @Volatile private var row = RecordingEntity(
        id = 1, profileId = 1, channelId = 5, sourceId = 3, channelName = "Channel", title = "News",
        streamUrl = "http://127.0.0.1:${provider.localPort}/old", programmeStartMs = 0,
        programmeStopMs = System.currentTimeMillis() + 600_000,
        startMs = System.currentTimeMillis() - 1_000, stopMs = System.currentTimeMillis() + 600_000,
        filePath = File(dir, "News.ts").absolutePath,
    )
    @Volatile private var channel: ChannelEntity? = ChannelEntity(
        id = 5, sourceId = 3, name = "Channel", streamUrl = "http://127.0.0.1:${provider.localPort}/new",
    )

    init {
        thread(isDaemon = true) {
            while (!provider.isClosed) {
                val socket = runCatching { provider.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    runCatching {
                        val reader = socket.getInputStream().bufferedReader()
                        requests += generateSequence { reader.readLine()?.takeIf(String::isNotEmpty) }.joinToString("\n")
                        val body = ByteArray(300_000)
                        socket.getOutputStream().apply {
                            write("HTTP/1.1 $status\r\nContent-Type: video/mp2t\r\n\r\n".toByteArray())
                            if (status.startsWith("200")) write(body)
                            flush()
                        }
                        if (status.startsWith("200")) {
                            holding.countDown()
                            while (reader.read() >= 0) { /* until the recorder hangs up */ }
                        }
                    }
                    socket.close()
                }
            }
        }
    }

    @After
    fun cleanUp() {
        scope.cancel()
        provider.close()
        LearnedUserAgent.forUrl = { null }
        dir.deleteRecursively()
    }

    @Suppress("UNCHECKED_CAST")
    private inline fun <reified T> fake(crossinline answer: (String, Array<Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            answer(method.name, args ?: emptyArray())
        } as T

    private val context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = dir
        override fun getNoBackupFilesDir() = dir
        override fun getCacheDir() = dir
        override fun getSystemService(name: String): Any? = null
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = preferences
    }
    private val preferences = fake<SharedPreferences> { name, args -> if (name == "getString") args[1] else null }

    /** The further files of the recording, as entries of their own. */
    private val entries = CopyOnWriteArrayList<RecordingEntity>()

    private val recordings = fake<RecordingDao> { name, args ->
        when (name) {
            "getById" -> (listOf(row) + entries).firstOrNull { args[0] == it.id }
            "forFile" -> (listOf(row) + entries).firstOrNull { args[0] == it.filePath }
            "filePaths" -> (listOf(row) + entries).mapNotNull { it.filePath }
            "upsert" -> (args[0] as RecordingEntity).copy(id = 100L + entries.size).also { entries += it }.id
            "running" -> listOf(row).filter { it.status == RecordingStatus.RECORDING }
            "dueAt" -> listOf(row).filter {
                it.status in setOf(RecordingStatus.SCHEDULED, RecordingStatus.RECORDING) && it.stopMs > args[0] as Long
            }
            "updateProgress" -> {
                if (args[0] == row.id) row = row.copy(
                    status = args[1] as RecordingStatus, failure = args[2] as RecordingFailure, bytes = args[3] as Long,
                    filePath = args[4] as String?, startedAt = args[5] as Long?, endedAt = args[6] as Long?,
                )
                Unit
            }
            else -> error("not expected: $name")
        }
    }

    private val settings by lazy { SettingsRepository(context, LocaleStore(preferences, null)) }

    private val engine: RecordingEngine by lazy {
        val client = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
        val stalker = StalkerClient(client)
        RecordingEngine(
            context = context,
            recordingDao = recordings,
            channelDao = fake<ChannelDao> { _, _ -> channel },
            client = client,
            sourceDao = fake<SourceDao> { _, _ -> SourceEntity(id = 3, name = "p", type = SourceType.M3U, url = "http://127.0.0.1/") },
            streamUrlResolver = StreamUrlResolver(StalkerAuthManager(stalker), stalker),
            streams = OpenStreamRegistry(),
            settings = settings,
            connectivity = ConnectivityObserver(context),
            activityTracker = RecordingActivityTracker(),
            server = DownloadServer(client, DownloadServerProfileStore(context)),
        )
    }

    private var room = Long.MAX_VALUE / 4

    /** Halves of [pairs] pairs as a process that died left them, and a muxer that puts one behind the other. */
    private fun leaveHalves(pairs: Int) {
        repeat(pairs * 2) { File(dir, "owntv-dash-1-$it.part").writeBytes(ByteArray(40_000)) }
        engine.join = RecordingJoin(
            context,
            mux = { inputs, output, _ -> output.writeBytes(ByteArray(inputs.sumOf { it.length() }.toInt())); true },
            tracksOf = { listOf("video/avc", "audio/mp4a-latm") },
            freeSpace = { room },
        )
    }

    private fun temps() = dir.listFiles().orEmpty().filter { it.name.startsWith("owntv-dash-") }

    @Test
    fun `halves left by a dead process are joined pair by pair`() = runBlocking {
        leaveHalves(pairs = 2)
        row = row.copy(status = RecordingStatus.RECORDING, stopMs = System.currentTimeMillis() - 1_000)
        engine.drainQueue {}
        assertEquals(RecordingStatus.COMPLETED, row.status)
        assertEquals(File(dir, "News.mp4").absolutePath, row.filePath)
        assertEquals(80_000L, row.bytes)
        assertEquals("News (2)", entries.single().title)
        assertEquals(80_000L, File(dir, "News (2).mp4").length())
        assertTrue(temps().isEmpty())
    }

    @Test
    fun `a join that had no room says so and is made up for later`() = runBlocking {
        leaveHalves(pairs = 1)
        room = 0
        row = row.copy(status = RecordingStatus.RECORDING, stopMs = System.currentTimeMillis() - 1_000)
        engine.drainQueue {}
        assertEquals(RecordingStatus.FAILED, row.status)
        assertEquals(RecordingFailure.NO_SPACE, row.failure)
        assertEquals(2, temps().size)

        val ended = row.endedAt
        Thread.sleep(20)
        room = Long.MAX_VALUE / 4
        engine.drainQueue {}
        assertEquals(RecordingStatus.COMPLETED, row.status)
        assertEquals(RecordingFailure.NONE, row.failure)
        assertEquals("it ended when it ended", ended, row.endedAt)
        assertTrue(temps().isEmpty())
    }

    @Test
    fun `halves without a recording are deleted after a week, those of one still to come are not`() = runBlocking {
        leaveHalves(pairs = 1)
        val week = 7 * 24 * 60 * 60_000L
        fun halves(id: Int, age: Long) = File(dir, "owntv-dash-$id-0.part")
            .apply { writeBytes(ByteArray(10)); setLastModified(System.currentTimeMillis() - age) }
        halves(98, week - 60_000) // may belong to a recording of another device
        halves(99, week + 60_000)
        row = row.copy(status = RecordingStatus.SCHEDULED, startMs = Long.MAX_VALUE - 1, stopMs = 0)
        engine.drainQueue {}
        assertEquals(listOf("owntv-dash-1-0.part", "owntv-dash-1-1.part", "owntv-dash-98-0.part"), temps().map { it.name }.sorted())
    }

    /** A drive of another device holds halves under a number that is used here too. */
    @Test
    fun `halves in another folder than the recording's are not joined into it`() = runBlocking {
        val drive = File(dir, "drive").apply { mkdirs() }
        val foreign = File(drive, "owntv-dash-1-0.part").apply { writeBytes(ByteArray(10)) }
        entries += row.copy(id = 50, filePath = File(drive, "Film.ts").absolutePath, status = RecordingStatus.COMPLETED)
        row = row.copy(status = RecordingStatus.COMPLETED, stopMs = 0, bytes = 5)
        val before = row
        engine.drainQueue {}
        assertEquals(before, row)
        assertTrue(foreign.exists())
    }

    /** Its start-up work never gets past the first query. */
    private fun manager(): RecordingManager {
        val dao = fake<RecordingDao> { name, args ->
            when (name) {
                "scheduled" -> kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
                "forProgramme" -> null
                "delete" -> { deleted += (args[0] as RecordingEntity).id; Unit }
                "getById" -> row.takeIf { args[0] == it.id }
                "updateProgress" -> { row = row.copy(status = args[1] as RecordingStatus, failure = args[2] as RecordingFailure); Unit }
                else -> error("not expected: $name")
            }
        }
        return RecordingManager(
            context, dao, fake<SourceDao> { _, _ -> null }, settings, OpenStreamRegistry(), engine,
            RecordingScheduler(context, dao), fake<ChannelDao> { _, _ -> null }, fake { _, _ -> null },
        )
    }
    private val deleted = CopyOnWriteArrayList<Long>()

    @Test
    fun `a stop leaves the reason the engine wrote down`() = runBlocking {
        row = row.copy(status = RecordingStatus.FAILED, failure = RecordingFailure.NO_SPACE)
        manager().stop(row).join()
        assertEquals(RecordingFailure.NO_SPACE, row.failure)
        row = row.copy(status = RecordingStatus.RECORDING, failure = RecordingFailure.NONE)
        manager().stop(row).join()
        assertEquals("one the system cut off is ended", RecordingStatus.FAILED, row.status)
    }

    @Test
    fun `deleting a recording takes its halves with it`() {
        leaveHalves(pairs = 2)
        File(dir, "News.ts").writeBytes(ByteArray(10))
        row = row.copy(status = RecordingStatus.FAILED, failure = RecordingFailure.NO_SPACE)
        manager().delete(row)
        val until = System.currentTimeMillis() + 10_000
        while (deleted.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(20)
        assertEquals(listOf(1L), deleted.toList())
        assertTrue(temps().isEmpty())
        assertTrue(!File(dir, "News.ts").exists())
    }

    @Test
    fun `deleting takes the halves and the unlisted further files, never another entry's file`() = runBlocking {
        leaveHalves(pairs = 1)
        File(dir, "News (2).mp4").writeBytes(ByteArray(10))
        File(dir, "News (3).mp4").writeBytes(ByteArray(10))
        entries += row.copy(id = 50, filePath = File(dir, "News (3).mp4").absolutePath)
        engine.deleteLeftovers(row)
        assertTrue(temps().isEmpty())
        assertTrue(!File(dir, "News (2).mp4").exists())
        assertTrue(File(dir, "News (3).mp4").exists())
    }

    private fun waitForHold() {
        assertTrue("the provider was asked", holding.await(20, TimeUnit.SECONDS))
        Thread.sleep(500) // the recorder is inside a read that gives nothing now
    }

    @Test
    fun `stopping ends a blocked read at once and finishes the recording`() = runBlocking {
        val work = scope.launch { engine.drainQueue {} }
        waitForHold()
        val asked = System.nanoTime()
        engine.stop(1)
        val tookMs = (System.nanoTime() - asked) / 1_000_000
        assertTrue("took ${tookMs}ms", tookMs < 2_000)
        assertEquals(RecordingStatus.COMPLETED, row.status)
        assertEquals(300_000L, row.bytes)
        assertEquals(300_000L, File(dir, "News.ts").length())
        work.cancelAndJoin()
    }

    @Test
    fun `the system ending the work leaves the recording open, and the next run goes on in the same file`() = runBlocking {
        val work = scope.launch { engine.drainQueue {} }
        waitForHold()
        work.cancelAndJoin()
        assertEquals(RecordingStatus.RECORDING, row.status)
        assertEquals(300_000L, row.bytes)

        val again = scope.launch { engine.drainQueue {} }
        val until = System.currentTimeMillis() + 10_000
        while (File(dir, "News.ts").length() < 600_000 && System.currentTimeMillis() < until) Thread.sleep(50)
        engine.stop(1)
        assertEquals(RecordingStatus.COMPLETED, row.status)
        assertEquals(600_000L, row.bytes)
        again.cancelAndJoin()
    }

    @Test
    fun `the channel's present link is asked for, with the User-Agent that was learned for it`() = runBlocking {
        LearnedUserAgent.forUrl = { if (it.endsWith("/new")) "Learned/1" else null }
        val work = scope.launch { engine.drainQueue {} }
        waitForHold()
        engine.stop(1)
        work.cancelAndJoin()
        val request = requests.first().lines()
        assertTrue(request.first(), request.first().startsWith("GET /new "))
        assertTrue("User-Agent: Learned/1" in request)
    }

    @Test
    fun `a channel that left the playlist is tried by its old link and named as the reason`() = runBlocking {
        channel = null
        status = "404 Not Found"
        row = row.copy(stopMs = System.currentTimeMillis() + 3_000)
        val work = scope.launch { engine.drainQueue {} }
        work.join()
        assertTrue(requests.first().startsWith("GET /old "))
        assertEquals(RecordingStatus.FAILED, row.status)
        assertEquals(RecordingFailure.CHANNEL_GONE, row.failure)
    }
}
