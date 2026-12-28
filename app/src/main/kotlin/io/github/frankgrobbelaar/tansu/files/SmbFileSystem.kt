package io.github.frankgrobbelaar.tansu.files

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msdtyp.FileTime
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.FileInformationClass
import com.hierynomus.msfscc.fileinformation.FileAllInformation
import com.hierynomus.msfscc.fileinformation.FileBasicInformation
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ImpersonationLevel
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.mssmb2.messages.SMB2QueryInfoRequest.SMB2QueryInfoType
import com.hierynomus.protocol.commons.EnumWithValue.EnumUtils
import com.hierynomus.protocol.commons.socket.ProxySocketFactory
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.SMB2GuestSigningRequiredException
import com.hierynomus.smbj.session.Session as SmbSession
import com.hierynomus.smbj.share.Directory
import com.hierynomus.smbj.share.DiskEntry
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File
import com.hierynomus.smbj.share.NamedPipe
import com.hierynomus.smbj.share.PipeShare
import io.github.frankgrobbelaar.tansu.servers.Secrets
import io.github.frankgrobbelaar.tansu.servers.Server
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.EnumSet
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A file system that can say which shares its server has, as SMB's can. */
interface ListsShares {
    /** The disk shares on the server that this login can see, by name. */
    suspend fun shares(): List<String>
}

