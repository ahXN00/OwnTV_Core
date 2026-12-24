package tv.own.owntv.core.recording

import android.content.Context
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import tv.own.owntv.core.database.dao.RecordingDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.RecordingEntity
import tv.own.owntv.core.live.OpenStreamRegistry
import tv.own.owntv.core.live.StreamGrant
import tv.own.owntv.core.live.StreamPurpose
import tv.own.owntv.core.live.connectionBudget
import tv.own.owntv.core.download.DownloadReasons
import tv.own.owntv.core.download.DownloadServer
import tv.own.owntv.core.model.DownloadReason
import tv.own.owntv.core.model.RecordingFailure
import tv.own.owntv.core.model.RecordingStatus
import tv.own.owntv.core.network.ConnectivityObserver
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.network.LearnedUserAgent
import tv.own.owntv.core.network.StreamHeaders
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.settings.SourceOverrides
import tv.own.owntv.core.storage.MediaTarget
import tv.own.owntv.core.stalker.StalkerClient
import tv.own.owntv.core.stalker.StreamUrlResolver
import tv.own.owntv.core.timeshift.HlsMaster
import tv.own.owntv.core.timeshift.resolveSegmentUrl
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * The byte pump behind live recording: [tv.own.owntv.core.download.DownloadEngine]'s shape, with the
 * four differences a live stream forces.
 *
 * 1. **A time-based stop.** A live `.ts` URL never returns end-of-body, so the recording ends at
 *    `stopMs` and nowhere else.
 * 2. **No `Range` resume.** Resuming a live stream at a byte offset is meaningless. A dropped
 *    connection re-requests from *now* and **appends**: what the provider sends twice is left out
 *    ([TsRecorder]), what it no longer has is a gap in the file. The gap is honest and unavoidable, and
 *    a `.ts` survives it.
 * 3. **Its own queue.** Recordings must not be serialised behind a 6 GB film — `DownloadEngine`
 *    drains strictly one at a time, deliberately, and a film would eat the nine o'clock news.
 * 4. **Concurrency bounded by the provider, not by us**. Several recordings run at once, up to
 *    what the playlist's `maxConnections` allows, with one stream kept back so the user can still
 *    watch — unless they have said otherwise.
 *
 * [RecordingDao] is the single source of truth, exactly as the download queue is: the engine holds no
 * queue of its own, it drains whatever rows are due.
 */
