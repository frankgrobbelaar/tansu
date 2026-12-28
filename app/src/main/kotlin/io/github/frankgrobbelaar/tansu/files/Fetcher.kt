package io.github.frankgrobbelaar.tansu.files

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Copies files from a server into tansu's cache: for another app to open or share, as other apps
 * can't read a server, only a file on the phone, and for pictures to be shown from. Copies are
 * kept, up to [room] bytes of them, so what was opened before opens at once. A copy is named as its
 * file is, cut to fit if need be: it's only lent to the other app.
 */
class Fetcher(
    cache: File,
    private val room: Long = ROOM,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    /** Where copies are kept, each in a folder of its own: two names cut to fit can be the same. */
    private val folder = File(cache, FOLDER)

    /** The folders of what [fetch] last brought: whoever it was for may still be reading it. */
    @Volatile private var lent = emptySet<File>()

    /**
     * Where a copy is until it's whole. Emptied, before it's first used, of any that a process that
     * ended mid-way left.
     */
    private val scratch = lazy { File(cache, SCRATCH).apply { deleteRecursively() } }

    /**
     * Fetches [entries] from [drawer] one after another, telling [progress] the bytes so far, to
     * open or share them. The app they go to says nothing of when it's done with them, so they stay
     * till others are fetched this way.
     */
    suspend fun fetch(
        drawer: Drawer,
        entries: List<Entry>,
        progress: (Long) -> Unit = {},
    ): List<File> {
        val copies = copiesOf(drawer, entries, BIG_PIECE, emptySet(), progress)
        lent = copies.mapNotNull { it.parentFile }.toSet()
        return copies
    }

    /** Fetches [picture] from [drawer] to be shown from, unless it's swiped past before it's in. */
    suspend fun fetchPicture(drawer: Drawer, picture: Entry): File =
        copiesOf(drawer, listOf(picture), SMALL_PIECE, lent) {}.single()

    /**
     * Copies of [entries], read [pieceBytes] at a time. One that's kept will do, if the server says
     * its file hasn't changed since. What's [lent] doesn't make way for them.
     */
    private suspend fun copiesOf(
        drawer: Drawer,
        entries: List<Entry>,
        pieceBytes: Int,
        lent: Set<File>,
        progress: (Long) -> Unit,
    ): List<File> =
        withContext(io) {
            val current = entries.map { asItIsNow(drawer, it) }
            val toCome = current.filter { keptCopy(drawer, it) == null }
            makeRoom(toCome.sumOf { it.size }, current.map { folderFor(drawer, it) }, lent)
            var done = 0L
            current.map { entry ->
                val before = done
                val copy =
                    keptCopy(drawer, entry)
                        ?: bring(drawer, entry, pieceBytes) { progress(before + it) }
                done += copy.length()
                progress(done)
                // Its folder says when it was last wanted.
                copy.also { it.parentFile?.setLastModified(System.currentTimeMillis()) }
            }
        }

    /** Lets every copy go, as when a server is removed. */
    suspend fun clear() {
        withContext(io) { folder.deleteRecursively() }
    }

    /** [listed] as the server has it now, which only matters if there's a copy that might do. */
    private suspend fun asItIsNow(drawer: Drawer, listed: Entry): Entry =
        if (keptCopy(drawer, listed) == null) listed
        else drawer.fileSystem.stat(listed.path) ?: throw FileSystemException.NotFound(listed.path)

    private fun keptCopy(drawer: Drawer, entry: Entry): File? = copyIn(folderFor(drawer, entry))

    /** Where a copy of [entry] is kept. Its size and date tell a changed file apart. */
    private fun folderFor(drawer: Drawer, entry: Entry): File {
        val version = "${drawer.id}:${entry.path}:${entry.size}:${entry.modified}"
        return File(folder, UUID.nameUUIDFromBytes(version.toByteArray()).toString())
    }

    private fun copyIn(folder: File): File? = folder.listFiles()?.singleOrNull()

    /** Copies [entry] to the phone, whole or not at all, telling [progress] its bytes so far. */
    private suspend fun bring(
        drawer: Drawer,
        entry: Entry,
        pieceBytes: Int,
        progress: (Long) -> Unit,
    ): File {
        val half = File(scratch.value, UUID.randomUUID().toString())
        try {
            half.mkdirs()
            val copy = File(half, fitted(entry.name))
            // A big one for another app would hold up what's browsed, once it's cancelled.
            val isBig = pieceBytes == BIG_PIECE && entry.size > BIG_FILE
            val files = if (isBig) drawer.fileSystem.forTransfer() else drawer.fileSystem
            files.read(entry.path).use { it.saveTo(copy, pieceBytes, progress) }
            // One that has changed since it was listed, or has no date to tell, isn't found again.
            val isKnown = copy.length() == entry.size && entry.modified > 0
            val kept = if (isKnown) folderFor(drawer, entry) else File(folder, half.name)
            return putAway(copy, kept)
        } catch (e: StreamRefused) {
            // The server said no, as to a file this login can't read: say why.
            throw e.refusal
        } catch (e: IOException) {
            // Opening the copy and closing either side included, as a connection that drops as its
            // file closes does.
            throw FileSystemException.Unreadable(entry.path, e)
        } finally {
            half.deleteRecursively()
        }
    }

    /** Moves [copy]'s folder to [kept], unless another fetch has brought the same one by now. */
    @Synchronized
    private fun putAway(copy: File, kept: File): File {
        copyIn(kept)?.let {
            return it
        }
        kept.deleteRecursively()
        folder.mkdirs()
        Files.move(checkNotNull(copy.parentFile).toPath(), kept.toPath())
        return File(kept, copy.name)
    }

    /**
     * Makes room for [bytes] more: those wanted longest ago go first, but none of the [spared].
     * What's [lent] stays too, and takes up none of the room.
     */
    private fun makeRoom(bytes: Long, spared: List<File>, lent: Set<File>) {
        class Kept(val folder: File) {
            val wanted = folder.lastModified()
            val bytes = copyIn(folder)?.length() ?: 0
        }
        val all = folder.listFiles().orEmpty().filterNot { it in lent }.map(::Kept)
        var over = all.sumOf { it.bytes } + bytes - room
        for (kept in all.filterNot { it.folder in spared }.sortedBy { it.wanted }) {
            if (over <= 0) return
            kept.folder.deleteRecursively()
            over -= kept.bytes
        }
    }

    companion object {
        /** The cache folder copies are kept in; the FileProvider shares it as "fetched". */
        const val FOLDER = "fetched"
        private const val SCRATCH = "fetching"

        /** Room for some 100 photos. */
        private const val ROOM = 512L * 1024 * 1024
    }
}

