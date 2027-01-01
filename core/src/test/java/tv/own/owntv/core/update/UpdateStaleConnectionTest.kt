package tv.own.owntv.core.update

import android.content.Context
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.settings.SettingsRepository
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** A server that closes a connection the app still keeps for the next request, without saying so. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UpdateStaleConnectionTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
    private val connections = AtomicInteger()
    private val closed = CountDownLatch(1)
    private val url = "http://127.0.0.1:${server.localPort}/app.apk"

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                connections.incrementAndGet()
                socket.use {
                    val reader = it.getInputStream().bufferedReader()
                    while (reader.readLine()?.isNotEmpty() == true) Unit
                    it.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Length: 7\r\nConnection: keep-alive\r\n\r\nnot-apk".toByteArray())
                        flush()
                    }
                }
                closed.countDown()
            }
        }
    }

    @After
    fun tearDown() = server.close()

    @Test
    fun `a request goes out again when the kept connection is dead`() {
        // Like the app's shared client.
        val shared = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
        val updates = UpdateManager(context, shared, SettingsRepository(context, LocaleStore.from(context)))

        // The file arrives both times; it is only no app package.
        assertThrows(UpdateManager.DamagedDownloadException::class.java) { updates.fetch(url) {} }
        assertTrue(closed.await(5, TimeUnit.SECONDS))
        Thread.sleep(100) // the close reaches this side
        assertThrows(UpdateManager.DamagedDownloadException::class.java) { updates.fetch(url) {} }
        assertEquals(2, connections.get())
    }
}
