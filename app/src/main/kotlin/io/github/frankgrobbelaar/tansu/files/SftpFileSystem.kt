package io.github.frankgrobbelaar.tansu.files

import com.hierynomus.sshj.userauth.fido.SecurityKeyPrivateKey
import io.github.frankgrobbelaar.tansu.servers.Secret
import io.github.frankgrobbelaar.tansu.servers.Secrets
import io.github.frankgrobbelaar.tansu.servers.Server
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.PublicKey
import java.util.Base64
import java.util.EnumSet
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.schmizz.concurrent.Promise
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.DisconnectReason
import net.schmizz.sshj.common.KeyType
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.PacketType
import net.schmizz.sshj.sftp.RemoteFile
import net.schmizz.sshj.sftp.RenameFlags
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPException
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import net.schmizz.sshj.userauth.UserAuthException
import net.schmizz.sshj.userauth.keyprovider.KeyProvider
import net.schmizz.sshj.userauth.password.PasswordUtils

/**
 * An SFTP server through sshj, with one SSH connection kept open and reused. The server's key must
 * match the one pinned when it was added; a server never seen before is refused until its key is
 * trusted.
 *
 * @param sockets makes the connections' sockets: the system's, or a test's that breaks them.
 * @param onAlgorithm is told the trusted key with its algorithm, once a server has let tansu in
 *   with one trusted before tansu kept that.
 */
