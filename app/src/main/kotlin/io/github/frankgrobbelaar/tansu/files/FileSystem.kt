package io.github.frankgrobbelaar.tansu.files

import io.github.frankgrobbelaar.tansu.servers.Secret
import io.github.frankgrobbelaar.tansu.servers.SecretLost
import io.github.frankgrobbelaar.tansu.servers.Secrets
import io.github.frankgrobbelaar.tansu.servers.Server
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.UnknownHostException
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/**
 * One place files live: the phone, an SMB share or an SFTP server. Screens and jobs only ever see
 * this interface. Paths are absolute within the file system and use `/` between names.
 *
 * Every call fails with a [FileSystemException]. The streams it hands out block, so they're used
 * off the main thread, and fail with [java.io.IOException] like any stream.
 */
interface FileSystem {
    /**
     * Whether a link to a folder can look like the folder itself, as Samba shows one. An id, where
     * the server gives one, tells a link back up from a folder, and what's listed in a link to a
     * folder elsewhere may say so ([Entry.isBehindLink]). Elsewhere a link shows as one.
     */
    val linksLookLikeFolders: Boolean
        get() = false

    /** What's in the folder at [path], in no particular order. */
    suspend fun list(path: String): List<Entry>

    /** The file or folder at [path], or null when there's nothing there. */
    suspend fun stat(path: String): Entry?

    /**
     * Reads the file at [path], starting [offset] bytes in. The caller closes the stream. A
     * server's asks for what's next before it's read: a lot of it when it's read in big pieces from
     * the first, as a copy is, and little when it's read a little at a time, as is best for what
     * may be left part-way.
     */
    suspend fun read(path: String, offset: Long = 0): InputStream

    /**
     * Writes a new file at [path]. Fails with Exists if something already has that name, which on
     * the phone and SMB ignores case, unless told to [replace] it.
     */
    suspend fun write(path: String, replace: Boolean = false): OutputStream

    /**
     * Writes into the file at [path] from [offset] on, keeping what's before it: for carrying on
     * with a file whose writing broke off. Fails with NotFound if there's no file there.
     */
    suspend fun writeAt(path: String, offset: Long): OutputStream

    suspend fun createFolder(path: String)

    /**
     * Moves [from] to [to] within this file system: a link itself, not what it leads to, or fails
     * with Link. Fails with Exists if [to] is taken, in any case on the phone and SMB, unless told
     * to [replace] the file there, in one step.
     */
    suspend fun rename(from: String, to: String, replace: Boolean = false)

    /**
     * Deletes the file, the empty folder or the link at [path]. A link's target stays, whatever it
     * is: where a server can't delete the link alone, this fails, with Link if that's known.
     */
    suspend fun delete(path: String)

    /**
     * Has the file or folder at [path] say it last changed at [modified], in milliseconds since the
     * epoch: for a copy to keep its original's date.
     */
    suspend fun setModified(path: String, modified: Long)

    /**
     * The most bytes a name in [folder] takes, in UTF-8, when the file system says; when it
     * doesn't, a name that's too long fails only as it's given.
     */
    suspend fun nameLimit(folder: String): Int? = null

    companion object {
        /**
         * How much at the end of a file whose writing broke off may have gaps, at most: a server
         * can be sent several pieces before it answers for the first, and any of them can be lost
         * with the connection.
         */
        const val UNSURE_END = 1024 * 1024
    }
}

/** A file or folder as Browse shows it. */
@Serializable
data class Entry(
    val name: String,
    val path: String,
    val isFolder: Boolean,
    /** Bytes for a file; 0 for a folder. */
    val size: Long,
    /**
     * When it last changed, in milliseconds since the epoch. For a folder, that's only when
     * something was last put straight into it, taken out or renamed.
     */
    val modified: Long,
    /** How many things a folder holds, when that's cheap to know. */
    val childCount: Int? = null,
    /** A link to somewhere else; [isFolder] and [size] are what it points to. */
    val isLink: Boolean = false,
    /**
     * What tells a folder apart however it's reached, when the file system says: an SMB server's
     * file id. Samba shows a link to a folder as the folder itself, so a folder inside one with the
     * same id is a link back up to it.
     */
    val id: String? = null,
    /**
     * When anything in a folder last changed, however deep, as far as tansu has looked
     * ([RememberingFileSystem]); null until it has.
     */
    @Transient val newest: Long? = null,
    /**
     * The folder it was listed in is a link to another, though the listing that one is in shows it
     * as a folder, as Samba does.
     */
    @Transient val isBehindLink: Boolean = false,
    /**
     * A folder beside it is this very one, under another name: one of the two is a link to the
     * other, as Samba shows it, and nothing says which.
     */
    @Transient val hasTwin: Boolean = false,
) {
    val isHidden: Boolean
        get() = isHiddenName(name)

    /** A folder with files of its own, rather than a link to one elsewhere. */
    val isOwnFolder: Boolean
        get() = isFolder && !isLink

    /** When it last changed as a person means it: a folder does as anything in it does. */
    val changed: Long?
        get() = if (isOwnFolder) newest else modified
}

