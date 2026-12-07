package tv.own.owntv.core.download

import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * Where a server download goes, stored in the download row's `filePath`: the saved server, the
 * folders under its root, and the file name. [localDir] is where the same download goes on this
 * device if the user switches it to local. [id] names the partial file on the share.
 */
internal data class ServerDownloadTarget(
    val serverId: String,
    val folders: List<String>,
    val fileName: String,
    val localDir: String,
    val id: UUID = UUID.randomUUID(),
) {
    fun store(): String = PREFIX + JSONObject().put("server", serverId).put("folders", JSONArray(folders))
        .put("name", fileName).put("local", localDir).put("id", id.toString()).toString()

    /** The partial upload's name: hidden, and with an extension no media library scans. */
    val partialName: String get() = ".owntv-$id.part"

    companion object {
        const val PREFIX = "server-download:"

        fun read(stored: String?): ServerDownloadTarget? {
            if (!isServerDownload(stored)) return null
            return runCatching {
                val json = JSONObject(requireNotNull(stored).removePrefix(PREFIX))
                val array = json.getJSONArray("folders")
                ServerDownloadTarget(json.getString("server"), (0 until array.length()).map(array::getString),
                    json.getString("name"), json.optString("local"), UUID.fromString(json.getString("id")))
                    .takeIf { DownloadServer.validSegment(it.fileName) && it.folders.all(DownloadServer::validSegment) }
            }.getOrNull()
        }
    }
}

fun isServerDownload(stored: String?): Boolean = stored?.startsWith(ServerDownloadTarget.PREFIX) == true