class SftpFileSystem(
    private val server: Server,
    private val secrets: Secrets,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val sockets: SocketFactory = SocketFactory.getDefault(),
    private val onAlgorithm: (HostKey) -> Unit = {},
) : FileSystem, Closeable {
    /** The key the server must have, with its algorithm as soon as that's known. */
    @Volatile private var trusted = server.trustedKey

    /** An SSH connection, signed in, with its SFTP channel open. */
    private class Session(val ssh: SSHClient, val sftp: SFTPClient) {
        /**
         * Whether a file's stream on it lost the connection. sshj can't say: a request that broke
         * as it was sent leaves the channel half-written, while sshj says it's connected until it
         * reads the connection's end.
         */
        val lost = AtomicBoolean()
    }

    private val sessions =
        Reconnecting(
            open = { connect(secretOf(secrets, server)) },
            alive = { !it.lost.get() && it.ssh.isConnected && it.ssh.isAuthenticated },
            end = ::hangUp,
        )

    override suspend fun list(path: String): List<Entry> =
        onServer(path) { sftp ->
            sftp.listAhead(path).map { (name, attributes) ->
                // A link shows as what it points to, so that's looked up.
                sftpEntryOf(name, join(path, name), attributes, sftp::statExistence)
            }
        }

    override suspend fun stat(path: String): Entry? =
        onServer(path) { sftp ->
            sftp.statExistence(path)?.let { attributes ->
                val isFolder = attributes.type == FileMode.Type.DIRECTORY
                Entry(
                    name = nameOf(path),
                    path = path,
                    isFolder = isFolder,
                    size = if (isFolder) 0 else attributes.size,
                    modified = attributes.mtime * MILLIS_PER_SECOND,
                )
            }
        }

    override suspend fun read(path: String, offset: Long): InputStream = openedFor { opened ->
        inSession(path) { session ->
            val file = session.sftp.open(path, EnumSet.of(OpenMode.READ))
            opened(SftpInput(file, offset, path, session.lost))
        }
    }

    override suspend fun write(path: String, replace: Boolean): OutputStream = openedFor { opened ->
        inSession(path) { session ->
            val sftp = session.sftp
            val mode =
                if (replace) EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.TRUNC)
                else EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL)
            val file =
                try {
                    sftp.open(path, mode)
                } catch (e: SFTPException) {
                    // SFTP 3 has no word for "already there": OpenSSH says only that it failed.
                    if (!replace && sftp.statExistence(path) != null) {
                        throw FileSystemException.Exists(path)
                    }
                    throw e
                }
            opened(SftpOutput(file, 0, path, session.lost))
        }
    }

    override suspend fun writeAt(path: String, offset: Long): OutputStream = openedFor { opened ->
        inSession(path) { session ->
            val file = session.sftp.open(path, EnumSet.of(OpenMode.WRITE))
            opened(SftpOutput(file, offset, path, session.lost))
        }
    }

    override suspend fun createFolder(path: String) =
        madeOnce(path) {
            onServer(path, retry = false) { sftp ->
                try {
                    sftp.mkdir(path)
                } catch (e: SFTPException) {
                    // As with files, OpenSSH says only that it failed when the folder is there.
                    if (sftp.statExistence(path) != null) throw FileSystemException.Exists(path)
                    throw e
                }
            }
        }

    override suspend fun rename(from: String, to: String, replace: Boolean) {
        // Tried once: done twice, its second go would find nothing to rename.
        onServer(to, retry = false) { sftp ->
            if (replace) {
                replaceWith(sftp, from, to)
            } else {
                // SFTP's rename quietly replaces on some servers: refuse if the name is taken.
                if (sftp.statExistence(to) != null) throw FileSystemException.Exists(to)
                sftp.rename(from, to)
            }
        }
    }

    /** [from] takes [to]'s place in one step where the server can, as OpenSSH's can. */
    private fun replaceWith(sftp: SFTPClient, from: String, to: String) {
        if (sftp.sftpEngine.supportsServerExtension("posix-rename", "openssh.com")) {
            sftp.rename(from, to, EnumSet.of(RenameFlags.OVERWRITE))
        } else {
            // A server without it: the old one goes first.
            if (sftp.statExistence(to) != null) sftp.rm(to)
            sftp.rename(from, to)
        }
    }

    override suspend fun delete(path: String) {
        onServer(path) { sftp ->
            // Not through a link: a link goes on its own, and what it points to stays.
            if (sftp.lstat(path).type == FileMode.Type.DIRECTORY) sftp.rmdir(path)
            else sftp.rm(path)
        }
    }

    override suspend fun setModified(path: String, modified: Long) {
        val seconds = (modified / MILLIS_PER_SECOND).coerceIn(0, LATEST_SECOND)
        onServer(path) { sftp ->
            // SFTP 3 sets when a file was last read and changed only together.
            sftp.setattr(path, FileAttributes.Builder().withAtimeMtime(seconds, seconds).build())
        }
    }

    override fun close() = sessions.close()

    /** Runs [block] on the server, off the main thread, connecting first if need be. */
    private suspend fun <T> onServer(
        path: String,
        retry: Boolean = true,
        block: (SFTPClient) -> T,
    ): T = inSession(path, retry) { block(it.sftp) }

    /** Runs [block] as [onServer] does, with the session, for a stream that marks it lost. */
    private suspend fun <T> inSession(
        path: String,
        retry: Boolean = true,
        block: (Session) -> T,
    ): T = withContext(io) { sessions.use(retry) { session -> mapErrors(path) { block(session) } } }

    private fun connect(secret: Secret): Session {
        val verifier = PinnedKey(trusted)
        val client =
            SSHClient(sshConfig).apply {
                socketFactory = PromptSockets(sockets)
                connectTimeout = CONNECT_TIMEOUT_MILLIS
                timeout = ANSWER_TIMEOUT_MILLIS
                // The key exchange and each request wait this long too.
                transport.timeoutMs = ANSWER_TIMEOUT_MILLIS
                connection.timeoutMs = ANSWER_TIMEOUT_MILLIS
                addHostKeyVerifier(verifier)
            }
        var connected = false
        try {
            mapErrors("", connecting = true) {
                try {
                    client.connect(server.host, server.port)
                } catch (e: IOException) {
                    verifier.refusal()?.let { throw it }
                    throw e
                }
                signIn(client, secret)
            }
            val sftp =
                mapErrors("", connecting = true) {
                    client.newSFTPClient().apply { sftpEngine.timeoutMs = ANSWER_TIMEOUT_MILLIS }
                }
            connected = true
            verifier.filledIn()?.let {
                trusted = it
                onAlgorithm(it)
            }
            return Session(client, sftp)
        } finally {
            if (!connected) quietly { client.disconnect() }
        }
    }

    /**
     * Hangs up without waiting on the server: the SFTP channel ends with the connection, where
     * closing it first would wait out a silent server's whole timeout.
     */
    private fun hangUp(session: Session) {
        quietly { session.ssh.disconnect() }
    }

    private fun signIn(client: SSHClient, secret: Secret) {
        when (server.signIn) {
            Server.SignIn.Key -> client.authPublickey(server.username, keyOf(client, secret))
            else -> client.authPassword(server.username, secret.password)
        }
    }

    /** The private key, read now so a bad file or passphrase is told apart from a refusal. */
    private fun keyOf(client: SSHClient, secret: Secret): KeyProvider {
        val passphrase =
            secret.passphrase
                .takeIf { it.isNotEmpty() }
                ?.let {
                    PasswordUtils.createOneOff(it.toCharArray())
                }
        val key = readingKey {
            client.loadKeys(secret.privateKey, null, passphrase).also { it.private }
        }
        // A key kept on a security key signs only with it plugged in, which tansu can't ask for.
        if (key.private is SecurityKeyPrivateKey) throw FileSystemException.SecurityKeyNeeded()
        return key
    }

    /**
     * Turns sshj's and the network's failures into the ones the UI explains, as they mean one call
     * on a connection that's up, or while [connecting].
     */
    private inline fun <T> mapErrors(path: String, connecting: Boolean = false, block: () -> T): T =
        try {
            block()
        } catch (e: UserAuthException) {
            throw FileSystemException.AuthFailed(server.host, e)
        } catch (e: SFTPException) {
            throw when (e.statusCode) {
                Response.StatusCode.PERMISSION_DENIED -> FileSystemException.AccessDenied(path)
                Response.StatusCode.NO_SUCH_FILE,
                Response.StatusCode.NO_SUCH_PATH -> FileSystemException.NotFound(path)
                Response.StatusCode.FILE_ALREADY_EXISTS -> FileSystemException.Exists(path)
                Response.StatusCode.NO_SPACE_ON_FILESYSTEM,
                Response.StatusCode.QUOTA_EXCEEDED -> FileSystemException.NoSpace(path)
                in CONNECTION_GONE -> FileSystemException.Unreachable(server.host, e)
                else -> FileSystemException.Unreadable(path, e)
            }
        } catch (e: TransportException) {
            throw transportFailureOf(e, server.host)
        } catch (e: IOException) {
            throw FileSystemException.Unreachable(server.host, e)
        } catch (expected: RuntimeException) {
            // sshj's own failures, not the server answering no: on a connection that's up, a broken
            // one, as when a request trips over one that broke as it was sent, which sshj leaves
            // half-written.
            throw runtimeFailureOf(expected, server.host, connecting)
        }
}

