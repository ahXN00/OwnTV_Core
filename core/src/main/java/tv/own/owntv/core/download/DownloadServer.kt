package tv.own.owntv.core.download

import android.util.Xml
import java.io.IOException
import java.io.StringReader
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.xmlpull.v1.XmlPullParser
import tv.own.owntv.core.model.DownloadReason

/**
 * A writable WebDAV folder used as a download destination, separate from any media server. A
 * download is streamed straight onto the share as a hidden partial file and renamed into place
 * only once complete, with an overwrite-protected `MOVE`, so a media library never indexes half a
 * film and a finished file is never replaced.
 */
class DownloadServer(http: OkHttpClient, private val profiles: DownloadServerProfileStore) {
    private val client = http.newBuilder().followRedirects(false).followSslRedirects(false).build()

    /** Uploads and renames run as long as the film takes; a server may also take minutes to answer after the last byte. */
    private val transfers = client.newBuilder().callTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(2, TimeUnit.MINUTES).readTimeout(15, TimeUnit.MINUTES).build()

    class Failure(val reason: DownloadReason, val status: Int? = null) : IOException("Download server request failed")

    suspend fun test(profile: DownloadServerProfile, password: String?) {
        val root = address(profile)
        val auth = authorization(profile, password)
        val name = ".owntv-${UUID.randomUUID()}"
        val probe = root.newBuilder().addPathSegment("$name.part").build()
        val moved = root.newBuilder().addPathSegment("$name.test").build()
        inspect(root, auth)
        call(probe, auth, "PUT", EMPTY, mapOf("If-None-Match" to "*")) { Unit }
        try {
            call(probe, auth, "MOVE", headers = mapOf("Destination" to moved.toString(), "Overwrite" to "F")) { Unit }
            call(moved, auth, "DELETE") { Unit }
        } catch (e: Failure) {
            runCatching { call(probe, auth, "DELETE") { Unit } }
            runCatching { call(moved, auth, "DELETE") { Unit } }
            throw e
        }
    }

    suspend fun folders(profile: DownloadServerProfile, segments: List<String>): List<String> =
        entries(profile, segments).filter { it.folder }.map { it.name }.sortedWith(String.CASE_INSENSITIVE_ORDER)

    /** One entry of a server folder, as Files lists it. */
    data class Entry(val name: String, val folder: Boolean, val sizeBytes: Long?, val modifiedAt: Long?)

    /** The folders and files directly inside [segments]; anything pointing outside that folder is left out. */
    suspend fun entries(profile: DownloadServerProfile, segments: List<String>): List<Entry> {
        val folder = address(profile, segments)
        val auth = authorization(profile, profiles.password(profile))
        return inspect(folder, auth).entries.mapNotNull { entry ->
            val child = folder.resolve(entry.href) ?: return@mapNotNull null
            if (child.scheme != folder.scheme || child.host != folder.host || child.port != folder.port ||
                child.username.isNotEmpty() || child.password.isNotEmpty()) return@mapNotNull null
            val parentParts = folder.pathSegments.dropLastWhile { it.isEmpty() }
            val childParts = child.pathSegments.dropLastWhile { it.isEmpty() }
            if (childParts.size != parentParts.size + 1 || childParts.dropLast(1) != parentParts) return@mapNotNull null
            childParts.last().takeIf(::validSegment)?.let { Entry(it, entry.collection, entry.size, entry.modified) }
        }.distinctBy { it.name }
    }

    /** The address of the file [name] inside [segments], without any sign-in in it. */
    fun fileUrl(profile: DownloadServerProfile, segments: List<String>, name: String): String {
        require(validSegment(name))
        val folder = address(profile, segments)
        return folder.newBuilder().removePathSegment(folder.pathSize - 1).addPathSegment(name).build().toString()
    }

    /**
     * A small file of [profile]'s, such as a subtitle, read whole; null when it is larger than [limit].
     * Only an address on the server's own host is asked, so its sign-in never goes anywhere else.
     */
    suspend fun read(profile: DownloadServerProfile, url: String, limit: Long): ByteArray? {
        val root = address(profile)
        val target = url.toHttpUrlOrNull() ?: throw Failure(DownloadReason.FOLDER_UNAVAILABLE)
        if (target.scheme != root.scheme || target.host != root.host || target.port != root.port) throw Failure(DownloadReason.FOLDER_UNAVAILABLE)
        return call(target, authorization(profile, profiles.password(profile)), "GET") { response ->
            val body = response.body.source()
            if (body.request(limit + 1)) null else body.readByteArray()
        }
    }

    /** The sign-in header for reading [profile]'s files, in the player's header form; null without a username. */
    suspend fun readHeaders(profile: DownloadServerProfile): String? =
        authorization(profile, profiles.password(profile))?.let { tv.own.owntv.core.network.StreamHeaders.encode(mapOf("Authorization" to it)) }