class RecordingEngine(
    /** Only to resolve a stored `filePath` into something writable — a document needs a resolver. */
    private val context: Context,
    private val recordingDao: RecordingDao,
    /** Only to read the channel's declared DRM — see the refusal at the top of [attemptRecord]. */
    private val channelDao: tv.own.owntv.core.database.dao.ChannelDao,
    client: OkHttpClient,
    private val sourceDao: SourceDao,
    private val streamUrlResolver: StreamUrlResolver,
    private val streams: OpenStreamRegistry,
    private val settings: SettingsRepository,
    private val connectivity: ConnectivityObserver,
    private val activityTracker: RecordingActivityTracker,
    internal val server: tv.own.owntv.core.download.DownloadServer,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Recordings currently running, so one can be stopped precisely without touching the others. */
    private val active = ConcurrentHashMap<Long, Job>()

    /** Ids the user has just stopped or deleted; the drain loop steps over them. */
    private val suppressed = Collections.newSetFromMap(ConcurrentHashMap<Long, Boolean>())

    /**
     * The DASH state of each running recording, kept **across reconnects**.
     *
     * A DASH recording fixes on its Representations at the start and must keep them: a second attempt
     * that re-chose would append a different quality to the same file, which is exactly the
     * mid-stream codec change the mux cannot absorb. Removed, and its temp files dealt with, by
     * [finishDashSession] when the recording ends however it ends.
     */
    private val dashSessions = ConcurrentHashMap<Long, DashSession>()

    /**
     * What each recording knows beyond one connection. Kept when the system stops the work in the middle
     * of a programme, so the next run goes on exactly where this one was cut off.
     */
    private val captures = ConcurrentHashMap<Long, Capture>()

    /** The recording the running thread works for, so a request can be tied to it wherever it is made. */
    private val guards = ThreadLocal<CallGuard?>()
    private val client = client.newBuilder()
        .eventListenerFactory { call -> guards.get()?.started(call); okhttp3.EventListener.NONE }
        .build()

    @Volatile
    private var queueDirty = false

    fun markQueued() {
        queueDirty = true
    }

    /** True while anything is being written — what the worker checks before it lets go. */
    val isRecording: Boolean get() = active.isNotEmpty()

    /**
     * Start everything that is due, keep it running, and return when nothing is recording and
     * nothing is due.
     *
     * Unlike the download drain this does **not** run one at a time: each due row gets its own child
     * job, and the loop then polls so a recording that becomes due while another is still running is
     * picked up without waiting for it.
     */
    suspend fun drainQueue(onProgress: (RecordingProgress) -> Unit) = coroutineScope {
        val report: (RecordingProgress) -> Unit = { activityTracker.progress(it); onProgress(it) }
        // Before anything starts, so it can never race a live recording for the same temp files.
        recoverInterruptedDashRecordings()
        while (currentCoroutineContext().isActive) {
            queueDirty = false
            val now = clock()
            val reserve = settings.recordingReserveConnection()
            // Checked once per pass, not per row: it is one system call and every row this pass gets
            // the same answer.
            val meteredRefused = connectivity.isMeteredNow() && !settings.recordingOverMobileData()
            for (row in recordingDao.dueAt(now)) {
                if (active.containsKey(row.id) || row.id in suppressed) continue
                // A blank stream URL means "somebody else is writing this file": a
                // "record what I'm watching" row, whose bytes come from the player's already-open
                // stream. Touching it would open a second connection, which is the one
                // thing that mode exists to avoid.
                if (row.streamUrl.isBlank()) continue
                // Said as a MISSED row with a reason rather than by deferring the work. A download
                // waits for Wi-Fi because the film is there tomorrow; a live programme is not.
                if (meteredRefused) {
                    refuse(row, RecordingFailure.METERED_CONNECTION)
                    continue
                }
                when (val grant = grantFor(row, reserve)) {
                    is StreamGrant.Refused -> refuse(row, RecordingRules.missedBecause(grant.reason))
                    StreamGrant.Allowed -> start(row, report)
                }
            }
            // A recording whose window has closed while its read was blocked: the pump checks the
            // clock itself, but a socket that never delivers another byte would keep the job alive
            // past its stop time. This is the backstop, and it is why the stop is reliable.
            active.forEach { (id, job) ->
                val row = recordingDao.getById(id)
                // A programme that runs over has its end moved while it is being recorded.
                if (row != null) captures[id]?.stopMs = row.stopMs
                if (row == null || RecordingRules.isOverrunning(clock(), row.stopMs)) job.cancel()
            }
            if (active.isEmpty()) {
                if (queueDirty) continue else return@coroutineScope
            }
            delay(POLL_MS)
        }
    }

    private fun kotlinx.coroutines.CoroutineScope.start(row: RecordingEntity, report: (RecordingProgress) -> Unit) {
        val claim = streams.claim(row.sourceId, StreamPurpose.RECORDING)
        // LAZY so the job is in the map before it can finish and try to remove itself.
        val job = launch(start = CoroutineStart.LAZY) {
            val guard = CallGuard()
            try {
                withContext(Dispatchers.IO + guards.asContextElement(guard)) {
                    // A blocking read does not notice a cancel; closing its connection is what ends it. Woken
                    // when the stop is asked for, not when the read has run into its timeout.
                    val watcher = launch(Dispatchers.Unconfined) {
                        try { awaitCancellation() } finally { guard.cancel() }
                    }
                    runRecording(row.id, report)
                    watcher.cancel()
                }
            } finally {
                streams.release(claim)
                activityTracker.finished(row.id)
            }
        }
        active[row.id] = job
        job.invokeOnCompletion { active.remove(row.id, job) }
        job.start()
    }

    /** May this recording have one of the playlist's connections right now? */
    private suspend fun grantFor(row: RecordingEntity, reserveOneForWatching: Boolean): StreamGrant =
        connectionBudget(
            source = sourceDao.getById(row.sourceId),
            open = streams.openOn(row.sourceId),
            purpose = StreamPurpose.RECORDING,
            reserveOneForWatching = reserveOneForWatching,
        )

    /**
     * Stop the recording of [id] and wait for it to let go of the file, keeping the drain loop off it
     * until [release] is called — the same handshake pause/delete use for a download.
     */
    suspend fun stop(id: Long) {
        suppressed += id
        active.remove(id)?.cancelAndJoin()
    }

    fun release(id: Long) {
        suppressed -= id
    }

    /**
     * One recording, from its first byte to its last.
     *
     * The attempt loop runs until the window closes rather than for a fixed number of tries: a
     * two-hour recording may legitimately reconnect a dozen times, and a channel that is briefly down
     * at 20:00 should still record the rest of the programme.
     */
    internal fun stage(remote: tv.own.owntv.core.download.ServerDownloadTarget): MediaTarget.Path =
        MediaTarget.Path(File(context.noBackupFilesDir, remote.id.toString() + ".ts"))

    private fun localTarget(row: RecordingEntity): MediaTarget? =
        server.target(row.filePath)?.let(::stage)?.let { staged ->
            // Fragmented MP4 was renamed as soon as it was recognised; the row only knows the server's name.
            val mp4 = File(staged.file.parentFile, RecordingRules.muxedNameOf(staged.file.name))
            if (staged.file.exists() || !mp4.exists()) staged else MediaTarget.Path(mp4)
        } ?: MediaTarget.of(context, row.filePath)

    private suspend fun runRecording(id: Long, onProgress: (RecordingProgress) -> Unit) {
        var row = recordingDao.getById(id) ?: return
        val startedAt = clock()
        val target = localTarget(row) ?: return finish(row, 0, RecordingFailure.FOLDER_UNAVAILABLE, startedAt)
        val remote = server.target(row.filePath)
        val refusal = when {
            remote != null -> RecordingFailure.SERVER_UNAVAILABLE.takeUnless { server.canWrite(remote) }
            canRecordInto(target) -> null
            else -> if (target.ensureWritable()) RecordingFailure.NO_SPACE else RecordingFailure.FOLDER_UNAVAILABLE
        }
        if (refusal != null) {
            android.util.Log.w(TAG, "recording target unavailable id=$id reason=$refusal")
            conclude(row, target, refusal, startedAt)
            return
        }
        // Only a recording that was cut off goes on from memory; a retry of a finished one starts afresh.
        if (row.status != RecordingStatus.RECORDING) captures.remove(id)
        val capture = captures.getOrPut(id) {
            Capture(RecordingOutput(target, RecordingParts(context, target), fileLimitOf(target)), row.stopMs)
        }
        recordingDao.updateProgress(
            id = id,
            status = RecordingStatus.RECORDING,
            failure = RecordingFailure.NONE,
            bytes = maxOf(row.bytes, capture.bytes),
            filePath = row.filePath ?: target.stored,
            startedAt = startedAt,
            endedAt = null,
            timestamp = clock(),
        )

        var failure = RecordingFailure.NONE
        var attempt = 0
        try {
            while (currentCoroutineContext().isActive && !RecordingRules.shouldStop(clock(), capture.stopMs)) {
                attempt++
                val attemptStart = clock()
                row = recordingDao.getById(id) ?: row
                capture.stopMs = row.stopMs
                var reason = try {
                    attemptRecord(row, capture, onProgress)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // A stop closes the connection under the read: that is the end asked for, not a drop.
                    currentCoroutineContext().ensureActive()
                    android.util.Log.w(TAG, "recording attempt $attempt failed id=$id: ${e.javaClass.simpleName}" +
                        if (e is HlsDropped || e is HlsUnsupported) " (${e.message})" else "")
                    failureOf(e)
                }
                if (reason == RecordingFailure.STREAM_UNAVAILABLE && channelOf(row) == null) {
                    reason = RecordingFailure.CHANNEL_GONE
                }
                failure = reason
                if (RecordingRules.isFinal(reason)) break
                // The end was moved while this attempt still went by the old one.
                if (reason == RecordingFailure.NONE && RecordingRules.shouldStop(clock(), row.stopMs) &&
                    !RecordingRules.shouldStop(clock(), capture.stopMs)
                ) continue
                // NONE means the attempt ended of its own accord rather than by failing: the window
                // closed, the playlist said `#EXT-X-ENDLIST`, or an archive stream served the whole
                // programme. None of those is worth reconnecting for.
                if (reason == RecordingFailure.NONE) break
                android.util.Log.i(TAG, "recording attempt $attempt ended early id=$id: $reason")
                if (RecordingRules.shouldStop(clock(), capture.stopMs)) break
                // Earned back by a long run of good recording: hours later, the next drop is as brief as the first.
                if (RecordingRules.wasHealthy(clock() - attemptStart)) attempt = 1
                delay(RecordingRules.retryDelayMs(attempt))
            }
        } finally {
            // Also the path a cancellation takes: a recording stopped by hand, or by the drain loop's
            // overrun backstop, still has its bytes written down and its file kept.
            val cutOff = !currentCoroutineContext().isActive
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                if (cutOff && RecordingRules.staysOpen(id in suppressed, clock(), capture.stopMs) &&
                    recordingDao.getById(id) != null
                ) {
                    android.util.Log.i(TAG, "recording interrupted by the system, stays open id=$id")
                    writeProgress(row, capture.bytes, pathOf(row, capture.output))
                } else {
                    conclude(row, capture.output.first, failure, startedAt)
                }
            }
        }
    }

    /** What an exception out of an attempt says about the recording. */
    private fun failureOf(e: Exception): RecordingFailure = when (e) {
        is DownloadServer.Failure ->
            if (e.reason == DownloadReason.NO_SPACE) RecordingFailure.NO_SPACE else RecordingFailure.SERVER_UNAVAILABLE
        is WriteFailure -> when (DownloadReasons.ofError(e)) {
            DownloadReason.NO_SPACE -> RecordingFailure.NO_SPACE
            DownloadReason.FILE_TOO_LARGE -> RecordingFailure.NETWORK // goes on in the next file
            else -> RecordingFailure.FOLDER_UNAVAILABLE
        }
        is HlsDropped ->
            if (e.httpCode == RecordingRules.SESSION_LIMIT_CODE) RecordingFailure.NO_CONNECTION else RecordingFailure.STREAM_UNAVAILABLE
        is HlsUnsupported -> when (e.reason) {
            HlsUnsupported.Reason.ENCRYPTED -> RecordingFailure.ENCRYPTED
            HlsUnsupported.Reason.SOUND -> RecordingFailure.SEPARATE_SOUND
            HlsUnsupported.Reason.FORMAT -> RecordingFailure.STREAM_UNAVAILABLE
        }
        else -> RecordingFailure.NETWORK
    }

    /** The channel [row] records, as the playlist has it today; null when it is no longer there. */
    private suspend fun channelOf(row: RecordingEntity) =
        channelDao.getById(row.channelId)?.takeIf { it.sourceId == row.sourceId }

    /**
     * End a recording however it ended: put separate halves together, before the size is read, and write
     * the row down.
     */
    private suspend fun conclude(row: RecordingEntity, target: MediaTarget, failure: RecordingFailure, startedAt: Long) {
        val capture = captures.remove(row.id)
        val remote = server.target(row.filePath)
        val direct = capture?.direct
            ?: (remote != null && row.bytes > 0 && target.length() == 0L &&
                runCatching { server.directStorage(remote) != null }.getOrDefault(false))
        var reason = failure
        val pair = capture?.pair
        val temps = if (capture == null && !dashSessions.containsKey(row.id)) orphanedDashTemps(row.id, target) else emptyList()
        val finished = when {
            pair != null -> finishPair(row.id, pair, target) ?: target.also {
                if (pair.finished().isEmpty()) reason = RecordingFailure.SEPARATE_SOUND.takeIf { pair.bytes > 0 } ?: failure
                else if (failure == RecordingFailure.NONE) reason = RecordingFailure.UNKNOWN
            }
            // Left by a run whose process died while the programme was still on.
            temps.isNotEmpty() -> muxInto(row.id, target, temps).let { result ->
                if (result.succeeded) temps.forEach { it.delete() }
                result.movedTo ?: target
            }
            else -> finishDashSession(row.id, target) ?: target
        }
        // Written straight onto a share there is nothing here to measure; the row was kept up to date.
        val bytes = if (direct) recordingDao.getById(row.id)?.bytes ?: row.bytes else finished.length()
        finish(row, bytes, reason, row.startedAt ?: startedAt, finished.stored, direct)
    }

    /**
     * The one place where an HLS recording uses the DASH mux: picture and sound of a fragmented MP4 channel,
     * put together into one file for every pair. Says where the first is, null when none came out. The temp
     * files stay when the muxer failed or left the sound out: a silent recording is not kept.
     */
    private fun finishPair(id: Long, pair: HlsPair, target: MediaTarget): MediaTarget? {
        val parts = RecordingParts(context, target)
        var first: MediaTarget? = null
        for (temps in pair.finished()) {
            val into = if (first == null) target else parts.create(parts.others().size + 2, "ts") ?: break
            val result = muxInto(id, into, temps)
            if (!result.succeeded) continue // the temp files are the recording: kept
            val made = result.movedTo ?: into
            if (!hasSound(made)) {
                android.util.Log.w(TAG, "the muxer left the sound out id=$id")
                made.delete()
                continue
            }
            temps.forEach { it.delete() }
            if (first == null) first = made
        }
        return first
    }

    private fun hasSound(target: MediaTarget): Boolean {
        val extractor = android.media.MediaExtractor()
        return try {
            when (target) {
                is MediaTarget.Path -> extractor.setDataSource(target.file.absolutePath)
                is MediaTarget.Document -> extractor.setDataSource(context, target.uri, null)
                else -> return true
            }
            (0 until extractor.trackCount).any {
                extractor.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
            }
        } catch (_: Exception) {
            false
        } finally {
            extractor.release()
        }
    }

    /** How large one file may get where [target] is, null when nothing says so. */
    private fun fileLimitOf(target: MediaTarget): Long? {
        val path = when (target) {
            is MediaTarget.Path -> target.file.absolutePath
            is MediaTarget.Document -> "/storage/" + android.provider.DocumentsContract.getDocumentId(target.uri).substringBefore(':')
            else -> return null
        }
        return runCatching { RecordingRules.fileLimitFor(path, File("/proc/mounts").readText()) }.getOrNull()
    }

    /**
     * One connection's worth of recording. Returns [RecordingFailure.NONE] when it ended because the
     * window closed, or the reason it ended early — the caller decides whether to reconnect.
     */
    private suspend fun attemptRecord(
        row: RecordingEntity,
        capture: Capture,
        onProgress: (RecordingProgress) -> Unit,
    ): RecordingFailure {
        // Read from the channel rather than the recording row so it follows a re-sync: a password or a
        // token in the link may have changed since the recording was scheduled.
        val channel = channelOf(row)
        // A channel whose playlist declares a licence can never be written down: the CDM
        // decrypts only into a secure decoder for immediate display, so there is no point at which
        // these bytes exist in the clear for us to keep. Refused BEFORE the request, so it costs no
        // connection at all — unlike the HLS `#EXT-X-KEY` refusal, which can only be found by asking.
        if (channel?.drmConfig != null) {
            android.util.Log.w(TAG, "recording refused, DRM-protected channel id=${row.id}")
            return RecordingFailure.DRM_PROTECTED
        }
        val (url, agent, headers) = resolveTarget(row, channel)

        // A playlist's own answer is closed before its segments are fetched: held open for the whole
        // recording, it can be the account's only connection.
        val follow: suspend () -> RecordingFailure = client.newCall(request(url, agent, headers)).execute().use { response ->
            if (!response.isSuccessful) {
                return if (response.code == RecordingRules.SESSION_LIMIT_CODE) {
                    // The provider itself says the account is already streaming. The budget thought
                    // there was room — a stale or absent maxConnections — so this is the backstop,
                    // and it is a refusal rather than a fault.
                    RecordingFailure.NO_CONNECTION
                } else {
                    RecordingFailure.STREAM_UNAVAILABLE
                }
            }
            // An HLS channel is a list of segments, not a body of video. Peek at enough of it to tell
            // — the content type is unreliable and the `.m3u8` in the URL disappears behind a
            // redirect, but the first line of the body never lies.
            val peek = response.peekBody(PLAYLIST_PEEK_BYTES).string()
            val contentType = response.header("Content-Type")
            // The playlist's *final* URL, so relative segment URIs resolve against wherever the
            // redirects actually landed rather than where we asked.
            val finalUrl = response.request.url.toString()
            when {
                HlsMediaPlaylist.looksLikePlaylist(contentType, peek) -> {
                    val text = response.wholeBody(MAX_PLAYLIST_BYTES, "playlist").toString(Charsets.UTF_8)
                    ({ recordHls(row, capture, finalUrl, text, agent, headers, onProgress) })
                }
                // A DASH manifest is a document too, and a few kilobytes of it. Before this existed it
                // fell through to the byte pump below, which wrote the XML into the recording, read
                // end-of-body, reported NETWORK, reconnected and appended the same XML again for the
                // whole window — a file of concatenated manifests and a reconnect storm to produce it.
                DashManifest.looksLikeDashManifest(contentType, peek) -> ({
                    capture.writesDirectly(false)
                    recordDash(row, capture.output.first, finalUrl, agent, headers, onProgress)
                })
                else -> return withStreamOutput(row, capture) { output ->
                    recordTransport(row, capture, output, response.body, onProgress)
                }
            }
        }
        return follow()
    }

    /** A stream that can be appended to goes straight onto a share that takes it, into the local file otherwise. */
    private suspend fun withStreamOutput(
        row: RecordingEntity, capture: Capture, write: suspend (RecordingOutput) -> RecordingFailure,
    ): RecordingFailure {
        val remote = server.target(row.filePath)
        val storage = remote?.let { server.directStorage(it) }
        capture.writesDirectly(storage != null)
        if (remote == null || storage == null) return write(capture.output)
        return storage.connected {
            recording(remote, existing = false).use { file ->
                val share = tv.own.owntv.core.storage.SmbRecordingTarget(file, ::capacity, requireNotNull(row.filePath), remote.fileName)
                try {
                    write(RecordingOutput(share, parts = null))
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: WriteFailure) {
                    throw e.cause // the share's own error, for [connected] to judge
                } catch (e: Exception) {
                    // The channel's: passed on as an exception it would be blamed on the server.
                    currentCoroutineContext().ensureActive()
                    failureOf(e)
                }
            }
        }
    }

    private suspend fun recordTransport(
        row: RecordingEntity,
        capture: Capture,
        output: RecordingOutput,
        body: okhttp3.ResponseBody,
        onProgress: (RecordingProgress) -> Unit,
    ): RecordingFailure {
        val recorder = TsRecorder(capture.ts, output, clock)
        body.byteStream().use { input ->
            try {
                val buffer = ByteArray(BUFFER_BYTES)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    mayGoOn(row, capture, output)?.let { return it }
                    val read = input.read(buffer)
                    if (read < 0) {
                        // End of body means opposite things for the two kinds of recording. An
                        // archive stream ends because it has served the whole programme; a live
                        // stream never ends of its own accord, so when it does the provider
                        // dropped us and the right answer is to reconnect and append.
                        return if (RecordingSchedule.isCatchUp(row)) RecordingFailure.NONE else RecordingFailure.NETWORK
                    }
                    recorder.feed(buffer, read)
                    report(row, output.totalBytes, pathOf(row, capture.output), onProgress)
                }
            } finally {
                output.close()
            }
        }
    }

    /** Null while the recording may go on, the reason it ends otherwise. */
    private fun mayGoOn(row: RecordingEntity, capture: Capture, output: RecordingOutput): RecordingFailure? = when {
        RecordingRules.shouldStop(clock(), capture.stopMs) -> RecordingFailure.NONE
        !RecordingRules.hasSpace(output.usableSpace()) -> {
            android.util.Log.w(TAG, "recording stopped, disk reserve reached id=${row.id}")
            RecordingFailure.NO_SPACE
        }
        else -> null
    }

    /**
     * Record an HLS channel until the window closes or the list says it has ended. [HlsSource] does the
     * reading; this decides where it is written:
     *  - MPEG-TS segments, separate sound joined in, one behind the other into the `.ts`;
     *  - fragmented MP4 behind its init segment, into an `.mp4`;
     *  - fragmented MP4 with separate sound into two temp files, muxed at the end ([HlsPair]).
     *
     * Only MPEG-TS goes straight onto a share: the other two need a file that can be renamed or put
     * together afterwards, so they are kept here and sent when the recording is over.
     */
    private suspend fun recordHls(
        row: RecordingEntity,
        capture: Capture,
        playlistUrl: String,
        text: String,
        userAgent: String,
        headers: Map<String, String>,
        onProgress: (RecordingProgress) -> Unit,
    ): RecordingFailure {
        val language = settings.preferredAudioLang.first()
        val source = HlsSource(
            call = { client.newCall(request(it, userAgent, headers)).execute() },
            position = capture.hls,
            choose = { master, previous -> HlsMaster.chooseForRecording(master, language, previous) },
            edgeOnly = false,
            archive = RecordingSchedule.isCatchUp(row),
            soundFile = true,
            clock = clock,
            log = { android.util.Log.i(TAG, "recording id=${row.id}: $it") },
        )
        source.open(playlistUrl, text)
        if (!source.fragmented) {
            return withStreamOutput(row, capture) { output ->
                RecorderSink(row, capture, output, onProgress).also { source.run(it) }.outcome
            }
        }
        capture.writesDirectly(false)
        if (source.separateSound && capture.pair == null) {
            val directory = (capture.output.first as? MediaTarget.Path)?.file?.parentFile ?: context.cacheDir
            capture.pair = HlsPair(
                temp = { index -> File(directory, "$TEMP_PREFIX${row.id}-$index$TEMP_SUFFIX") },
                limitBytes = fileLimitOf(capture.output.first),
            )
        }
        return RecorderSink(row, capture, capture.output, onProgress).also { source.run(it) }.outcome
    }

    /** Where [HlsSource] writes a recording. */
    private inner class RecorderSink(
        private val row: RecordingEntity,
        private val capture: Capture,
        private val output: RecordingOutput,
        private val onProgress: (RecordingProgress) -> Unit,
    ) : HlsSink {
        /** Why the recording ended when it was not the playlist that did. */
        var outcome = RecordingFailure.NONE
            private set

        override suspend fun proceed(): Boolean {
            mayGoOn(row, capture, output)?.let { outcome = it; return false }
            report(row, capture.pair?.bytes ?: output.totalBytes, pathOf(row, capture.output), onProgress)
            return true
        }

        override fun header(track: HlsTrack, init: ByteArray) =
            capture.pair?.header(track.ordinal, init) ?: output.beginFragments(init)

        override fun resumes(track: HlsTrack) = capture.pair?.resumes(track.ordinal) ?: output.canResume

        override fun begin(track: HlsTrack, segment: HlsMediaPlaylist.Segment, resumed: Boolean) {
            val pair = capture.pair
            if (pair != null) return pair.begin(track.ordinal, resumed)
            if (segment.map == null) output.beginStream()
            output.beginSegment(resumed)
        }

        override fun write(track: HlsTrack, bytes: ByteArray, offset: Int, length: Int) =
            capture.pair?.write(track.ordinal, bytes, offset, length) ?: output.write(bytes, offset, length)

        override fun end(track: HlsTrack, segment: HlsMediaPlaylist.Segment, complete: Boolean) =
            capture.pair?.close() ?: output.endSegment()
    }

    /**
     * Record a DASH channel: poll the manifest, fetch every segment that is new, repeat until the
     * window closes.
     *
     * **The difference from [recordHls], and the only one that matters.** An HLS segment is MPEG-TS
     * with audio and video already multiplexed, so concatenation produces a playable file. DASH
     * normally keeps them in two Representations, so the two halves are written to a temp file each
     * and muxed together at the end — see [finishDashSession]. A Representation that already carries
     * both needs none of that and is written straight into the recording, exactly as HLS is.
     *
     * **The Representations are chosen once and kept**, held in [dashSessions] so a reconnect
     * continues the same two files rather than starting a second pair at a different quality. A
     * resolution or codec change partway through is precisely what the mux cannot absorb.
     *
     * **The manifest is re-read every cycle and no segment URL is ever kept**, for the same reason
     * [recordHls] documents: several providers sign each segment individually, so a URL cached for
     * one cycle is a 403 in the next. Segments are identified by their **number**, never their URL.
     *
     * **A protected manifest is refused, not attempted.** The DASH `#EXT-X-KEY`: it can only be found
     * by asking, and writing the segments out unchanged would produce a file of the right size that
     * will not play.
     */
    private suspend fun recordDash(
        row: RecordingEntity,
        target: MediaTarget,
        manifestUrl: String,
        userAgent: String,
        headers: Map<String, String>,
        onProgress: (RecordingProgress) -> Unit,
    ): RecordingFailure {
        while (currentCoroutineContext().isActive) {
            if (RecordingRules.shouldStop(clock(), row.stopMs)) return RecordingFailure.NONE
            if (!RecordingRules.hasSpace(target.usableSpace())) {
                android.util.Log.w(TAG, "recording stopped, disk reserve reached id=${row.id}")
                return RecordingFailure.NO_SPACE
            }
            val text = client.newCall(request(manifestUrl, userAgent, headers)).execute().use { response ->
                if (!response.isSuccessful) return RecordingFailure.STREAM_UNAVAILABLE
                response.body.string()
            }
            val manifest = DashManifest.parse(text) ?: return RecordingFailure.STREAM_UNAVAILABLE
            if (manifest.contentProtected) {
                android.util.Log.w(TAG, "recording refused, protected manifest id=${row.id}")
                return RecordingFailure.DRM_PROTECTED
            }

            val session = dashSessions[row.id] ?: run {
                val selection = DashRecordingPlan.selectTracks(manifest)
                    ?: return RecordingFailure.STREAM_UNAVAILABLE
                openDashSession(row, target, selection).also { dashSessions[row.id] = it }
            }

            var wrote = false
            // Whichever track was resolved first sets the poll rate: the tracks of one manifest share
            // a segment duration, and `minimumUpdatePeriod` usually decides it anyway.
            var pace: DashRepresentation? = null
            for (track in session.tracks) {
                // Resolved fresh from this cycle's manifest — a SegmentTimeline lists different
                // segments every time — but always by the id chosen at the start.
                val representation = manifest.representations.firstOrNull { it.id == track.id }
                    ?: run {
                        // The quality we fixed on has gone. Said as a failure rather than quietly
                        // continued at another one, which would change codec or resolution mid-file.
                        android.util.Log.w(TAG, "recording lost its representation id=${row.id} rep=${track.id}")
                        return RecordingFailure.STREAM_UNAVAILABLE
                    }
                if (pace == null) pace = representation
                if (!track.initWritten) {
                    // The initialisation segment carries the codec configuration. Without it first,
                    // the file is a stream of fragments nothing can read — so this is fatal, unlike
                    // a media segment, which is only a gap.
                    val init = representation.initializationUrl
                    if (init != null && !writeDashSegment(row, track, target, manifestUrl, init, userAgent, headers)) {
                        return RecordingFailure.STREAM_UNAVAILABLE
                    }
                    track.initWritten = true
                }
                val plan = DashRecordingPlan.nextSegments(manifest, representation, track.lastNumber, clock())
                if (plan.unschedulable) {
                    android.util.Log.w(TAG, "recording cannot schedule manifest id=${row.id} rep=${track.id}")
                    return RecordingFailure.STREAM_UNAVAILABLE
                }
                for (segment in plan.segments) {
                    if (!currentCoroutineContext().isActive) return RecordingFailure.NONE
                    if (RecordingRules.shouldStop(clock(), row.stopMs)) return RecordingFailure.NONE
                    if (!RecordingRules.hasSpace(target.usableSpace())) return RecordingFailure.NO_SPACE
                    val ok = writeDashSegment(
                        row, track, target, manifestUrl, segment.url, userAgent, headers,
                    )
                    // One segment the provider would not serve is a gap, not a failure — the same
                    // judgement recordHls makes, and for the same reason.
                    if (!ok) {
                        android.util.Log.w(TAG, "segment refused id=${row.id} rep=${track.id} n=${segment.number}")
                    }
                    wrote = true
                }
                track.lastNumber = plan.lastNumber
            }
            report(row, target, onProgress)

            // A static manifest is a finite window — catch-up, usually. It is finished when a whole
            // cycle finds nothing new, which is not the same as one pass: a numbered template is
            // deliberately taken a bounded number of segments at a time.
            if (!manifest.dynamic) {
                if (!wrote) return RecordingFailure.NONE
                continue
            }
            pace?.let { delay(DashRecordingPlan.pollIntervalMs(manifest, it)) }
        }
        return RecordingFailure.NONE
    }

    /**
     * Open somewhere for each chosen Representation to be written.
     *
     * A single Representation carrying everything is written **straight into the recording** — no
     * temp file, no mux, nothing to go wrong, exactly as HLS behaves. Two separate tracks each get a
     * temp file, which is what [finishDashSession] later muxes together.
     *
     * Temp files sit **beside the recording** when it is an ordinary file, so they share its volume
     * and the space checks that already guard it. A recording into a Storage Access Framework
     * document has no sibling directory to use, so those fall back to the app's cache.
     */
    private fun openDashSession(
        row: RecordingEntity,
        target: MediaTarget,
        selection: DashTrackSelection,
    ): DashSession {
        val needsMux = selection.needsMux
        val directory = (target as? MediaTarget.Path)?.file?.parentFile ?: context.cacheDir
        val tracks = selection.tracks.mapIndexed { index, representation ->
            DashTrack(
                id = representation.id,
                kind = representation.kind,
                temp = if (needsMux) File(directory, "$TEMP_PREFIX${row.id}-$index$TEMP_SUFFIX") else null,
            )
        }
        // A reconnect reuses this session; a *new* recording must never inherit a previous one's
        // half-written fragments, so anything left behind under these names is cleared first.
        tracks.forEach { it.temp?.delete() }
        android.util.Log.i(
            TAG,
            "dash recording id=${row.id} tracks=${tracks.joinToString(",") { "${it.kind}:${it.id}" }} mux=$needsMux",
        )
        return DashSession(tracks = tracks, needsMux = needsMux)
    }

    /** One segment or initialisation segment, appended to wherever its track is being written. */
    private fun writeDashSegment(
        row: RecordingEntity,
        track: DashTrack,
        target: MediaTarget,
        manifestUrl: String,
        url: String,
        userAgent: String,
        headers: Map<String, String>,
    ): Boolean {
        // Resolved against the manifest's *final* URL, so relative segment paths follow the redirects
        // rather than the address we asked for.
        val absolute = absoluteUrl(manifestUrl, url) ?: return false
        return runCatching {
            client.newCall(request(absolute, userAgent, headers)).execute().use { response ->
                if (!response.isSuccessful) return@use false
                // Opened per segment rather than held open, exactly as recordHls does: a recording
                // that is killed mid-programme keeps every byte already flushed.
                val out = track.temp?.let { java.io.FileOutputStream(it, true) } ?: target.openOutput(append = true)
                out.use { sink -> response.body.byteStream().use { input -> input.copyTo(sink, BUFFER_BYTES) } }
                true
            }
        }.getOrElse { error ->
            android.util.Log.w(TAG, "segment failed id=${row.id} rep=${track.id}: ${error.message}")
            false
        }
    }

    /**
     * End a DASH recording: put its two halves together and clear up after it.
     *
     * Called from [runRecording]'s `finally`, so it runs however the recording ended — the window
     * closing, the user stopping it, the overrun backstop cancelling it, or a failure. Does nothing
     * at all for a recording that was not DASH, or one written straight into the file.
     *
     * Returns where the finished recording now is, when muxing moved it. A muxed recording is an
     * **MP4**, so it is given an `.mp4` name rather than the `.ts` a live recording normally gets:
     * [RecordingRules.fileName] chooses `.ts` because a transport stream survives being cut off, but
     * the file this produces is not one, and a file manager should not be told otherwise.
     */
    private suspend fun finishDashSession(id: Long, target: MediaTarget): MediaTarget? {
        val session = dashSessions.remove(id) ?: return null
        if (!session.needsMux) return null
        val temps = session.tracks.mapNotNull { it.temp }
        val result = withContext(Dispatchers.IO) { muxInto(id, target, temps) }
        // **Kept when the mux failed.** They are the recording — a few gigabytes of it — and deleting
        // them on the one path where the finished file does not exist would throw away everything the
        // recording captured. `recoverInterruptedDashRecordings` tries them once more on the next
        // pass, and clears them then if it still cannot.
        if (result.succeeded) temps.forEach { it.delete() }
        return result.movedTo
    }

    /**
     * Mux [temps] into the recording, and say where it ended up.
     *
     * An ordinary file is muxed **directly** into its `.mp4` sibling and the empty `.ts` removed — a
     * recording can be several gigabytes, and copying it afterwards would double both the time and
     * the space. A Storage Access Framework document has no sibling to write to, so it is muxed in
     * the cache and copied in; that path keeps the name it was given.
     */
    private fun muxInto(id: Long, target: MediaTarget, temps: List<File>): MuxResult {
        if (target is MediaTarget.Path) {
            val muxed = File(target.file.parentFile, RecordingRules.muxedNameOf(target.file.name))
            if (!DashRemux.mux(temps, muxed)) {
                android.util.Log.w(TAG, "dash mux produced nothing id=$id")
                muxed.delete()
                return MuxResult(succeeded = false, movedTo = null)
            }
            // Only once there is something to replace it with.
            target.delete()
            android.util.Log.i(TAG, "dash recording muxed id=$id bytes=${muxed.length()}")
            return MuxResult(succeeded = true, movedTo = MediaTarget.Path(muxed))
        }
        val scratch = File(context.cacheDir, "$TEMP_PREFIX$id$MUXED_SUFFIX")
        return try {
            if (!DashRemux.mux(temps, scratch)) {
                android.util.Log.w(TAG, "dash mux produced nothing id=$id")
                return MuxResult(succeeded = false, movedTo = null)
            }
            scratch.inputStream().use { input ->
                target.openOutput(append = false).use { out -> input.copyTo(out, BUFFER_BYTES) }
            }
            android.util.Log.i(TAG, "dash recording muxed id=$id bytes=${scratch.length()}")
            MuxResult(succeeded = true, movedTo = null)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "dash mux could not be stored id=$id: ${e.message}")
            MuxResult(succeeded = false, movedTo = null)
        } finally {
            scratch.delete()
        }
    }

    /**
     * Put back together any DASH recording whose two halves were captured but never muxed, because
     * the process died before it could.
     *
     * **This is what makes the temp files a safety net rather than debris.** The mux runs once, at
     * the end — `MediaMuxer` cannot append to an existing MP4, so remuxing every couple of minutes
     * would mean redoing the whole recording each time, sixty times over a two-hour programme. The
     * temp files are the crash-proof part instead: each is a valid fragmented-MP4 stream, flushed a
     * segment at a time, and this turns them into a playable recording on the next run.
     *
     * Runs once per drain, before anything starts, so it can never collide with a live recording.
     *
     * **A recording whose window is still open is left alone** and simply restarts, losing what it
     * captured before the crash. Resuming into the same temp files would need certainty that this run
     * picks the same Representations as the last one, and nothing on disk records what those were.
     *
     * Any other recording the process died in the middle of is written down here too, exactly as one
     * whose connection dropped: what it captured is kept, and published to its server when it has one.
     */
    private suspend fun recoverInterruptedDashRecordings() {
        for (row in recordingDao.running()) {
            if (active.containsKey(row.id) || row.id in suppressed) continue
            if (!RecordingRules.shouldStop(clock(), row.stopMs)) continue
            val target = localTarget(row) ?: continue
            val temps = orphanedDashTemps(row.id, target)
            if (temps.isEmpty()) {
                // Left alone, a device recording claimed to be recording for ever, and a server
                // recording's capture stayed a hidden partial file nobody could open or play.
                val remote = server.target(row.filePath)
                val direct = remote != null && runCatching { server.directStorage(remote) != null }.getOrDefault(false)
                finish(row, maxOf(row.bytes, target.length()), RecordingFailure.NETWORK, row.startedAt ?: clock(), target.stored, direct)
                continue
            }
            android.util.Log.i(TAG, "recovering interrupted dash recording id=${row.id} parts=${temps.size}")
            val result = withContext(Dispatchers.IO) { muxInto(row.id, target, temps) }
            // Cleared either way this time: a second failure on the same bytes will not become a
            // first success, and leaving gigabytes behind forever is its own fault.
            if (result.succeeded || server.target(row.filePath) == null) temps.forEach { it.delete() }
            val finished = result.movedTo ?: target
            val reason = if (server.target(row.filePath) == null) RecordingFailure.NONE else RecordingFailure.NETWORK
            finish(row, finished.length(), reason, row.startedAt ?: clock(), finished.stored)
        }
    }

    /** Temp files left behind for [id], wherever that recording was writing them. */
    private fun orphanedDashTemps(id: Long, target: MediaTarget): List<File> {
        val directory = (target as? MediaTarget.Path)?.file?.parentFile ?: context.cacheDir
        val prefix = "$TEMP_PREFIX$id-"
        return directory
            ?.listFiles { file -> file.isFile && file.name.startsWith(prefix) && file.name.endsWith(TEMP_SUFFIX) }
            ?.sortedBy { it.name }
            .orEmpty()
    }

    /** One request, carrying the channel's own headers and the User-Agent that goes with them. */
    private fun request(url: String, userAgent: String, headers: Map<String, String>): Request {
        val builder = Request.Builder().url(url).header("User-Agent", userAgent)
        headers.forEach { (name, value) -> if (!name.equals("User-Agent", true)) builder.header(name, value) }
        return builder.build()
    }

    /** A segment URI resolved against the playlist it came from; null when it is not a URL at all. */
    private fun absoluteUrl(base: String, uri: String): String? = resolveSegmentUrl(base, uri)

    /** Write the byte count down and tell the pill, at most twice a second. */
    private suspend fun report(row: RecordingEntity, target: MediaTarget, onProgress: (RecordingProgress) -> Unit) =
        report(row, target.length(), row.filePath ?: target.stored, onProgress)

    private suspend fun report(row: RecordingEntity, bytes: Long, path: String, onProgress: (RecordingProgress) -> Unit) {
        val now = clock()
        if (now - lastReportAt < PROGRESS_INTERVAL_MS) return
        lastReportAt = now
        writeProgress(row, bytes, path)
        onProgress(RecordingProgress(row.id, row.title, row.channelName, bytes, row.stopMs))
    }

    private suspend fun writeProgress(row: RecordingEntity, bytes: Long, path: String) = recordingDao.updateProgress(
        id = row.id,
        status = RecordingStatus.RECORDING,
        failure = RecordingFailure.NONE,
        bytes = bytes,
        filePath = path,
        startedAt = row.startedAt ?: clock(),
        endedAt = null,
        timestamp = clock(),
    )

    /** What the row points at: its place on the server, or the first file, whose name can change on the way. */
    private fun pathOf(row: RecordingEntity, output: RecordingOutput): String =
        row.filePath?.takeIf { server.target(it) != null } ?: output.first.stored

    @Volatile
    private var lastReportAt = 0L

    /**
     * Write down how it ended. Uses `updateProgress` and never `upsert`: the table's unique index on
     * `(profileId, channelId, programmeStartMs)` would make a REPLACE delete this row and insert a
     * new one with a different id, orphaning anything still holding the old one.
     */
    private suspend fun finish(
        row: RecordingEntity,
        bytes: Long,
        failure: RecordingFailure,
        startedAt: Long,
        /** Where the file actually is — a muxed DASH recording has moved from `.ts` to `.mp4`. */
        filePath: String? = null,
        direct: Boolean = false,
    ) {
        val remote = server.target(row.filePath)
        var finalBytes = bytes
        var destination = filePath ?: row.filePath
        var (status, reason) = RecordingRules.outcomeOf(bytes, failure)
        var notSent = false
        if (remote != null) {
            destination = row.filePath
            val file = (MediaTarget.of(context, filePath) as? MediaTarget.Path)?.file
            // The same rule as a device recording: an attempt that dropped and reconnected earlier
            // still leaves a recording worth keeping. Publishing refuses a file too small to play.
            val keep = failure != RecordingFailure.NO_SPACE && failure != RecordingFailure.ENCRYPTED &&
                failure != RecordingFailure.DRM_PROTECTED
            if (keep && file != null) {
                for (attempt in 0..2) {
                    try {
                        if (direct) {
                            val result = server.publishDirect(remote)
                            destination = result.first
                            finalBytes = result.second
                            status = RecordingStatus.COMPLETED
                            reason = RecordingFailure.NONE
                        } else if (status == RecordingStatus.COMPLETED) {
                            destination = server.publishRecording(remote, file)
                        }
                        break
                    } catch (e: java.io.IOException) {
                        android.util.Log.w(TAG, "publish to server failed id=${row.id} attempt=$attempt: " +
                            if (e is DownloadServer.Failure) "${e.reason} ${e.status}" else e.javaClass.simpleName)
                        if (e is DownloadServer.Failure && e.reason == DownloadReason.NO_SPACE) {
                            reason = RecordingFailure.NO_SPACE
                            break
                        }
                        notSent = status == RecordingStatus.COMPLETED
                        if (attempt < 2) delay(1000L shl attempt)
                    }
                }
            }
            if (destination == row.filePath) {
                status = RecordingStatus.FAILED
                // A recording that is all here and could not be sent is the server's fault, whatever the
                // channel did before.
                if (reason != RecordingFailure.NO_SPACE) {
                    reason = if (notSent) RecordingFailure.SERVER_UNAVAILABLE
                        else failure.takeUnless { it == RecordingFailure.NONE } ?: RecordingFailure.NETWORK
                }
            }
        }
        recordingDao.updateProgress(
            id = row.id,
            status = status,
            failure = reason,
            bytes = finalBytes,
            filePath = destination,
            startedAt = row.startedAt ?: startedAt,
            endedAt = clock(),
            timestamp = clock(),
        )
        if (remote != null && status == RecordingStatus.COMPLETED) MediaTarget.of(context, filePath)?.delete()
        val local = MediaTarget.of(context, filePath) ?: return
        val others = RecordingParts(context, local).others()
        // Gone with its profile or deleted meanwhile: nothing more is listed.
        if (others.isEmpty() || recordingDao.getById(row.id) == null) return
        others.forEachIndexed { index, part -> finishPart(row, remote, part, index + 2, startedAt) }
    }

    /**
     * A recording's second or later file becomes an entry of its own beside the first, `Title (2)`, so it
     * can be played, exported and deleted like any other. It is a millisecond later than the one before:
     * the list keeps them together, and the table allows one entry per channel and start.
     */
    private suspend fun finishPart(
        row: RecordingEntity, remote: tv.own.owntv.core.download.ServerDownloadTarget?, part: MediaTarget, number: Int, startedAt: Long,
    ) {
        if (part.length() < RecordingRules.MIN_PLAYABLE_BYTES) {
            part.delete()
            return
        }
        var file = part
        var stored = part.stored
        if (remote != null && part is MediaTarget.Path) {
            val extension = part.file.extension
            val own = remote.copy(id = java.util.UUID.randomUUID(), fileName = RecordingRules.partName(remote.fileName, number, extension))
            val staged = File(part.file.parentFile, own.id.toString() + "." + extension)
            if (part.file.renameTo(staged)) {
                file = MediaTarget.Path(staged)
                stored = server.store(own)
            }
        }
        // Written down as failed until it is where it belongs: [finish] says otherwise in a moment.
        val entry = recordingDao.forFile(stored) ?: row.copy(
            id = 0,
            title = "${row.title} ($number)",
            programmeStartMs = row.programmeStartMs + number - 1,
            startMs = row.startMs + number - 1,
            status = RecordingStatus.FAILED,
            failure = RecordingFailure.SERVER_UNAVAILABLE,
            filePath = stored,
            startedAt = startedAt,
            endedAt = clock(),
            ruleId = null,
        ).let { it.copy(id = recordingDao.upsert(it)) }
        android.util.Log.i(TAG, "recording id=${row.id} file $number becomes id=${entry.id}")
        finish(entry, file.length(), RecordingFailure.NONE, startedAt, file.stored)
    }

    /**
     * A recording that may not (go on to) use a connection. One that already has something in its file, cut
     * off earlier and now not allowed to continue, is finished with what it has.
     */
    private suspend fun refuse(row: RecordingEntity, failure: RecordingFailure) {
        val target = localTarget(row)
        val begun = row.status == RecordingStatus.RECORDING && target != null && withContext(Dispatchers.IO) {
            row.bytes > 0 || target.length() > 0 || orphanedDashTemps(row.id, target).isNotEmpty()
        }
        if (!begun) return markMissed(row, failure)
        withContext(Dispatchers.IO) { conclude(row, requireNotNull(target), failure, row.startedAt ?: clock()) }
    }

    /** Nothing was written and nothing will be: the programme is gone and the row says why. */
    private suspend fun markMissed(row: RecordingEntity, failure: RecordingFailure) {
        android.util.Log.i(TAG, "recording missed id=${row.id} reason=$failure")
        recordingDao.updateProgress(
            id = row.id,
            status = RecordingStatus.MISSED,
            failure = failure,
            bytes = 0,
            filePath = null,
            startedAt = null,
            endedAt = clock(),
            timestamp = clock(),
        )
    }

    private data class Link(val url: String, val userAgent: String, val headers: Map<String, String>)

    /**
     * Where and how this attempt should ask, resolved **fresh every time**: a Stalker portal mints a
     * single-use link that dies long before a two-hour recording does. The headers and the User-Agent are
     * the ones playback would send, the learned one included, so a channel that plays also records.
     *
     * [channel] is null when it has left the playlist; the link stored with the recording is then tried.
     * An archive recording always uses its stored link: that one names the programme, not the channel.
     */
    private suspend fun resolveTarget(
        row: RecordingEntity, channel: tv.own.owntv.core.database.entity.ChannelEntity?,
    ): Link {
        val source = sourceDao.getById(row.sourceId)
        val headers = StreamHeaders.decode(
            SourceOverrides.headersWithReferer(if (channel != null) channel.httpHeaders else row.httpHeaders, source),
        )
        val stated = StreamHeaders.userAgentOf(headers) ?: source?.userAgent?.takeIf { it.isNotBlank() }
        val link = channel?.streamUrl?.takeIf { it.isNotBlank() && !RecordingSchedule.isCatchUp(row) } ?: row.streamUrl
        if (source != null && streamUrlResolver.needsResolve(source)) {
            return Link(streamUrlResolver.resolve(source, link, vod = false), stated ?: StalkerClient.DEFAULT_MAG_USER_AGENT, headers)
        }
        return Link(link, stated ?: LearnedUserAgent.forUrl(link) ?: HttpClient.DEFAULT_USER_AGENT, headers)
    }

    /**
     * Somewhere to write, **and room to write into it**. The second half is this engine's own and not
     * a download's: a recording has no content length to check against up front, so the only moment
     * it can refuse for want of space is before it starts and then again as it goes.
     */
    private fun canRecordInto(target: MediaTarget): Boolean =
        target.ensureWritable() && RecordingRules.hasSpace(target.usableSpace())

    /** One recording's memory across connections; see [captures]. */
    private class Capture(val output: RecordingOutput, @Volatile var stopMs: Long) {
        val hls = HlsPosition()
        val ts = TsJoin()
        var pair: HlsPair? = null

        /** Whether it is written straight onto a share. Settled by the first connection. */
        var direct: Boolean? = null
            private set

        val bytes: Long get() = pair?.bytes ?: output.totalBytes

        /** A reconnect must never leave one half on the share and the other here. */
        fun writesDirectly(now: Boolean) {
            if (direct != null && direct != now) throw java.io.IOException("the recording is already kept elsewhere")
            direct = now
        }
    }

    /** The request a recording is waiting on, so that a stop can end it. */
    private class CallGuard {
        @Volatile private var current: okhttp3.Call? = null
        @Volatile private var cancelled = false

        fun started(call: okhttp3.Call) {
            current = call
            if (cancelled) call.cancel() // made between the stop and this moment
        }

        fun cancel() {
            cancelled = true
            current?.cancel()
        }
    }

    /**
     * One DASH recording's fixed choice of Representations, and where each is being written.
     *
     * Lives for the whole recording rather than one attempt — see [dashSessions].
     */
    private class DashSession(
        val tracks: List<DashTrack>,
        /** True when the two halves still have to be put back together. */
        val needsMux: Boolean,
    )

    /** Whether the mux produced a playable file, and where it left it. */
    private class MuxResult(val succeeded: Boolean, val movedTo: MediaTarget?)

    /** One Representation being recorded, and how far through it we are. */
    private class DashTrack(
        /** The Representation id fixed on at the start, re-resolved against each new manifest. */
        val id: String,
        val kind: DashTrackKind,
        /** Its temp file, or null when this track is written straight into the recording. */
        val temp: File?,
        /** The last segment number written. −1 until the first cycle has run. */
        var lastNumber: Long = -1L,
        /** Whether the initialisation segment has been written, which it must be before any other. */
        var initWritten: Boolean = false,
    )

    private companion object {
        const val TAG = "RecordingEngine"
        const val BUFFER_BYTES = 128 * 1024
        const val PROGRESS_INTERVAL_MS = 500L

        /** Temp files for a DASH recording's separate tracks, named so a reconnect finds them again. */
        const val TEMP_PREFIX = "owntv-dash-"
        const val TEMP_SUFFIX = ".part"

        /** What a muxed DASH recording is, as opposed to the `.ts` a live recording normally gets. */
        const val MUXED_SUFFIX = ".mp4"

        /** Enough of the body to see whether the first line is `#EXTM3U`. */
        const val PLAYLIST_PEEK_BYTES = 1024L

        /** How often the drain loop looks for newly due rows and overrunning ones. */
        const val POLL_MS = 2_000L
    }
}