/**
 * The names in the folder at [path] with their attributes, asked for several requests at a time. A
 * server sends about a hundred names for each, and that there are no more it says only when it's
 * asked once more. sshj's own `ls` waits for each answer before it asks again: four trips to the
 * server and back for the smallest folder, and dozens for a big one. Here two requests go out
 * together, which does for a small folder, then twice as many each time, up to [READS_AT_ONCE]. The
 * answer to closing the folder isn't waited for either: there's nothing in it to know.
 */
private fun SFTPClient.listAhead(path: String): List<Pair<String, FileAttributes>> {
    val engine = sftpEngine
    val charset = engine.subsystem.remoteCharset
    fun Promise<Response, SFTPException>.answer() =
        retrieve(engine.timeoutMs.toLong(), TimeUnit.MILLISECONDS)

    val opening = engine.newRequest(PacketType.OPENDIR).putString(path, charset)
    val folder = engine.request(opening).answer().ensurePacketTypeIs(PacketType.HANDLE).readBytes()
    fun ask(type: PacketType) = engine.request(engine.newRequest(type).putBytes(folder))

    val found = mutableListOf<Pair<String, FileAttributes>>()
    Closeable { ask(PacketType.CLOSE) }
        .use {
            var atOnce = 2
            var more = true
            while (more) {
                // All of them are read, whatever one says: a server that works on several at once
                // can say that's all in one before it sends the last names in another.
                for (asked in List(atOnce) { ask(PacketType.READDIR) }) {
                    val answer = asked.answer()
                    if (answer.type == PacketType.NAME) {
                        repeat(answer.readUInt32AsInt()) {
                            val name = answer.readString(charset)
                            // The line `ls -l` would show for it.
                            answer.readString()
                            found += name to answer.readFileAttributes()
                        }
                    } else if (more) {
                        answer.ensureStatusIs(Response.StatusCode.EOF)
                        more = false
                    }
                }
                atOnce = minOf(atOnce * 2, READS_AT_ONCE)
            }
        }
    return found.filterNot { (name, _) -> name == "." || name == ".." }
}