    suspend fun createFolder(profile: DownloadServerProfile, segments: List<String>, name: String) {
        require(validSegment(name))
        call(address(profile, segments + name), authorization(profile, profiles.password(profile)), "MKCOL") { Unit }
    }

    /** Throws [Failure] unless the server answers and its root is there. */
    internal suspend fun available(target: ServerDownloadTarget) {
        val profile = configured(target)
        inspect(address(profile), authorization(profile, profiles.password(profile)))
    }

    /**
     * Streams [body] onto the share as [target]. The show and season folders are made when missing.
     * A file of the same name and [length] already there is this download finished on an earlier
     * try, so nothing is sent again; a different file of that name is kept, and this one is saved
     * beside it as `Name (2).ext`. Returns the name the file was saved under.
     */
    internal suspend fun upload(target: ServerDownloadTarget, length: Long?, body: RequestBody): String {
        val profile = configured(target)
        val auth = authorization(profile, profiles.password(profile))
        val folder = ensureFolder(profile, target.folders, auth)
        val free = inspect(folder, auth).available
        if (length != null && free != null && free < length) throw Failure(DownloadReason.NO_SPACE, 507)
        val name = freeName(folder, target.fileName, length, auth) ?: return target.fileName
        val partial = folder.newBuilder().addPathSegment(target.partialName).build()
        val final = folder.newBuilder().addPathSegment(name).build()
        call(partial, auth, "PUT", body, client = transfers) { Unit }
        try {
            call(partial, auth, "MOVE", headers = mapOf("Destination" to final.toString(), "Overwrite" to "F"), client = transfers) { Unit }
        } catch (e: Failure) {
            // Another try finished the same file first.
            if (e.status != 412 || sizeOf(final, auth) != length) throw e
            runCatching { call(partial, auth, "DELETE") { Unit } }
        }
        return name
    }

    /** Removes the partial file of a cancelled or deleted download. */
    internal suspend fun discard(target: ServerDownloadTarget) {
        val profile = configured(target)
        val partial = address(profile, target.folders).newBuilder().addPathSegment(target.partialName).build()
        try { call(partial, authorization(profile, profiles.password(profile)), "DELETE") { Unit } }
        catch (e: Failure) { if (e.status != 404 && e.status != 409) throw e }
    }

    private suspend fun ensureFolder(profile: DownloadServerProfile, folders: List<String>, auth: String?): HttpUrl {
        val folder = address(profile, folders)
        try {
            inspect(folder, auth)
        } catch (e: Failure) {
            if (e.status != 404) throw e
            for (depth in 1..folders.size) {
                try { call(address(profile, folders.take(depth)), auth, "MKCOL") { Unit } }
                catch (made: Failure) { if (made.status != 405) throw made } // 405: it is already there
            }
        }
        return folder
    }

    /** [wanted], or the first `Name (n).ext` not taken; null when [wanted] is already this very file. */
    private suspend fun freeName(folder: HttpUrl, wanted: String, length: Long?, auth: String?): String? {
        val dot = wanted.lastIndexOf('.').takeIf { it > 0 } ?: wanted.length
        for (n in 1..MAX_NAME_TRIES) {
            val name = if (n == 1) wanted else "${wanted.take(dot)} ($n)${wanted.drop(dot)}"
            val size = sizeOf(folder.newBuilder().addPathSegment(name).build(), auth) ?: return name
            if (n == 1 && length != null && size == length) return null
        }
        throw Failure(DownloadReason.FOLDER_UNAVAILABLE, 412)
    }

    /** The size of the file at [url], or null when there is none. */
    private suspend fun sizeOf(url: HttpUrl, auth: String?): Long? = try {
        call(url, auth, "HEAD") { it.header("Content-Length")?.toLongOrNull() ?: -1L }
    } catch (e: Failure) {
        if (e.status == 404) null else throw e
    }

    private fun configured(target: ServerDownloadTarget): DownloadServerProfile =
        profiles.byId(target.serverId) ?: throw Failure(DownloadReason.FOLDER_UNAVAILABLE)

    private fun authorization(profile: DownloadServerProfile, password: String?): String? =
        profile.username.takeIf { it.isNotBlank() }?.let { Credentials.basic(it, password.orEmpty(), Charsets.UTF_8) }

