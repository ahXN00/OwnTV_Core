package tv.own.owntv.core.timeshift

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.PMT_PID
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.VIDEO_PID
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.packet
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.patPayload
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.pmtPayload
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** A rewind goes back as far as it was asked to, also when the channel was away for a while in between. */
class TimeshiftHoleTest {

    private val dir: File = Files.createTempDirectory("timeshift-hole").toFile()
    private val now = AtomicLong(START)
    private val session = TimeshiftSession("tok", "ch", File(dir, "s"), clock = { now.get() })

    @After
    fun cleanUp() {
        session.close()
        runCatching { dir.deleteRecursively() }
    }

    /** [seconds] of TS with a keyframe every two seconds, its clock starting at [startMs]. */
    private fun segment(startMs: Long, seconds: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(packet(pid = 0, pusi = true, payload = patPayload()))
        out.write(packet(pid = PMT_PID, pusi = true, payload = pmtPayload()))
        for (i in 0 until seconds * 2) {
            out.write(packet(pid = VIDEO_PID, pusi = true, rai = i % 4 == 0, pcrMs = startMs + i * 500L))
        }
        return out.toByteArray()
    }

    private fun save(bytes: ByteArray, durationMs: Long) {
        session.beginPiece()
        session.write(bytes, 0, bytes.size)
        session.endPiece(durationMs)
    }

    /** Everything a player gets that opens the copy at its start. */
    private fun readAll(size: Int): ByteArray =
        session.open(requireNotNull(session.pieceAt(START))).use { ByteArray(size).also { b -> java.io.DataInputStream(it).readFully(b) } }

    private fun stampBytes(ticks: Long, mark: Int) = byteArrayOf(
        (mark shl 4 or ((ticks shr 29).toInt() and 0x0E) or 1).toByte(), (ticks shr 22).toByte(),
        ((ticks shr 14).toInt() and 0xFE or 1).toByte(), (ticks shr 7).toByte(), ((ticks shl 1).toInt() and 0xFE or 1).toByte(),
    )

    private fun stampOf(b: ByteArray, at: Int): Long {
        fun u(i: Int) = b[at + i].toLong() and 0xFF
        return ((u(0) and 0x0E) shl 29) or (u(1) shl 22) or ((u(2) and 0xFE) shl 14) or (u(3) shl 7) or (u(4) shr 1)
    }

    /** Pictures every 500 ms from [fromMs], each with its program clock, presentation and decoding time. */
    private fun pictures(fromMs: Long, count: Int): ByteArray {
        val out = ByteArrayOutputStream()
        for (i in 0 until count) {
            val ms = fromMs + i * 500L
            val pes = byteArrayOf(0, 0, 1, 0xE0.toByte(), 0, 0, 0x80.toByte(), 0xC0.toByte(), 10) +
                stampBytes((ms + 200) * 90 and 0x1FFFFFFFFL, 3) + stampBytes((ms + 100) * 90 and 0x1FFFFFFFFL, 1)
            out.write(packet(pid = VIDEO_PID, pusi = true, pcrMs = ms and Long.MAX_VALUE, payload = pes))
        }
        return out.toByteArray()
    }

    private fun checkPictures(read: ByteArray, count: Int) {
        for (i in 0 until count) {
            val p = i * TsCutter.PACKET
            fun u(at: Int) = read[p + at].toLong() and 0xFF
            val pcr = (u(6) shl 25) or (u(7) shl 17) or (u(8) shl 9) or (u(9) shl 1) or (u(10) shr 7)
            val pes = p + 5 + (read[p + 4].toInt() and 0xFF)
            // 500 ms between pictures, 40 ms across the hole.
            val expected = if (i < 20) i * 500L else 19 * 500L + 40 + (i - 20) * 500L
            assertEquals("clock of picture $i", expected, pcr / 90)
            assertEquals("time of picture $i", expected + 200, stampOf(read, pes + 9) / 90)
            assertEquals("decoding time of picture $i", expected + 100, stampOf(read, pes + 14) / 90)
        }
    }

    @Test
    fun `twelve missing ten second segments do not reach the player as two minutes`() {
        session.setContainer(TimeshiftSession.Container.TS)
        val first = pictures(0, 20)
        val second = pictures(130_000, 20)
        val third = pictures(140_000, 20)
        save(first, 10_000)
        session.markGap()
        now.addAndGet(130_000)
        save(second, 10_000)
        save(third, 10_000)
        checkPictures(readAll(first.size + second.size + third.size), 60)
        assertEquals("before the hole", START + 9_000, session.wallAt(9_000))
        assertEquals("behind the hole the missing time counts", START + 130_000 + 5_000, session.wallAt(15_000))
    }

