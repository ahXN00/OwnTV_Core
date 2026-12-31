package tv.own.owntv.core.timeshift

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Keeps a saved copy's clock running across a hole.
 *
 * The provider's own time stamps go on counting while pictures are missing. Handed to a player in one stream,
 * two missing minutes read as two minutes of media: it waits them out with a still picture, or throws frames
 * away until sound and picture agree again. From the first hole a reader crosses, everything after it is
 * therefore moved back by what is missing. A copy without a hole is passed on byte for byte.
 *
 * One instance per hole: a reader that crosses another one makes a new instance, whose [shift] already
 * holds everything taken out before. Bytes in, bytes out, called from the reader's thread only.
 */
internal sealed class HoleClock {
    /** What the stamps move back by, in units of 1/[UNITS] of a second. */
    abstract val shift: Long

    /** A new piece begins: boxes and packets never reach across pieces. Returns what was still held back. */
    abstract fun startPiece(): ByteArray

    /** [length] more bytes of the piece; returns what is ready to be read, which may be nothing yet. */
    abstract fun feed(bytes: ByteArray, length: Int): ByteArray

    /** MPEG-TS: the program clock, and the time stamps of every elementary stream. */
    class Ts(override val shift: Long) : HoleClock() {
        private var held = ByteArray(0)

        override fun startPiece() = held.also { held = ByteArray(0) }

        override fun feed(bytes: ByteArray, length: Int): ByteArray {
            val all = held + bytes.copyOf(length)
            val whole = all.size - all.size % TsCutter.PACKET
            held = all.copyOfRange(whole, all.size)
            val out = all.copyOf(whole)
            for (at in 0 until whole step TsCutter.PACKET) if (out[at] == SYNC) packet(out, at)
            return out
        }

        private fun packet(b: ByteArray, p: Int) {
            pcrAt(b, p)?.let { writePcr(b, p + 6, moved(it)) }
            val pes = pesAt(b, p) ?: return
            val flags = b[pes + 7].toInt()
            if (flags and 0x80 != 0) moveStamp(b, pes + 9, p + TsCutter.PACKET)
            if (flags and 0xC0 == 0xC0) moveStamp(b, pes + 14, p + TsCutter.PACKET)
        }

        private fun moved(ticks: Long) = (ticks - shift) and CLOCK_MASK

        private fun moveStamp(b: ByteArray, at: Int, end: Int) {
            val stamp = stampAt(b, at, end) ?: return
            val t = moved(stamp)
            b[at] = ((b[at].toInt() and 0xF0) or ((t shr 29).toInt() and 0x0E) or 1).toByte()
            b[at + 1] = (t shr 22).toByte()
            b[at + 2] = (((t shr 14).toInt() and 0xFE) or 1).toByte()
            b[at + 3] = (t shr 7).toByte()
            b[at + 4] = (((t shl 1).toInt() and 0xFE) or 1).toByte()
        }

        /** The base is 33 bits; the last byte's lowest bit and the byte after it are the fine part. */
        private fun writePcr(b: ByteArray, at: Int, ticks: Long) {
            b[at] = (ticks shr 25).toByte()
            b[at + 1] = (ticks shr 17).toByte()
            b[at + 2] = (ticks shr 9).toByte()
            b[at + 3] = (ticks shr 1).toByte()
            b[at + 4] = (((ticks shl 7).toInt() and 0x80) or (b[at + 4].toInt() and 0x7F)).toByte()
        }
    }

    /** Fragmented MP4: the decode time of every fragment. Only `moof` boxes are held back until they are whole. */
    class Mp4(override val shift: Long, private val scales: Map<Int, Track>) : HoleClock() {
        private var held = ByteArray(0)
        /** Bytes of the box being read that go through as they are. */
        private var passing = 0L

        override fun startPiece() = held.also { held = ByteArray(0); passing = 0 }

        override fun feed(bytes: ByteArray, length: Int): ByteArray {
            val all = held + bytes.copyOf(length)
            var at = 0
            while (at < all.size) {
                if (passing > 0) {
                    val n = minOf(passing, (all.size - at).toLong()).toInt()
                    passing -= n
                    at += n
                    continue
                }
                val box = boxAt(all, at) ?: break // its header is not here yet
                if (box.type != MOOF || box.size > MAX_MOOF_BYTES) {
                    passing = box.size
                    continue
                }
                if (all.size - at < box.size) break
                fragments(ByteBuffer.wrap(all, at, box.size.toInt()).slice(), scales) { track, time, wide, ticks, _ ->
                    val moved = (ticks - shift * track.scale / UNITS).coerceAtLeast(0)
                    if (wide) time.putLong(4, moved) else time.putInt(4, moved.toInt())
                }
                at += box.size.toInt()
            }
            held = all.copyOfRange(at, all.size)
            return all.copyOf(at)
        }
    }

    /** [clock] is null when the time stamps go on by themselves: nothing is missing. */
    class Step(val clock: HoleClock?)

    internal class Track(val scale: Long, val defaultDuration: Long)
    private class Box(val type: Int, val size: Long)