/** An SMB share (SMB 2 or 3) through smbj, with one connection kept open and reused. */
class SmbFileSystem(
    private val server: Server,
    private val secrets: Secrets,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : FileSystem, ListsShares, Closeable {

    private val client = newClient()

    /** A connection signed in to the server, with the share open. */
    private class Session(val connection: Connection, val share: DiskShare)

    private val sessions =
        Reconnecting(
            open = ::connect,
            alive = { it.connection.isConnected && it.share.isConnected },
            end = { session -> quietly { session.connection.close(true) } },
        )

    // Samba follows a link to a folder, as it does by default, and shows it as the folder.
    override val linksLookLikeFolders = true

    private val links = SmbLinks()

    /** Whether the server says what it opened by name, as far as it's been asked. */
    @Volatile private var saysNames = true

    override suspend fun list(path: String): List<Entry> =
        onShare(path) { share ->
            val listed = share.listNow(smbPath(path))
            val behindLink = links.isLink(path, listingOf(listed), Lookup(share))
            val twins = twinsIn(listed)
            listed
                .filterNot { it.isDots }
                .map { entryOf(path, it, behindLink, hasTwin = it.isFolder && markOf(it) in twins) }
        }

    override suspend fun stat(path: String): Entry? =
        onShare(path) { share ->
            try {
                val info = share.getFileInformation(smbPath(path))
                val isFolder = info.standardInformation.isDirectory
                if (isFolder) markOf(info)?.let { links.meet(path, it) }
                Entry(
                    name = nameOf(path),
                    path = path,
                    isFolder = isFolder,
                    size = if (isFolder) 0 else info.standardInformation.endOfFile,
                    modified = info.basicInformation.lastWriteTime.toEpochMillis(),
                    // The id a listing gives, so a job knows the folders above what it walks.
                    id =
                        if (isFolder) smbFolderIdOf(info.internalInformation.indexNumber) else null,
                )
            } catch (e: SMBApiException) {
                if (e.status.name in NOT_FOUND) null else throw e
            }
        }

    override suspend fun read(path: String, offset: Long): InputStream = openedFor { opened ->
        onShare(path) { share ->
            val file =
                share.openFile(
                    smbPath(path),
                    EnumSet.of(AccessMask.GENERIC_READ),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null,
                )
            // Fails as smbIo says: a read the server turns down isn't the end of the file, as
            // smbj's own stream takes it for. The answer to closing it has nothing in it to know.
            opened(
                ReadAhead(
                    position = offset,
                    pieceBytes = READ_CHUNK,
                    end = { smbIo(path) { file.closeNoWait() } },
                    readAt = { at, bytes -> smbIo(path) { file.read(bytes, at) } },
                )
            )
        }
    }

    override suspend fun write(path: String, replace: Boolean): OutputStream = openedFor { opened ->
        onShare(path) { share ->
            val file =
                share.openFile(
                    smbPath(path),
                    EnumSet.of(AccessMask.GENERIC_WRITE),
                    EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                    SMB2ShareAccess.ALL,
                    // A new file fails if the name is taken, in any case, rather than overwriting.
                    if (replace) SMB2CreateDisposition.FILE_OVERWRITE_IF
                    else SMB2CreateDisposition.FILE_CREATE,
                    null,
                )
            opened(SmbOutput(file, path))
        }
    }

    override suspend fun writeAt(path: String, offset: Long): OutputStream = openedFor { opened ->
        onShare(path) { share ->
            val file =
                share.openFile(
                    smbPath(path),
                    EnumSet.of(AccessMask.GENERIC_WRITE),
                    EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null,
                )
            opened(SmbOutput(file, path, start = offset))
        }
    }

    override suspend fun createFolder(path: String) =
        madeOnce(path) { onShare(path, retry = false) { share -> share.mkdir(smbPath(path)) } }

    override suspend fun rename(from: String, to: String, replace: Boolean) {
        // Tried once: done twice, its second go would find nothing to rename.
        onShare(to, retry = false) { share ->
            share.onItself(from) { it.rename(smbPath(to), replace) }
        }
    }

    override suspend fun delete(path: String) {
        onShare(path) { share ->
            try {
                share.onItself(path) { it.deleteOnClose() }
            } catch (e: SMBApiException) {
                when (e.status.name) {
                    // Someone's deleting it already, which is what this was for.
                    "STATUS_DELETE_PENDING" -> Unit
                    // Samba told to follow links anywhere takes one to a folder for the folder, and
                    // then can't remove it as one.
                    NOT_A_FOLDER -> throw FileSystemException.Link(path)
                    else -> throw e
                }
            }
        }
    }

    override suspend fun setModified(path: String, modified: Long) {
        val keep = FileBasicInformation.DONT_SET
        val dates = FileBasicInformation(keep, keep, FileTime.ofEpochMillis(modified), keep, 0)
        onShare(path) { share -> share.setFileInformation(smbPath(path), dates) }
    }

    /**
     * Asks the server which shares it has, for when [Server.share] isn't one of them. On a
     * connection of its own, it signs in, asks the srvsvc pipe on IPC$, and hangs up.
     */
    override suspend fun shares(): List<String> =
        withContext(io) {
            // A client of its own: a client lends its open connection to everyone who connects to
            // the same server, and hanging up here would end the drawer's too.
            newClient().use { own ->
                val session = signIn(own)
                try {
                    askForShares(session)
                } finally {
                    quietly { session.connection.close(true) }
                }
            }
        }

    override fun close() = sessions.close()

    /** Runs [block] on the share, off the main thread, connecting first if need be. */
    private suspend fun <T> onShare(
        path: String,
        retry: Boolean = true,
        block: (DiskShare) -> T,
    ): T =
        withContext(io) {
            sessions.use(retry) { session -> mapErrors(path) { block(session.share) } }
        }

    // No socket timeout: smbj treats one as a dead connection, so an idle minute would end it.
    // Each request still has its own, and connecting has its own too, longer than smbj's five
    // seconds, which a server reached through Tailscale can take to answer while it wakes up.
    private fun newClient() =
        SMBClient(
            SmbConfig.builder()
                .withSecurityProvider(SmbSecurity())
                .withSocketFactory(PromptSockets(ProxySocketFactory(CONNECT_TIMEOUT_MILLIS)))
                .withTimeout(ANSWER_TIMEOUT_MILLIS.toLong(), TimeUnit.MILLISECONDS)
                .withReadBufferSize(READ_CHUNK)
                .build()
        )

    private suspend fun connect(): Session {
        val session = signIn(client)
        var connected = false
        try {
            val share = mapErrors("", connecting = true) { openShare(session) }
            connected = true
            return Session(session.connection, share)
        } finally {
            if (!connected) quietly { session.connection.close(true) }
        }
    }

    /** A connection to the server from [client], signed in. It's ended if signing in fails. */
    private suspend fun signIn(client: SMBClient): SmbSession {
        val secret = secretOf(secrets, server)
        val connection =
            mapErrors("", connecting = true) { client.connect(server.host, server.port) }
        var signedIn = false
        try {
            val login =
                if (server.signIn == Server.SignIn.Guest) AuthenticationContext.guest()
                else AuthenticationContext(server.username, secret.password.toCharArray(), null)
            val session =
                mapErrors("", connecting = true) {
                    try {
                        connection.authenticate(login)
                    } catch (e: SMBApiException) {
                        // Any refusal while signing in is about the login, whatever status it comes
                        // with. A connection lost meanwhile is still the network's.
                        throw server.loginRefused(e)
                    }
                }
            if (server.letInAsGuest(session.isGuest, session.isAnonymous)) {
                throw FileSystemException.LetInAsGuest(server.host)
            }
            signedIn = true
            return session
        } finally {
            if (!signedIn) quietly { connection.close(true) }
        }
    }

    private fun openShare(session: SmbSession): DiskShare =
        try {
            session.connectShare(server.share) as? DiskShare
        } catch (_: IllegalArgumentException) {
            // smbj won't take a share name with a backslash in it.
            null
        } ?: throw FileSystemException.ShareMissing(server.share)

    /** Asks the srvsvc pipe on IPC$ for the server's shares: a bind, then NetrShareEnum. */
    private fun askForShares(session: SmbSession): List<String> =
        try {
            mapErrors(IPC) {
                val ipc =
                    session.connectShare(IPC) as? PipeShare
                        ?: throw ShareEnumFailed("$IPC isn't a share of pipes")
                // Hanging up closes the pipe and the share with it, without waiting on the server.
                val pipe =
                    ipc.open(
                        SRVSVC_PIPE,
                        SMB2ImpersonationLevel.Impersonation,
                        EnumSet.of(AccessMask.GENERIC_READ, AccessMask.GENERIC_WRITE),
                        null,
                        EnumSet.of(
                            SMB2ShareAccess.FILE_SHARE_READ,
                            SMB2ShareAccess.FILE_SHARE_WRITE,
                        ),
                        SMB2CreateDisposition.FILE_OPEN,
                        null,
                    )
                Srvsvc.checkBound(pipe.call(Srvsvc.bind()))
                Srvsvc.shares(pipe.call(Srvsvc.shareEnum()))
            }
        } catch (e: ShareEnumFailed) {
            throw if (e.denied) FileSystemException.AccessDenied(IPC)
            else FileSystemException.Unreadable(IPC, e)
        }

    /**
     * Turns smbj's and the network's failures into the ones the UI explains, as they mean one call
     * on a session that's up, or while [connecting].
     */
    private inline fun <T> mapErrors(path: String, connecting: Boolean = false, block: () -> T): T =
        try {
            block()
        } catch (e: SMBApiException) {
            throw when (e.status.name) {
                in LOGIN_REFUSED -> FileSystemException.AuthFailed(server.host, e)
                "STATUS_BAD_NETWORK_NAME" -> FileSystemException.ShareMissing(server.share)
                ACCESS_DENIED -> FileSystemException.AccessDenied(path)
                "STATUS_OBJECT_NAME_COLLISION" -> FileSystemException.Exists(path)
                "STATUS_DISK_FULL" -> FileSystemException.NoSpace(path)
                in NOT_FOUND -> FileSystemException.NotFound(path)
                // The server ended the session or the share: connect again.
                in SESSION_GONE -> FileSystemException.Unreachable(server.host, e)
                else -> FileSystemException.Unreadable(path, e)
            }
        } catch (expected: RuntimeException) {
            // smbj's own failures, of whatever kind, not the server answering no.
            throw smbFailureOf(expected, server, connecting)
        } catch (e: IOException) {
            throw FileSystemException.Unreachable(server.host, e)
        }

    /**
     * Has [act] delete or rename what's at [path] itself: a link rather than what it leads to.
     * Windows opens the link when it's asked to, as Samba does from 4.22 on, and before 4.20 Samba
     * goes by the name it's given. In between it opens what the link leads to and would delete
     * that: then the name it has for that gives it away, and nothing's done.
     */
    private fun DiskShare.onItself(path: String, act: (DiskEntry) -> Unit) =
        open(
                smbPath(path),
                // Only that: asked for more, Samba goes by a link's own permissions, which mean
                // nothing.
                EnumSet.of(AccessMask.DELETE),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                EnumSet.of(SMB2CreateOptions.FILE_OPEN_REPARSE_POINT),
            )
            .use { opened ->
                // A file of tansu's own is no link, and one is renamed for each that's copied.
                val named = if (nameOf(path).startsWith(OWN_FILE)) null else nameFor(opened)
                if (named != null && links.wentThrough(path, named, Lookup(this))) {
                    throw FileSystemException.Link(path)
                }
                act(opened)
            }

    /** The path the server has for what it [opened]; null if it won't say, as Windows won't. */
    private fun DiskShare.nameFor(opened: DiskEntry): String? {
        if (!saysNames) return null
        return try {
            queryInfo(
                    opened.fileId,
                    SMB2QueryInfoType.SMB2_0_INFO_FILE,
                    null,
                    FileInformationClass.FileNameInformation,
                    null,
                )
                .outputBuffer
                // How long it is comes first.
                .drop(Int.SIZE_BYTES)
                .toByteArray()
                .toString(Charsets.UTF_16LE)
                .replace('\\', '/')
                .takeIf { it.startsWith('/') }
        } catch (e: SMBApiException) {
            if (e.status.name in UNASKABLE) saysNames = false
            null
        }
    }

    /** Asks the server about the folders on [share], as far as it lets tansu. */
    private inner class Lookup(private val share: DiskShare) : FolderLookup {
        override fun at(path: String) = told {
            markOf(share.getFileInformation(smbPath(path)))
        }

        override fun listed(path: String) = told { listingOf(share.listNow(smbPath(path))) }

        private inline fun <T> told(ask: () -> T): T? =
            try {
                ask()
            } catch (e: SMBApiException) {
                if (e.status.name in UNTOLD) null else throw e
            }
    }

    private fun entryOf(
        parent: String,
        info: FileIdBothDirectoryInformation,
        behindLink: Boolean,
        hasTwin: Boolean,
    ): Entry {
        val isFolder = info.isFolder
        return Entry(
            name = info.fileName,
            path = join(parent, info.fileName),
            isFolder = isFolder,
            size = if (isFolder) 0 else info.endOfFile,
            modified = info.lastWriteTime.toEpochMillis(),
            isLink = info.isLink,
            // Samba shows a link to a folder as the folder, with the folder's own id.
            id = if (isFolder) smbFolderIdOf(info.fileId) else null,
            isBehindLink = behindLink,
            hasTwin = hasTwin,
        )
    }

    private companion object {
        /** The share every SMB server has for its named pipes, and the pipe that lists shares. */
        const val IPC = "IPC$"
        const val SRVSVC_PIPE = "srvsvc"
        const val ACCESS_DENIED = "STATUS_ACCESS_DENIED"
        const val NOT_A_FOLDER = "STATUS_NOT_A_DIRECTORY"
        val LOGIN_REFUSED =
            setOf(
                "STATUS_LOGON_FAILURE",
                "STATUS_WRONG_PASSWORD",
                "STATUS_ACCOUNT_DISABLED",
                "STATUS_ACCOUNT_RESTRICTION",
                "STATUS_ACCOUNT_LOCKED_OUT",
                "STATUS_ACCOUNT_EXPIRED",
                "STATUS_PASSWORD_EXPIRED",
                "STATUS_PASSWORD_MUST_CHANGE",
            )
        val NOT_FOUND =
            setOf(
                "STATUS_OBJECT_NAME_NOT_FOUND",
                "STATUS_OBJECT_PATH_NOT_FOUND",
                NOT_A_FOLDER,
            )

        /** What the server says of a folder it won't tell tansu about, or that can't be one. */
        val UNTOLD = NOT_FOUND + setOf(ACCESS_DENIED, "STATUS_OBJECT_NAME_INVALID")

        /** What it says when a file's name isn't something it can be asked for. */
        val UNASKABLE = setOf("STATUS_NOT_SUPPORTED", "STATUS_INVALID_INFO_CLASS")

        /** smbj wants share-relative paths with backslashes. */
        fun smbPath(path: String) = path.trim('/').replace('/', '\\')
    }
}

/**
 * What's in the folder at [path] now. smbj's own `list` keeps what it was told and says it again
 * without asking, for as long as the server lets it (an SMB 3 directory lease, which Samba gives
 * from 4.22 on). But Samba can't tell it of a change made other than through Samba, as by a program
 * on the NAS itself, and smbj can miss what it is told (its issue 914). So the folder is opened
 * without a lease, and asked each time. Nor is the server's answer to closing it waited for:
 * there's nothing in it to know.
 */
private fun DiskShare.listNow(path: String): List<FileIdBothDirectoryInformation> {
    val folder =
        open(
            path,
            EnumSet.of(
                AccessMask.FILE_LIST_DIRECTORY,
                AccessMask.FILE_READ_ATTRIBUTES,
                AccessMask.FILE_READ_EA,
            ),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            EnumSet.of(SMB2CreateOptions.FILE_DIRECTORY_FILE),
        )
            as Directory
    try {
        return folder.list()
    } finally {
        folder.closeNoWait()
    }
}

/**
 * What a read asks the server for at a time: big enough that a server across Tailscale isn't a
 * round trip per few kilobytes, small enough that a slow link answers each in time.
 */
private const val READ_CHUNK = 256 * 1024

/** What the server says when it's ended the session or the share. */
private val SESSION_GONE =
    setOf(
        "STATUS_USER_SESSION_DELETED",
        "STATUS_NETWORK_SESSION_EXPIRED",
        "STATUS_NETWORK_NAME_DELETED",
    )

/** A file on the share written from [start] on, as a stream. It fails as [smbIo] says. */
private class SmbOutput(private val file: File, private val path: String, start: Long = 0) :
    OutputStream() {
    private var position = start

    override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)

    override fun write(buffer: ByteArray, offset: Int, length: Int) =
        smbIo(path) {
            position += file.write(buffer, position, offset, length)
        }

    override fun close() = smbIo(path) { file.close() }
}

