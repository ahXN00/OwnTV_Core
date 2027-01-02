package tv.own.owntv.core.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import tv.own.owntv.core.CoreBuildInfo
import tv.own.owntv.core.goback.GoBack
import java.io.File
import java.io.IOException

/**
 * In-app updates straight from GitHub Releases: checks the repo's latest release, compares its tag
 * with the installed version, downloads the release APK, and hands it to the system installer.
 * No server of our own — each app's releases CI already publishes one APK per ABI flavour per tag
 * (`OwnTV-vX.Y.Z.apk` / `OwnTV-x86_64-vX.Y.Z.apk` on the television, `OwnTV-Mobile-…` on the phone),
 * and the asset matching this device's ABI is chosen, so updates also work on an x86_64 emulator.
 * **Which repository is asked is the host app's to say** — see [CoreBuildInfo.releaseRepo].
 */
class UpdateManager(
    private val context: Context,
    client: OkHttpClient,
    private val settings: tv.own.owntv.core.settings.SettingsRepository,
) {
    /**
     * The shared client never sends a request again by itself. GitHub closes a connection that was idle for a
     * while, so the next check or download went out on a dead one and failed once. This one opens a new
     * connection then; everything else (pool, proxy, DNS) is shared.
     */
    private val client: OkHttpClient = client.newBuilder().retryOnConnectionFailure(true).build()

    data class UpdateInfo(val version: String, val notes: String, val apkUrl: String)

    sealed interface Failure {
        data class CheckHttp(val code: Int) : Failure
        data object NoCompatibleApk : Failure
        data object InvalidReleaseResponse : Failure
        data object CheckNetwork : Failure
        data class DownloadHttp(val code: Int) : Failure
        data object EmptyDownload : Failure
        data object DownloadNetwork : Failure
        data object Install : Failure

        /** Internal storage cannot hold the APK twice (download + install session). */
        data class NotEnoughSpace(val requiredBytes: Long) : Failure

        /** The file that arrived is truncated or not a readable OwnTV package — never install it. */
        data object DamagedDownload : Failure

        /** The system installer refused the package; [message] is its own wording when it gave one. */
        data class InstallRejected(val message: String?) : Failure
    }

    sealed interface State {
        data object Idle : State
        data object Checking : State
        data object UpToDate : State
        data class Available(val info: UpdateInfo) : State
        data class Downloading(val percent: Int) : State
        data class Failed(val failure: Failure, val retryInfo: UpdateInfo? = null) : State
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    /** A file of a release on GitHub. */
    data class Asset(val name: String, val url: String)

    private class CheckHttpException(val code: Int) : IOException()
    private class DownloadHttpException(val code: Int) : IOException()
    private class NoCompatibleApkException : IOException()
    private class InvalidReleaseResponseException : IOException()
    private class EmptyDownloadException : IOException()
    private class NotEnoughSpaceException(val requiredBytes: Long) : IOException()
    internal class DamagedDownloadException(reason: String) : IOException(reason)

    internal fun failureFor(error: Throwable, checking: Boolean): Failure = when (error) {
        is InstallException -> Failure.Install
        is CheckHttpException -> Failure.CheckHttp(error.code)
        is DownloadHttpException -> Failure.DownloadHttp(error.code)
        is NoCompatibleApkException -> Failure.NoCompatibleApk
        is InvalidReleaseResponseException -> Failure.InvalidReleaseResponse
        is EmptyDownloadException -> Failure.EmptyDownload
        is NotEnoughSpaceException -> Failure.NotEnoughSpace(error.requiredBytes)
        is DamagedDownloadException -> Failure.DamagedDownload
        else -> if (checking) Failure.CheckNetwork else Failure.DownloadNetwork
    }

    val currentVersion: String = CoreBuildInfo.versionName

    /** Queries GitHub's latest release; moves to Available / UpToDate / a semantic failure. */
    fun check() {
        if (_state.value is State.Checking || _state.value is State.Downloading) return
        _state.value = State.Checking
        scope.launch {
            runCatching {
                run {
                    val o = release("latest")
                    val version = o.optString("tag_name").removePrefix("v").takeIf { it.isNotBlank() }
                        ?: throw InvalidReleaseResponseException()
                    val notes = o.optString("body").take(16_000)
                    // Releases carry one APK per ABI flavor (arm = generic, x86_64 suffixed). Never
                    // silently install an APK for the wrong ABI.
                    val wantX86 = wantsX86()
                    val apkUrl = assetsOf(o)
                        .firstOrNull { it.name.endsWith(".apk") && it.name.contains("x86_64", ignoreCase = true) == wantX86 }
                        ?.url
                        ?: throw NoCompatibleApkException()
                    val info = UpdateInfo(version, notes, apkUrl)
                    settings.recordUpdateCheck(System.currentTimeMillis())
                    // The version the user went back from cannot be installed again, and was left for a reason.
                    if (isNewer(version, currentVersion) && version != GoBack.leftVersion(context)) _state.value = State.Available(info)
                    else _state.value = State.UpToDate
                }
            }.onFailure { error ->
                Log.w(TAG, "update check failed: ${error.message}", error)
                _state.value = State.Failed(failureFor(error, checking = true))
            }
        }
    }

    /** One release of this app, by its place in GitHub's address: `latest` or `tags/v5.3.0`. */
    private suspend fun release(which: String): JSONObject {
        val body = latestReleaseBody(
            Request.Builder()
                .url("https://api.github.com/repos/${CoreBuildInfo.releaseRepo}/releases/$which")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "OwnTV")
                .build(),
        )
        if (body.isBlank()) throw InvalidReleaseResponseException()
        return runCatching { JSONObject(body) }.getOrElse { throw InvalidReleaseResponseException() }
    }

    private fun assetsOf(release: JSONObject): List<Asset> {
        val assets = release.optJSONArray("assets") ?: throw InvalidReleaseResponseException()
        return (0 until assets.length()).mapNotNull { assets.optJSONObject(it) }
            .map { Asset(it.optString("name"), it.optString("browser_download_url")) }
            .filter { it.url.isNotBlank() }
    }

    internal suspend fun releaseAssets(which: String): List<Asset> = assetsOf(release(which))

    /**
     * The latest-release answer. A 5xx is GitHub itself briefly failing — it happens for a few
     * seconds at a time — so it is asked again before the user is shown the code; anything else
     * (a 403 rate limit, a 404) would answer the same again and fails at once.
     */
    private suspend fun latestReleaseBody(request: Request): String {
        var attempt = 0
        while (true) {
            val (code, retryAfter, body) = client.newCall(request).execute().use { resp ->
                Triple(resp.code, resp.header("Retry-After"), if (resp.isSuccessful) resp.body.string() else null)
            }
            if (body != null) return body
            val wait = checkRetryDelayMs(code, retryAfter, attempt) ?: throw CheckHttpException(code)
            Log.i(TAG, "update check got HTTP $code — asking again in $wait ms")
            delay(wait)
            attempt++
        }
    }

    /** Downloads the release APK with progress, then opens the system installer. */
    fun downloadAndInstall() {
        val info = (_state.value as? State.Available)?.info ?: return
        _state.value = State.Downloading(0)
        scope.launch {
            runCatching {
                val apk = fetch(info.apkUrl) { _state.value = State.Downloading(it) }
                try {
                    install(apk) { _state.value = State.Failed(it) }
                } catch (e: Throwable) {
                    apk.delete()
                    throw e
                }
                _state.value = State.Available(info) // dialog stays sane if the user cancels install
            }.onFailure { error ->
                Log.w(TAG, "update download failed: ${error.message}", error)
                _state.value = State.Failed(failureFor(error, checking = false), retryInfo = info)
            }
        }
    }

    /** Downloads the package at [url] and makes sure it is one of this app's. */
    internal fun fetch(url: String, onPercent: (Int) -> Unit): File {
        val dir = File(context.filesDir, "updates").apply { mkdirs() }
        val out = File(dir, "owntv-update.apk")
        out.delete() // never build on top of a previous half-download
        val request = Request.Builder().url(url).header("User-Agent", "OwnTV").build()
        try {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) throw DownloadHttpException(resp.code)
                val body = resp.body
                val total = body.contentLength()
                // The APK is written once here and copied again into the install session, so
                // the download needs room for two of it. Checking up front turns a silent short
                // write — which reaches the installer as "App not installed" — into a real message.
                if (total > 0 && dir.usableSpace < total * 2) throw NotEnoughSpaceException(total * 2)
                var copied = 0L
                body.byteStream().use { input ->
                    out.outputStream().use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            copied += n
                            if (total > 0) onPercent((copied * 100 / total).toInt())
                        }
                    }
                }
                if (copied == 0L) throw EmptyDownloadException()
                if (total > 0 && copied != total) {
                    throw DamagedDownloadException("truncated: got $copied of $total bytes")
                }
            }
            versionCodeOf(out)
        } catch (e: Throwable) {
            out.delete() // a bad file must not linger and be retried as-is
            throw e
        }
        return out
    }

    /**
     * The version number of a downloaded package; refuses anything the system cannot read back as this app's package. A truncated or corrupted
     * APK is otherwise only rejected by the installer itself, which reports nothing to us and shows
     * the user a bare "App not installed" — the failure this whole guard exists to explain.
     */
    internal fun versionCodeOf(apk: File): Long {
        val info = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
            ?: throw DamagedDownloadException("unparseable APK (${apk.length()} bytes)")
        if (info.packageName != context.packageName) {
            throw DamagedDownloadException("wrong package ${info.packageName}")
        }
        @Suppress("DEPRECATION")
        return if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    }

    /**
     * Installs through [PackageInstaller] rather than an `ACTION_VIEW` intent on a FileProvider URI.
     * Two reasons: the session reads the APK from our own storage (no cross-app URI grant to go wrong
     * on older TV installers), and its status broadcast carries the real reason a package was refused
     * — insufficient storage, a signature conflict, a bad file — instead of the system's silent
     * "App not installed". [onFailure] hears of a refusal; the user cancelling is not one.
     */
    internal fun install(apk: File, onFailure: (Failure) -> Unit) {
        onInstallFailure = onFailure
        registerInstallReceiver()
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val sessionId = try {
            installer.createSession(params)
        } catch (e: IOException) {
            throw InstallException(e)
        }
        installer.openSession(sessionId).use { session ->
            session.openWrite(SESSION_ENTRY, 0, apk.length()).use { output ->
                apk.inputStream().use { it.copyTo(output) }
                session.fsync(output)
            }
            val intent = Intent(INSTALL_STATUS_ACTION).setPackage(context.packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            session.commit(PendingIntent.getBroadcast(context, 0, intent, flags).intentSender)
        }
        apk.delete() // the session owns its own copy now
    }

    /** Registered once, for the app's lifetime: the confirmation round trip outlives any one call. */
    private fun registerInstallReceiver() {
        if (installReceiverRegistered) return
        installReceiverRegistered = true
        ContextCompat.registerReceiver(
            context,
            installStatusReceiver,
            IntentFilter(INSTALL_STATUS_ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    private var installReceiverRegistered = false

    @Volatile
    private var onInstallFailure: (Failure) -> Unit = {}

    private val installStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
            when (status) {
                // The user still has to approve the install — this is the system prompt, not a failure.
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                    confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { confirm?.let { context.startActivity(it) } }
                        .onFailure { onInstallFailure(Failure.Install) }
                }
                PackageInstaller.STATUS_SUCCESS -> Log.i(TAG, "update installed")
                // Declining the system prompt is a choice, not an error — leave the dialog as it was.
                PackageInstaller.STATUS_FAILURE_ABORTED -> Log.i(TAG, "install cancelled by user")
                else -> {
                    Log.w(TAG, "install refused status=$status message=$message")
                    onInstallFailure(Failure.InstallRejected(message?.takeIf { it.isNotBlank() }))
                }
            }
        }
    }

    /** Retries the failed phase without losing a successfully resolved release asset. */
    fun retry() {
        val failed = _state.value as? State.Failed ?: return
        val info = failed.retryInfo
        if (info != null && failed.failure !is Failure.CheckHttp && failed.failure !is Failure.NoCompatibleApk &&
            failed.failure !is Failure.InvalidReleaseResponse && failed.failure !is Failure.CheckNetwork
        ) {
            _state.value = State.Available(info)
            downloadAndInstall()
        } else {
            check()
        }
    }

    fun reset() {
        if (_state.value !is State.Downloading) _state.value = State.Idle
    }

    /** Numeric segment-wise compare: "1.10.0" > "1.9.3"; non-numeric junk compares as 0. */
    private fun isNewer(remote: String, local: String): Boolean {
        val r = remote.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val l = local.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(r.size, l.size)) {
            val a = r.getOrElse(i) { 0 }
            val b = l.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    private class InstallException(cause: Throwable) : IOException(cause)

    companion object {
        /** Whether this device needs the emulator's build; never install a package for the wrong processor. */
        internal fun wantsX86(): Boolean = android.os.Build.SUPPORTED_ABIS.firstOrNull() == "x86_64"

        private const val TAG = "UpdateManager"
        private const val SESSION_ENTRY = "owntv-update"
        private const val INSTALL_STATUS_ACTION = "tv.own.owntv.UPDATE_INSTALL_STATUS"

        /** Two more tries after the first answer, so a short outage costs a few seconds, not a failure. */
        private const val CHECK_RETRIES = 2
        private const val CHECK_RETRY_BASE_MS = 1_500L
        /** A `Retry-After` longer than this is not waited out behind a "Checking…" card. */
        private const val CHECK_RETRY_MAX_MS = 10_000L

        /**
         * How long to wait before asking again after HTTP [code] on try [attempt] (0 = the first), or
         * null to give up: only a 5xx is retried, at most [CHECK_RETRIES] times, after the server's own
         * `Retry-After` seconds when it gives them, else a growing pause.
         */
        internal fun checkRetryDelayMs(code: Int, retryAfter: String?, attempt: Int): Long? {
            if (code !in 500..599 || attempt >= CHECK_RETRIES) return null
            val asked = retryAfter?.trim()?.toLongOrNull()?.takeIf { it >= 0 }?.times(1_000)
            return (asked ?: (CHECK_RETRY_BASE_MS * (attempt + 1))).coerceAtMost(CHECK_RETRY_MAX_MS)
        }
    }
}