    /** mpv starts again at the live edge after ten silent seconds, and the jump over the hole would be back. */
    @Test
    fun `a player waiting in front of a hole hears stuffing and then goes on behind it`() {
        session.setContainer(TimeshiftSession.Container.TS)
        val first = pictures(0, 20)
        val second = pictures(130_000, 20)
        save(first, 10_000)
        val read = java.io.DataInputStream(session.open(requireNotNull(session.pieceAt(START))))
        val before = ByteArray(first.size).also { read.readFully(it) }
        val waiting = ByteArray(TsCutter.PACKET).also { read.readFully(it) }
        assertEquals("a packet of the null PID", listOf(0x47, 0x1F, 0xFF), waiting.take(3).map { it.toInt() and 0xFF })
        session.markGap()
        now.addAndGet(130_000)
        save(second, 10_000)
        val behind = ByteArray(second.size).also { read.readFully(it) }
        checkPictures(before + behind, 40)
        read.close()
    }

    @Test
    fun `a second hole and an encoder that starts again at zero are passed the same way`() {
        session.setContainer(TimeshiftSession.Container.TS)
        val parts = listOf(pictures(0, 20), pictures(130_000, 1), pictures(0, 1), pictures(500, 1))
        parts.forEachIndexed { i, it ->
            if (i == 1 || i == 2) { session.markGap(); now.addAndGet(130_000) }
            save(it, if (i == 0) 10_000 else 500)
        }
        val read = readAll(parts.sumOf { it.size })
        val times = (0 until 23).map { p -> stampOf(read, p * TsCutter.PACKET + 5 + (read[p * TsCutter.PACKET + 4].toInt() and 0xFF) + 9) / 90 }
        assertEquals(listOf(9_700L, 9_740L, 9_780L, 10_280L), times.takeLast(4))
        assertEquals(START + 260_000 + 100, session.wallAt(10_600))
    }

    @Test
    fun `a copy without a hole is passed on byte for byte`() {
        session.setContainer(TimeshiftSession.Container.TS)
        val bytes = pictures(0, 20)
        save(bytes, 10_000)
        save(bytes, 10_000)
        org.junit.Assert.assertArrayEquals(bytes + bytes, readAll(bytes.size * 2))
    }

    @Test
    fun `a break that lost nothing is passed on byte for byte`() {
        session.setContainer(TimeshiftSession.Container.TS)
        val first = pictures(0, 20)
        val second = pictures(10_000, 20)
        save(first, 10_000)
        session.markGap()
        now.addAndGet(12_000)
        save(second, 10_000)
        org.junit.Assert.assertArrayEquals(first + second, readAll(first.size + second.size))
    }

    private fun box(type: String, vararg parts: ByteArray): ByteArray {
        val body = parts.fold(ByteArray(0)) { a, b -> a + b }
        return java.nio.ByteBuffer.allocate(8).putInt(8 + body.size).put(type.toByteArray()).array() + body
    }

    private fun ints(vararg values: Int) = java.nio.ByteBuffer.allocate(values.size * 4).also { b -> values.forEach(b::putInt) }.array()

    @Test
    fun `fragment decode times run on across the hole for every track`() {
        fun track(id: Int, scale: Int) = box("trak", box("tkhd", ints(0, 0, 0, id)), box("mdia", box("mdhd", ints(0, 0, 0, scale, 0))))
        val init = box("moov", track(1, 90_000), track(2, 48_000), box("mvex", box("trex", ints(0, 2, 1, 1_024, 0, 0))))
        // Ten seconds: 250 pictures with their own length, and the sound with the default one.
        fun fragment(second: Int) = box(
            "moof",
            box("traf", box("tfhd", ints(0x20000, 1)), box("tfdt", ints(0, second * 90_000)), box("trun", ints(0x100, 250), ints(*IntArray(250) { 3_600 }))),
            box("traf", box("tfhd", ints(0x20000, 2)), box("tfdt", ints(1 shl 24, 0, second * 48_000)), box("trun", ints(0, 468))),
        ) + box("mdat", ByteArray(300_000) { it.toByte() })
        session.setContainer(TimeshiftSession.Container.FMP4, init)
        val parts = listOf(fragment(0), fragment(130), fragment(140))
        save(parts[0], 10_000)
        session.markGap()
        now.addAndGet(130_000)
        save(parts[1], 10_000)
        save(parts[2], 10_000)
        val read = readAll(init.size + parts.sumOf { it.size })
        val expected = init + fragment(0) + fragment(10) + fragment(20)
        org.junit.Assert.assertArrayEquals(expected, read)
        assertEquals(START + 135_000, session.wallAt(15_000))
    }