/**
 * Sends [pdu] down the pipe and reads the answer, to its last fragment: a long list of shares can
 * come in several, and the first read may not hold them all.
 */
private fun NamedPipe.call(pdu: ByteArray): ByteArray =
    Srvsvc.answer(transact(pdu), more = { read(it) })

/** Ends a connection without waiting on the server; one that's already gone is ended enough. */
private inline fun quietly(block: () -> Unit) {
    try {
        block()
    } catch (_: IOException) {
        // Gone already.
    } catch (_: RuntimeException) {
        // The server answered the goodbye with an error, or smbj tripped over what's left: gone.
    }
}

/**
 * Runs smbj [block] on the file at [path], turning its failures into the ones streams promise. The
 * server refusing, as with a full share, a lock or a disk error, is a [StreamRefused], so it isn't
 * waited out like a dropped connection. The server ending the session is an I/O failure, to try
 * again on a new one, as is anything else of smbj's: a dropped connection or a request that timed
 * out, which smbj says as its own failures, or smbj tripping over itself.
 */
internal inline fun <T> smbIo(path: String, block: () -> T): T =
    try {
        block()
    } catch (e: SMBApiException) {
        if (e.status.name in SESSION_GONE) throw IOException(e)
        throw StreamRefused(refusalOf(e, path))
    } catch (expected: RuntimeException) {
        throw IOException(expected)
    }

