package tv.own.owntv.core.timeshift

import tv.own.owntv.core.recording.DashPosition
import tv.own.owntv.core.recording.HlsPosition
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * One channel's timeshift buffer on disk: a folder of short pieces, the oldest dropped as the
 * newest arrive, and any number of readers following it — each reader is a player watching from some
 * piece onwards, at the live edge or behind it.
 *
 * **Readers block, they never see "the end".** A reader that reaches the piece still being written
 * waits for more, exactly as a network socket waits for the provider; that is what lets a paused player
 * resume from the saved copy and lets the live edge play with no added delay. Only [close] ends a reader.
 *
 * Thread-safe: one writer (the downloader) and blocking readers (the local server's threads) share
 * [lock]. Wall times are the viewer's clock: a piece starts where the previous one ended, re-anchored to
 * arrival after a gap, so a burst of bytes never compresses minutes of television into a second.
 */
class TimeshiftSession(
    /** Unguessable, and part of every URL, so a stale URL can never reach a newer buffer. */
    val token: String,
    /** Which channel this is the buffer of (the controller's key). */
    val channelKey: String,
    private val dir: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    enum class Container(val extension: String, val mimeType: String) {
        TS("ts", "video/mp2t"),
        FMP4("mp4", "video/mp4"),
    }

    class Piece(
        val index: Long,
        val file: File,
        val wallStartMs: Long,
        val arrivedAtMs: Long,
        val gapBefore: Boolean,
    ) {
        @Volatile var bytes: Long = 0
        @Volatile var durationMs: Long = 0
        /** When its newest bytes came. */
        @Volatile var lastBytesAtMs: Long = arrivedAtMs
        @Volatile var complete: Boolean = false
    }

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN") // wait/notifyAll need a java.lang.Object
    private val lock = Object()
    private val pieces = ArrayDeque<Piece>()
    private var nextIndex = 0L
    private var out: OutputStream? = null
    private var pendingGap = false
    @Volatile private var closed = false
    private var lastGrowthMs: Long? = null
    @Volatile internal var downloading = false
    @Volatile internal var reconnecting = false

    /** Milliseconds without media during a stall, zero while healthy, null without a running copy.
     * The live edge of an open piece keeps moving even when the provider stops sending bytes. */
    fun stalledForMs(): Long? = synchronized(lock) {
        if (closed || !downloading) return@synchronized null
        val age = lastGrowthMs?.let { (clock() - it).coerceAtLeast(0) } ?: return@synchronized null
        // A playlist can be silent for several target durations before its first retry.
        if (reconnecting || age >= 12_000L) age.coerceAtLeast(1L) else 0L
    }

    @Volatile var container: Container = Container.TS
        private set

    /**
     * The stream clock (MPEG-TS PCR, ms) of the newest saved picture, or null when nothing is saved or the
     * stream has no such clock. A reconnect skips what it already has up to here — see [TsCutter].
     */
    @Volatile var savedPcrMs: Long? = null

    /**
     * Whether the connection that wrote the saved copy flagged random-access keyframes. A stream that
     * never sets the flag cannot wait for one on resume; a stream known to set it keeps waiting.
     */
    @Volatile var savedStreamFlaggedRandomAccess: Boolean = true

    /**
     * How far the channel's HLS playlist has been saved. Kept when the pieces are dropped (a new init
     * segment): it says what the provider was already asked for, not what is still on disk.
     */
    internal val hls = HlsPosition()

    /** The same for a DASH channel. */
    internal val dash = DashPosition()

    private var initFile: File? = null
    private var initBytes: ByteArray? = null

    private val readers = AtomicInteger(0)
    /** Players reading this buffer right now. Zero for a while means nobody is watching (see the manager). */
    val readerCount: Int get() = readers.get()
    @Volatile var lastReaderLeftMs: Long = clock()
        private set

    /** Called on the reader threads when the count changes, so the manager can react without polling. */
    @Volatile var onReadersChanged: (() -> Unit)? = null

    init {
        dir.mkdirs()
    }

    // --- Writer side (the downloader) --------------------------------------------------------------

    /**
     * What the pieces are, and for fragmented MP4 the initialisation segment every reader is given first.
     * A different init mid-buffer (the provider changed codec) cannot be joined to the old pieces, so the
     * buffer starts over.
     */
    fun setContainer(value: Container, init: ByteArray? = null) = synchronized(lock) {
        val changed = container != value || (init != null && initBytes != null && !initBytes!!.contentEquals(init))
        if (changed && pieces.isNotEmpty()) dropAllLocked()
        container = value
        if (init != null && (initBytes == null || changed)) {
            initBytes = init
            initFile = File(dir, "init.mp4").also { it.writeBytes(init) }
        }
        lock.notifyAll()
    }

    /** The connection broke; the next piece follows a hole. */
    fun markGap() = synchronized(lock) { pendingGap = true }

    /** Delete every saved piece but stay open: readers wait for the next piece, as at a new buffer's start. */
    fun discardSaved() = synchronized(lock) {
        dropAllLocked()
        // With nothing kept there is nothing to repeat: the channel starts as if tuned afresh.
        hls.main.restart()
        dash.tracks.forEach { it.restart() }
        lock.notifyAll()
    }

    fun beginPiece() = synchronized(lock) {
        finishOpenPieceLocked(durationMs = null)
        val now = clock()
        val previous = pieces.lastOrNull()
        val gap = pendingGap || previous == null
        val wallStart = if (gap) now else previous.wallStartMs + previous.durationMs
        val index = nextIndex++
        val piece = Piece(
            index = index,
            file = File(dir, index.toString().padStart(10, '0') + "." + container.extension),
            wallStartMs = wallStart,
            arrivedAtMs = now,
            gapBefore = pendingGap && previous != null,
        )
        pendingGap = false
        out = BufferedOutputStream(piece.file.outputStream(), WRITE_BUFFER)
        pieces.addLast(piece)
        lock.notifyAll()
    }

    /** A piece is being written; false after a drop or a park closed it. */
    val hasOpenPiece: Boolean get() = synchronized(lock) { out != null }

    fun write(bytes: ByteArray, offset: Int, length: Int) {
        val stream = synchronized(lock) { out } ?: return
        stream.write(bytes, offset, length)
    }

    /** Make what has been written visible to readers. Called after every network read. */
    fun flush() {
        synchronized(lock) {
            val stream = out ?: return
            stream.flush()
            pieces.lastOrNull()?.let {
                val size = it.file.length()
                it.lastBytesAtMs = clock()
                if (size > it.bytes) {
                    lastGrowthMs = it.lastBytesAtMs
                    reconnecting = false
                }
                it.bytes = size
            }
            lock.notifyAll()
        }
    }

    /** Close the running piece at [durationMs] of television; null measures how long its bytes took to come. */
    fun endPiece(durationMs: Long?) = synchronized(lock) {
        finishOpenPieceLocked(durationMs)
        lock.notifyAll()
    }

    private fun finishOpenPieceLocked(durationMs: Long?) {
        val stream = out ?: return
        runCatching { stream.flush(); stream.close() }
        out = null
        pieces.lastOrNull()?.let { piece ->
            piece.bytes = piece.file.length()
            // Closed without a measured length (a broken connection): the wall clock is all there is, up to
            // the last bytes. The silence before the connection was given up belongs to the hole behind it.
            piece.durationMs = durationMs ?: (piece.lastBytesAtMs - piece.arrivedAtMs).coerceAtLeast(0)
            piece.complete = true
        }
    }

    /** Drop what the window and the storage floor no longer allow. Returns how many pieces went. */
    fun trim(windowMs: Long, usableBytes: Long = dir.usableSpace): Int = synchronized(lock) {
        val list = pieces.toList()
        val drop = TimeshiftRules.piecesToDrop(
            durationsMs = list.map { durationOfLocked(it) },
            sizes = list.map { it.bytes },
            windowMs = windowMs,
            usableBytes = usableBytes,
        )
        repeat(drop) { pieces.removeFirst().file.delete() }
        drop
    }

    // --- Timeline ----------------------------------------------------------------------------------

    private fun durationOfLocked(piece: Piece): Long =
        if (piece.complete) piece.durationMs else (clock() - piece.arrivedAtMs).coerceAtLeast(0)

    val isEmpty: Boolean get() = synchronized(lock) { pieces.isEmpty() }

    /** The wall-clock instant the oldest saved picture belongs to. */
    fun oldestWallMs(): Long? = synchronized(lock) { pieces.firstOrNull()?.wallStartMs }

    /** The wall-clock instant of the newest saved picture. */
    fun liveEdgeWallMs(): Long? = synchronized(lock) { pieces.lastOrNull()?.let { it.wallStartMs + durationOfLocked(it) } }

    /**
     * "Live" for this buffer: its newest picture, but never later than now. A provider answers a new
     * connection with a burst of what it already had — often 20–30 s of a `.ts` channel, and the three
     * segments an HLS player starts with — so the saved copy runs that far *ahead* of the clock. An
     * ordinary player plays that burst too and is still called live, so the copy measures behind-live
     * from the clock, not from its own edge.
     */
    fun playableEdgeWallMs(): Long? = liveEdgeWallMs()?.coerceAtMost(clock())

    /**
     * The piece holding wall-clock instant [wallMs]; the oldest when that has already been dropped.
     *
     * Inside a hole it is the piece behind it: the one before starts earlier by the whole outage, so a
     * rewind of a minute would land two minutes back. Only a step back from the pictures right behind the
     * hole ([watchingWallMs] is what is on screen) goes to the piece before, or it could never get across.
     */
    fun pieceAt(wallMs: Long, watchingWallMs: Long? = null): Long? = synchronized(lock) {
        val at = pieces.indexOfLast { it.wallStartMs <= wallMs }
        val piece = pieces.getOrNull(at) ?: return pieces.firstOrNull()?.index
        val next = pieces.getOrNull(at + 1)?.takeIf { it.gapBefore } ?: return piece.index
        if (wallMs < piece.wallStartMs + durationOfLocked(piece)) return piece.index
        val stuck = watchingWallMs != null && wallMs < watchingWallMs && watchingWallMs - next.wallStartMs < MIN_STEP_MS
        if (stuck) piece.index else next.index
    }

    /** Wall-clock spans that hold nothing (the connection was down), oldest first. */
    fun gaps(): List<LongRange> = synchronized(lock) {
        val list = pieces.toList()
        list.zipWithNext().mapNotNull { (a, b) ->
            val end = a.wallStartMs + durationOfLocked(a)
            if (b.gapBefore && b.wallStartMs > end) end until b.wallStartMs else null
        }
    }

    /** Wait until the first piece exists, or the session closed. False when closed. */
    fun awaitFirstPiece(timeoutMs: Long): Boolean = synchronized(lock) {
        val until = clock() + timeoutMs
        while (!closed && (pieces.isEmpty() || pieces.last().bytes == 0L && !pieces.last().complete)) {
            val left = until - clock()
            if (left <= 0) return false
            lock.wait(minOf(left, WAIT_SLICE_MS))
        }
        !closed
    }

    // --- Reader side (the local server) ------------------------------------------------------------

    /**
     * A stream of this buffer from piece [fromIndex] onwards — null is the live edge, resolved now, so a
     * player that reconnects by itself rejoins the edge rather than where it first started — blocking at
     * the live edge. For fragmented MP4 the initialisation segment comes first. A piece already dropped
     * starts at the oldest instead.
     */
    fun open(fromIndex: Long?): InputStream = Reader(fromIndex)

    /**
     * Where the newest reader's stream starts on the wall clock. The player's position counts from
     * there, whichever way it (re)opened the buffer — which makes "what is on screen" exact even after an
     * engine reconnects on its own.
     */
    val readingFromWallMs: Long? get() = timeline?.fromWallMs

    /**
     * The wall-clock instant the newest reader's player shows at [positionMs]. Its clock runs on across a hole
     * ([HoleClock]), so what is missing there is added back.
     */
    fun wallAt(positionMs: Long): Long? = timeline?.let { t ->
        val hole = t.holes.lastOrNull { it.positionMs <= positionMs } ?: return t.fromWallMs + positionMs
        hole.wallMs + (positionMs - hole.positionMs)
    }

    @Volatile private var timeline: Timeline? = null

    /** A reader's stream on the wall clock: where it starts, and the holes it has left out. */
    private class Timeline(val fromWallMs: Long) {
        @Volatile var holes: List<Hole> = emptyList()
    }

    /** From [positionMs] of the stream on, the pictures belong to [wallMs] and later. */
    private class Hole(val positionMs: Long, val wallMs: Long)

    private inner class Reader(fromIndex: Long?) : InputStream() {
        private val line: Timeline
        private var index = synchronized(lock) {
            val first = pieces.firstOrNull()?.index ?: 0L
            // After a hole (a parked buffer, a dropped connection) the live edge is the piece still to
            // come. Starting on the last saved one would play it and then jump by the whole hole in the
            // stream's own timestamps, which a player counts as buffered and waits out with no picture.
            val live = if (pendingGap) nextIndex else pieces.lastOrNull()?.let { newest ->
                val edge = minOf(newest.wallStartMs + durationOfLocked(newest), clock())
                pieces.lastOrNull { it.wallStartMs <= edge }?.index ?: newest.index
            }
            val start = (fromIndex ?: live ?: 0L).coerceAtLeast(first)
            line = Timeline(pieces.firstOrNull { it.index == start }?.wallStartMs ?: clock())
            timeline = line
            start
        }
        private var input: FileInputStream? = null
        private var readInPiece = 0L
        private var init: ByteArray? = synchronized(lock) { if (container == Container.FMP4) initBytes else null }
        private var initPos = 0
        private var done = false

        /** The length of what has been read, up to the piece being read now. */
        private var readMs = 0L
        /** The piece read before this one, and the same while the hole between the two is still to be looked at. */
        private var lastRead: Piece? = null
        private var beforeHole: Piece? = null
        /** Set from the first hole on; [ready] holds what it has given back and the player has not taken yet. */
        private var holeClock: HoleClock? = null
        private var ready = NOTHING
        private var readyPos = 0
        private val chunk by lazy(LazyThreadSafetyMode.NONE) { ByteArray(WRITE_BUFFER) }

        init {
            readers.incrementAndGet()
            onReadersChanged?.invoke()
        }

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            init?.let { head ->
                val n = minOf(len, head.size - initPos)
                System.arraycopy(head, initPos, b, off, n)
                initPos += n
                if (initPos >= head.size) init = null
                return n
            }
            while (!done) {
                if (readyPos < ready.size) {
                    val n = minOf(len, ready.size - readyPos)
                    System.arraycopy(ready, readyPos, b, off, n)
                    readyPos += n
                    return n
                }
                val stream = input ?: openPiece() ?: if (readyPos < ready.size) continue else return -1
                if (!pastHole()) {
                    if (closed) return -1
                    continue
                }
                val moving = holeClock
                val n = if (moving == null) stream.read(b, off, len) else stream.read(chunk, 0, chunk.size)
                if (n > 0) {
                    readInPiece += n
                    if (moving == null) return n
                    give(moving.feed(chunk, n))
                    continue
                }
                // At the end of what is on disk: the next piece, or wait for this one to grow.
                synchronized(lock) {
                    val piece = pieces.firstOrNull { it.index == index }
                    when {
                        closed -> return -1
                        piece == null -> advance() // dropped under us while we were reading it
                        piece.complete && readInPiece >= piece.bytes -> {
                            readMs += piece.durationMs
                            lastRead = piece
                            advance()
                        }
                        piece.bytes > readInPiece -> Unit // grew since our read — read again
                        else -> lock.wait(WAIT_SLICE_MS)
                    }
                }
            }
            return -1
        }

        /**
         * Open piece [index], or the oldest if it is gone; waits while it does not exist yet. mpv takes ten silent
         * seconds for a lost connection and starts again at the live edge, without saying where it was. So a
         * longer wait, as in front of a hole, ends now and then with null and a filler that players skip in [ready].
         */
        private fun openPiece(): FileInputStream? = synchronized(lock) {
            val since = System.nanoTime()
            while (!closed && !done) {
                val first = pieces.firstOrNull()
                if (first != null && index < first.index) index = first.index
                val piece = pieces.firstOrNull { it.index == index }
                if (piece != null) {
                    readInPiece = 0
                    val stream = runCatching { FileInputStream(piece.file) }.getOrNull()
                    if (stream != null) {
                        input = stream
                        if (piece.gapBefore) beforeHole = lastRead
                        return stream
                    }
                    index++ // dropped between the lookup and the open
                    continue
                }
                // Between two pieces, so never inside a packet or box. Before the first piece a player still probes.
                if (lastRead != null && System.nanoTime() - since >= FILLER_AFTER_MS * 1_000_000) {
                    give(if (container == Container.FMP4) FREE_BOX else NULL_PACKET)
                    return null
                }
                lock.wait(WAIT_SLICE_MS)
            }
            null
        }

        private fun advance() {
            runCatching { input?.close() }
            input = null
            index++
            holeClock?.let { give(it.startPiece()) }
        }

        private fun give(bytes: ByteArray) {
            ready = bytes
            readyPos = 0
        }

        /**
         * At the first piece behind a hole: let the clock run on over it. False while that piece has not
         * brought its own clock yet; when it never does, it is read as it is.
         */
        private fun pastHole(): Boolean {
            val before = beforeHole ?: return true
            val piece = synchronized(lock) { pieces.firstOrNull { it.index == index } }
            if (piece == null) { // dropped under us
                beforeHole = null
                return true
            }
            val enough = piece.complete || piece.bytes >= HoleClock.SCAN_BYTES
            val step = HoleClock.across(before.file, piece.file, initBytes, holeClock?.shift ?: 0)
            if (step == null && !enough) {
                synchronized(lock) { if (!closed && !done) lock.wait(WAIT_SLICE_MS) }
                return false
            }
            beforeHole = null
            if (step == null) readMs += (piece.wallStartMs - before.wallStartMs - before.durationMs).coerceAtLeast(0)
            step?.clock?.let {
                holeClock = it
                line.holes += Hole(readMs, piece.wallStartMs)
            }
            return true
        }

        override fun close() {
            if (done) return
            done = true
            runCatching { input?.close() }
            input = null
            if (readers.decrementAndGet() == 0) lastReaderLeftMs = clock()
            onReadersChanged?.invoke()
        }
    }

    // --- Lifetime ----------------------------------------------------------------------------------

    val isClosed: Boolean get() = closed

    /** Stop everything and delete the folder. Readers get end-of-stream. */
    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            runCatching { out?.close() }
            out = null
            dropAllLocked()
            initFile?.delete()
            runCatching { dir.deleteRecursively() } // the walk throws if the folder vanishes under it
            lock.notifyAll()
        }
    }

    private fun dropAllLocked() {
        savedPcrMs = null
        savedStreamFlaggedRandomAccess = true
        runCatching { out?.close() }
        out = null
        pieces.forEach { it.file.delete() }
        pieces.clear()
    }

    private companion object {
        val NOTHING = ByteArray(0)
        const val WRITE_BUFFER = 64 * 1024
        const val WAIT_SLICE_MS = 250L
        const val FILLER_AFTER_MS = 2_000L

        /** An MPEG-TS packet of the null PID: stuffing, dropped by every demuxer. */
        val NULL_PACKET = ByteArray(TsCutter.PACKET) { 0xFF.toByte() }.also {
            it[0] = 0x47
            it[1] = 0x1F
            it[3] = 0x10
        }

        /** An empty `free` box, the same for fragmented MP4. */
        val FREE_BOX = byteArrayOf(0, 0, 0, 8) + "free".toByteArray(Charsets.US_ASCII)

        /** A step back that would move the picture by less than this does nothing the viewer can see. */
        const val MIN_STEP_MS = 3_000L
    }
}