/** Whether the folder these were listed in is a link that only shows as one from the inside. */
val List<Entry>.areBehindLink: Boolean
    get() = firstOrNull()?.isBehindLink == true

/** Names starting with a dot are hidden, as on Linux and Android. */
internal fun isHiddenName(name: String) = name.startsWith(".")

/** What the names of tansu's own files start with: a copy's, until it's whole. */
internal const val OWN_FILE = ".tansu-"

/**
 * A stream's failure that waiting won't fix, such as a full disk, as opposed to a dropped
 * connection. It carries the [refusal] to report.
 */
class StreamRefused(val refusal: FileSystemException) : IOException(refusal.message, refusal)

/**
 * Opens a stream for a caller that may stop waiting meanwhile, as Coil and Media3 often do: [open]
 * hands what it opened to the given function, and if the caller has gone by the time it's open,
 * it's closed rather than lost with its handle still open on the server.
 */
internal suspend fun <T : Closeable> openedFor(open: suspend (opened: (T) -> T) -> T): T {
    var stream: T? = null
    try {
        return open { it.also { opened -> stream = opened } }
    } catch (e: CancellationException) {
        stream?.let { withContext(NonCancellable + Dispatchers.IO) { closeQuietly(it) } }
        throw e
    }
}

/**
 * This stream, [offset] bytes in. One that can't get there, as a file that shrank meanwhile can't,
 * is closed before the failure goes on.
 */
internal fun InputStream.from(offset: Long): InputStream {
    try {
        if (offset > 0) skipNBytes(offset)
    } catch (e: IOException) {
        close()
        throw e
    }
    return this
}

/** Closes what nobody will read: its failing to close has no one to tell. */
private fun closeQuietly(stream: Closeable) {
    try {
        stream.close()
    } catch (_: IOException) {
        // Its connection is gone already, and the server lets go of it with that.
    }
}

/**
 * A server's identity key: its [algorithm] as SSH names it, `ssh-ed25519` say, and the fingerprint
 * it's shown and pinned by.
 */
data class HostKey(val algorithm: String, val fingerprint: String) {
    /** The kind of key, as it's shown: `ssh-ed25519` is ED25519, `ecdsa-sha2-nistp256` ECDSA. */
    val type: String
        get() = algorithm.removePrefix("ssh-").substringBefore('-').uppercase()
}

/** What went wrong reaching a file system, in terms the UI can put into words. */
sealed class FileSystemException(message: String, cause: Throwable? = null) :
    Exception(message, cause) {
    /** Tansu isn't allowed in: no All files access, or a folder the server keeps closed. */
    class AccessDenied(path: String) : FileSystemException("No access to $path")

    /** The folder or file isn't there (any more). */
    class NotFound(path: String) : FileSystemException("Nothing at $path")

    /** Something with that name is already there. */
    class Exists(path: String) : FileSystemException("Already at $path")

    /** The phone or server is full. */
    class NoSpace(path: String) : FileSystemException("No space for $path")

    /** The storage or server failed to read it, for a reason with no better name. */
    class Unreadable(path: String, cause: Throwable? = null) :
        FileSystemException("Can't read $path", cause)

    /** The server didn't answer: wrong name, switched off, or Tailscale is off. */
    class Unreachable(val host: String, cause: Throwable? = null) :
        FileSystemException("Can't reach $host", cause) {
        /** What the network said about it, as far as it said anything. */
        val why: Why = whyOf(cause)

        enum class Why {
            /** Nothing came back in time: switched off, asleep, or out of reach. */
            NoAnswer,
            /** No server has that name: mistyped, or a Tailscale name with Tailscale off. */
            UnknownName,
            /** The server is there, but nothing on it takes connections on that port. */
            Refused,
        }
    }

    /** The server turned the username, password or key down. */
    class AuthFailed(val host: String, cause: Throwable? = null) :
        FileSystemException("$host turned the login down", cause)

    /** The private key can't be read: not a key, or the passphrase is wrong. */
    class BadKey(cause: Throwable? = null) : FileSystemException("Unreadable private key", cause)

    /** The private key signs only with a security key plugged in, which tansu can't ask for. */
    class SecurityKeyNeeded : FileSystemException("A key that needs a security key")

    /**
     * The SMB server won't let guests in: its guest account is off, say, or it signs every
     * connection, as Windows 11's does, which a guest can't.
     */
    class GuestRefused(val host: String, cause: Throwable? = null) :
        FileSystemException("$host doesn't let guests in", cause)

    /**
     * The SMB server let the login in only as a guest, as Samba does a username it doesn't know
     * with `map to guest = bad user`: the username is likely mistyped, and a guest's access isn't
     * what was asked for.
     */
    class LetInAsGuest(val host: String, cause: Throwable? = null) :
        FileSystemException("$host let the login in only as a guest", cause)

    /**
     * Tansu and the SFTP server have no way of connecting in common: no key exchange, cipher or the
     * like that both take.
     */
    class Incompatible(val host: String, cause: Throwable? = null) :
        FileSystemException("Nothing in common to connect to $host with", cause)

    /**
     * Connecting to [host] failed in a way nobody foresaw, neither the network nor a refusal, as
     * when smbj or sshj trips over something. Trying again at once won't help; [detail] says what
     * it was, for whoever looks into it.
     */
    class Unexpected(val host: String, cause: Throwable) :
        FileSystemException("Connecting to $host failed unexpectedly", cause) {
        val detail: String = detailOf(cause)
    }

    /**
     * What's there is a link, and the server would have done what was asked to what it leads to, as
     * Samba 4.20 and 4.21 would delete or rename that instead.
     */
    class Link(path: String) : FileSystemException("A link at $path")

    /** The name is longer than the file system takes: on the phone, more than 255 bytes. */
    class NameTooLong(path: String) : FileSystemException("Name too long: $path")

    /** The SMB share named for this drawer isn't on the server. */
    class ShareMissing(val share: String) : FileSystemException("No share called $share")

    /** The first connection to an SFTP server: its key needs checking before it's trusted. */
    class HostKeyUnknown(val key: HostKey) : FileSystemException("New key ${key.fingerprint}")

    /** An SFTP server presented a different key from the one pinned when it was added. */
    class HostKeyChanged(val trusted: String, val presented: HostKey) :
        FileSystemException("Key changed from $trusted to ${presented.fingerprint}")
}