/**
 * A folder's id from its SMB file id, unless the server gives none: 0, as Samba can for a Mac, or
 * all ones, the id that isn't one, as ReFS can give.
 */
internal fun smbFolderIdOf(fileId: Long): String? =
    fileId.takeIf { it != 0L && it != NO_FILE_ID }?.toString()

/** The file id that isn't one: all ones. */
private const val NO_FILE_ID = -1L

private val FileIdBothDirectoryInformation.isFolder: Boolean
    get() = EnumUtils.isSet(fileAttributes, FileAttributes.FILE_ATTRIBUTE_DIRECTORY)

/** Whether it's the folder that was listed, or the one that's in, rather than what's in it. */
private val FileIdBothDirectoryInformation.isDots: Boolean
    get() = fileName == "." || fileName == ".."

/**
 * A Windows link or junction. Other reparse points, such as deduplicated files or cloud
 * placeholders, are ordinary files.
 */
private val FileIdBothDirectoryInformation.isLink: Boolean
    get() =
        EnumUtils.isSet(fileAttributes, FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT) &&
            // With a reparse point, the field holds its tag.
            eaSize in setOf(REPARSE_SYMLINK, REPARSE_MOUNT_POINT)

private const val REPARSE_SYMLINK = 0xA000000CL
private const val REPARSE_MOUNT_POINT = 0xA0000003L

