package tv.own.owntv.core.timeshift

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import tv.own.owntv.core.recording.DashManifest
import tv.own.owntv.core.recording.DashRecordingPlan
import tv.own.owntv.core.recording.HlsMediaPlaylist
import tv.own.owntv.core.recording.HlsSink
import tv.own.owntv.core.recording.HlsSource
import tv.own.owntv.core.recording.HlsTrack
import tv.own.owntv.core.recording.HlsUnsupported
import tv.own.owntv.core.recording.MAX_INIT_BYTES
import tv.own.owntv.core.recording.MAX_PLAYLIST_BYTES
import tv.own.owntv.core.recording.wholeBody
import java.io.InputStream

/**
 * The one connection of a timeshift buffer: the channel is downloaded here, once, and
 * every player watches the saved copy. It keeps downloading while the player is paused — that is the
 * whole point — and it is the only thing that talks to the provider while timeshift is on.
 *
 * Three shapes, the same three the recorder meets, reusing its parsers:
 *  - **MPEG-TS** (a plain `.ts` channel, and HLS with TS segments): one continuous stream cut by
 *    [TsCutter] into short pieces that each start on a keyframe with the tables in front.
 *  - **HLS with fragmented MP4** (`#EXT-X-MAP`): one piece per segment, the init segment kept once.
 *  - **DASH** with one Representation carrying picture and sound: one piece per segment.
 *
 * HLS `METHOD=AES-128` is decrypted as it arrives, as the recorder does: the key is a plain URL every
 * player fetches, and a saved copy of ciphertext is a channel no engine can open.
 *
 * HLS sound with a playlist of its own is joined into the MPEG-TS stream, when the channel has just one.
 *
 * What it cannot turn into one stream — other encrypted HLS, a choice of separate sounds, two-track DASH,
 * protected DASH, anything that is not TS or fragmented MP4 — is [Result.Unsupported], and the channel
 * plays the ordinary way instead. A refusal on the first connection is [Result.Refused] for the same
 * reason: timeshift must never make a channel less playable than it was without it.
 *
 * Signed segment URLs: the playlist or manifest is re-read every cycle and segments are identified by
 * number, never by URL — the recorder's rule, for the recorder's reason.
 */
