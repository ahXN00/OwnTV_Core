package tv.own.owntv.player

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.entity.playStreamUrl
import tv.own.owntv.core.database.entity.resolveStreamUrl
import tv.own.owntv.core.epg.displayLogoUrl
import tv.own.owntv.core.player.EnginePreference
import tv.own.owntv.core.player.ForceMpvStore
import tv.own.owntv.core.player.enginePinKey
import tv.own.owntv.core.settings.LiveBuffer
import tv.own.owntv.core.settings.LiveLatency
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.settings.SourceOverrides
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.network.StreamHeaders
import tv.own.owntv.core.stalker.ReconnectUrlProvider
import tv.own.owntv.core.stalker.StalkerClient
import tv.own.owntv.core.stalker.StreamUrlResolver
import tv.own.owntv.core.timeshift.TimeshiftDownloader
import tv.own.owntv.core.timeshift.TimeshiftManager
import tv.own.owntv.core.timeshift.TimeshiftServer
import tv.own.owntv.core.timeshift.TimeshiftSession

/**
 * One live channel from "tune" to "playing" or "gave up", for both apps.
 *
 * This is the orchestration the television's `LiveViewModel` and the phone's `LiveTuner` each carried
 * in their own ~600 lines, and which had drifted apart: engine routing ([LiveRouting]), the fallback
 * [LiveLadder] and its "Give up after" alarm, the ExoPlayer ⇄ mpv handover with its decoder-release
 * wait, the Prefer-HLS `.ts` rung, HLS-redirect learning, the Stalker reconnect link and the
 * per-playlist overrides. Each app now keeps only presentation — which channel is on screen, the HUD,
 * history, casting.
 *
 * **Every tune is one job, and a newer one cancels it** ([launch]). Two quick picks can no longer
 * finish in the wrong order, and a catch-up started while a live tune is still resolving is not then
 * overtaken by it.
 *
 * Everything is main-thread: [scope] must be a Main-dispatched scope, as the engines require.
 */