/** How long a server has to take a connection: one reached through Tailscale may be waking up. */
internal const val CONNECT_TIMEOUT_MILLIS = 20_000

/** How long a server has to answer each call: a NAS whose disks were asleep takes a while. */
internal const val ANSWER_TIMEOUT_MILLIS = 30_000

/** What [e] was, in a line: its kind, and what it says. */
internal fun detailOf(e: Throwable): String =
    listOfNotNull(e.javaClass.simpleName, e.message).joinToString(": ")

/**
 * What a library's own failure [e], not the server answering no, means for [host]. On a connection
 * that's up, it's the connection breaking under it. While [connecting], only one with the network's
 * failure behind it is, as when smbj wraps a broken connection in its own; anything else is
 * [FileSystemException.Unexpected], which trying again won't help.
 */
internal fun runtimeFailureOf(
    e: RuntimeException,
    host: String,
    connecting: Boolean,
): FileSystemException {
    val network =
        generateSequence(e.cause) { it.cause }.any { it is IOException || it is TimeoutException }
    return if (connecting && !network) FileSystemException.Unexpected(host, e)
    else FileSystemException.Unreachable(host, e)
}

/** What [cause], or what's behind it, says about why a server couldn't be reached. */
private fun whyOf(cause: Throwable?): FileSystemException.Unreachable.Why =
    generateSequence(cause) { it.cause }
        .firstNotNullOfOrNull { e ->
            when {
                e is UnknownHostException -> FileSystemException.Unreachable.Why.UnknownName
                // Android and Java both say "Connection refused", Android with ECONNREFUSED.
                e is ConnectException &&
                    e.message.orEmpty().contains("refused", ignoreCase = true) ->
                    FileSystemException.Unreachable.Why.Refused
                else -> null
            }
        } ?: FileSystemException.Unreachable.Why.NoAnswer

/** [parent] and [name] joined with one `/`. */
fun join(parent: String, name: String) =
    if (parent.endsWith('/')) parent + name else "$parent/$name"

/** The folder holding [path]. */
fun parentOf(path: String): String = path.substringBeforeLast('/').ifEmpty { "/" }

/** The last name in [path]. */
fun nameOf(path: String): String = path.substringAfterLast('/')

/** Whether [this] path is [root] or somewhere inside it. */
internal fun String.isWithin(root: String) =
    this == root || startsWith(if (root.endsWith('/')) root else "$root/")

/** The secret that signs in to [server]. One that can't be opened is a login to enter again. */
internal suspend fun secretOf(secrets: Secrets, server: Server): Secret =
    try {
        secrets.read(server.id)
    } catch (e: SecretLost) {
        throw FileSystemException.AuthFailed(server.host, e)
    }
