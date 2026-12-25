package tv.own.owntv.core.recording

import android.content.Context
import android.provider.DocumentsContract
import tv.own.owntv.core.download.DownloadReasons
import tv.own.owntv.core.model.DownloadReason
import tv.own.owntv.core.storage.MediaRoot
import tv.own.owntv.core.storage.MediaTarget
import java.io.File
import java.io.IOException
import java.io.OutputStream

/** Writing failed: the disk's or the server's fault, never the channel's. */
internal class WriteFailure(override val cause: Exception) : IOException(cause.message, cause)

/** The other files of one recording, found by name beside its first (see [RecordingRules.partName]). */
internal class RecordingParts(private val context: Context, private val first: MediaTarget) {

    /** The files after the first, in order. */
    fun others(): List<MediaTarget> =
        generateSequence(2) { it + 1 }
            .map { number -> EXTENSIONS.firstNotNullOfOrNull { sibling(name(number, it))?.takeIf(MediaTarget::exists) } }
            .takeWhile { it != null }.filterNotNull().toList()

    fun create(number: Int, extension: String): MediaTarget? {
        val name = name(number, extension)
        if (first is MediaTarget.Path) return MediaTarget.Path(File(first.file.parentFile, name))
        return createNamed(name)
    }

    private fun createNamed(name: String): MediaTarget? {
        val uri = (first as? MediaTarget.Document)?.uri ?: return null
        return runCatching {
            val folder = DocumentsContract.buildDocumentUriUsingTree(uri, folderOf(uri) ?: return null)
            DocumentsContract.createDocument(context.contentResolver, folder, MediaRoot.mimeOf(name), name)
        }.getOrNull()?.let { MediaTarget.Document(context, it) }
    }

    /**
     * [target] under an `.mp4` name. A file must still be empty; a document is renamed as it is, and has another
     * address afterwards. It keeps its name when the folder will not rename it, or has a file of that name already.
     */
    fun asMp4(target: MediaTarget): MediaTarget {
        val name = RecordingRules.muxedNameOf(target.displayName)
        return when (target) {
            is MediaTarget.Path -> MediaTarget.Path(File(target.file.parentFile, name)).also { target.delete() }
            is MediaTarget.Document -> {
                val named = sibling(name)
                if (named?.exists() == true) return target
                val size = target.length()
                val answer = runCatching { DocumentsContract.renameDocument(context.contentResolver, target.uri, name) }
                    .getOrNull()?.let { MediaTarget.Document(context, it) }
                // What the folder answers is not always what it did: the address that leads to the file counts.
                listOfNotNull(target, answer, named).firstOrNull { it.exists() && it.length() == size } ?: target
            }
            else -> target
        }
    }

    /**
     * The first document under the `.mp4` name it got, when the app died before that was written down; [bytes]
     * is its size, noted before the renaming. Another recording can have the same name, and so can a copy the
     * user made: only a file of exactly that size is taken for this one.
     */
    fun renamed(bytes: Long): MediaTarget? {
        if (first !is MediaTarget.Document || bytes <= 0 || first.exists()) return null
        return sibling(RecordingRules.muxedNameOf(first.displayName))?.takeIf { it.length() == bytes }
    }

    /**
     * The first file, made anew when it is a document that is gone: two recordings of the same name share one
     * until the first of them gets its `.mp4` name. Only a document has to be there before it is written.
     */
    fun thereAgain(): MediaTarget {
        if (first !is MediaTarget.Document || first.exists()) return first
        return createNamed(first.displayName) ?: first
    }

    private fun name(number: Int, extension: String) = RecordingRules.partName(first.displayName, number, extension)

    private fun sibling(name: String): MediaTarget? {
        if (first is MediaTarget.Path) return MediaTarget.Path(File(first.file.parentFile, name))
        val uri = (first as? MediaTarget.Document)?.uri ?: return null
        return runCatching {
            MediaTarget.Document(context, DocumentsContract.buildDocumentUriUsingTree(uri, "${folderOf(uri)}/$name"))
        }.getOrNull()
    }

    private fun folderOf(document: android.net.Uri): String? =
        DocumentsContract.getDocumentId(document).takeIf { '/' in it }?.substringBeforeLast('/')

    private companion object {
        val EXTENSIONS = listOf("ts", "mp4")
    }
}

/**
 * The file a recording is being written to, and the next one when a single file will not do: the drive
 * takes no larger one (FAT32 ends at 4 GB), or the stream changed in a way one file cannot hold.
 *
 * Every error of the file comes out as [WriteFailure], so that a full or missing drive is never taken for
 * a channel that dropped. [parts] is null where there can be only one file (a stream written straight onto
 * a share); [first] then takes everything.
 */