class LiveTuneController(
    private val scope: CoroutineScope,
    private val engines: LiveEngines,
    private val host: Host,
) {

    /** What the controller needs from outside the engines. [CoreHost] is the one both apps use. */
    interface Host {
        suspend fun sourceOf(sourceId: Long): SourceEntity?
        /** A Stalker playlist stores a portal command, minted into a URL per play. */
        fun needsResolve(source: SourceEntity?): Boolean
        suspend fun resolve(source: SourceEntity, cmd: String): String?
        /** true = pinned to mpv, false = pinned to ExoPlayer, null = follow the setting. */
        suspend fun enginePin(channel: ChannelEntity): Boolean?
        suspend fun pin(channel: ChannelEntity, onMpv: Boolean)
        suspend fun globalPreference(): EnginePreference
        /** Settings → "Give up on a channel after", in seconds; 0 is Never. */
        suspend fun globalBudgetSecs(): Int
        fun meta(channel: ChannelEntity): MediaMeta
        /** Mirror a ladder decision into the user-visible playback error log. */
        fun recordLadderEvent(onExo: Boolean, reason: PlayerFailureReason, detail: String)
        fun nowMs(): Long = android.os.SystemClock.elapsedRealtime()
        /** An engine has just taken the stream (the phone publishes its media session here). */
        fun onEngineStarted() {}
        /** A handover is re-opening the channel at its live edge, so any rewind is over. */
        fun onBackToLiveEdge() {}
        /** The saved-copy buffers; null where there are none (tests). */
        val timeshift: TimeshiftManager? get() = null
        /** Settings → the window in minutes while local timeshift is on; null while it is off. */
        suspend fun timeshiftWindowMinutes(): Int? = null
        /** Settings → what coming back to a kept copy does ("Continue where you left off?"). */
        suspend fun timeshiftResumeMode(): SettingsRepository.ResumeMode = SettingsRepository.ResumeMode.ASK
        /** Settings → Maximum video quality, for the variant a buffer saves; null for none. */
        suspend fun maxVideoHeight(): Int? = null
        /** A download is using the only stream [sourceId] allows, so the preview pane must not take it. */
        fun downloadHoldsOnlyStream(sourceId: Long): Boolean = false
        fun recordingBlocksPreview(channel: ChannelEntity): Boolean = false
    }

    /**
     * The channel on screen is playing from its saved copy ([session]: how far back it reaches, its
     * gaps; [timeshiftWatchingWallMs]: what is on screen). [resumeAtWallMs] is set when the user came back
     * to a channel they had left: where they were, for "Resume from buffer / Go live".
     */
    class LocalTimeshift(
        val session: TimeshiftSession,
        val resumeAtWallMs: Long?,
    )

    private val _liveOnExo = MutableStateFlow(false)

    /**
     * Whether live is on ExoPlayer right now — false is mpv. The *actual* engine rather than the pin:
     * an automatic handover leaves a channel on mpv while still unpinned.
     */
    val liveOnExo: StateFlow<Boolean> = _liveOnExo.asStateFlow()

    private val _previewBlocked = MutableStateFlow(false)

    /** True while the preview pane is held back because its panel allows one stream and mpv — or a
     *  download — has it. */
    val previewBlockedSingleSession: StateFlow<Boolean> = _previewBlocked.asStateFlow()

    private val recall = ChannelRecall()

    private var ts: TimeshiftSession? = null
    /** The piece the engine's stream starts at; null is the live edge. */
    private var tsFromIndex: Long? = null
    private var tsRequest: LiveRequest? = null
    private var tsWindowSec = 0
    private val _localTimeshift = MutableStateFlow<LocalTimeshift?>(null)

    /** Non-null while the channel plays from its saved copy (see [LocalTimeshift]). */
    val localTimeshift: StateFlow<LocalTimeshift?> = _localTimeshift.asStateFlow()

    init {
        host.timeshift?.let { manager ->
            scope.launch {
                manager.gaveUp.collect { (token, why) -> if (ts?.token == token) onTimeshiftLost(why) }
            }
        }
    }

    /** The channel watched before the one on screen — the "previous channel" key's target. The app
     *  still vets it (profile, playlists, adult filter) before tuning it. */
    val previousChannel: StateFlow<ChannelEntity?> = recall.previous

    /** A channel the user is watching that did not go through [start] — the phone's cast hand-off, where
     *  the receiver plays it. Without this, casting would leave "previous channel" pointing at the past. */
    fun noteWatched(channel: ChannelEntity) = recall.onWatched(channel)

    /** The channel this controller is tuning or playing full-screen; null when it is not driving one. */
    private var current: ChannelEntity? = null

    private val ladder = LiveLadder()

    init {
        // A slideshow on ExoPlayer goes to mpv while this tune still has an mpv rung; with none ("ExoPlayer
        // only", or mpv already tried) the moving picture is kept rather than replaced by an error.
        engines.setSlideshowHandOff {
            current?.let { !ladder.owns(it.streamUrl) || ladder.hasUntried(onMpv = true) } ?: true
        }
    }

    private var armedBudgetMs: Long = LiveLadder.NO_BUDGET

    /**
     * The channel whose ExoPlayer rung is the explicit `.ts` one. Keyed by channel, not a bare flag: the
     * preview tunes through [exoUrlFor] too, so a flag left set by one channel's TS rung would send every
     * other channel's preview to `.ts` until the next tune.
     */
    private var forceTsFor: String? = null

    /** The Stalker command whose minted URL ExoPlayer holds, so a re-focus or a promote can tell "same
     *  channel" without minting again — the engine's own URL is the minted link, not the command. */
    private var exoStalkerCmd: String? = null

    /** The channel whose stream this controller last gave ExoPlayer. A promotion needs it as well as the
     *  URL: two playlist entries can share a URL and differ in headers, User-Agent and saved zoom. */
    private var exoChannel: ChannelEntity? = null

    /** Whether ExoPlayer holds [channel]'s stream in a state worth promoting (not failed). */
    private fun exoHolds(channel: ChannelEntity): Boolean = exoChannel?.id == channel.id && !engines.exoFailed

    private fun exoPlay(channel: ChannelEntity, url: String, muted: Boolean, request: LiveRequest) {
        exoChannel = channel
        engines.exoPlay(url, muted, request)
    }

    /** The tune no engine has the stream of yet; the engines take Play and Pause for it (see [WaitingTune]). */
    private var waiting: WaitingTune? = null

    /** A channel is being opened and no engine has its stream yet: an app asking "is anything playing"
     *  finds both engines idle then, although Play and Pause already count. */
    val opening: Boolean get() = waiting != null

    private val _waitingForEngine = MutableStateFlow(false)

    /** [opening] as it changes, for a player's waiting ring: neither engine says "loading" yet. */
    val waitingForEngine: StateFlow<Boolean> = _waitingForEngine.asStateFlow()

    private fun setWaiting(tune: WaitingTune?) {
        waiting = tune
        _waitingForEngine.value = tune != null
        engines.setWaitingTune(tune)
    }

    /** An engine gets the stream now, or none will. Returns whether the user paused the tune meanwhile. */
    private fun endWaiting(): Boolean {
        val paused = waiting?.paused == true
        if (waiting != null) setWaiting(null)
        return paused
    }

    /** The user has paused the channel being opened, or else the one on screen. */
    private fun pausedByUser(): Boolean = waiting?.paused ?: engines.pausedByUser(_liveOnExo.value)

    /** Unmute the stream ExoPlayer already holds (the preview being opened full screen). */
    private fun promoteExo() {
        engines.exoSetMuted(false)
        if (endWaiting()) engines.exoPause()
    }

    /** When this controller last stopped ExoPlayer, for [awaitExoRelease]. */
    private var exoStoppedAtMs: Long? = null

    /**
     * Which tune is in charge. Bumped by everything that ends one — a new tune, the engine button, leaving
     * full screen, a stop, the app being hidden — and compared after every wait, so a step resuming after
     * its tune was replaced does nothing. Comparing the channel was not enough: the engine button and the
     * app's return keep the channel and replace the tune.
     */
    private var tuneToken = 0

    /** The app is hidden (television only, see [onHidden]): nothing may open an engine until [onVisible]. */
    private var hidden = false

    /** The full-screen channel to tune again when the app is visible again. */
    private var retuneOnVisible: ChannelEntity? = null

    /** This tune has already offered a channel mpv lost after playing to ExoPlayer (see [watchMpv]). */
    private var mpvHandedBack = false

    /** ExoPlayer has shown this tune's channel. */
    private var exoOpened = false

    /** This tune has already offered a channel ExoPlayer lost after playing to mpv (see [advance]). */
    private var exoHandedOn = false

    private var tuneJob: Job? = null
    private var previewJob: Job? = null
    private var exoResolveJob: Job? = null
    private var exoWatchJob: Job? = null
    private var mpvOutcomeJob: Job? = null
    private var mpvHandoffJob: Job? = null
    private var exoHandoffJob: Job? = null
    private var deadlineJob: Job? = null

    // --- Entry points -----------------------------------------------------------------------------

    /**
     * Run [block] as the one tune in flight, cancelling whichever was running. Every playback-changing
     * entry point of an app goes through here — a tune, a catch-up, a retune at the live edge — so the
     * last thing asked for is the thing that happens.
     *
     * The tune being replaced loses its watchers and its "Give up after" alarm here, at once, not when
     * [block] gets to [start]: in between (the playlist lookup, a zap's delay) they could still climb its
     * ladder or give up on the channel the user is leaving. A [block] that then refuses the new channel
     * leaves the old one playing, without a ladder.
     */
    fun launch(block: suspend LiveTuneController.() -> Unit): Job = launchTune { block() }

    /** [launch], with the [tuneToken] it took passed to [block]. */
    private fun launchTune(startPaused: Boolean = false, block: suspend LiveTuneController.(token: Int) -> Unit): Job {
        tuneJob?.cancel()
        cancelLadderJobs()
        val token = ++tuneToken
        val mine = WaitingTune(startPaused)
        setWaiting(mine)
        val job = scope.launch { block(token) }.also { tuneJob = it }
        // Refused, cancelled or failed without an engine started, and no detached step left that would:
        // nothing is waiting any more.
        job.invokeOnCompletion {
            val stillOpening = listOf(exoResolveJob, mpvHandoffJob, exoHandoffJob).any { it?.isActive == true }
            if (waiting === mine && !stillOpening) endWaiting()
        }
        return job
    }

    /** Tune [channel] full-screen, as the one tune in flight. */
    fun tune(channel: ChannelEntity): Job = launch { start(channel, host.sourceOf(channel.sourceId)) }

    /**
     * Retry on the error screen of a live channel: a whole new tune, with its alarm, its watcher and the
     * other engine — an engine's own retry has none of those, so a server that accepts the connection and
     * sends nothing left a spinner for minutes. A saved copy opens again at the instant it had reached.
     *
     * False when this controller drives no channel (a film, a catch-up): the engine's own retry it is.
     */
    fun retry(): Boolean {
        val channel = current ?: return false
        // The failure on screen is the full-screen tune's, not the preview's: ExoPlayer gets its turn again.
        previewedChannelId = null
        engineLog("retry '${channel.name}'")
        launch { begin(channel, host.sourceOf(channel.sourceId), resolved = null, retry = true) }
        return true
    }

    /**
     * Route [channel], arm its ladder and start the first engine. Called from inside [launch].
     *
     * [resolved] is a URL already minted for a Stalker channel by this tune (the phone mints one before
     * offering the channel to a cast receiver): minting ends the portal's previous session, so the first
     * rung reuses it and only later rungs mint again.
     */
    suspend fun start(channel: ChannelEntity, source: SourceEntity?, resolved: String? = null) =
        begin(channel, source, resolved, retry = false)

    /** [start]; [retry] says the same channel is opened again after an error (see the function of that name). */
    private suspend fun begin(channel: ChannelEntity, source: SourceEntity?, resolved: String?, retry: Boolean) {
        previewJob?.cancel()
        cancelLadderJobs()
        val token = ++tuneToken
        current = channel
        if (hidden) {
            // A tune asked for behind the launcher (a delayed zap landing): it would play there. The
            // return tunes it.
            retuneOnVisible = channel
            endWaiting()
            engineLog("tune '${channel.name}' while the app is hidden — it opens on return")
            return
        }
        // The block that led here may have stopped everything first, which ended the wait.
        if (waiting == null) setWaiting(WaitingTune())
        recall.onWatched(channel)
        _previewBlocked.value = false
        // What earlier runs learned about the panels decides the route; a tune at launch waits for it.
        LiveStreamQuirks.awaitPersisted()
        val setting = source?.liveEnginePreference
            ?.let { name -> EnginePreference.entries.firstOrNull { it.name == name } }
            ?: host.globalPreference()
        val route = LiveRouting.decide(
            setting = setting,
            pin = host.enginePin(channel),
            drmProtected = channel.drmConfig != null,
            panelRefusesSegments = panelRefusesSegments(channel, source),
            untrustedCertificate = panelCertificateUntrusted(channel, source),
            onlyMpvOpens = LiveRouting.onlyMpvOpens(channel.streamUrl),
        )
        engineLog("tune '${channel.name}' -> ${route.why} [${route.preference.name}]")
        // "Give up after" counts from here: the wait for a saved copy's first data is part of the tune.
        var startedAtMs = host.nowMs()
        if (openTimeshift(channel, source, resolved, retry) == TimeshiftStart.FAILED) {
            startedAtMs = budgetStartAfterFailedCopy(startedAtMs, host.nowMs(), budgetMsFor(source))
        }
        arm(channel, source, route.preference, token, startedAtMs)
        when {
            route.onMpv -> startOnMpv(channel, source, route.why, token, resolved = resolved)
            // The preview already found that ExoPlayer can't open this channel. Promoting it put the
            // preview's error on screen for ~1 s while the ladder moved on to mpv: go there directly.
            // Only when the ladder has somewhere to go — with ExoPlayer the only rung, giving up at once
            // would put the error on mpv's surface; ExoPlayer opens it again instead.
            previewedChannelId == channel.id && engines.exoFailed &&
                (ladder.hasUntried(onMpv = true) || ladder.hasUntried(onMpv = false)) -> {
                engineLog("'${channel.name}' — its ExoPlayer preview had already failed; trying the next engine")
                advance(channel, source, HandOver("the ExoPlayer preview had already failed"), token, aboutFormat = false)
            }
            else -> startOnExo(channel, source, token, resolved)
        }
    }

    /** The channel the preview pane last asked ExoPlayer for (see [expectPromotion]). */
    private var previewedChannelId: Long? = null

    /** The pane's last [preview] and its mute, to open it again directly when its saved copy is lost. */
    private var lastPreview: Pair<ChannelEntity, Boolean>? = null

    /**
     * The user is opening [channel] full screen. When ExoPlayer is already previewing it, say so at once,
     * before the full-screen player is first drawn: it then shows ExoPlayer's surface from the start
     * instead of building mpv's and swapping it out when [start] gets there. Measured on a 4K channel:
     * ~4 s of black on opening, with the engine pill reading "MPV" meanwhile. [start] still decides the
     * engine, and turns this off again if that is mpv.
     */
    fun expectPromotion(channel: ChannelEntity) {
        if (previewedChannelId == channel.id && engines.exoUrl != null && !engines.exoFailed) _liveOnExo.value = true
    }

    /**
     * The HUD's engine button: flip the channel on screen between the two engines and pin the choice.
     *
     * For THIS tune the ladder is armed "only" on the engine the user just named — bouncing them off it
     * seconds later makes the control look broken. The next tune of the channel reads the pin and gets
     * the full ladder back. The app refuses first while a catch-up or a rewind is on screen.
     */
    fun toggleEngine() {
        val channel = current ?: return
        // A protected channel has only one engine that can obtain its key.
        if (channel.drmConfig != null) return
        val goToMpv = _liveOnExo.value
        // On a saved copy the other engine continues at the moment on screen, not at the live edge.
        ts?.let { session ->
            if (behindLive()) timeshiftWatchingWallMs()?.let { tsFromIndex = session.pieceAt(it) }
        }
        engineLog("engine toggle '${channel.name}' -> ${if (goToMpv) "mpv" else "exoplayer"}")
        // [launchTune] cancels an automatic hand-over still inside its release wait, which would otherwise
        // start its engine after this one starts the other: two engines on one channel.
        launchTune { token ->
            host.pin(channel, goToMpv)
            val source = host.sourceOf(channel.sourceId)
            arm(channel, source, EnginePreference.onlyOn(goToMpv), token)
            if (goToMpv) startOnMpv(channel, source, "user chose compatibility mode", token)
            else switchToExo(channel, source, token)
        }
    }

    /**
     * The television's preview pane: play [channel] on ExoPlayer, muted or not, with no ladder.
     *
     * Never while a channel is full screen, on either engine — a late preview would re-mute the
     * full-screen stream, or (on mpv) park its saved copy, open ExoPlayer beside it and take its Stalker
     * reconnect link. On a one-session panel a preview while mpv plays would lock the user's own stream
     * out, so the pane stays silent and [previewBlockedSingleSession] says why.
     */
    fun preview(channel: ChannelEntity, muted: Boolean) {
        if (current != null) return
        lastPreview = channel to muted
        if (_liveOnExo.value) {
            // An [expectPromotion] no tune followed (an external player, a refused channel): the pane is
            // still the pane, and must not stay frozen on the last channel.
            _liveOnExo.value = false
        }
        previewedChannelId = channel.id
        if (host.recordingBlocksPreview(channel)) {
            parkTimeshift()
            stopExo()
            _previewBlocked.value = true
            return
        }
        ts?.let { session ->
            // The pane already shows this channel from its saved copy (Back from full screen): it keeps
            // saving, because the user has not left the channel.
            if (session.channelKey == timeshiftKey(channel) && TimeshiftServer.isLocal(engines.exoUrl) && !engines.exoFailed) {
                previewJob?.cancel()
                engines.exoSetMuted(muted)
                return
            }
            // Browsing to another channel is leaving this one.
            parkTimeshift()
        }
        previewJob?.cancel()
        previewJob = scope.launch {
            LiveStreamQuirks.awaitPersisted()
            val source = host.sourceOf(channel.sourceId)
            if (host.needsResolve(source)) {
                if (exoStalkerCmd == channel.streamUrl && exoHolds(channel)) {
                    engines.exoSetMuted(muted)
                    return@launch
                }
                // Before minting, not after: a new link ends the portal's current session, which may be
                // the stream mpv or a download is playing.
                if (blockedBeforeMint(channel, source)) return@launch
                val url = host.resolve(source!!, channel.streamUrl) ?: return@launch
                if (_liveOnExo.value || current != null) return@launch // went full screen while resolving
                if (blockedBySingleSession(url, channel)) return@launch
                exoStalkerCmd = channel.streamUrl
                setReconnect(channel, source)
                exoPlay(channel, url, muted, request(channel, source))
                return@launch
            }
            val url = exoUrlFor(channel, source)
            if (blockedBySingleSession(url, channel)) return@launch
            if (engines.exoUrl == url && exoHolds(channel)) {
                engines.exoSetMuted(muted) // already previewing it (a re-focus) — just re-apply the mute
                return@launch
            }
            exoStalkerCmd = null
            setReconnect(null, null)
            exoPlay(channel, url, muted, request(channel, source))
        }
    }

    /**
     * Tune [channel] into a Multiview tile's own [engine] — same URL, headers, overrides and Stalker
     * minting as a full-screen tune, so the grid can never drift from it. No ladder: a tile that fails
     * shows its failure. [muted] is asked when the stream starts: the sound can move to another tile
     * while a Stalker link is being minted.
     */
    suspend fun playTile(engine: LivePreviewEngine, channel: ChannelEntity, muted: () -> Boolean) {
        LiveStreamQuirks.awaitPersisted()
        val source = host.sourceOf(channel.sourceId)
        val url = if (host.needsResolve(source)) {
            host.resolve(source!!, channel.streamUrl) ?: run {
                engine.abandon("'${channel.name}': the portal gave no link for it")
                return
            }
        } else {
            exoUrlFor(channel, source)
        }
        // A tile that loses its stream needs a new link as much as a full-screen channel does.
        engine.reconnectUrlProvider = newLinks(channel, source)
        engine.play(url, muted(), request(channel, source))
    }

    /**
     * Stop driving the channel but leave the stream playing — leaving full-screen for the Live screen,
     * where the pane re-takes ExoPlayer as a preview. Watchers and the alarm stand down: a preview has
     * no ladder.
     */
    fun detach() {
        tuneJob?.cancel()
        cancelLadderJobs()
        tuneToken++
        endWaiting()
        current = null
        _liveOnExo.value = false
        exoChannel?.sourceId?.let(::yieldPreview)
    }

    /** Only the pane gives way. A promoted stream waits for the viewer to decide. */
    fun yieldPreview(sourceId: Long) {
        if (current != null || _liveOnExo.value) return
        val pending = lastPreview?.first?.takeIf { it.sourceId == sourceId }?.let(host::recordingBlocksPreview) == true
        if (pending) previewJob?.cancel()
        if (exoChannel?.takeIf { it.sourceId == sourceId }?.let(host::recordingBlocksPreview) == true) {
            parkTimeshift()
            if (pending) stopExo() else stopExoEngine()
        }
        if (pending) _previewBlocked.value = true
    }

    /** Stop ExoPlayer (the preview, or a detached stream) without touching mpv. */
    fun stopExo() {
        previewJob?.cancel()
        exoResolveJob?.cancel()
        exoWatchJob?.cancel()
        exoStalkerCmd = null
        setReconnect(null, null)
        stopExoEngine()
    }

    /** Cancel the tune in flight, from outside [launch]. */
    fun cancelTune() {
        tuneJob?.cancel()
    }

    /**
     * Give playback to mpv for something that is not the live stream — a catch-up programme, a rewind
     * into the archive, a film. ExoPlayer lets go of its connection and decoder first, or the live
     * stream plays on underneath with a second sound. The whole ladder goes too: an alarm left armed
     * would stop a replay that plays perfectly well.
     *
     * Does not cancel the tune in flight, because a catch-up calls this from inside its own [launch] —
     * which is what cancels a live tune still resolving, so it cannot start over the archive. A caller
     * outside [launch] uses [cancelTune] first.
     */
    fun releaseForArchive() {
        parkTimeshift()
        cancelLadderJobs()
        tuneToken++
        // Inside its own [launch] a catch-up is about to give the player its archive, which takes a Pause
        // pressed while the address was fetched from the waiting tune; the end of that job ends the wait.
        if (tuneJob?.isActive != true) endWaiting()
        current = null
        _liveOnExo.value = false
        stopExo()
    }

    /** Stop before a remote player opens the same account. Both release waits are bounded. */
    suspend fun stopForHandoff() {
        cancelTune()
        releaseForArchive()
        host.timeshift?.watching(null)
        engines.mpvStopAndAwaitRelease()
        awaitExoRelease()
    }

    /** Stop everything: both engines, every watcher. */
    fun stop() {
        cancelTune()
        releaseForArchive()
        engines.mpvStop()
        host.timeshift?.watching(null)
    }

    /**
     * Television: the app is hidden (Home, the screensaver, the set switched off) and [PlaybackEngines] is
     * freeing every engine. The tune in flight and every ladder job stand down — left running, a watcher
     * that saw its engine stop would climb to the next rung and start it behind the launcher. A full-screen
     * channel stays [current] and its saved copy is parked, so [onVisible] opens it again (and offers
     * Resume). Returns whether there is such a channel: its engine then needs no restore of its own.
     */
    fun onHidden(): Boolean {
        if (!hidden) {
            hidden = true
            tuneJob?.cancel()
            previewJob?.cancel()
            cancelLadderJobs()
            tuneToken++
            endWaiting()
            retuneOnVisible = current
            current?.let { channel ->
                parkTimeshift()
                engineLog("app hidden — '${channel.name}' stopped, it opens again on return")
            }
        }
        return retuneOnVisible != null
    }

    /**
     * Television: visible again, after the relock check — a channel it sealed was stopped, which cleared
     * [current], so it does not come back. Tunes the full-screen channel [onHidden] left, at its live edge
     * or its saved copy.
     */
    fun onVisible() {
        if (!hidden) return
        hidden = false
        val channel = retuneOnVisible ?: return
        retuneOnVisible = null
        if (current?.id != channel.id) return
        host.onBackToLiveEdge()
        tune(channel)
    }

    /** Television: forget what [onVisible] would bring back — see [PlaybackEngines.discardBackgroundRestore].
     *  That caller sends no [onVisible] (the app never left the screen), so the hidden state ends here too. */
    fun discardBackgroundRestore() {
        hidden = false
        retuneOnVisible = null
    }

    // --- Behind live ---------------------------------------------------------------------------

    /**
     * How far the full-screen channel is behind live, in whole seconds (as ms), or null while it plays at
     * its normal delay or nobody can tell. Asked once a second and only while collected, so a player
     * collects it with its controls on screen and pays nothing otherwise. A channel playing from its saved copy
     * has the rewind counter for this ([localRewind]) and says nothing here.
     */
    val behindLiveMs: Flow<Long?> = flow {
        while (true) {
            emit(behindLiveNow())
            delay(BEHIND_LIVE_POLL_MS)
        }
    }.distinctUntilChanged()

    private fun behindLiveNow(): Long? {
        if (current == null || hidden || waiting != null || ts != null) return null
        return engines.behindLiveMs(_liveOnExo.value)?.let { it / 1000 * 1000 }
    }

    /** "Go to live" for the full-screen channel: its saved copy or its engine jumps to the live edge. The
     *  tune, its ladder and its watchers stay as they are. */
    fun goToLive() {
        val channel = current ?: return
        if (hidden || waiting != null) return
        engineLog("go to live '${channel.name}'")
        if (ts != null) seekTimeshift(null) else engines.goToLiveEdge(_liveOnExo.value)
    }

    // --- Local timeshift ---------------------------------------------------------------------

    /**
     * Show the saved copy from wall-clock instant [wallMs], or from the live edge when null. The engine
     * on screen re-opens the copy at the piece holding that instant — the same "open the stream at a
     * point" a catch-up rewind does. No-op while the channel is not playing from a copy.
     */
    fun seekTimeshift(wallMs: Long?) {
        val session = ts ?: return
        val request = tsRequest ?: return
        val channel = current ?: return
        tsFromIndex = if (wallMs == null) null else session.pieceAt(wallMs, watchingWallMs = timeshiftWatchingWallMs()) ?: return
        publishTimeshift(resumeAtWallMs = null)
        val url = localUrl() ?: return
        if (_liveOnExo.value) exoPlay(channel, url, muted = false, request) else engines.mpvPlay(url, request)
    }

    /**
     * The channel's saved copy as a rewind source for [tv.own.owntv.core.live.LiveTimeshift]: the
     * apps' existing rewind bar, counter, "Go back to…" list and "Go to live" work on it unchanged.
     */
    val localRewind: tv.own.owntv.core.live.LiveTimeshift.Local = object : tv.own.owntv.core.live.LiveTimeshift.Local {
        override fun windowSec(ch: ChannelEntity): Int? =
            ts?.takeIf { it.channelKey == timeshiftKey(ch) && current?.id == ch.id }?.let { tsWindowSec }
        override fun depthSec(): Int {
            val session = ts ?: return 0
            val oldest = session.oldestWallMs() ?: return 0
            val edge = session.playableEdgeWallMs() ?: return 0
            return ((edge - oldest) / 1000).toInt().coerceAtLeast(0)
        }
        override fun watchingWallMs(): Long? = if (current == null) null else timeshiftWatchingWallMs()
        override fun liveEdgeWallMs(): Long? = ts?.playableEdgeWallMs()
        override fun seek(wallMs: Long?) = seekTimeshift(wallMs)
    }

    /** The "Resume from buffer / Go live" question has been answered (or ignored). */
    fun dismissResumeOffer() = publishTimeshift(resumeAtWallMs = null)

    /** The wall-clock spans the saved copy has no picture for (the connection dropped); empty without a copy. */
    fun localGaps(): List<LongRange> = ts?.gaps().orEmpty()

    /** What is on screen on the wall clock, while playing from a copy. */
    fun timeshiftWatchingWallMs(): Long? {
        val session = ts ?: return null
        return session.readingFromWallMs?.plus(engines.positionMs(_liveOnExo.value))
    }

    /**
     * Start (or wake, or keep) [channel]'s saved copy when local timeshift applies: Settings on, a live
     * channel with no provider archive (catch-up channels rewind into that instead), not protected. The
     * buffer is the only connection to the provider from here on, so nothing of ours may still hold the
     * channel when it connects. When the copy does not apply, or was tried and could not start, the
     * channel plays the ordinary way.
     */
    private suspend fun openTimeshift(
        channel: ChannelEntity,
        source: SourceEntity?,
        resolved: String?,
        retry: Boolean,
    ): TimeshiftStart {
        // Where a rewound copy was when it failed. Read first: the engines are stopped further down.
        val retryAt = if (retry && behindLive()) timeshiftWatchingWallMs() else null
        val manager = host.timeshift ?: return TimeshiftStart.NONE
        val key = timeshiftKey(channel)
        // The channel being left, parked by the manager with what was on screen — see [TimeshiftManager.open].
        val leaving = ts?.takeIf { it.channelKey != key }
        val leavingWallMs = leaving?.let { timeshiftWatchingWallMs() }
        val window = if (channel.catchup || channel.drmConfig != null) null else host.timeshiftWindowMinutes()
        if (window == null) {
            if (leaving != null) parkTimeshift()
            manager.watching(key)
            clearTimeshift()
            return TimeshiftStart.NONE
        }
        if (engines.exoUrl != null && !TimeshiftServer.isLocal(engines.exoUrl)) stopExoEngine()
        if (engines.mpvHasStream) engines.mpvStopAndAwaitRelease()
        val stalker = host.needsResolve(source)
        var minted = resolved
        val headers = StreamHeaders.decode(SourceOverrides.headersWithReferer(channel.httpHeaders, source))
        // "Prefer HLS", unless this channel was caught having no working `.m3u8` — what playing it directly
        // asks for. Decided once: a copy cannot change container at a reconnect.
        val address = if (LiveStreamQuirks.lacksHlsVariant(channel.streamUrl)) channel.streamUrl else channel.playStreamUrl(source)
        val target = TimeshiftDownloader.Target(
            url = {
                val first = minted
                when {
                    !stalker -> address
                    // The tune's own link first; every reconnect mints a fresh one (a link is single-use).
                    first != null -> first.also { minted = null }
                    else -> host.resolve(source!!, channel.streamUrl)
                }
            },
            userAgent = StreamHeaders.userAgentOf(headers)
                ?: source?.userAgent?.takeIf { it.isNotBlank() }
                ?: StalkerClient.DEFAULT_MAG_USER_AGENT.takeIf { stalker }
                ?: HttpClient.FALLBACK_USER_AGENT.takeIf { LiveStreamQuirks.blocksDefaultUserAgent(channel.streamUrl) }
                ?: HttpClient.DEFAULT_USER_AGENT,
            headers = headers,
            maxVideoHeight = host.maxVideoHeight(),
            sourceId = channel.sourceId,
        )
        val opened = manager.open(key, target, window, TIMESHIFT_FIRST_PIECE_MS, leavingWallMs)
        if (opened == null) {
            engineLog("timeshift: '${channel.name}' cannot be saved — playing it directly")
            clearTimeshift()
            return TimeshiftStart.FAILED
        }
        ts = opened.session
        val resumeAt = opened.resumeAtWallMs
        val mode = if (resumeAt == null) SettingsRepository.ResumeMode.ASK else host.timeshiftResumeMode()
        // AUTO opens the copy where the user was; NEVER plays it from the live edge. Neither asks, and nor
        // does a retry: the user has not been away.
        val openAt = retryAt ?: resumeAt.takeIf { mode == SettingsRepository.ResumeMode.AUTO }
        tsFromIndex = openAt?.let { opened.session.pieceAt(it) }
        tsWindowSec = window * 60
        // The copy is plain TS or fragmented MP4 on loopback: no container hint, no fallback address,
        // no licence, and the provider's headers stay with the downloader. A zoom or volume chosen on it
        // is the channel's, so it is kept under the channel's own address when the channel has no key.
        val direct = request(channel, source)
        tsRequest = direct.copy(
            meta = direct.meta.copy(contentKey = direct.meta.contentKey ?: channel.playStreamUrl(source)),
            httpHeaders = null, drmConfig = null, manifestType = null, directSource = null,
        )
        publishTimeshift(resumeAtWallMs = resumeAt.takeIf { mode == SettingsRepository.ResumeMode.ASK && !retry })
        engineLog("timeshift: '${channel.name}' plays from its saved copy")
        return TimeshiftStart.COPY
    }

    private enum class TimeshiftStart {
        /** No copy for this channel: timeshift off, a catch-up channel, a protected one. */
        NONE,
        /** It plays from its saved copy. */
        COPY,
        /** A copy was tried and received nothing in time; the channel plays directly. */
        FAILED,
    }

    /** The user left the channel: stop saving it, but keep it for a return. */
    private fun parkTimeshift() {
        val session = ts ?: return
        host.timeshift?.park(session, timeshiftWatchingWallMs())
        clearTimeshift()
    }

    private fun clearTimeshift() {
        ts = null
        tsRequest = null
        _localTimeshift.value = null
    }

    private fun publishTimeshift(resumeAtWallMs: Long?) {
        val session = ts ?: return
        _localTimeshift.value = LocalTimeshift(session = session, resumeAtWallMs = resumeAtWallMs)
    }

    /** The copy on screen is further behind its live edge than a player keeps buffered (a pause). */
    private fun behindLive(): Boolean {
        val watching = timeshiftWatchingWallMs() ?: return false
        val edge = ts?.playableEdgeWallMs() ?: return false
        return edge - watching > LIVE_SLACK_MS
    }

    private fun localUrl(): String? = ts?.takeIf { !it.isClosed }?.let { TimeshiftServer.urlFor(it, tsFromIndex) }

    /**
     * The copy could not reconnect (an outage longer than its reconnect budget): the channel is opened again
     * instead. Giving up here left the engine on the copy's closed loopback address, and its own "network
     * restored" retry asked that address for ever (404) — "Reconnecting…" that never ended. A fresh tune
     * starts a new copy when the provider answers, or plays the channel directly when it does not, and the
     * live engines' own outage handling takes it from there.
     */
    private fun onTimeshiftLost(why: String) {
        val lostKey = ts?.channelKey
        val channel = current
        clearTimeshift()
        // Opened again even while the app is hidden: [start] then only remembers it for the return.
        if (channel != null) {
            engineLog("'${channel.name}' — its saved copy lost the connection ($why); opening it again")
            // Not the user's tune: a channel paused, perhaps behind another app, stays paused.
            launchTune(startPaused = pausedByUser()) { start(channel, host.sourceOf(channel.sourceId)) }
            return
        }
        // The pane was showing the copy (Back from full screen keeps it saving): preview it directly.
        val pane = lastPreview?.takeIf { timeshiftKey(it.first) == lostKey && TimeshiftServer.isLocal(engines.exoUrl) } ?: return
        engineLog("'${pane.first.name}' — the pane's saved copy lost the connection ($why); previewing it directly")
        preview(pane.first, pane.second)
    }

    private fun timeshiftKey(channel: ChannelEntity): String = "${channel.sourceId}:${channel.id}"

    // --- Engines ----------------------------------------------------------------------------------

    /**
     * Open [channel] on ExoPlayer and watch it. If ExoPlayer already holds this channel — the preview
     * the user just pressed OK on — it is promoted (unmuted) instead of rebuilt.
     */
    private suspend fun startOnExo(channel: ChannelEntity, source: SourceEntity?, token: Int, resolved: String? = null) {
        mpvOutcomeJob?.cancel() // ExoPlayer owns the channel now
        _liveOnExo.value = true
        if (engines.mpvHasStream && singleSessionPanel(channel, source)) {
            // mpv's stop is asynchronous: on a one-connection panel ExoPlayer opening while mpv still holds
            // the previous channel's socket is the app competing with itself for the only session (458).
            // Wait for mpv to let go first; bounded by mpv's release timeout, and only on such a panel.
            engines.mpvStopAndAwaitRelease()
            if (!isCurrent(token)) return // zapped on while mpv released
        } else {
            engines.mpvStop() // mpv lets go of the connection and the decoder before ExoPlayer claims either
        }
        val local = localUrl()
        if (local != null) {
            // The same address is not the same picture after a pause: "live" then means re-opening it.
            if (engines.exoUrl == local && exoHolds(channel) && !behindLive()) {
                promoteExo()
            } else {
                engines.exoReleaseUhdDecoder()
                exoStalkerCmd = null
                setReconnect(null, null)
                val request = tsRequest ?: request(channel, source)
                exoPlay(channel, local, muted = false, request.copy(startPaused = endWaiting()))
            }
            host.onEngineStarted()
            watchExo(channel, source, token)
            return
        }
        if (host.needsResolve(source)) {
            startOnExoStalker(channel, source!!, token, resolved)
            return
        }
        val url = exoUrlFor(channel, source)
        if (engines.exoUrl == url && exoHolds(channel)) {
            promoteExo() // instant if already playing, otherwise keeps loading
        } else {
            // Leaving a UHD channel: release its 4K decoder before the rebuild (no-op for SD/HD).
            engines.exoReleaseUhdDecoder()
            exoStalkerCmd = null
            setReconnect(null, null)
            exoPlay(channel, url, muted = false, request(channel, source).copy(startPaused = endWaiting()))
        }
        host.onEngineStarted()
        watchExo(channel, source, token)
    }

    private suspend fun startOnExoStalker(channel: ChannelEntity, source: SourceEntity, token: Int, resolved: String?) {
        if (exoStalkerCmd == channel.streamUrl && resolved == null && exoHolds(channel)) {
            promoteExo() // the preview that already holds this command
            setReconnect(channel, source)
            host.onEngineStarted()
            watchExo(channel, source, token)
            return
        }
        exoResolveJob?.cancel()
        engines.exoReleaseUhdDecoder()
        if (resolved != null) {
            // Already minted by this tune: start now, so the caller's next line finds the stream there.
            playExoStalker(channel, source, token, resolved)
            return
        }
        // The channel being left plays on while the link is minted; silenced, it cannot be heard under
        // the new channel's name, for ever if the portal gives no link.
        if (engines.exoUrl != null) engines.exoSetMuted(true)
        // Detached: minting is a network call, and a ladder step that got here from a watcher must not
        // die with that watcher when [watchExo] replaces it.
        exoResolveJob = scope.launch {
            val url = host.resolve(source, channel.streamUrl)
            if (!isCurrent(token)) return@launch // zapped away while minting
            if (url == null) {
                // The channel being left goes first, so the ladder does not mistake its reconnects for
                // this channel's.
                stopExoEngine()
                advance(channel, source, HandOver("the portal gave no link for it"), token, aboutFormat = false)
                return@launch
            }
            playExoStalker(channel, source, token, url)
        }
    }

    private fun playExoStalker(channel: ChannelEntity, source: SourceEntity, token: Int, url: String) {
        exoStalkerCmd = channel.streamUrl
        setReconnect(channel, source)
        exoPlay(channel, url, muted = false, request(channel, source).copy(startPaused = endWaiting()))
        host.onEngineStarted()
        watchExo(channel, source, token)
    }

    /** Put [channel] on ExoPlayer, releasing mpv first when it holds the stream — mpv's stop is
     *  asynchronous, and handing over too early makes the app its own competitor for a session. */
    private suspend fun switchToExo(channel: ChannelEntity, source: SourceEntity?, token: Int) {
        host.onBackToLiveEdge()
        if (!_liveOnExo.value) {
            engines.mpvStopAndAwaitRelease()
            delay(OwnTVPlayer.SURFACE_HANDOFF_MS)
            if (!isCurrent(token)) return
        }
        startOnExo(channel, source, token)
    }

    /**
     * Open [channel] on mpv — a pinned channel, "mpv first", or ExoPlayer having given up.
     *
     * [forceTs] marks the `.ts` rung: "Prefer HLS" must not rewrite the URL. [resolved] is the first
     * rung's already-minted Stalker link; later rungs mint afresh, because a spent link is not reusable.
     */
    private suspend fun startOnMpv(
        channel: ChannelEntity,
        source: SourceEntity?,
        reason: String,
        token: Int,
        forceTs: Boolean = false,
        resolved: String? = null,
    ) {
        engineLog("starting mpv for '${channel.name}' — reason=$reason")
        host.onBackToLiveEdge()
        // What ExoPlayer discovered before it let go: some panels redirect their advertised `.ts` to HLS,
        // and handing mpv that misleading URL traps FFmpeg at the manifest EOF. "Discovered" strictly
        // means ExoPlayer asked for something that was NOT HLS and got HLS anyway — an `.m3u8` we
        // requested teaches nothing about the `.ts` endpoint, and recording it branded a whole panel.
        val exoTuned = engines.exoUrl
        val exoDiscoveredHls = _liveOnExo.value && engines.exoIsHls &&
            exoTuned != null && !LiveStreamQuirks.isExplicitHlsUrl(exoTuned)
        exoWatchJob?.cancel() // mpv owns the channel now
        exoResolveJob?.cancel()
        mpvOutcomeJob?.cancel()
        _liveOnExo.value = false
        exoStalkerCmd = null
        stopExoEngine()
        awaitExoRelease()
        if (!isCurrent(token)) {
            // The only exit that leaves the screen on mpv's surface with nothing loaded. Normal when the
            // user zapped during the release wait; in a support log it tells "abandoned" from "vanished".
            engineLog("mpv handoff for '${channel.name}' abandoned — the channel changed while ExoPlayer released")
            return
        }
        localUrl()?.let { local ->
            setReconnect(null, null)
            engines.mpvPlay(local, (tsRequest ?: request(channel, source)).copy(startPaused = endWaiting()))
            host.onEngineStarted()
            watchMpv(channel, source, token)
            return
        }
        val stalker = host.needsResolve(source)
        val raw = when {
            !stalker -> channel.streamUrl
            resolved != null -> resolved
            else -> host.resolve(source!!, channel.streamUrl) ?: run {
                // Returning here left no ladder, and the channel being left playing on mpv under this one's
                // name. That channel stops, so neither it nor Retry brings it back: the next rung, or the error.
                if (!isCurrent(token)) return
                engines.mpvStop()
                advance(channel, source, HandOver("the portal gave no link for it"), token, aboutFormat = false)
                return
            }
        }
        // Same "Prefer HLS" opt-out as the ExoPlayer URL, but keyed to mpv's OWN verdict: ExoPlayer
        // failing this channel's `.m3u8` says nothing about whether mpv can play it.
        val preferred = if (forceTs || LiveStreamQuirks.lacksHlsVariantMpv(channel.streamUrl)) raw
            else resolveStreamUrl(raw, source)
        // Against the PANEL: the redirect is the provider's, so every later channel starts out knowing.
        if (exoDiscoveredHls) LiveStreamQuirks.rememberHlsRedirect(preferred)
        val url = if (LiveStreamQuirks.isKnownHls(preferred)) LiveStreamQuirks.toHlsUrl(preferred) else preferred
        if (!isCurrent(token)) return // zapped away while minting
        setReconnect(if (stalker) channel else null, source)
        engines.mpvPlay(url, request(channel, source).copy(startPaused = endWaiting()))
        host.onEngineStarted()
        watchMpv(channel, source, token)
    }

    /**
     * Let ExoPlayer's decoder go before mpv initialises. Nothing exposes "the MediaCodec is released",
     * so the only alternative to waiting is guessing, and guessing short reproduces the 0x80001000
     * codec-claim failure. Measured at ≈500 ms on a Realtek box.
     *
     * Only the part of the wait that has not already passed since ExoPlayer was last stopped: a tune
     * that starts on mpv with nothing on ExoPlayer for a while has no decoder to wait for, and half a
     * second of black on each of those would be a handover cost charged to a tune that never handed over.
     */
    private suspend fun awaitExoRelease() {
        val stoppedAt = exoStoppedAtMs ?: return
        val left = OwnTVPlayer.SURFACE_HANDOFF_MS - (host.nowMs() - stoppedAt)
        if (left > 0) delay(left)
    }

    private fun stopExoEngine() {
        if (engines.exoUrl != null) exoStoppedAtMs = host.nowMs()
        exoChannel = null
        engines.exoStop()
    }

    // --- Watchers ---------------------------------------------------------------------------------

    private fun watchExo(channel: ChannelEntity, source: SourceEntity?, token: Int) {
        exoWatchJob?.cancel()
        exoWatchJob = scope.launch {
            engines.watchExo(
                channelName = channel.name,
                // A watchdog outlives the tune that armed it; firing after that would stop a stream
                // nobody complained about.
                stillOurs = { isStillExo(token) },
                // Into the ladder rather than straight to mpv: the ladder decides what "next" means.
                handOver = { reason -> advance(channel, source, reason, token) },
                onOpened = {
                    exoOpened = true
                    standDownAlarm()
                },
                // A provider back-off is a wait OwnTV agreed to; it is not charged to the budget.
                postponeDeadline = { ladder.postponeDeadline(it) },
                log = ::engineLog,
            )
        }
    }

    /**
     * mpv runs its own retry and format ladder first, so its deadline is looser than ExoPlayer's.
     *
     * After the channel opens, the watch goes on: once mpv's own reconnects are spent it puts its error on
     * screen and stays there, while ExoPlayer — allowed, and never tried — might still play it. That
     * channel is offered to ExoPlayer once per tune, with a fresh budget (the opening one is long spent by
     * then), as ExoPlayer's own after-opening watchdog hands its failures to mpv.
     */
    private fun watchMpv(channel: ChannelEntity, source: SourceEntity?, token: Int) {
        mpvOutcomeJob?.cancel()
        mpvOutcomeJob = scope.launch {
            val outcome = engines.awaitMpvOutcome(MPV_OPEN_TIMEOUT_MS)
            if (!isStillMpv(token)) return@launch
            val reason = when {
                outcome == null -> HandOver("mpv never opened it (${MPV_OPEN_TIMEOUT_MS / 1000}s, no picture and no error)")
                outcome.opened -> {
                    engineLog("'${channel.name}' opened on mpv")
                    standDownAlarm()
                    val failure = engines.awaitMpvFailure()
                    if (!isStillMpv(token) || waitForCopy(channel)) return@launch
                    if (mpvHandedBack || !ladder.hasUntried(onMpv = false)) return@launch
                    mpvHandedBack = true
                    ladder.restartDeadline(host.nowMs(), armedBudgetMs)
                    // Not about the format: the stream played, so the other engine goes first.
                    advance(channel, source, HandOver("mpv lost it after playing: $failure"), token, aboutFormat = false)
                    return@launch
                }
                else -> HandOver.engineError("mpv couldn't play it", outcome.error)
            }
            advance(channel, source, reason, token)
        }
    }

    // --- The ladder -------------------------------------------------------------------------------

    private suspend fun arm(
        channel: ChannelEntity,
        source: SourceEntity?,
        preference: EnginePreference,
        token: Int,
        /** When this tune began, so time already spent on it is charged to the budget. */
        startedAtMs: Long = host.nowMs(),
    ) {
        forceTsFor = null
        mpvHandedBack = false
        exoOpened = false
        exoHandedOn = false
        armedBudgetMs = budgetMsFor(source)
        ladder.arm(channel.streamUrl, preference, budgetMs = armedBudgetMs, nowMs = startedAtMs) {
            // A saved copy is one address; the ladder is only the two engines.
            ts == null && hasHlsAlternative(channel, source)
        }
        startAlarm(channel, token)
    }

    /** "Give up after" for [source]'s channels: the playlist's own, else the setting; [LiveLadder.NO_BUDGET] for Never. */
    private suspend fun budgetMsFor(source: SourceEntity?): Long {
        val secs = SourceOverrides.liveTuneTimeoutSecsOf(source) ?: host.globalBudgetSecs()
        return if (secs <= 0) LiveLadder.NO_BUDGET else secs * 1000L
    }

    /**
     * The alarm behind "Give up after", so the budget bounds the black screen rather than only the
     * decision to climb another rung: a rung entered at 24 s with a 35 s timeout of its own would
     * otherwise run to 59 s. The deadline is re-read on each pass, so a postponement moves the alarm.
     * A channel that opens stands the alarm down — later stalls belong to the watchdogs.
     */
    private fun startAlarm(channel: ChannelEntity, token: Int) {
        deadlineJob?.cancel()
        deadlineJob = scope.launch {
            while (ladder.owns(channel.streamUrl)) {
                val left = (ladder.deadlineAt() ?: return@launch) - host.nowMs()
                if (left <= 0) break
                delay(left)
            }
            // Both gates matter: the ladder can still own a channel the user walked away from, and this
            // alarm stops an engine — on mpv's side the shared player, which may be showing a film.
            if (!ladder.owns(channel.streamUrl)) return@launch
            if (!isCurrent(token) || waitForCopy(channel)) return@launch
            val detail = "no picture within ${armedBudgetMs / 1000}s of tuning"
            engineLog("'${channel.name}' — giving up: $detail")
            host.recordLadderEvent(_liveOnExo.value, PlayerFailureReason.LIVE_NO_FALLBACK, "'${channel.name}': $detail")
            exoWatchJob?.cancel()
            exoResolveJob?.cancel()
            mpvOutcomeJob?.cancel()
            mpvHandoffJob?.cancel()
            exoHandoffJob?.cancel()
            abandon(channel, detail)
        }
    }

    private fun waitForCopy(channel: ChannelEntity): Boolean {
        val session = ts ?: return false
        val stalled = session.stalledForMs() ?: return false
        if (stalled !in 1L until COPY_LIMIT_MS) return false
        // Both engines read the same empty edge. Keep a reader while neither plays, otherwise the
        // manager parks the downloader. A zap or a downloader failure cancels this tune and reader.
        launchTune(startPaused = pausedByUser()) {
            val grew = session.open(null).use {
                engines.waitForCopy(_liveOnExo.value)
                awaitCopyGrowth(stalled, session::stalledForMs)
            }
            if (ts !== session || session.isClosed || session.stalledForMs() == null) return@launchTune
            if (grew) {
                start(channel, host.sourceOf(channel.sourceId))
            } else {
                abandon(channel, "no data from the saved copy")
            }
        }
        return true
    }

    private fun standDownAlarm() {
        deadlineJob?.cancel()
        deadlineJob = null
    }

    /**
     * Move to the next untried rung after a failure, or give up when there is nothing left. The only
     * place the ladder is climbed, from either engine's watcher — which is what makes "each rung at most
     * once" hold, and that finiteness is what stops a channel bouncing between the engines for ever.
     */
    private suspend fun advance(
        channel: ChannelEntity,
        source: SourceEntity?,
        handOver: HandOver,
        token: Int,
        /** Whether the failure says anything about the stream's format; by default, unless it was a refusal. */
        aboutFormat: Boolean = !handOver.refused,
    ) {
        val reason = handOver.text
        if (!isCurrent(token) || !ladder.owns(channel.streamUrl)) return // a newer tune owns the ladder now
        if ((!_liveOnExo.value || !engines.exoContentBroken) && waitForCopy(channel)) return
        val nowMs = host.nowMs()
        // ExoPlayer played this channel, then found its content unplayable (not a connection problem).
        // The opening budget is long spent by then, which would refuse mpv, the engine most likely to
        // play it: give this handover a fresh one.
        if (_liveOnExo.value && engines.exoContentBroken) ladder.restartDeadline(nowMs, armedBudgetMs)
        // ExoPlayer played it and then lost it for good (a freeze it could not recover from): mpv gets it
        // once per tune with a fresh budget, as ExoPlayer does when mpv loses a channel ([watchMpv]).
        else if (_liveOnExo.value && exoOpened && !exoHandedOn && ladder.hasUntried(onMpv = true)) {
            exoHandedOn = true
            ladder.restartDeadline(nowMs, armedBudgetMs)
        }
        val outOfTime = ladder.expired(nowMs)
        // A panel refusing the *request* (a busy 458, a 403, a rate limit) says nothing about the format,
        // so nothing may be learned from it.
        val next = ladder.advance(failureWasAboutFormat = aboutFormat, nowMs = nowMs) ?: run {
            val detail = if (outOfTime) "$reason — gave up after ${armedBudgetMs / 1000}s" else reason
            // Nowhere to go, but ExoPlayer is still reconnecting a channel that played. Abandoning here
            // sets its gaveUp flag, which stops those reconnects: measured on an upstream outage of ~50s
            // with the link still up (so no "network restored" to resume on), the next connect failure
            // left a black screen until the user pressed Retry. The engine reports "Lost connection"
            // itself once its own ladder is spent.
            if (_liveOnExo.value && engines.exoStillReconnecting) {
                engineLog("'${channel.name}' — no fallback left ($detail); leaving ExoPlayer's own reconnects running")
                return
            }
            engineLog("'${channel.name}' — no fallback left ($detail)")
            host.recordLadderEvent(_liveOnExo.value, PlayerFailureReason.LIVE_NO_FALLBACK, "'${channel.name}': $detail")
            abandon(channel, detail)
            return
        }
        val label = ladder.label(next)
        engineLog("'${channel.name}' falling back to $label ($reason)")
        // A channel that had opened stood the alarm down; the rung it now climbs to is bounded by "Give up
        // after" again (on what is left of the budget, or the fresh one given above), not only by that
        // engine's own open timeout.
        if (deadlineJob?.isActive != true) startAlarm(channel, token)
        // The next engine takes a while to start: a channel the user paused stays paused on it, and a Play or
        // Pause pressed meanwhile counts.
        if (waiting == null) setWaiting(WaitingTune(pausedByUser()))
        // Before the switch, so the record still names the engine that failed.
        host.recordLadderEvent(_liveOnExo.value, PlayerFailureReason.LIVE_FALLBACK, "'${channel.name}': $label — $reason")
        if (next.onMpv == _liveOnExo.value) engines.carrySoundOnly(toMpv = next.onMpv)
        if (next.onMpv) {
            // Detached on purpose. Every automatic rung is dispatched from inside a watcher job, and the
            // handoff cancels those watchers the moment it takes over — run inline it would cancel itself
            // at its first suspension point: mpv's surface up, mpv never asked to load, a black screen.
            mpvHandoffJob?.cancel()
            mpvHandoffJob = scope.launch { startOnMpv(channel, source, reason, token, forceTs = !next.isHls) }
        } else {
            forceTsFor = if (next.isHls) null else channel.streamUrl
            // Detached for the same reason: ExoPlayer taking over cancels mpv's watcher, and on a
            // one-connection panel it then waits for mpv's release — inside that watcher it would be
            // cancelled there, with ExoPlayer never asked to play.
            exoHandoffJob?.cancel()
            exoHandoffJob = scope.launch { switchToExo(channel, source, token) }
        }
    }

    /** Put the failure on screen: a stream that delivers no segment produces no frame AND no error, so
     *  the honest answer is written by whoever decided to stop trying — on the engine the HUD reads. */
    private fun abandon(channel: ChannelEntity, detail: String) {
        val reason = "'${channel.name}': $detail"
        endWaiting()
        if (_liveOnExo.value) engines.exoAbandon(reason) else engines.mpvAbandon(reason)
    }

    private fun cancelLadderJobs() {
        exoResolveJob?.cancel()
        exoWatchJob?.cancel()
        mpvOutcomeJob?.cancel()
        mpvHandoffJob?.cancel()
        exoHandoffJob?.cancel()
        deadlineJob?.cancel()
    }

    // --- Small helpers ----------------------------------------------------------------------------

    /** The tune [token] was taken for is still the one in charge (see [tuneToken]). */
    private fun isCurrent(token: Int): Boolean = token == tuneToken

    private fun isStillExo(token: Int): Boolean = _liveOnExo.value && isCurrent(token)

    private fun isStillMpv(token: Int): Boolean = !_liveOnExo.value && isCurrent(token)

    /** The panel allows one stream at a time: it said so at sync (`max_connections = 1`) or was caught
     *  refusing a second session this run. */
    private fun singleSessionPanel(channel: ChannelEntity, source: SourceEntity?): Boolean =
        source?.maxConnections == 1 || LiveStreamQuirks.isSingleSession(channel.streamUrl)

    private fun blockedBySingleSession(url: String, channel: ChannelEntity): Boolean {
        val blocked = (engines.mpvHasStream && LiveStreamQuirks.isSingleSession(url)) ||
            host.downloadHoldsOnlyStream(channel.sourceId) || host.recordingBlocksPreview(channel)
        _previewBlocked.value = blocked
        return blocked
    }

    /** [blockedBySingleSession] for a Stalker channel before its link exists: what the playlist says about
     *  its session limit, and the download guard. */
    private fun blockedBeforeMint(channel: ChannelEntity, source: SourceEntity?): Boolean {
        val blocked = (engines.mpvHasStream && singleSessionPanel(channel, source)) ||
            host.downloadHoldsOnlyStream(channel.sourceId) || host.recordingBlocksPreview(channel)
        _previewBlocked.value = blocked
        return blocked
    }

    /**
     * Which of the channel's two addresses ExoPlayer should ask for: the "Prefer HLS" `.m3u8`, except on
     * the ladder's `.ts` rung or a channel already caught this session having no working `.m3u8`.
     */
    private fun exoUrlFor(channel: ChannelEntity, source: SourceEntity?): String =
        if (forceTsFor == channel.streamUrl || LiveStreamQuirks.lacksHlsVariant(channel.streamUrl)) channel.streamUrl
        else channel.playStreamUrl(source)

    /** Whether "Prefer HLS" rewrites this channel's URL at all; if not, HLS and TS rungs are one
     *  attempt and the ladder drops the HLS ones. A Stalker command is not a URL. */
    private fun hasHlsAlternative(channel: ChannelEntity, source: SourceEntity?): Boolean =
        !host.needsResolve(source) && channel.playStreamUrl(source) != channel.streamUrl

    /** Whether this channel's panel was caught refusing its own signed segment URLs. Stalker is excluded:
     *  its command has no host to key on until minted — a network call routing must not make. */
    private fun panelRefusesSegments(channel: ChannelEntity, source: SourceEntity?): Boolean =
        !host.needsResolve(source) && LiveStreamQuirks.refusesSegments(channel.playStreamUrl(source))

    private fun panelCertificateUntrusted(channel: ChannelEntity, source: SourceEntity?): Boolean =
        !host.needsResolve(source) && LiveStreamQuirks.distrustsCertificate(channel.playStreamUrl(source))

    /**
     * Install the Stalker reconnect link on both engines while a Stalker channel plays, so a mid-session
     * stream death mints a fresh `create_link` instead of looping on the expired one; cleared otherwise.
     */
    private fun setReconnect(channel: ChannelEntity?, source: SourceEntity?) {
        engines.setReconnectProvider(newLinks(channel, source))
    }

    /** Mints a new link for a Stalker [channel] on every reconnect; null for a channel whose address lasts. */
    private fun newLinks(channel: ChannelEntity?, source: SourceEntity?): ReconnectUrlProvider? {
        if (channel == null || source == null || !host.needsResolve(source)) return null
        return ReconnectUrlProvider {
            try {
                host.resolve(source, channel.streamUrl)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w(ENGINE_TAG, "stalker reconnect re-resolve failed '${channel.name}'", e)
                null
            }
        }
    }

    private fun request(channel: ChannelEntity, source: SourceEntity?) = LiveRequest(
        meta = host.meta(channel),
        userAgent = source?.userAgent,
        prerollSecs = source?.livePrerollSecs?.takeIf { it >= 0 },
        liveBuffer = source?.liveLatencyMode?.let { mode ->
            LiveBuffer.Override(LiveBuffer.effectiveSeconds(LiveLatency.fromName(mode), source.liveLatencyCustomSecs))
        },
        httpHeaders = SourceOverrides.headersWithReferer(channel.httpHeaders, source),
        drmConfig = channel.drmConfig,
        manifestType = channel.manifestType,
        directSource = channel.directSource,
    )

    /** Routing decisions go to logcat unconditionally (`adb logcat -s LiveEngine`) and to the
     *  diagnostics ring. Channel names only — never a stream URL. */
    private fun engineLog(message: String) {
        android.util.Log.i(ENGINE_TAG, message)
        LiveDiagnosticsLog.event("engine: $message")
    }

    /**
     * The [Host] both apps use: pins from [ForceMpvStore], the settings store, the playlist row, and
     * Stalker minting through [StreamUrlResolver]. [label] is the line under the channel name (the
     * television's "#123"); [sourceOf] lets the television read its warm playlist map.
     */
    class CoreHost(
        private val context: Context,
        private val settings: SettingsRepository,
        private val sourceDao: SourceDao,
        private val resolver: StreamUrlResolver,
        private val forceMpvStore: ForceMpvStore,
        private val label: (ChannelEntity) -> String? = { null },
        private val sourceLookup: (suspend (Long) -> SourceEntity?)? = null,
        private val engineStarted: () -> Unit = {},
        private val backToLiveEdge: () -> Unit = {},
        /** Core's `DownloadWatchGuard.holdsOnlyStream`; see [Host.downloadHoldsOnlyStream]. */
        private val downloadHolds: (Long) -> Boolean = { false },
        private val recordingHolds: (ChannelEntity) -> Boolean = { false },
    ) : Host {
        override suspend fun sourceOf(sourceId: Long): SourceEntity? =
            sourceLookup?.invoke(sourceId) ?: sourceDao.getById(sourceId)

        override fun needsResolve(source: SourceEntity?): Boolean = resolver.needsResolve(source)

        override fun downloadHoldsOnlyStream(sourceId: Long): Boolean = downloadHolds(sourceId)
        override fun recordingBlocksPreview(channel: ChannelEntity) = recordingHolds(channel)

        // A cancelled tune must stay cancelled: read as "no link", it would carry on as a failed mint.
        override suspend fun resolve(source: SourceEntity, cmd: String): String? =
            try {
                resolver.resolve(source, cmd)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w(ENGINE_TAG, "stalker resolve failed", e)
                null
            }

        override suspend fun enginePin(channel: ChannelEntity): Boolean? =
            forceMpvStore.pinFor(pinKey(channel), channel.streamUrl)

        override suspend fun pin(channel: ChannelEntity, onMpv: Boolean) {
            // The stable key, with any legacy URL-keyed entry cleared so an older pin cannot contradict it.
            val key = pinKey(channel)
            forceMpvStore.pin(key ?: channel.streamUrl, onMpv)
            if (key != null) forceMpvStore.forget(channel.streamUrl)
        }

        // Both wait for the settings snapshot, so a tune started at a cold start — Last-channel
        // autoplay — is routed and budgeted by the stored settings, never by defaults.
        override suspend fun globalPreference(): EnginePreference =
            PlaybackSettings.await(settings).liveEnginePreference

        override suspend fun globalBudgetSecs(): Int = PlaybackSettings.await(settings).liveTuneTimeoutSecs

        override fun meta(channel: ChannelEntity): MediaMeta = MediaMeta(
            title = channel.name,
            subtitle = label(channel),
            logoUrl = channel.displayLogoUrl,
            contentKey = pinKey(channel),
        )

        override fun recordLadderEvent(onExo: Boolean, reason: PlayerFailureReason, detail: String) =
            PlaybackErrorLog.event(
                context = context,
                engine = if (onExo) "ExoPlayer" else "mpv",
                live = true,
                reason = reason,
                detail = detail,
            )

        override fun onEngineStarted() = engineStarted()
        override fun onBackToLiveEdge() = backToLiveEdge()

        override val timeshift: TimeshiftManager? by lazy {
            org.koin.core.context.GlobalContext.getOrNull()?.getOrNull<TimeshiftManager>()
        }

        override suspend fun timeshiftWindowMinutes(): Int? =
            if (settings.timeshiftEnabled.first()) settings.timeshiftWindowMinutes.first() else null

        override suspend fun timeshiftResumeMode(): SettingsRepository.ResumeMode = settings.timeshiftResumeMode.first()

        override suspend fun maxVideoHeight(): Int? =
            PlaybackSettings.await(settings).maxVideoHeight.takeIf { it > 0 }

        private fun pinKey(channel: ChannelEntity): String? =
            enginePinKey(channel.sourceId, tv.own.owntv.core.model.MediaType.LIVE.name, channel.remoteId)
    }

    companion object {
        /** Tag for the engine decisions, so a support log can be filtered to just them. */
        const val ENGINE_TAG = "LiveEngine"

        /**
         * How long mpv gets to produce a picture before the ladder moves on. Looser than ExoPlayer's:
         * mpv walks its own internal retry and format ladder first.
         *
         * With the default "Give up after" (30 s) the tune's alarm ends a silent mpv open before this
         * does. This bound is the one that acts when the budget is off or set above 35 s.
         */
        const val MPV_OPEN_TIMEOUT_MS = 35_000L

        /** How long a new saved copy gets to receive its first bytes before the channel plays directly. */
        const val TIMESHIFT_FIRST_PIECE_MS = 12_000L

        private const val COPY_LIMIT_MS = 90_000L

        internal suspend fun awaitCopyGrowth(stalled: Long, age: () -> Long?): Boolean =
            withTimeoutOrNull(COPY_LIMIT_MS - stalled) {
                while (true) {
                    val current = age() ?: return@withTimeoutOrNull false
                    if (current == 0L) break
                    delay(250)
                }
                true
            } ?: false

        /** What playing a channel directly is left at least, after its saved copy failed to start: the
         *  smallest "Give up after" on offer. */
        private val MIN_DIRECT_BUDGET_MS = LiveLadder.BUDGET_CHOICES_SECS.filter { it > 0 }.min() * 1000L

        /**
         * When "Give up after" counts from for a tune whose saved copy was tried from [startedAtMs] and
         * gave up at [nowMs]. That wait counts, but it can be most of the budget (12 s of 15), leaving
         * playing the channel directly almost nothing: it keeps at least [MIN_DIRECT_BUDGET_MS] (or the
         * whole budget, when a playlist sets a shorter one).
         */
        internal fun budgetStartAfterFailedCopy(startedAtMs: Long, nowMs: Long, budgetMs: Long): Long =
            if (budgetMs == LiveLadder.NO_BUDGET) startedAtMs
            else maxOf(startedAtMs, nowMs - budgetMs + minOf(MIN_DIRECT_BUDGET_MS, budgetMs))

        /** How often [behindLiveMs] looks while somebody shows it. */
        private const val BEHIND_LIVE_POLL_MS = 1_000L

        /** Behind the copy's edge by more than this is not live any more (the rewind counter's own slack). */
        const val LIVE_SLACK_MS = 8_000L
    }
}

/** A provider refusal can be explained by a running recording. Decoder and network errors cannot. */
fun PlaybackFailure.mayConflictWithRecording(): Boolean = when (this) {
    PlaybackFailure.AccountInUse, is PlaybackFailure.StreamUnavailable -> true
    is PlaybackFailure.Raw -> message.contains(tv.own.owntv.core.recording.RecordingRules.SESSION_LIMIT_CODE.toString())
    else -> false
}
