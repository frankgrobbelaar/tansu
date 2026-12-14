package io.github.frankgrobbelaar.tansu.files

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Copies files from a server into tansu's cache, so another app can open or share them: other apps
 * can't read a server, only a file on the phone. Each fetch replaces the last one's files. A copy
 * is named as its file is, cut to fit if need be: it's only lent to the other app.
 */
class Fetcher(private val cache: File, private val io: CoroutineDispatcher = Dispatchers.IO) {

    /** Fetches [entries] from [files] one after another, telling [progress] the bytes so far. */
    suspend fun fetch(
        files: FileSystem,
        entries: List<Entry>,
        progress: (Long) -> Unit,
    ): List<File> =
        withContext(io) {
            val folder =
                File(cache, FOLDER).apply {
                    deleteRecursively()
                    mkdirs()
                }
            var done = 0L
            entries.mapIndexed { index, entry ->
                // Each in a folder of its own: two names cut to fit can come out the same.
                val target = File(File(folder, "$index").apply { mkdirs() }, fitted(entry.name))
                try {
                    files.read(entry.path).use { input ->
                        target.outputStream().use { output ->
                            val buffer = ByteArray(CHUNK)
                            while (true) {
                                ensureActive()
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                done += read
                                progress(done)
                            }
                        }
                    }
                } catch (e: StreamRefused) {
                    // The server said no, as to a file this login can't read: say why.
                    throw e.refusal
                } catch (e: IOException) {
                    // Opening the copy and closing either side included, as a connection that
                    // drops as its file closes does.
                    throw FileSystemException.Unreadable(entry.path, e)
                }
                target
            }
        }

    companion object {
        /** The cache folder fetched files go in; the FileProvider shares it as "fetched". */
        const val FOLDER = "fetched"
        private const val CHUNK = 256 * 1024
    }
}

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