/** The most requests for a folder's names on their way at once, as sshfs has: some 3,200 names. */
private const val READS_AT_ONCE = 32

private const val MILLIS_PER_SECOND = 1000L

/** The last second SFTP 3 can say, in 2106: it counts them in 32 bits. */
private const val LATEST_SECOND = 0xFFFFFFFFL

/**
 * The entry for the file listed as [name] at [path] with [listed] attributes. A link shows as what
 * it points to, as [stat] says; one that points nowhere, or somewhere the server won't let tansu
 * look, shows as the link itself, rather than failing the folder it's in.
 */
internal fun sftpEntryOf(
    name: String,
    path: String,
    listed: FileAttributes,
    stat: (String) -> FileAttributes?,
): Entry {
    val isLink = listed.type == FileMode.Type.SYMLINK
    val attributes = (if (isLink) targetOf(path, stat) else null) ?: listed
    val isFolder = attributes.type == FileMode.Type.DIRECTORY
    return Entry(
        name = name,
        path = path,
        isFolder = isFolder,
        size = if (isFolder) 0 else attributes.size,
        modified = attributes.mtime * MILLIS_PER_SECOND,
        isLink = isLink,
    )
}

/** What the link at [path] points to, as [stat] says: null if nothing, or the server won't say. */
private fun targetOf(path: String, stat: (String) -> FileAttributes?): FileAttributes? =
    try {
        stat(path)
    } catch (e: SFTPException) {
        // The connection gone fails the listing, as it would any request.
        if (e.statusCode in CONNECTION_GONE) throw e
        null
    }

/** sshj's words for a request that timed out, or a channel that closed. */
private val CONNECTION_GONE =
    setOf(
        Response.StatusCode.UNKNOWN,
        Response.StatusCode.NO_CONNECTION,
        Response.StatusCode.CONNECITON_LOST,
    )

/**
 * A file on the server being read, from [start] on, on the connection it was opened on, with the
 * next pieces asked for before they're read, so a transfer isn't a round trip per piece. sshj asks
 * for each piece as much as is read at once, and drops every piece in flight when the server sends
 * one short, as OpenSSH does any piece asked for over 255 KiB, which then comes again. So it asks
 * sshj for at most [PIECE] at a time, which a server sends whole, and fills what's read from as
 * many pieces as that takes. A stream read in big pieces from the first, as a copy's is, keeps
 * [MANY] in flight; one read a little at a time, as a picture is, or its start for the thumbnail in
 * it, keeps [FEW], so little is asked for that's never read. It fails as [sftpIo] says.
 */