/** What was [listed], as far as it tells links from folders. */
private fun listingOf(listed: List<FileIdBothDirectoryInformation>): FolderListing {
    val inside = listed.filterNot { it.isDots }
    return FolderListing(
        own = listed.find { it.fileName == "." }?.let { markOf(it) },
        above = listed.find { it.fileName == ".." }?.let { markOf(it) },
        names = inside.map { it.fileName },
        folders = inside.filter { it.isFolder }.map { it.fileName },
    )
}

/** The folders that are in what was [listed] more than once, under other names. */
private fun twinsIn(listed: List<FileIdBothDirectoryInformation>): Set<FolderMark> =
    listed
        .filter { it.isFolder && !it.isDots }
        .mapNotNull { markOf(it) }
        .groupingBy { it }
        .eachCount()
        .filterValues { it > 1 }
        .keys

private fun markOf(info: FileIdBothDirectoryInformation): FolderMark? =
    markOf(info.fileId, info.lastWriteTime, info.changeTime)

private fun markOf(info: FileAllInformation): FolderMark? =
    info.basicInformation.let {
        markOf(info.internalInformation.indexNumber, it.lastWriteTime, it.changeTime)
    }

private fun markOf(id: Long, written: FileTime, changed: FileTime): FolderMark? =
    if (smbFolderIdOf(id) == null) null
    else FolderMark(id, written.windowsTimeStamp, changed.windowsTimeStamp)

