package io.github.frankgrobbelaar.tansu.files

import android.system.ErrnoException
import android.system.Os
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.DirectoryIteratorException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.name
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * The phone's own storage, read with `java.nio` under All files access. [namemax] is the most bytes
 * a name in a folder takes, as `statvfs` says: Android's FUSE passes on the disk's own limit.
 */
class LocalFileSystem(
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val namemax: (String) -> Long = { Os.statvfs(it).f_namemax },
) : FileSystem {

    override suspend fun list(path: String): List<Entry> =
        withContext(io) {
            mapErrors(path) {
                Files.newDirectoryStream(Paths.get(path)).use { children ->
                    // A big folder takes a while: stop as soon as nobody wants the listing.
                    children.mapNotNull { child ->
                        ensureActive()
                        entryOf(child)
                    }
                }
            }
        }

    override suspend fun stat(path: String): Entry? =
        withContext(io) { mapErrors(path) { entryOf(Paths.get(path), counted = false) } }

    override suspend fun nameLimit(folder: String): Int? =
        withContext(io) {
            try {
                namemax(folder).toInt()
            } catch (_: ErrnoException) {
                // Not known, as for a folder that isn't there: a name too long fails as it's given.
                null
            }
        }

    override suspend fun read(path: String, offset: Long): InputStream = openedFor { opened ->
        withContext(io) {
            mapErrors(path) {
                opened(Files.newInputStream(Paths.get(path))).from(offset)
            }
        }
    }

    override suspend fun write(path: String, replace: Boolean): OutputStream = openedFor { opened ->
        withContext(io) {
            mapErrors(path) {
                val options =
                    if (replace)
                        arrayOf(StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)
                    else arrayOf(StandardOpenOption.CREATE_NEW)
                opened(LocalOutput(Files.newOutputStream(Paths.get(path), *options), path))
            }
        }
    }

    override suspend fun writeAt(path: String, offset: Long): OutputStream = openedFor { opened ->
        withContext(io) {
            mapErrors(path) {
                val channel = FileChannel.open(Paths.get(path), StandardOpenOption.WRITE)
                opened(LocalOutput(Channels.newOutputStream(channel.position(offset)), path))
            }
        }
    }

    override suspend fun createFolder(path: String) {
        withContext(io) { mapErrors(path) { Files.createDirectory(Paths.get(path)) } }
    }

    override suspend fun rename(from: String, to: String, replace: Boolean) {
        val source = Paths.get(from)
        val target = Paths.get(to)
        withContext(io) {
            mapErrors(to) {
                when {
                    // An atomic move is one rename(2): the old file is replaced, never first
                    // removed.
                    replace -> Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
                    sameButForCase(source, target) -> recase(source, target)
                    else -> Files.move(source, target)
                }
            }
            if (replace) dateAnew(target)
        }
    }

    /** Whether [source] is to get the name it has in other letters, [target], big or small. */
    private fun sameButForCase(source: Path, target: Path): Boolean =
        source.toString().equals(target.toString(), ignoreCase = true) &&
            Files.exists(target) &&
            Files.isSameFile(source, target)

    /**
     * Renames [source] to [target], which the phone takes for the same name and so leaves as it is:
     * it goes by way of another name, one that shows, should tansu be ended in between.
     */
    private fun recase(source: Path, target: Path) {
        val between =
            generateSequence(1) { it + 1 }
                .map { source.resolveSibling("$it ${source.fileName}") }
                .first { Files.notExists(it) }
        Files.move(source, between)
        try {
            Files.move(between, target)
        } catch (e: IOException) {
            Files.move(between, source)
            throw e
        }
    }

    /**
     * Gives [file], which has just taken another's place, the date it already has. Android's list
     * of media, which Gallery shows, would otherwise go on saying the other's, as seen on Android
     * 17, and an app that tells pictures apart by it could go on showing the old one.
     */
    private fun dateAnew(file: Path) {
        try {
            Files.setLastModifiedTime(file, Files.getLastModifiedTime(file))
        } catch (_: IOException) {
            // The file's there, under its name: only what that list says of it is at stake.
        }
    }

    override suspend fun delete(path: String) {
        withContext(io) { mapErrors(path) { Files.delete(Paths.get(path)) } }
    }

    override suspend fun setModified(path: String, modified: Long) {
        withContext(io) {
            mapErrors(path) {
                Files.setLastModifiedTime(Paths.get(path), FileTime.fromMillis(modified))
            }
        }
    }

    /** An entry for [file], or nothing when it vanished or can't be read since it was listed. */
    private fun entryOf(file: Path, counted: Boolean = true): Entry? =
        try {
            val own =
                Files.readAttributes(
                    file,
                    BasicFileAttributes::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                )
            // A link shows as what it points to.
            val attributes =
                if (own.isSymbolicLink) Files.readAttributes(file, BasicFileAttributes::class.java)
                else own
            Entry(
                name = file.name,
                path = file.invariantSeparatorsPathString,
                isFolder = attributes.isDirectory,
                size = if (attributes.isDirectory) 0 else attributes.size(),
                modified = attributes.lastModifiedTime().toMillis(),
                childCount =
                    if (attributes.isDirectory && counted && !own.isSymbolicLink) childCount(file)
                    else null,
                isLink = own.isSymbolicLink,
            )
        } catch (_: IOException) {
            null
        }

    /** What a folder holds as Browse shows it, so hidden files aren't counted. */
    private fun childCount(folder: Path): Int? =
        try {
            Files.newDirectoryStream(folder).use { children ->
                children.count { !isHiddenName(it.name) }
            }
        } catch (_: IOException) {
            null
        } catch (_: DirectoryIteratorException) {
            null
        }

    /** Turns `java.nio`'s failures into the ones the UI explains. */
    private inline fun <T> mapErrors(path: String, block: () -> T): T =
        try {
            block()
        } catch (_: AccessDeniedException) {
            throw FileSystemException.AccessDenied(path)
        } catch (_: NoSuchFileException) {
            throw FileSystemException.NotFound(path)
        } catch (_: NotDirectoryException) {
            throw FileSystemException.NotFound(path)
        } catch (_: FileAlreadyExistsException) {
            throw FileSystemException.Exists(path)
        } catch (e: DirectoryNotEmptyException) {
            throw FileSystemException.Unreadable(path, e)
        } catch (e: IOException) {
            throw localFailureOf(e, path)
        } catch (e: DirectoryIteratorException) {
            throw FileSystemException.Unreadable(path, e)
        }

    /** A file being written, with a full phone said as one rather than as a broken stream. */
    private class LocalOutput(out: OutputStream, private val path: String) :
        FilterOutputStream(out) {
        override fun write(b: Int) = refusals { out.write(b) }

        override fun write(b: ByteArray, off: Int, len: Int) = refusals { out.write(b, off, len) }

        override fun flush() = refusals { out.flush() }

        override fun close() = refusals { super.close() }

        private inline fun refusals(block: () -> Unit) {
            try {
                block()
            } catch (e: IOException) {
                throw if (e.message?.contains(NO_SPACE) == true) {
                    StreamRefused(FileSystemException.NoSpace(path))
                } else {
                    e
                }
            }
        }
    }
}

/** How Linux words ENOSPC. */
private const val NO_SPACE = "No space left"

/** How Linux words ENAMETOOLONG. */
private const val NAME_TOO_LONG = "File name too long"

/**
 * What `java.nio`'s failure [e] at [path] means, for the failures it says only in words: a full
 * phone, or a name longer than the phone takes, as one from a server can be. Anything else is a
 * file that couldn't be read or written.
 */
internal fun localFailureOf(e: IOException, path: String): FileSystemException {
    val words = e.message.orEmpty()
    return when {
        NO_SPACE in words -> FileSystemException.NoSpace(path)
        NAME_TOO_LONG in words -> FileSystemException.NameTooLong(path)
        else -> FileSystemException.Unreadable(path, e)
    }
}
