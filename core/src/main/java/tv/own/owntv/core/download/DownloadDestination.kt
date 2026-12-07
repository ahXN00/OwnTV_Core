package tv.own.owntv.core.download

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import tv.own.owntv.core.R
import tv.own.owntv.core.model.DownloadReason

/**
 * The "Download to" panel's state, one copy for both apps: where waiting downloads go (this device
 * or a saved server and folder), adding, editing and removing servers, and the offline choice. Each
 * app only draws [step] and calls these actions; Back is [back] everywhere and never cancels more
 * than one step.
 */
class DownloadDestination(
    private val manager: DownloadManager,
    private val server: DownloadServer,
    private val profiles: DownloadServerProfileStore,
) {
    sealed interface Step {
        /** This device, each saved server, and Add server. */
        data object Choose : Step

        /** The saved servers, to edit or remove (Settings › Downloads). */
        data object Manage : Step

        /** Adding a server ([original] null) or editing one; [from] null = opened on its own (Sources, Files), closed by Back and Save. */
        data class Edit(val original: DownloadServerProfile?, val from: Step?) : Step

        /** Folders inside [path] on [server]. */
        data class Browse(val server: DownloadServerProfile, val path: List<String>, val folders: List<String>) : Step

        /** [server] did not answer when the user chose it. */
        data class Offline(val server: DownloadServerProfile) : Step
    }

    /** A line under the panel; [error] is drawn in the error colour. */
    data class Message(val text: Int, val error: Boolean)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _step = MutableStateFlow<Step?>(null)
    val step: StateFlow<Step?> = _step.asStateFlow()
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()
    private val _message = MutableStateFlow<Message?>(null)
    val message: StateFlow<Message?> = _message.asStateFlow()
    private var work: Job? = null

    val servers = profiles.profiles
    val lastServer = profiles.selected

    /** Server downloads stopped by an offline server, waiting for [answerFallback]. */
    val fallback = manager.serverFallback

    /** Saves the stopped server downloads on this device ([local]), or leaves them failed for a later Retry. */
    fun answerFallback(local: Boolean) = manager.chooseFallback(local)

    init {
        scope.launch {
            manager.destinationPending.collect { waiting ->
                if (waiting > 0 && _step.value == null) go(Step.Choose)
                if (waiting == 0 && _step.value != null && _step.value !is Step.Manage && fromDownload()) close()
            }
        }
    }

    /** Whether the panel was opened by a download, not from Settings. */
    private fun fromDownload(): Boolean = when (val step = _step.value) {
        is Step.Edit -> step.from != null && step.from != Step.Manage
        Step.Manage, null -> false
        else -> true
    }

    /** Opens the list of saved servers. */
    fun manage() = go(Step.Manage)

    private fun go(step: Step?) {
        work?.cancel()
        _busy.value = false
        _message.value = null
        _step.value = step
    }

    /** One step back: a folder to its parent, a form to where it was opened from, the first step closes. */
    fun back() {
        when (val step = _step.value) {
            is Step.Browse -> if (step.path.isEmpty()) go(Step.Choose) else open(step.server, step.path.dropLast(1))
            is Step.Edit -> go(step.from)
            is Step.Offline -> go(Step.Choose)
            Step.Choose, Step.Manage, null -> close()
        }
    }

    /** Closes the panel; downloads still waiting for a destination are not queued. */
    fun close() {
        go(null)
        manager.cancelDestination()
    }

    fun chooseDevice() {
        manager.chooseDestination()
        go(null)
    }

    fun chooseServer(profile: DownloadServerProfile) {
        open(profile, profiles.lastFolder(profile.id), fallbackToRoot = true)
    }

    fun addServer() = edit(null)

    /** Opens the form over the step shown; with the panel closed, the form stands alone and Back or Save closes it. */
    fun edit(profile: DownloadServerProfile?) {
        go(Step.Edit(profile, _step.value?.takeUnless { it is Step.Edit }))
    }

    /** Credentials sent to a plain `http://` address travel unencrypted. */
    fun plainHttpCredentials(root: String, username: String): Boolean =
        root.trim().startsWith("http://", ignoreCase = true) && username.isNotBlank()

    /** Checks the form against the server: it answers, the account may write, a test file can be renamed. */
    fun test(name: String, root: String, username: String, password: String) {
        val editing = (_step.value as? Step.Edit)?.original
        run {
            server.test(profileOf(editing, name, root, username), passwordFor(editing, root, username, password))
            _message.value = Message(R.string.settings_sources_test_ok, error = false)
        }
    }

    /** Tests and saves the form; a new server then opens its folders when a download is waiting. */
    fun save(name: String, root: String, username: String, password: String) {
        val step = _step.value as? Step.Edit ?: return
        run {
            val profile = profileOf(step.original, name, root, username)
            val pass = passwordFor(step.original, root, username, password)
            server.test(profile, pass)
            val saved = profiles.save(profile, if (password.isNotEmpty() || step.original == null) pass else null)
            if (step.from == null) go(null)
            else if (step.from == Step.Manage || manager.destinationPending.value == 0) go(Step.Manage)
            else openNow(saved, emptyList(), fallbackToRoot = false)
        }
    }

    fun remove(profile: DownloadServerProfile) {
        run {
            profiles.remove(profile.id)
            manager.serverRemoved(profile.id)
            go((_step.value as? Step.Edit)?.let { if (it.from == null) null else Step.Manage } ?: Step.Manage)
        }
    }

    /** Opens the folder named [folder] inside the one shown. */
    fun open(folder: String) {
        val step = _step.value as? Step.Browse ?: return
        open(step.server, step.path + folder)
    }

    fun createFolder(name: String) {
        val step = _step.value as? Step.Browse ?: return
        val folder = name.trim()
        if (!DownloadServer.validSegment(folder)) return
        run {
            server.createFolder(step.server, step.path, folder)
            load(step.server, step.path + folder)
        }
    }

    /** Sends the waiting downloads into the folder shown, and remembers it for next time. */
    fun useFolder() {
        val step = _step.value as? Step.Browse ?: return
        run {
            profiles.rememberFolder(step.server.id, step.path)
            manager.chooseDestination(step.server, step.path)
            go(null)
        }
    }

    private fun open(profile: DownloadServerProfile, path: List<String>, fallbackToRoot: Boolean = false) {
        run { openNow(profile, path, fallbackToRoot) }
    }

    private suspend fun openNow(profile: DownloadServerProfile, path: List<String>, fallbackToRoot: Boolean) {
        profiles.select(profile.id)
        try {
            load(profile, path)
        } catch (e: DownloadServer.Failure) {
            // The folder used last time is gone: start at the root.
            if (!fallbackToRoot || e.status != 404 || path.isEmpty()) throw e
            load(profile, emptyList())
        }
    }

    private suspend fun load(profile: DownloadServerProfile, path: List<String>) {
        try {
            val folders = server.folders(profile, path)
            _step.value = Step.Browse(profile, path, folders)
        } catch (e: DownloadServer.Failure) {
            if (e.reason == DownloadReason.CONNECTION_LOST && manager.destinationPending.value > 0) {
                _step.value = Step.Offline(profile)
                return
            }
            throw e
        }
    }

    private fun profileOf(original: DownloadServerProfile?, name: String, root: String, username: String) =
        DownloadServerProfile(original?.id.orEmpty(), name.trim(), root.trim(), username.trim())

    /** An empty password field keeps the saved password, as long as the address and user are unchanged. */
    private suspend fun passwordFor(original: DownloadServerProfile?, root: String, username: String, typed: String): String? =
        typed.takeIf { it.isNotEmpty() }
            ?: original?.takeIf { it.root == root.trim().trimEnd('/') && it.username == username.trim() }?.let { profiles.password(it) }

    /** One action at a time; its failure becomes the message under the panel. */
    private fun run(block: suspend () -> Unit) {
        if (_busy.value) return
        work = scope.launch {
            _busy.value = true
            _message.value = null
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: DownloadServer.Failure) {
                _message.value = Message(messageOf(e), error = true)
            } catch (_: IllegalArgumentException) {
                _message.value = Message(R.string.download_server_bad_address, error = true)
            } finally {
                _busy.value = false
            }
        }
    }

    internal companion object {
        fun messageOf(e: DownloadServer.Failure): Int = when {
            e.status == 401 -> R.string.download_server_auth_failed
            e.status == 403 -> R.string.download_server_no_permission
            e.reason == DownloadReason.NO_SPACE -> R.string.download_server_full
            e.reason == DownloadReason.CONNECTION_LOST -> R.string.sync_error_unreachable
            else -> R.string.download_server_no_folder
        }
    }
}