internal class RecordingOutput(
    first: MediaTarget,
    private val parts: RecordingParts?,
    private val limitBytes: Long? = null,
    private val open: (MediaTarget) -> OutputStream = { it.openOutput(append = true) },
) {
    /** What the recording's row points at. Changes its name once, when the stream turns out to be MP4. */
    var first: MediaTarget = first
        private set

    /** The file being written. After a restart, the last one there is. */
    private var current: MediaTarget = first
    private var number = 1
    private var earlier = 0L
    private var size: Long
    private var out: OutputStream? = null
    private var initSegment: ByteArray? = null
    private var segmentStart: Long? = null

    init {
        parts?.others()?.forEach {
            earlier += current.length()
            current = it
            number++
        }
        size = current.length()
    }

    /** All of the recording's files together. */
    val totalBytes: Long get() = earlier + size

    fun usableSpace(): Long = current.usableSpace()

    /** Time for the next file, at the next place one can begin. */
    val isFull: Boolean get() = limitBytes != null && size >= limitBytes

    /** No good place came in time. */
    val isOverfull: Boolean get() = limitBytes != null && size >= limitBytes + OVERFULL_MARGIN_BYTES

    /** What follows is MPEG-TS, or anything else that plays from wherever it starts. */
    fun beginStream() {
        if (initSegment != null || (size > 0 && current.displayName.endsWith(MP4))) {
            initSegment = null
            nextPart("ts")
        }
    }

    /**
     * What follows are fragments that need [header] in front. A second header in one file is something no
     * player can be trusted with, so other bytes than before begin a new one. So does a file left by an
     * earlier run: whether its last fragment is whole is not known.
     */
    fun beginFragments(header: ByteArray) {
        if (initSegment?.contentEquals(header) == true) return
        initSegment = null
        if (size > 0) {
            nextPart("mp4")
        } else if (parts != null && !current.displayName.endsWith(MP4)) {
            current = parts.asMp4(current).also { if (number == 1) first = it }
            size = current.length()
            if (size > 0) nextPart("mp4") // left by an earlier try
        }
        initSegment = header
        append(header, 0, header.size)
        close()
    }

    /** The segment that broke off is in this file; false once another file was begun. */
    val canResume: Boolean get() = parts == null || segmentStart != null

    fun beginSegment(resumed: Boolean) {
        if (!resumed && isFull) nextPart()
        if (!resumed || segmentStart == null) segmentStart = size
    }

    fun endSegment() = close()

    fun write(bytes: ByteArray, offset: Int, length: Int) {
        val before = size
        try {
            append(bytes, offset, length)
        } catch (e: WriteFailure) {
            if (DownloadReasons.ofError(e) != DownloadReason.FILE_TOO_LARGE || parts == null || before == 0L) throw e
            // A file that takes no more takes the segment's first part with it: moved, so the next file
            // begins with a whole one.
            val old = current
            val from = segmentStart ?: before
            nextPart()
            segmentStart = size
            copy(old, from, before)
            append(bytes, offset, length)
        }
    }

    /** Goes on in a new file, with the header in front when the stream has one. */
    fun nextPart(extension: String = if (initSegment != null) "mp4" else "ts") {
        close()
        earlier += size
        current = parts?.create(++number, extension) ?: throw WriteFailure(IOException("no further file can be made"))
        size = 0
        segmentStart = null
        android.util.Log.i("RecordingEngine", "recording goes on in file $number")
        initSegment?.let { append(it, 0, it.size) }
    }

    private fun copy(from: MediaTarget, start: Long, end: Long) {
        if (end <= start) return
        val buffer = ByteArray(COPY_BYTES)
        from.openInput().use { input ->
            var skip = start
            while (skip > 0) skip -= input.skip(skip).also { if (it <= 0) return }
            var left = end - start
            while (left > 0) {
                val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                if (n < 0) return
                append(buffer, 0, n)
                left -= n
            }
        }
    }

    private fun append(bytes: ByteArray, offset: Int, length: Int) = writing {
        val stream = out ?: open(current).also { out = it }
        stream.write(bytes, offset, length)
        size += length
    }

    fun close() {
        val stream = out ?: return
        out = null
        writing { stream.close() }
    }

    private inline fun writing(block: () -> Unit) = try {
        block()
    } catch (e: IOException) {
        throw WriteFailure(e)
    } catch (e: RuntimeException) {
        // A share's library and a document's provider report their errors this way.
        throw WriteFailure(e)
    }

    private companion object {
        const val MP4 = ".mp4"
        const val COPY_BYTES = 128 * 1024
        const val OVERFULL_MARGIN_BYTES = 100_000_000L
    }
}