    companion object {
        /** MPEG-TS counts in these; fragmented MP4 is converted from its own scale. */
        const val UNITS = 90_000L
        private const val CLOCK_MASK = 0x1FFFFFFFFL
        private const val SYNC: Byte = 0x47

        /** A step up to this is an ordinary one between two pieces, not a hole. */
        private const val MIN_JUMP = UNITS
        /** The picture behind the hole follows the last one before it by about this. */
        private const val STEP = UNITS / 25

        /** Every stream has shown its clock within this much of a piece. */
        const val SCAN_BYTES = 2 * 1024 * 1024
        private const val MAX_MOOF_BYTES = 4L * 1024 * 1024
        private const val MOOF = 0x6D6F6F66

        /**
         * What a reader does at the hole between [previous] and [next], everything before it already moved back
         * by [shifted]. Null when a clock cannot be read, or not yet: [next] may still be growing.
         */
        fun across(previous: File, next: File, init: ByteArray?, shifted: Long): Step? = runCatching {
            if (init == null) {
                val end = tsClock(tail(previous), last = true) ?: return null
                val start = tsClock(head(next), last = false) ?: return null
                // The clock has 33 bits: past half of them the difference is a step back.
                var jump = (start - end) and CLOCK_MASK
                if (jump > CLOCK_MASK / 2) jump -= CLOCK_MASK + 1
                Step(if (jump in 0..MIN_JUMP) null else Ts(shifted + jump - STEP))
            } else {
                val tracks = tracks(init)
                val end = mp4Times(previous, tracks) ?: return null
                val start = mp4Times(next, tracks) ?: return null
                val jump = start.first - end.second
                Step(if (jump in -MIN_JUMP..MIN_JUMP) null else Mp4(shifted + jump, tracks))
            }
        }.getOrNull()

        private fun head(file: File): ByteArray = RandomAccessFile(file, "r").use { f ->
            ByteArray(minOf(f.length(), SCAN_BYTES.toLong()).toInt()).also { f.readFully(it) }
        }

        /** The end of [file], beginning on a packet: a piece holds whole packets only. */
        private fun tail(file: File): ByteArray = RandomAccessFile(file, "r").use { f ->
            val whole = f.length() - f.length() % TsCutter.PACKET
            val size = minOf(whole, (SCAN_BYTES - SCAN_BYTES % TsCutter.PACKET).toLong())
            f.seek(whole - size)
            ByteArray(size.toInt()).also { f.readFully(it) }
        }

        /** The first or last program clock in [b]; without one, the first or last time stamp of a stream. */
        private fun tsClock(b: ByteArray, last: Boolean): Long? {
            var clock: Long? = null
            var stamp: Long? = null
            for (p in 0..b.size - TsCutter.PACKET step TsCutter.PACKET) {
                if (b[p] != SYNC) continue
                pcrAt(b, p)?.let { clock = it }
                if (clock != null && !last) return clock
                if (stamp == null || last) pesAt(b, p)?.let { pes ->
                    if (b[pes + 7].toInt() and 0x80 != 0) stampAt(b, pes + 9, p + TsCutter.PACKET)?.let { stamp = it }
                }
            }
            return clock ?: stamp
        }

        private fun pcrAt(b: ByteArray, p: Int): Long? {
            if (b[p + 3].toInt() and 0x20 == 0 || (b[p + 4].toInt() and 0xFF) < 7 || b[p + 5].toInt() and 0x10 == 0) return null
            fun u(i: Int) = b[p + i].toLong() and 0xFF
            return (u(6) shl 25) or (u(7) shl 17) or (u(8) shl 9) or (u(9) shl 1) or (u(10) shr 7)
        }

        /** Where a PES header with room for time stamps begins in the packet at [p], or null. */
        private fun pesAt(b: ByteArray, p: Int): Int? {
            val control = b[p + 3].toInt()
            // Scrambled packets have no readable header.
            if (b[p + 1].toInt() and 0x40 == 0 || control and 0x10 == 0 || control and 0xC0 != 0) return null
            val at = p + 4 + if (control and 0x20 != 0) 1 + (b[p + 4].toInt() and 0xFF) else 0
            if (at + 9 > p + TsCutter.PACKET) return null
            if (b[at].toInt() != 0 || b[at + 1].toInt() != 0 || b[at + 2].toInt() != 1) return null
            // The streams without the optional header have other bytes there; its first two bits are always "10".
            return at.takeIf { b[at + 6].toInt() and 0xC0 == 0x80 }
        }

        private fun stampAt(b: ByteArray, at: Int, end: Int): Long? {
            if (at + 5 > end) return null
            fun u(i: Int) = b[at + i].toLong() and 0xFF
            if (u(0) and 1L == 0L || u(2) and 1L == 0L || u(4) and 1L == 0L) return null
            return ((u(0) and 0x0E) shl 29) or (u(1) shl 22) or ((u(2) and 0xFE) shl 14) or (u(3) shl 7) or (u(4) shr 1)
        }

        // --- Fragmented MP4 ---

        private fun boxAt(b: ByteArray, at: Int): Box? {
            if (b.size - at < 8) return null
            val buffer = ByteBuffer.wrap(b)
            val size = buffer.getInt(at).toLong() and 0xFFFFFFFFL
            val type = buffer.getInt(at + 4)
            return when (size) {
                0L -> Box(type, Long.MAX_VALUE) // to the end of the piece
                1L -> if (b.size - at < 16) null else Box(type, buffer.getLong(at + 8).coerceAtLeast(16))
                else -> Box(type, size.coerceAtLeast(8))
            }
        }

        private fun boxes(parent: ByteBuffer, visit: (type: Int, body: ByteBuffer) -> Unit) {
            var at = 0
            while (parent.limit() - at >= 8) {
                val size = parent.getInt(at)
                if (size < 8 || size > parent.limit() - at) return
                visit(parent.getInt(at + 4), parent.part(at + 8, size - 8))
                at += size
            }
        }

        private fun ByteBuffer.part(from: Int, size: Int): ByteBuffer = duplicate().apply { position(from); limit(from + size) }.slice()

        private fun type(name: String) = name.fold(0) { n, c -> n * 256 + c.code }

        private fun tracks(init: ByteArray): Map<Int, Track> {
            val scales = HashMap<Int, Long>()
            val durations = HashMap<Int, Long>()
            boxes(ByteBuffer.wrap(init)) { top, moov ->
                if (top == type("moov")) boxes(moov) { kind, body ->
                    if (kind == type("trak")) {
                        var id = 0
                        boxes(body) { t, b ->
                            if (t == type("tkhd")) id = b.getInt(if (b.get(0).toInt() == 1) 20 else 12)
                            if (t == type("mdia")) boxes(b) { m, h ->
                                if (m == type("mdhd")) scales[id] = h.getInt(if (h.get(0).toInt() == 1) 20 else 12).toLong() and 0xFFFFFFFFL
                            }
                        }
                    } else if (kind == type("mvex")) boxes(body) { t, b ->
                        if (t == type("trex")) durations[b.getInt(4)] = b.getInt(12).toLong() and 0xFFFFFFFFL
                    }
                }
            }
            return scales.filterValues { it > 0 }.mapValues { (id, scale) -> Track(scale, durations[id] ?: 0) }
        }

        /** Each fragment of a `moof`: its track, its `tfdt`, whether that is 64 bits wide, its value and its length. */
        private fun fragments(
            moof: ByteBuffer,
            tracks: Map<Int, Track>,
            visit: (track: Track, time: ByteBuffer, wide: Boolean, ticks: Long, length: Long) -> Unit,
        ) = boxes(moof.part(8, moof.limit() - 8)) { kind, traf ->
            if (kind != type("traf")) return@boxes
            var track: Track? = null
            var time: ByteBuffer? = null
            var each = 0L
            var length = 0L
            boxes(traf) { t, b ->
                when (t) {
                    type("tfhd") -> {
                        track = tracks[b.getInt(4)]
                        val flags = b.getInt(0)
                        val at = 8 + (if (flags and 1 != 0) 8 else 0) + (if (flags and 2 != 0) 4 else 0)
                        each = if (flags and 8 != 0) b.getInt(at).toLong() and 0xFFFFFFFFL else track?.defaultDuration ?: 0
                    }
                    type("tfdt") -> time = b
                    type("trun") -> {
                        val flags = b.getInt(0)
                        val samples = b.getInt(4)
                        if (flags and 0x100 == 0) length += samples * each else {
                            val row = 4 * Integer.bitCount(flags and 0xF00)
                            val from = 8 + (if (flags and 1 != 0) 4 else 0) + (if (flags and 4 != 0) 4 else 0)
                            for (i in 0 until samples) length += b.getInt(from + i * row).toLong() and 0xFFFFFFFFL
                        }
                    }
                }
            }
            val found = track
            val at = time
            if (found != null && at != null) {
                val wide = at.get(0).toInt() == 1
                visit(found, at, wide, if (wide) at.getLong(4) else at.getInt(4).toLong() and 0xFFFFFFFFL, length)
            }
        }

        /** Where the first fragment in [file] begins and the last one ends, in [UNITS]; null without a whole one. */
        private fun mp4Times(file: File, tracks: Map<Int, Track>): Pair<Long, Long>? = RandomAccessFile(file, "r").use { f ->
            var first: Long? = null
            var end = 0L
            var at = 0L
            val length = f.length()
            while (length - at >= 16) {
                f.seek(at)
                val box = boxAt(ByteArray(16).also { f.readFully(it) }, 0) ?: break
                if (box.size > length - at) break // still arriving
                if (box.type == MOOF && box.size <= MAX_MOOF_BYTES) {
                    f.seek(at)
                    val moof = ByteArray(box.size.toInt()).also { f.readFully(it) }
                    fragments(ByteBuffer.wrap(moof), tracks) { track, _, _, ticks, ticksLong ->
                        if (first == null) first = ticks * UNITS / track.scale
                        end = maxOf(end, (ticks + ticksLong) * UNITS / track.scale)
                    }
                }
                at += box.size
            }
            first?.let { it to end }
        }
    }
}
