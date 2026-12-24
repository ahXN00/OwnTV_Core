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

    private val recordings = fake<RecordingDao> { name, args ->
        when (name) {
            "getById", "forFile" -> row.takeIf { name == "forFile" || args[0] == row.id }
            "running" -> listOf(row).filter { it.status == RecordingStatus.RECORDING }
            "dueAt" -> listOf(row).filter {
                it.status in setOf(RecordingStatus.SCHEDULED, RecordingStatus.RECORDING) && it.stopMs > args[0] as Long
            }
            "updateProgress" -> {
                row = row.copy(
                    status = args[1] as RecordingStatus, failure = args[2] as RecordingFailure, bytes = args[3] as Long,
                    filePath = args[4] as String?, startedAt = args[5] as Long?, endedAt = args[6] as Long?,
                )
                Unit
            }
            else -> error("not expected: $name")
        }
    }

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
            settings = SettingsRepository(context, LocaleStore(preferences, null)),
            connectivity = ConnectivityObserver(context),
            activityTracker = RecordingActivityTracker(),
            server = DownloadServer(client, DownloadServerProfileStore(context)),
        )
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
