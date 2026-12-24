package tv.own.owntv.core.timeshift

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/** Fragmented MP4 HLS in the rewind buffer: a drop must neither repeat nor lose a fragment. */
class TimeshiftDownloaderHlsTest {

    private val dir: File = Files.createTempDirectory("timeshift-hls").toFile()
    private val session = TimeshiftSession("tok", "ch", File(dir, "s"))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val asked = CopyOnWriteArrayList<String>()

    @After
    fun cleanUp() {
        scope.cancel()
        session.close()
        runCatching { dir.deleteRecursively() }
    }

    @Volatile private var closed = 0
    @Volatile private var playlistOpen = false

    private fun body(text: String, path: String): ResponseBody {
        val source = object : ForwardingSource(Buffer().writeUtf8(text)) {
            override fun close() { if (path == "live.m3u8") closed++ }
        }.buffer()
        return source.asResponseBody(null, -1L)
    }

    private fun list(vararg names: String) = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:1\n" +
        "#EXT-X-MAP:URI=\"init.mp4\"\n" + names.joinToString("") { "#EXTINF:1,\n$it\n" }

    @Test
    fun `after a failed poll the fragments go on with the next one`() = runBlocking {
        val lists = listOf(list("a", "b"), null, list("a", "b", "c", "d"))
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath.trimStart('/')
            val answer = if (path == "live.m3u8") lists[minOf(asked.count { it == path }, 2)] else path
            asked += path
            if (path == "init.mp4") playlistOpen = playlistOpen or (closed < asked.count { it == "live.m3u8" })
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("")
                .code(if (answer == null) 503 else 200).body(body(answer.orEmpty(), path)).build()
        }.build()
        val downloader = TimeshiftDownloader(
            client = client,
            session = session,
            request = TimeshiftDownloader.Target({ "http://provider.test/live.m3u8" }, "test", emptyMap(), null),
            windowMs = { 600_000L },
        )
        val job = scope.launch { downloader.run() }
        val until = System.currentTimeMillis() + 20_000
        while ("d" !in asked && System.currentTimeMillis() < until) Thread.sleep(50)
        Thread.sleep(200)
        job.cancelAndJoin()
        assertTrue("$asked", "d" in asked)
        assertFalse("the playlist's connection is free before anything else is fetched", playlistOpen)
        assertEquals(listOf("a", "b", "c", "d"), asked.filter { it.length == 1 })
    }
}