    private fun address(profile: DownloadServerProfile, folders: List<String> = emptyList()): HttpUrl {
        val root = profile.root.toHttpUrlOrNull() ?: throw Failure(DownloadReason.FOLDER_UNAVAILABLE)
        if (root.username.isNotEmpty() || root.password.isNotEmpty() || root.query != null || root.fragment != null ||
            folders.any { !validSegment(it) }) throw Failure(DownloadReason.FOLDER_UNAVAILABLE)
        return root.newBuilder().apply {
            encodedPath(root.encodedPath.trimEnd('/').ifEmpty { "/" })
            folders.forEach(::addPathSegment)
            addPathSegment("")
        }.build()
    }

    private suspend fun inspect(folder: HttpUrl, auth: String?): FolderInfo = call(folder, auth, "PROPFIND", PROPERTIES,
        mapOf("Depth" to "1")) { response ->
        if (response.code != 207) throw Failure(DownloadReason.FOLDER_UNAVAILABLE, response.code)
        val body = response.body.source()
        if (body.request(MAX_FOLDER_BYTES + 1L)) throw Failure(DownloadReason.FOLDER_UNAVAILABLE)
        readFolders(body.readUtf8())
    }

    private suspend fun <T> call(
        url: HttpUrl, auth: String?, method: String, data: RequestBody? = null,
        headers: Map<String, String> = emptyMap(), client: OkHttpClient = this.client, read: (Response) -> T,
    ): T = suspendCancellableCoroutine { continuation ->
        val request = Request.Builder().url(url).method(method, data).apply {
            if (auth != null) header("Authorization", auth)
            if (data == null && method != "HEAD") header("Content-Length", "0")
            headers.forEach { (key, value) -> header(key, value) }
        }.build()
        val handle = client.newCall(request)
        continuation.invokeOnCancellation { handle.cancel() }
        handle.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(Failure(DownloadReason.CONNECTION_LOST))
            override fun onResponse(call: Call, response: Response) {
                try {
                    continuation.resume(response.use {
                        if (!it.isSuccessful) throw Failure(when (it.code) {
                            507 -> DownloadReason.NO_SPACE
                            401 -> DownloadReason.HTTP_ERROR
                            403, 404, 405, 409, 412 -> DownloadReason.FOLDER_UNAVAILABLE
                            else -> if (it.code >= 500) DownloadReason.CONNECTION_LOST else DownloadReason.HTTP_ERROR
                        }, it.code)
                        read(it)
                    })
                } catch (e: Failure) { continuation.resumeWithException(e) }
                catch (_: Exception) { continuation.resumeWithException(Failure(DownloadReason.FOLDER_UNAVAILABLE)) }
            }
        })
    }

    internal data class Listed(val href: String, val collection: Boolean, val size: Long?, val modified: Long?)

    private data class FolderInfo(val entries: List<Listed>, val available: Long?)

    private fun readFolders(body: String): FolderInfo {
        val parser = Xml.newPullParser()
        parser.setInput(StringReader(body))
        val listed = readListing(parser)
        return FolderInfo(listed.first, listed.second)
    }

    companion object {
        /** A PROPFIND answer's entries and the free space it reports, from any namespace prefix the server uses. */
        internal fun readListing(parser: XmlPullParser): Pair<List<Listed>, Long?> {
            val entries = mutableListOf<Listed>()
            var space: Long? = null
            var href: String? = null
            var collection = false
            var size: Long? = null
            var modified: Long? = null
            while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.START_TAG) when (parser.name) {
                    "response" -> { href = null; collection = false; size = null; modified = null }
                    "href" -> href = parser.nextText()
                    "collection" -> collection = true
                    "getcontentlength" -> size = parser.nextText().trim().toLongOrNull()?.takeIf { it >= 0L }
                    "getlastmodified" -> modified = httpDate(parser.nextText().trim())
                    "quota-available-bytes" -> if (space == null) space = parser.nextText().toLongOrNull()?.takeIf { it >= 0L }
                }
                if (parser.eventType == XmlPullParser.END_TAG && parser.name == "response") {
                    href?.let { entries += Listed(it, collection, size.takeUnless { collection }, modified) }
                }
                parser.next()
            }
            return entries to space
        }

        private fun httpDate(value: String): Long? =
            runCatching { java.time.ZonedDateTime.parse(value, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()

        internal fun validSegment(value: String): Boolean = value.isNotBlank() && value !in setOf(".", "..") &&
            value.none { it in "/\\" || it.code < 32 }

        private val OCTETS = "application/octet-stream".toMediaType()
        private val EMPTY = ByteArray(0).toRequestBody(OCTETS)
        private val PROPERTIES = """<?xml version="1.0"?><propfind xmlns="DAV:"><prop><resourcetype/><getcontentlength/><getlastmodified/><quota-available-bytes/></prop></propfind>"""
            .toRequestBody("application/xml".toMediaType())
        private const val MAX_FOLDER_BYTES = 2L * 1024 * 1024
        private const val MAX_NAME_TRIES = 50
    }
}
