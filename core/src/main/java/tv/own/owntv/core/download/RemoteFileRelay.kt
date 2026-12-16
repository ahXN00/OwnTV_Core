package tv.own.owntv.core.download

import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking

/** One listener and one revocable capability for exactly one open file. */
class RemoteFileRelay internal constructor(
    private val onUnavailable: (RemoteFileRelay) -> Unit = {},
    private val serve: (Request) -> Unit,
) : Closeable {
    private val unavailable = java.util.concurrent.atomic.AtomicBoolean()
    private val listener = ServerSocket(0, 6, InetAddress.getByName("127.0.0.1"))
    private val path = "/" + UUID.randomUUID()
    val url = "http://127.0.0.1:" + listener.localPort + path
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val pool = ThreadPoolExecutor(0, 4, 10, TimeUnit.SECONDS, SynchronousQueue()) { run ->
        Thread(run, "file-read").apply { isDaemon = true }
    }

    init {
        thread(isDaemon = true, name = "file-listener") {
            try {
                while (!listener.isClosed) {
                    val socket = listener.accept()
                    clients.add(socket)
                    try {
                        pool.execute {
                            try {
                                socket.use { handle(it) }
                            } catch (_: Exception) {
                                // The client may abort a range read when seeking.
                            } finally {
                                clients.remove(socket)
                            }
                        }
                    } catch (_: java.util.concurrent.RejectedExecutionException) {
                        // Every reader is busy: an answer lets the player retry instead of seeing a reset.
                        clients.remove(socket)
                        runCatching {
                            socket.getOutputStream().write(BUSY)
                            socket.shutdownOutput()
                        }
                        socket.close()
                    }
                }
            } catch (_: IOException) {
                close()
            }
        }
    }

    override fun close() {
        listener.close()
        pool.shutdownNow()
        clients.forEach { runCatching { it.close() } }
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = 5000
        val input = socket.getInputStream().buffered()
        val out = socket.getOutputStream()
        var budget = 16384
        fun line(): String {
            val text = StringBuilder()
            while (--budget >= 0) {
                val b = input.read()
                if (b == -1) throw IOException()
                if (b == 10) return text.toString().removeSuffix("\r")
                text.append(b.toChar())
            }
            throw IOException()
        }
        val fields = line().split(' ')
        if (fields.size != 3 || fields[1] != path || fields[0] !in listOf("GET", "HEAD")) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            return
        }
        var range: String? = null
        while (true) {
            val header = line()
            if (header.isEmpty()) break
            if (header.substringBefore(':').equals("Range", true)) {
                range = if (range == null) header.substringAfter(':').trim() else "invalid"
            }
        }
        val request = Request(out, fields[0] == "HEAD", range)
        try {
            serve(request)
            unavailable.set(false)
        } catch (_: Exception) {
            // Players routinely abort a successful range while seeking. Only signal failed opens.
            if (!request.sent && !listener.isClosed && unavailable.compareAndSet(false, true)) onUnavailable(this)
            if (!request.sent) out.write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        }
    }

    internal class Request(private val out: OutputStream, private val head: Boolean, private val range: String?) {
        var sent = false
            private set
        fun respond(size: Long, read: (ByteArray, Long, Int) -> Int) {
            require(size >= 0)
            val bounds = if (range == null) 0L until size else bounds(range, size)
            val count = bounds?.let { it.last - it.first + 1 } ?: 0L
            val status = when {
                bounds == null -> "416 Range Not Satisfiable"
                range == null -> "200 OK"
                else -> "206 Partial Content"
            }
            val headers = buildString {
                append("HTTP/1.1 $status\r\nAccept-Ranges: bytes\r\nContent-Length: $count\r\n")
                if (bounds == null) append("Content-Range: bytes */$size\r\n")
                else if (range != null) append("Content-Range: bytes ${bounds.first}-${bounds.last}/$size\r\n")
                append("Connection: close\r\n\r\n")
            }
            sent = true
            out.write(headers.toByteArray())
            if (head || bounds == null || count == 0L) return
            val data = ByteArray(256 * 1024)
            var offset = bounds.first
            while (offset <= bounds.last) {
                if (Thread.currentThread().isInterrupted) throw IOException()
                val limit = minOf(data.size.toLong(), bounds.last - offset + 1).toInt()
                val n = read(data, offset, limit)
                if (n !in 1..limit) throw IOException()
                out.write(data, 0, n)
                offset += n
            }
        }
    }

    companion object {
        fun isRemote(value: String?) = value?.startsWith("remote-file:") == true

        private val BUSY = "HTTP/1.1 503 Service Unavailable\r\nRetry-After: 1\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()

        internal fun bounds(range: String, size: Long): LongRange? {
            val match = Regex("bytes=([0-9]*)-([0-9]*)", RegexOption.IGNORE_CASE).matchEntire(range) ?: return null
            val (left, right) = match.destructured
            if (size <= 0) return null
            if (left.isEmpty()) {
                val suffix = right.toLongOrNull()?.takeIf { it > 0 } ?: return null
                return (size - suffix).coerceAtLeast(0) until size
            }
            val start = left.toLongOrNull()?.takeIf { it < size } ?: return null
            val end = if (right.isEmpty()) size - 1 else right.toLongOrNull() ?: return null
            return if (end < start) null else start..minOf(end, size - 1)
        }

        fun open(
            reference: String,
            onUnavailable: (RemoteFileRelay) -> Unit = {},
        ): RemoteFileRelay = RemoteFileRelay(onUnavailable) { request ->
            runBlocking {
                // The app's one store: it also knows files just listed in Files, before they are saved.
                val koin = org.koin.core.context.GlobalContext.get()
                val store = koin.get<DownloadServerProfileStore>()
                val (profile, parts) = store.resolve(reference)
                if (!profile.smb) {
                    koin.get<DownloadServer>().relay(profile, parts, request)
                    return@runBlocking
                }
                SmbStorage(profile, store.password(profile)).access {
                    open(parts).use { file ->
                        request.respond(file.fileInformation.standardInformation.endOfFile) { bytes, offset, count ->
                            file.read(bytes, offset, 0, count)
                        }
                    }
                }
            }
        }
    }
}