/**
 * What smbj's own failure [e], not the server answering no, means for [server], on a session that's
 * up or while [connecting]. A server that signs every connection, as Windows 11's does, can't take
 * a guest: one that came as a guest is turned away, and a login it let in only as one says so.
 * Anything else is as [runtimeFailureOf] has it: a dropped connection, a request that timed out, or
 * smbj tripping over what one left.
 */
internal fun smbFailureOf(
    e: RuntimeException,
    server: Server,
    connecting: Boolean = false,
): FileSystemException =
    when {
        e !is SMB2GuestSigningRequiredException -> runtimeFailureOf(e, server.host, connecting)
        server.signIn == Server.SignIn.Guest -> FileSystemException.GuestRefused(server.host, e)
        else -> FileSystemException.LetInAsGuest(server.host, e)
    }

/** [this] server turning its login down with [e]: for a guest, that it doesn't let guests in. */
internal fun Server.loginRefused(e: Throwable): FileSystemException =
    if (signIn == Server.SignIn.Guest) FileSystemException.GuestRefused(host, e)
    else FileSystemException.AuthFailed(host, e)

/**
 * Whether a login that isn't a guest's was let in only as a guest, or anonymously, as Samba lets in
 * a name it doesn't know with `map to guest = bad user`: the login typed wasn't the one accepted,
 * and would save a server with a guest's access.
 */
internal fun Server.letInAsGuest(guest: Boolean, anonymous: Boolean): Boolean =
    signIn != Server.SignIn.Guest && (guest || anonymous)

/** What the server refusing a file's read or write at [path] with [e] means. */
private fun refusalOf(e: SMBApiException, path: String): FileSystemException =
    when (e.status.name) {
        "STATUS_DISK_FULL" -> FileSystemException.NoSpace(path)
        "STATUS_ACCESS_DENIED" -> FileSystemException.AccessDenied(path)
        else -> FileSystemException.Unreadable(path, e)
    }