private class SftpInput(
    private val file: RemoteFile,
    private val start: Long,
    private val path: String,
    private val lost: AtomicBoolean,
) : InputStream() {
    /** sshj's stream, made at the first read, which says how many pieces to keep in flight. */
    private var ahead: InputStream? = null
    private val one = ByteArray(1)
    private var closed = false

    override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and BYTE

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val stream =
            ahead
                ?: file
                    .ReadAheadRemoteFileInputStream(if (length > PIECE) MANY else FEW, start)
                    .also { ahead = it }
        var done = 0
        while (done < length) {
            val read = io { stream.read(buffer, offset + done, minOf(length - done, PIECE)) }
            if (read < 0) break
            done += read
        }
        return if (done == 0) -1 else done
    }

    override fun available(): Int = ahead?.let { io { it.available() } } ?: 0

    override fun close() {
        // Closed again, the file's handle would be the server's to refuse.
        if (closed) return
        closed = true
        try {
            ahead?.let { io { it.close() } }
        } finally {
            io { file.close() }
        }
    }

    private inline fun <T> io(block: () -> T): T = sftpIo(path, lost, block)

    private companion object {
        /** What sshj's own downloads ask for at a time. */
        const val PIECE = 32 * 1024

        /** 2 MiB, as OpenSSH's sftp keeps in flight, and as much as sshj lets the server send. */
        const val MANY = 64
        const val FEW = 16
        const val BYTE = 0xFF
    }
}

/**
 * A file on the server being written, from [start] on, on the connection it was opened on. sshj
 * sends each write as one SFTP message and OpenSSH refuses any over 256 KiB, so writes go in small
 * pieces. It fails as [sftpIo] says.
 */
private class SftpOutput(
    private val file: RemoteFile,
    start: Long,
    private val path: String,
    private val lost: AtomicBoolean,
) : OutputStream() {
    private val stream = file.RemoteFileOutputStream(start, UNCONFIRMED_WRITES)
    private var closed = false

    override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)

    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        var at = offset
        while (at < offset + length) {
            val piece = minOf(MAX_WRITE, offset + length - at)
            io { stream.write(buffer, at, piece) }
            at += piece
        }
    }

    override fun flush() = io { stream.flush() }

    override fun close() {
        if (closed) return
        closed = true
        try {
            // Waits for the server to take every write still on its way.
            io { stream.close() }
        } finally {
            io { file.close() }
        }
    }

    private inline fun <T> io(block: () -> T): T = sftpIo(path, lost, block)

    private companion object {
        /** What sshj's own uploads send at a time. */
        const val MAX_WRITE = 32 * 1024

        /**
         * As sshj's own uploads have, and it has one more on its way than it's told: well within
         * [FileSystem.UNSURE_END], and a folder opened meanwhile waits behind them all.
         */
        const val UNCONFIRMED_WRITES = 16
    }
}

/**
 * Runs sshj [block] on the file at [path], turning its failures into the ones streams promise. The
 * server refusing, as with a full disk, is a [StreamRefused], so it isn't waited out like a dropped
 * connection. Any other failure of sshj's is the connection's, to try again on a new one: it's
 * marked [lost], so it isn't used again. sshj tripping over its own state is an I/O failure too,
 * and the connection's lost with it.
 */
internal inline fun <T> sftpIo(path: String, lost: AtomicBoolean, block: () -> T): T =
    try {
        block()
    } catch (e: SFTPException) {
        if (e.statusCode !in CONNECTION_GONE) throw StreamRefused(refusalOf(e, path))
        lost.set(true)
        throw e
    } catch (e: IOException) {
        // A channel closed, or a broken transport, as when a request broke as it was sent.
        lost.set(true)
        throw e
    } catch (expected: RuntimeException) {
        // As when a read loses track of what it asked for, or a request trips over one that broke
        // as it was sent: what sshj left half-done makes the connection no good for the next call.
        lost.set(true)
        throw IOException(expected)
    }

/** What the server refusing a file's read or write at [path] with [e] means. */
private fun refusalOf(e: SFTPException, path: String): FileSystemException =
    when (e.statusCode) {
        Response.StatusCode.NO_SPACE_ON_FILESYSTEM,
        Response.StatusCode.QUOTA_EXCEEDED -> FileSystemException.NoSpace(path)
        Response.StatusCode.PERMISSION_DENIED -> FileSystemException.AccessDenied(path)
        // OpenSSH's word for anything else: a full disk, a quota, a file too big or a read-only
        // one, or a disk that can't be read.
        else -> FileSystemException.Unreadable(path, e)
    }