class TimeshiftDownloader(
    private val client: OkHttpClient,
    private val session: TimeshiftSession,
    private val request: Target,
    private val windowMs: () -> Long,
    private val log: (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Where and how to connect. [url] is asked again on every reconnect (a Stalker link is single-use). */
    class Target(
        val url: suspend () -> String?,
        val userAgent: String,
        val headers: Map<String, String>,
        /** Settings → Maximum video quality, for an HLS master; null for none. */
        val maxVideoHeight: Int?,
        /** The playlist the channel belongs to, so background work on it can step aside; -1 = unknown. */
        val sourceId: Long = -1,
    )

    sealed interface Result {
        /** This stream cannot be buffered; play it the ordinary way. */
        data class Unsupported(val why: String) : Result
        /** The first connection failed before anything was saved; play it the ordinary way. */
        data class Refused(val why: String) : Result
        /** It played, then dropped more times in a row than [TimeshiftRules.MAX_RECONNECTS]. */
        data class GaveUp(val why: String) : Result
    }

    /** Something was saved at least once — after this, failures are reconnects, not refusals. */
    @Volatile var started = false
        private set

    private class Failure(val why: String) : Exception(why)
    private class NotSupported(val why: String) : Exception(why)

    /** Runs until cancelled (the normal end) or until it has to give up. */
    suspend fun run(): Result = coroutineScope {
        // A blocking read ignores coroutine cancellation; cancelling the call is what frees the provider
        // connection the moment the buffer is parked. Done by a watcher that wakes when the cancel is
        // asked for, not when the download has finished — that is after the blocking read returns, which a
        // panel holding its reply drags out to the read timeout (15–20 s of the provider's only session).
        val watcher = launch(Dispatchers.Unconfined) {
            try {
                awaitCancellation()
            } finally {
                cancelled = true
                current?.cancel()
            }
        }
        try {
            withContext(Dispatchers.IO) { loop() }
        } finally {
            watcher.cancel()
        }
    }

    @Volatile private var current: Call? = null

    /** Set the moment the download is cancelled: a call started after that is cancelled at once. */
    @Volatile private var cancelled = false

    private suspend fun loop(): Result {
        var failures = 0
        var sessionWaits = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val attemptStart = clock()
            var offline = false
            val why = try {
                attempt()
                "the stream ended"
            } catch (e: CancellationException) {
                throw e
            } catch (e: NotSupported) {
                log("timeshift: not buffered — ${e.why}")
                return Result.Unsupported(e.why)
            } catch (e: Failure) {
                e.why
            } catch (e: Exception) {
                offline = TimeshiftRules.isOffline(e)
                e.message ?: e.javaClass.simpleName
            }
            // A parked buffer's call is cancelled under it: that is the end asked for, not a failure.
            currentCoroutineContext().ensureActive()
            if (!started) {
                if (TimeshiftRules.isSessionLimit(why) && sessionWaits < TimeshiftRules.SESSION_LIMIT_RETRIES) {
                    val wait = TimeshiftRules.reconnectDelayMs(++sessionWaits)
                    log("timeshift: session still in use ($why) — trying again in ${wait}ms")
                    delay(wait)
                    continue
                }
                log("timeshift: first connection failed — $why")
                return Result.Refused(why)
            }
            if (offline) {
                breakOff()
                log("timeshift: no network ($why) — waiting")
                delay(TimeshiftRules.reconnectDelayMs(TimeshiftRules.MAX_RECONNECTS))
                continue
            }
            // Earned back by a long run of good downloading, as the live engines' reconnect budget is.
            if (clock() - attemptStart >= TimeshiftRules.HEALTHY_MS) failures = 0
            failures++
            breakOff()
            if (failures > TimeshiftRules.MAX_RECONNECTS) {
                log("timeshift: giving up after $failures drops — $why")
                return Result.GaveUp(why)
            }
            val wait = TimeshiftRules.reconnectDelayMs(failures)
            log("timeshift: connection dropped ($why) — reconnect $failures in ${wait}ms")
            delay(wait)
        }
    }

    /**
     * The piece the drop cut short is closed on the wall clock; the next one follows a hole. An HLS
     * fragment that can still be completed stays open: without its missing half the stream would be broken.
     */
    private fun breakOff() {
        val completable = session.hls.main.partial != null && session.container == TimeshiftSession.Container.FMP4
        if (!completable) session.endPiece(durationMs = null)
        session.markGap()
    }

    private suspend fun attempt() {
        val url = request.url() ?: throw Failure("no stream address")
        // A playlist's own answer is closed before its segments are fetched: held open for as long as the
        // channel is saved, it can be the account's only connection.
        val follow: suspend () -> Unit = call(url).use { response ->
            if (!response.isSuccessful) throw Failure("HTTP ${response.code}")
            val peek = response.peekBody(PEEK_BYTES).string()
            val type = response.header("Content-Type")
            val finalUrl = response.request.url.toString()
            when {
                HlsMediaPlaylist.looksLikePlaylist(type, peek) -> text(response).let { { hls(finalUrl, it) } }
                DashManifest.looksLikeDashManifest(type, peek) -> text(response).let { { dash(finalUrl, it) } }
                else -> return transportStream(response.body.byteStream())
            }
        }
        follow()
    }

    // --- MPEG-TS ------------------------------------------------------------------------------------

    private inner class PieceSink : TsCutter.Sink {
        var open = false
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            if (!open) { session.beginPiece(); open = true }
            session.write(bytes, offset, length)
        }
        override fun cut(durationMs: Long) {
            if (open) session.endPiece(durationMs)
            session.trim(windowMs())
            session.beginPiece()
        }
    }

    private suspend fun transportStream(input: InputStream) {
        session.setContainer(TimeshiftSession.Container.TS)
        val resumeAfter = session.savedPcrMs
        val cutter = TsCutter(
            resumeAfterPcrMs = resumeAfter,
            savedStreamFlaggedRandomAccess = session.savedStreamFlaggedRandomAccess,
            wallClock = clock,
        )
        val sink = PieceSink()
        val buffer = ByteArray(READ_BYTES)
        var joinLogged = false
        input.use {
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = it.read(buffer)
                // A read that returns after the park is the old channel's: it must not land in the copy.
                currentCoroutineContext().ensureActive()
                if (n < 0) throw Failure("end of stream")
                cutter.feed(buffer, 0, n, sink)
                if (!cutter.synced && cutter.discardedBytes > NOT_TS_BYTES) throw NotSupported("not an MPEG-TS stream")
                if (sink.open) {
                    if (!joinLogged) {
                        joinLogged = true
                        log("timeshift: joined at stream clock ${cutter.firstPcrMs}ms, saved up to ${resumeAfter ?: -1}ms, skipped ${cutter.packetsSkipped} packets")
                    }
                    session.flush()
                    cutter.writtenPcrMs.takeIf { it >= 0 }?.let { session.savedPcrMs = it }
                    session.savedStreamFlaggedRandomAccess = cutter.flaggedRandomAccess
                    started = true
                }
            }
        }
    }

    // --- HLS ----------------------------------------------------------------------------------------

    private suspend fun hls(url: String, firstText: String) {
        val source = HlsSource(
            call = ::call,
            position = session.hls,
            choose = { master, _ -> HlsMaster.chooseForRewind(master, request.maxVideoHeight) },
            edgeOnly = true,
            clock = clock,
            log = { log("timeshift: $it") },
        )
        try {
            source.open(url, firstText)
            source.run(RewindSink())
        } catch (e: HlsUnsupported) {
            throw NotSupported(e.message.orEmpty())
        }
        throw Failure("the playlist ended")
    }

    private inner class RewindSink : HlsSink {
        private val cutter = TsCutter(
            resumeAfterPcrMs = session.savedPcrMs,
            savedStreamFlaggedRandomAccess = session.savedStreamFlaggedRandomAccess,
            wallClock = clock,
        )
        private val pieces = PieceSink()

        override suspend fun proceed() = true

        override fun gap() = session.markGap()

        override fun header(track: HlsTrack, init: ByteArray) =
            session.setContainer(TimeshiftSession.Container.FMP4, init)

        // Fragments are copied as they are, so the rest of one goes behind its first part, as long as that
        // piece is still open. MPEG-TS is taken again from the start: the cutter drops what is saved.
        override fun resumes(track: HlsTrack) =
            session.container == TimeshiftSession.Container.FMP4 && session.hasOpenPiece

        override fun begin(track: HlsTrack, segment: HlsMediaPlaylist.Segment, resumed: Boolean) {
            if (segment.map == null) session.setContainer(TimeshiftSession.Container.TS)
            else if (!resumed) session.beginPiece()
        }

        override fun write(track: HlsTrack, bytes: ByteArray, offset: Int, length: Int) {
            if (session.container == TimeshiftSession.Container.FMP4) {
                session.write(bytes, offset, length)
                session.flush()
                started = true
                return
            }
            cutter.feed(bytes, offset, length, pieces)
            if (!pieces.open) return
            session.flush()
            cutter.writtenPcrMs.takeIf { it >= 0 }?.let { session.savedPcrMs = it }
            session.savedStreamFlaggedRandomAccess = cutter.flaggedRandomAccess
            started = true
        }

        override fun end(track: HlsTrack, segment: HlsMediaPlaylist.Segment, complete: Boolean) {
            if (!complete) return
            if (segment.map == null) {
                if (!cutter.synced) throw NotSupported("HLS segments are not MPEG-TS")
                return
            }
            session.endPiece((segment.durationSecs * 1000).toLong())
            session.trim(windowMs())
        }
    }

    /** One fragmented-MP4 segment of a DASH channel as one piece, readable while it is still arriving. */
    private suspend fun fmp4Piece(url: String, durationMs: Long): Boolean =
        call(url).use { response ->
            if (!response.isSuccessful) return false
            session.beginPiece()
            val buffer = ByteArray(READ_BYTES)
            response.body.byteStream().use { input ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buffer)
                    currentCoroutineContext().ensureActive() // see [transportStream]
                    if (n < 0) break
                    session.write(buffer, 0, n)
                    session.flush()
                    started = true
                }
            }
            session.endPiece(durationMs)
            session.trim(windowMs())
            true
        }

    // --- DASH ---------------------------------------------------------------------------------------

    private suspend fun dash(url: String, firstText: String) {
        var text = firstText
        var representationId: String? = null
        var lastNumber = -1L
        while (true) {
            currentCoroutineContext().ensureActive()
            val manifest = DashManifest.parse(text) ?: throw NotSupported("unreadable DASH manifest")
            if (manifest.contentProtected) throw NotSupported("protected DASH")
            val representation = if (representationId == null) {
                val selection = DashRecordingPlan.selectTracks(manifest) ?: throw NotSupported("DASH without tracks")
                if (selection.needsMux) throw NotSupported("DASH with separate audio and video")
                val chosen = selection.tracks.single()
                if (chosen.mimeType?.contains("webm", ignoreCase = true) == true) throw NotSupported("WebM DASH")
                val init = chosen.initializationUrl ?: throw NotSupported("DASH without an init segment")
                session.setContainer(
                    TimeshiftSession.Container.FMP4,
                    fetchBytes(absolute(url, init) ?: throw NotSupported("unreadable init segment address")),
                )
                representationId = chosen.id
                chosen
            } else {
                manifest.representations.firstOrNull { it.id == representationId }
                    ?: throw Failure("the DASH representation went away")
            }
            val plan = DashRecordingPlan.nextSegments(manifest, representation, lastNumber, clock())
            if (plan.unschedulable) throw NotSupported("unschedulable DASH manifest")
            for (segment in plan.segments) {
                currentCoroutineContext().ensureActive()
                val segmentUrl = absolute(url, segment.url) ?: run {
                    log("timeshift: DASH segment ${segment.number} has an unreadable address — skipped")
                    continue
                }
                if (!fmp4Piece(segmentUrl, segment.durationMs)) log("timeshift: DASH segment ${segment.number} refused")
            }
            lastNumber = plan.lastNumber
            if (!manifest.dynamic) throw Failure("the DASH manifest is not live")
            delay(DashRecordingPlan.pollIntervalMs(manifest, representation))
            text = fetchText(url)
        }
    }

    // --- HTTP ---------------------------------------------------------------------------------------

    private fun call(url: String): Response {
        val builder = Request.Builder().url(url).header("User-Agent", request.userAgent)
        request.headers.forEach { (name, value) -> if (!name.equals("User-Agent", true)) builder.header(name, value) }
        val call = client.newCall(builder.build())
        current = call
        if (cancelled) call.cancel() // parked between the watcher's cancel and this call
        return call.execute()
    }

    private fun fetchText(url: String): String = call(url).use(::text)

    /** A playlist or manifest body, read whole. */
    private fun text(response: Response): String = response.wholeBody(MAX_PLAYLIST_BYTES, "playlist").toString(Charsets.UTF_8)

    /** An init segment. */
    private fun fetchBytes(url: String): ByteArray = call(url).use { it.wholeBody(MAX_INIT_BYTES, "init segment") }

    private fun absolute(base: String, uri: String): String? = resolveSegmentUrl(base, uri)

    private companion object {
        const val PEEK_BYTES = 1024L
        const val READ_BYTES = 64 * 1024
        /** Half a megabyte without one TS sync pattern is not a transport stream. */
        const val NOT_TS_BYTES = 512L * 1024
    }
}

/**
 * [uri] resolved against [base]. OkHttp's resolver first: signed CDN tokens carry characters such as
 * `|`, `^` and spaces that `java.net.URI` refuses outright, which silently dropped every segment of
 * such a stream. `URI` stays as the fallback for a base OkHttp cannot parse.
 */
internal fun resolveSegmentUrl(base: String, uri: String): String? =
    base.toHttpUrlOrNull()?.resolve(uri)?.toString()
        ?: runCatching { java.net.URI(base).resolve(uri).toString() }.getOrNull()