    @Test
    fun `a player waiting at the live edge gets the first piece behind the hole while it is still arriving`() {
        session.setContainer(TimeshiftSession.Container.TS)
        val first = pictures(0, 20)
        val second = pictures(130_000, 20)
        save(first, 10_000)
        val writer = kotlin.concurrent.thread {
            Thread.sleep(100)
            session.markGap()
            now.addAndGet(130_000)
            session.beginPiece()
            session.flush()
            Thread.sleep(100)
            session.write(second, 0, second.size)
            session.flush()
        }
        checkPictures(readAll(first.size + second.size), 40)
        writer.join()
    }

    private fun list(first: Int, vararg names: String) =
        "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:$first\n" +
            names.joinToString("") { "#EXTINF:1,\n$it\n" }

    /** Six seconds saved, a minute of nothing, then the encoder counts from [restartAt] again. */
    private fun saveAcrossReset(restartAt: Int, before: Int) {
        val polls = AtomicInteger()
        val old = list(before, "old0", "old1", "old2")
        val new = list(restartAt, "new0", "new1", "new2")
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath.trimStart('/')
            val body = when {
                path == "live.m3u8" -> when (polls.getAndIncrement()) {
                    0 -> old
                    1 -> { now.set(START + 67_000); new }
                    else -> new
                }.toByteArray()
                path.startsWith("old") -> segment(500_000L + path.last().digitToInt() * 2_000L, 2)
                else -> segment(path.last().digitToInt() * 18_000L, 18)
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
                .body(body.toResponseBody()).build()
        }.build()
        val downloader = TimeshiftDownloader(
            client = client,
            session = session,
            request = TimeshiftDownloader.Target({ "http://provider.test/live.m3u8" }, "test", emptyMap(), null),
            windowMs = { 600_000L },
            clock = { now.get() },
        )
        runBlocking { withTimeoutOrNull(3_500) { downloader.run() } }
        assertTrue("the playlist was asked for again", polls.get() >= 3)
    }

    private fun rewindBySixtySeconds() {
        now.set(START + 67_000 + 54_000) // as long as the new pictures last
        val edge = session.playableEdgeWallMs()!!
        session.open(session.pieceAt(edge - 60_000)).use {
            val behind = edge - session.readingFromWallMs!!
            assertTrue("a rewind of 60 s showed ${behind / 1000} s behind live", behind in 50_000..62_000)
        }
    }

    @Test
    fun `a rewind of a minute stays one after the numbers started again a little lower`() {
        saveAcrossReset(restartAt = 1, before = 3)
        rewindBySixtySeconds()
    }

    @Test
    fun `a rewind of a minute stays one after the numbers started again far below`() {
        saveAcrossReset(restartAt = 1, before = 5_000)
        rewindBySixtySeconds()
    }

    @Test
    fun `a rewind of a minute stays one after the numbers started again at zero`() {
        saveAcrossReset(restartAt = 0, before = 5_000)
        rewindBySixtySeconds()
    }

    private fun piece(durationMs: Long) {
        session.beginPiece()
        session.write(byteArrayOf(1), 0, 1)
        session.flush()
        now.addAndGet(durationMs)
        session.endPiece(durationMs)
    }

    @Test
    fun `aiming into a hole lands behind it, and a step back from there gets across`() {
        repeat(3) { piece(2_000) }
        session.markGap()
        now.addAndGet(60_000)
        repeat(3) { piece(2_000) }
        val afterHole = session.gaps().single().last + 1
        assertEquals(3L, session.pieceAt(afterHole - 10_000))
        assertEquals(3L, session.pieceAt(afterHole - 10_000, watchingWallMs = afterHole + 5_000))
        assertEquals(2L, session.pieceAt(afterHole - 10_000, watchingWallMs = afterHole + 1_000))
        assertEquals("a step forward lands behind the hole too", 3L, session.pieceAt(START + 7_000, watchingWallMs = START + 5_000))
    }

    @Test
    fun `a piece cut short by a dead connection lasts as long as its bytes came`() {
        session.beginPiece()
        now.addAndGet(1_000)
        session.write(byteArrayOf(1), 0, 1)
        session.flush()
        now.addAndGet(20_000) // the socket stays silent until it times out
        session.endPiece(durationMs = null)
        assertEquals(START + 1_000, session.liveEdgeWallMs())
    }

    private companion object {
        const val START = 1_000_000L
    }
}