/**
 * What sshj's transport failing with [e] means for [host]. Tansu and the server having no way of
 * connecting in common, no key exchange, cipher or the like that both take, is said as such: sshj
 * always sees that itself, as it has both lists once the server's comes, which the server sends
 * before it can know. The rest of a key exchange failing, as a signature that doesn't check out or
 * the server saying it failed, isn't the network's either, nor is it fixed by trying again.
 * Anything else is the connection lost.
 */
internal fun transportFailureOf(e: TransportException, host: String): FileSystemException =
    when {
        // sshj's words when its list and the server's have nothing in common.
        e.message.orEmpty().startsWith("Unable to reach a settlement") ->
            FileSystemException.Incompatible(host, e)
        e.disconnectReason == DisconnectReason.KEY_EXCHANGE_FAILED ->
            FileSystemException.Unexpected(host, e)
        else -> FileSystemException.Unreachable(host, e)
    }

/** What [read] gives of a private key file, any way it fails meaning the key can't be read. */
private inline fun <T> readingKey(read: () -> T): T =
    try {
        read()
    } catch (e: IOException) {
        throw FileSystemException.BadKey(e)
    } catch (expected: RuntimeException) {
        // sshj's readers trip over a damaged file in all sorts of ways, from a number that isn't
        // one to a cipher they don't know: whichever, the key can't be read.
        throw FileSystemException.BadKey(expected)
    }

/**
 * Ends what's left of a connection; one that's already gone is ended enough, however sshj trips
 * over what it left behind.
 */
private inline fun quietly(block: () -> Unit) {
    try {
        block()
    } catch (_: IOException) {
        // Gone already.
    } catch (_: RuntimeException) {
        // Gone already.
    }
}

/** Accepts only the pinned key, remembering what was presented so a refusal can say why. */
private class PinnedKey(private val pinned: HostKey?) : HostKeyVerifier {
    private var presented: HostKey? = null

    override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
        val seen = hostKeyOf(key).also { presented = it }
        return seen.fingerprint == pinned?.fingerprint
    }

    /**
     * The pinned key's algorithm, which sshj then asks the server for first, as OpenSSH does for a
     * host in known_hosts: a server that adds a kind of key sshj would rather have, as an upgrade
     * or `ssh-keygen -A` can, still sends the one pinned. sshj takes the kind of key the algorithm
     * is for, so `ssh-rsa` stands for RSA's SHA-2 signatures too. A key pinned before tansu kept
     * its algorithm leaves sshj to its own order.
     */
    override fun findExistingAlgorithms(hostname: String, port: Int): List<String> =
        listOfNotNull(pinned?.algorithm?.takeIf { it.isNotEmpty() })

    /** The pinned key with the algorithm it was presented with, if it was pinned without one. */
    fun filledIn(): HostKey? = presented?.takeIf {
        it.fingerprint == pinned?.fingerprint && pinned.algorithm.isEmpty()
    }

    /** Why the server's key was refused, when it was. */
    fun refusal(): FileSystemException? {
        val seen = presented ?: return null
        return when {
            pinned == null -> FileSystemException.HostKeyUnknown(seen)
            seen.fingerprint != pinned.fingerprint ->
                FileSystemException.HostKeyChanged(pinned.fingerprint, seen)
            else -> null
        }
    }
}

/** A key's algorithm and its SHA-256 fingerprint, as `ssh-keygen -lf` shows it. */
fun hostKeyOf(key: PublicKey): HostKey {
    val blob = Buffer.PlainBuffer().putPublicKey(key).compactData
    val digest = MessageDigest.getInstance("SHA-256").digest(blob)
    return HostKey(
        algorithm = KeyType.fromKey(key).toString(),
        fingerprint = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest),
    )
}