/**
 * Saves the rest of this stream to [file], [pieceBytes] at a time, telling [progress] the bytes so
 * far, and stops as soon as nobody wants it.
 */
internal suspend fun InputStream.saveTo(
    file: File,
    pieceBytes: Int,
    progress: (Long) -> Unit = {},
) {
    val buffer = ByteArray(pieceBytes)
    var done = 0L
    file.outputStream().use { output ->
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
            done += read
            progress(done)
        }
    }
}

/** What's read at a time of a file that's waited for, so it's asked for far ahead. */
private const val BIG_PIECE = 256 * 1024

/** What makes a file worth a connection of its own, which takes a moment to make. */
private const val BIG_FILE = 4 * 1024 * 1024L

/**
 * What's read at a time of a picture, which may be swiped or scrolled past before it's in, so not
 * much more than half a megabyte is on its way then: whatever's wanted next waits behind it.
 */
internal const val SMALL_PIECE = 32 * 1024

/** The most bytes a name takes on the phone. */
private const val NAME_BYTES = 255

/** The longest extension a name keeps as it's cut: a file's, such as ".jpeg", is short. */
private const val EXTENSION_CHARS = 16

/**
 * [name], cut to the bytes a name on the phone can take, keeping its extension, so the right app
 * opens it, and every character whole. A server's names can be longer: a Windows share takes 255
 * characters, and in Japanese, say, each is three bytes.
 */
internal fun fitted(name: String): String {
    if (name.toByteArray().size <= NAME_BYTES) return name
    val dot = name.lastIndexOf('.')
    val extension = if (dot > 0 && name.length - dot <= EXTENSION_CHARS) name.substring(dot) else ""
    var room = NAME_BYTES - extension.toByteArray().size
    val stem = StringBuilder()
    for (point in name.dropLast(extension.length).codePoints().toArray()) {
        room -= String(Character.toChars(point)).toByteArray().size
        if (room < 0) break
        stem.appendCodePoint(point)
    }
    return stem.toString() + extension
}
