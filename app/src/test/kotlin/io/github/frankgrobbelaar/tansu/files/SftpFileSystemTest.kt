package io.github.frankgrobbelaar.tansu.files

import io.github.frankgrobbelaar.tansu.servers.Secret
import io.github.frankgrobbelaar.tansu.servers.Secrets
import io.github.frankgrobbelaar.tansu.servers.Server
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.nio.file.FileAlreadyExistsException
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
import javax.net.SocketFactory
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import net.schmizz.sshj.common.Buffer
import org.apache.sshd.common.cipher.BuiltinCiphers
import org.apache.sshd.common.compression.BuiltinCompressions
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyEncryptionContext
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.common.kex.KexProposalOption
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.session.Session
import org.apache.sshd.common.session.SessionListener
import org.apache.sshd.common.signature.BuiltinSignatures
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.server.session.ServerSession
import org.apache.sshd.sftp.SftpModuleProperties
import org.apache.sshd.sftp.common.SftpConstants
import org.apache.sshd.sftp.server.FileHandle
import org.apache.sshd.sftp.server.SftpErrorStatusDataHandler
import org.apache.sshd.sftp.server.SftpEventListener
import org.apache.sshd.sftp.server.SftpSubsystemEnvironment
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** SftpFileSystem against a real SSH server, Apache MINA's, running in the test. */
class SftpFileSystemTest {
    @get:Rule val folder = TemporaryFolder()

    private val hostKeys = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.genKeyPair()
    private val hostKey = hostKeyOf(hostKeys.public)
    private lateinit var sshd: SshServer

    /** How many bytes the server has read out of its files, to send. */
    private val served = AtomicLong()

    /** How many bytes it serves before it drops the connection, once, if it's to. */
    private val dropsAt = AtomicLong(NEVER)

    /** How it drops the connection: it hangs up, unless a test breaks it some other way. */
    @Volatile private var drops: (ServerSession) -> Unit = { it.close(true) }

    private class OneSecret(val secret: Secret) : Secrets {
        override suspend fun read(serverId: String) = secret

        override suspend fun write(serverId: String, secret: Secret) = Unit

        override suspend fun forget(serverId: String) = Unit
    }

    @Before
    fun startServer() {
        File(folder.root, "notes.txt").writeText("hello")
        File(folder.root, "photos").mkdir()
        sshd = server().apply { start() }
    }

    /** The test's SSH server, not started. */
    private fun server(): SshServer =
        SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = KeyPairProvider.wrap(hostKeys)
            passwordAuthenticator = PasswordAuthenticator { user, password, _ ->
                user == "sam" && password == "elm"
            }
            publickeyAuthenticator = PublickeyAuthenticator { user, key, _ ->
                user == "sam" && hostKeyOf(key).fingerprint == CLIENT_FINGERPRINT
            }
            subsystemFactories =
                listOf(
                    SftpSubsystemFactory.Builder()
                        .withSftpErrorStatusDataHandler(LikeOpenSsh)
                        .build()
                        .apply { addSftpEventListener(Serving(served, dropsAt) { drops(it) }) }
                )
            // OpenSSH refuses an SFTP message over 256 KiB; MINA takes bigger unless told.
            SftpModuleProperties.MAX_WRITEDATA_PACKET_LENGTH.set(this, OPENSSH_MAX_WRITE)
            // OpenSSH sends at most a little under 256 KiB for a read; MINA less unless told.
            SftpModuleProperties.MAX_READDATA_PACKET_LENGTH.set(this, OPENSSH_MAX_READ)
            fileSystemFactory = VirtualFileSystemFactory(folder.root.toPath())
        }

    @After
    fun stopServer() {
        sshd.stop(true)
    }

    private fun sftp(
        pinned: HostKey? = hostKey,
        secret: Secret = Secret(password = "elm"),
        signIn: Server.SignIn = Server.SignIn.Password,
        sockets: SocketFactory = SocketFactory.getDefault(),
        onAlgorithm: (HostKey) -> Unit = {},
    ) =
        SftpFileSystem(
            Server(
                id = "home",
                name = "Home",
                kind = Server.Kind.Sftp,
                host = "127.0.0.1",
                port = sshd.port,
                username = "sam",
                signIn = signIn,
                hostKey = pinned?.fingerprint.orEmpty(),
                hostKeyAlgorithm = pinned?.algorithm.orEmpty(),
            ),
            OneSecret(secret),
            sockets = sockets,
            onAlgorithm = onAlgorithm,
        )

    /** Lists [path], expecting [T] to be thrown. */
    private inline fun <reified T : FileSystemException> refusal(
        files: SftpFileSystem,
        path: String = "/",
    ): T = assertThrows(T::class.java) { runBlocking { files.list(path) } }

    @Test
    fun `lists a folder once the server's key is the one trusted`() {
        sftp().use { files ->
            val entries = runBlocking { files.list("/") }.associateBy { it.name }

            assertEquals(setOf("notes.txt", "photos"), entries.keys)
            assertEquals(5L, entries.getValue("notes.txt").size)
            assertEquals("/photos", entries.getValue("photos").path)
            assertTrue(entries.getValue("photos").isFolder)
        }
    }

    @Test
    fun `a big folder lists whole, each name once`() {
        val names = (1..1_000).map { "IMG_$it.jpg" }.toSet()
        names.forEach { File(folder.root, "photos/$it").writeText(it) }

        sftp().use { files ->
            repeat(2) {
                val entries = runBlocking { files.list("/photos") }

                assertEquals(names.size, entries.size)
                assertEquals(names, entries.map { it.name }.toSet())
                assertTrue(entries.all { it.size == it.name.length.toLong() })
            }
        }
    }

    @Test
    fun `an empty folder lists as empty`() {
        sftp().use { files ->
            assertEquals(emptyList<Entry>(), runBlocking { files.list("/photos") })
        }
    }

    @Test
    fun `a file and a folder take the date they're given, to the second`() {
        sftp().use { files ->
            runBlocking {
                files.setModified("/notes.txt", 1_700_000_000_123)
                files.setModified("/photos", 1_600_000_000_000)
            }
            val entries = runBlocking { files.list("/") }.associateBy { it.name }

            assertEquals(1_700_000_000_000, entries.getValue("notes.txt").modified)
            assertEquals(1_600_000_000_000, entries.getValue("photos").modified)
        }
    }

    @Test
    fun `a date past the last one SFTP can say becomes that one`() {
        sftp().use { files -> runBlocking { files.setModified("/photos", 9_000_000_000_000) } }

        // In 2106. Asked of the disk, as MINA can't say it.
        assertEquals(4_294_967_295_000, File(folder.root, "photos").lastModified())
    }

    @Test
    fun `a file read can be closed twice, as any stream can`() {
        sftp().use { files ->
            val notes = runBlocking { files.read("/notes.txt") }
            assertEquals('h'.code, notes.read())

            notes.close()
            notes.close()
        }
    }

    @Test
    fun `a server seen for the first time is refused, showing its key`() {
        sftp(pinned = null).use { files ->
            val refused = refusal<FileSystemException.HostKeyUnknown>(files)

            assertEquals(hostKey, refused.key)
            assertEquals("ECDSA", refused.key.type)
        }
    }

    @Test
    fun `a key other than the trusted one blocks the connection`() {
        sftp(pinned = HostKey(hostKey.algorithm, "SHA256:somethingElse")).use { files ->
            val refused = refusal<FileSystemException.HostKeyChanged>(files)

            assertEquals("SHA256:somethingElse", refused.trusted)
            assertEquals(hostKey, refused.presented)
        }
    }

    @Test
    fun `a server that adds a kind of key sshj would rather have is still known by the one trusted`() {
        // An RSA key trusted, then an ECDSA one added beside it, as an upgrade or ssh-keygen -A
        // can: sshj would rather have ECDSA, so it asks for the kind of key trusted first.
        val rsaKeys =
            KeyPairGenerator.getInstance("RSA").apply { initialize(RSA_BITS) }.genKeyPair()
        sshd.stop(true)
        sshd =
            server().apply {
                keyPairProvider = KeyPairProvider.wrap(rsaKeys, hostKeys)
                // Signing only with SHA-2, as OpenSSH has since 8.8: the ssh-rsa trusted stands
                // for those too.
                signatureFactories = signatureFactories.filterNot { it == BuiltinSignatures.rsa }
                start()
            }
        val trusted = hostKeyOf(rsaKeys.public)

        sftp(pinned = trusted).use { files ->
            assertTrue(runBlocking { files.list("/") }.any { it.name == "notes.txt" })
        }
        // A key trusted before tansu kept its kind leaves sshj to take the one it would rather.
        sftp(pinned = HostKey("", trusted.fingerprint)).use {
            refusal<FileSystemException.HostKeyChanged>(it)
        }
    }

    @Test
    fun `a key trusted before tansu kept its kind has it once the server lets tansu in`() {
        val rsaKeys =
            KeyPairGenerator.getInstance("RSA").apply { initialize(RSA_BITS) }.genKeyPair()
        sshd.keyPairProvider = KeyPairProvider.wrap(rsaKeys)
        val trusted = hostKeyOf(rsaKeys.public)
        val told = CopyOnWriteArrayList<HostKey>()

        sftp(pinned = HostKey("", trusted.fingerprint), onAlgorithm = { told += it }).use { files ->
            assertTrue(runBlocking { files.list("/") }.any { it.name == "notes.txt" })

            // The same file system asks for that kind of key first when it connects again.
            sshd.keyPairProvider = KeyPairProvider.wrap(rsaKeys, hostKeys)
            sshd.activeSessions.forEach { it.close(true).await() }
            assertTrue(runBlocking { files.list("/") }.any { it.name == "notes.txt" })
        }

        assertEquals(listOf(trusted), told)
    }

    @Test
    fun `a key trusted with its kind needs none filled in`() {
        val told = CopyOnWriteArrayList<HostKey>()

        sftp(onAlgorithm = { told += it }).use { files -> runBlocking { files.list("/") } }

        assertEquals(emptyList<HostKey>(), told)
    }

    @Test
    fun `a wrong password is turned down`() {
        sftp(secret = Secret(password = "oak")).use { files ->
            refusal<FileSystemException.AuthFailed>(files)
        }
    }

    @Test
    fun `a folder that isn't there says so`() {
        sftp().use { files -> refusal<FileSystemException.NotFound>(files, "/gone") }
    }

    @Test
    fun `a private key signs in, and a file that isn't one can't be read`() {
        sftp(secret = Secret(privateKey = CLIENT_KEY), signIn = Server.SignIn.Key).use { files ->
            assertEquals(2, runBlocking { files.list("/") }.size)
        }
        val garbled = CLIENT_KEY.replace("b3BlbnNzaC1rZXktdjEA", "AAAA")
        sftp(secret = Secret(privateKey = garbled), signIn = Server.SignIn.Key).use { files ->
            refusal<FileSystemException.BadKey>(files)
        }
    }

    @Test
    fun `a key file damaged in any way can't be read`() {
        val passphrase = UUID.randomUUID().toString()
        val locked = privateKeyText(KeyPairGenerator.getInstance("EC").genKeyPair(), passphrase)
        val damaged =
            listOf(
                // A PuTTY key whose version isn't a number.
                """
                PuTTY-User-Key-File-x: ecdsa-sha2-nistp256
                Encryption: none
                Comment: test
                """
                    .trimIndent(),
                // A PuTTY key cut short after its first lines.
                """
                PuTTY-User-Key-File-2: ecdsa-sha2-nistp256
                Encryption: none
                Comment: test
                """
                    .trimIndent(),
                // OpenSSH keys locked in ways sshj doesn't know.
                rewritten(locked, from = "bcrypt", to = "scrypt"),
                rewritten(locked, from = "aes256-ctr", to = "aes256-xyz"),
            )
        for (key in damaged) {
            val secret = Secret(privateKey = key, passphrase = passphrase)
            sftp(secret = secret, signIn = Server.SignIn.Key).use { files ->
                refusal<FileSystemException.BadKey>(files)
            }
        }
    }

    @Test
    fun `a key that signs only with a security key is one tansu can't use`() {
        sftp(secret = Secret(privateKey = securityKeyText()), signIn = Server.SignIn.Key).use {
            refusal<FileSystemException.SecurityKeyNeeded>(it)
        }
    }

    @Test
    fun `a server with no way of connecting in common says so, rather than out of reach`() {
        sshd.stop(true)
        // sshj doesn't compress, so it has nothing in common with a server that only will.
        sshd =
            server().apply {
                compressionFactories = listOf(BuiltinCompressions.zlib)
                start()
            }

        sftp().use { refusal<FileSystemException.Incompatible>(it) }
    }

    @Test
    fun `asks first for the ciphers Android is quick at, and takes what else a server has`() {
        val spoken = CopyOnWriteArrayList<String>()
        sshd.addSessionListener(
            object : SessionListener {
                override fun sessionEvent(session: Session, event: SessionListener.Event) {
                    if (event != SessionListener.Event.Authenticated) return
                    spoken += session.getNegotiatedKexParameter(KexProposalOption.S2CENC)
                }
            }
        )
        val offers =
            listOf(
                sshd.cipherFactories,
                listOf(BuiltinCiphers.aes256gcm),
                listOf(BuiltinCiphers.aes256ctr, BuiltinCiphers.cc20p1305_openssh),
                listOf(BuiltinCiphers.aes256ctr),
            )
        val bytes = ByteArray(300_000) { it.toByte() }

        offers.forEachIndexed { n, offered ->
            sshd.cipherFactories = offered
            sftp().use { files ->
                runBlocking { files.write("/$n.bin").use { it.write(bytes) } }
                assertArrayEquals(bytes, readOn(files, "/$n.bin"))
            }
        }

        assertEquals(
            listOf(
                "aes128-gcm@openssh.com",
                "aes256-gcm@openssh.com",
                "chacha20-poly1305@openssh.com",
                "aes256-ctr",
            ),
            spoken,
        )
    }

    @Test
    fun `big writes reach a server that takes at most 256 KiB at a time`() {
        val bytes = ByteArray(1_000_000) { it.toByte() }
        sftp().use { files ->
            runBlocking {
                files.write("/photos/big.bin").use { out ->
                    // The size jobs write in.
                    bytes.asList().chunked(256 * 1024).forEach { out.write(it.toByteArray()) }
                }
            }
        }
        assertTrue(File(folder.root, "photos/big.bin").readBytes().contentEquals(bytes))
    }

    @Test
    fun `no more of a file is on its way unanswered than a job writes again if it breaks off`() {
        val answering = CountDownLatch(1)
        val listener =
            object : SftpEventListener {
                override fun writing(
                    session: ServerSession,
                    remoteHandle: String,
                    localHandle: FileHandle,
                    offset: Long,
                    data: ByteArray,
                    dataOffset: Int,
                    dataLen: Int,
                ) = answering.await()
            }
        sshd.subsystemFactories.forEach {
            (it as SftpSubsystemFactory).addSftpEventListener(listener)
        }
        val piece = ByteArray(32 * 1024)
        val sent = AtomicLong()

        sftp().use { files ->
            val out = runBlocking { files.write("/photos/big.bin") }
            val writing = thread {
                out.use {
                    repeat(PIECES) {
                        out.write(piece)
                        sent.addAndGet(piece.size.toLong())
                    }
                }
            }
            // Left to itself for a while, it waits with some on its way.
            writing.join(STALL_MILLIS)
            assertTrue(sent.get() in 1..FileSystem.UNSURE_END)

            answering.countDown()
            writing.join()
        }
        assertEquals(PIECES * piece.size.toLong(), File(folder.root, "photos/big.bin").length())
    }

    @Test
    fun `carries on writing a file part-way, keeping what's before`() {
        val bytes = ByteArray(1_000_000) { it.toByte() }
        sftp().use { files ->
            runBlocking {
                files.write("/photos/film.part").use { it.write(bytes, 0, HALF) }
                files.writeAt("/photos/film.part", HALF.toLong()).use {
                    it.write(bytes, HALF, bytes.size - HALF)
                }
            }
        }
        assertTrue(File(folder.root, "photos/film.part").readBytes().contentEquals(bytes))
    }

    @Test
    fun `a new file never writes over one that's there, unless told to replace it`() {
        sftp().use { files ->
            assertThrows(FileSystemException.Exists::class.java) {
                runBlocking { files.write("/notes.txt").close() }
            }
            assertEquals("hello", File(folder.root, "notes.txt").readText())

            runBlocking {
                files.write("/notes.txt", replace = true).use { it.write("bye".toByteArray()) }
            }
            assertEquals("bye", File(folder.root, "notes.txt").readText())
        }
    }

    @Test
    fun `a folder that's there says so, though OpenSSH only says it failed`() {
        sftp().use { files ->
            assertThrows(FileSystemException.Exists::class.java) {
                runBlocking { files.createFolder("/photos") }
            }
        }
    }

    @Test
    fun `a rename replaces the file there only when told to`() {
        File(folder.root, "new.txt").writeText("new")
        sftp().use { files ->
            assertThrows(FileSystemException.Exists::class.java) {
                runBlocking { files.rename("/new.txt", "/notes.txt") }
            }
            runBlocking { files.rename("/new.txt", "/notes.txt", replace = true) }
        }
        assertEquals("new", File(folder.root, "notes.txt").readText())
        assertTrue(!File(folder.root, "new.txt").exists())
    }

    @Test
    fun `a file read through as jobs read it is asked of the server once, in whole chunks`() {
        val bytes = Random(5).nextBytes(WHOLE)
        File(folder.root, "photos/film.mp4").writeBytes(bytes)
        sftp().use { files ->
            val (read, counts) = runBlocking { files.read("/photos/film.mp4") }.use(::readThrough)

            assertArrayEquals(bytes, read)
            // As much as is asked for, so a copy writes as much at a time as it reads.
            assertTrue(counts.dropLast(1).all { it == CHUNK })
            assertEquals(WHOLE.toLong(), served.get())
        }
    }

    @Test
    fun `the start of a file read a little at a time brings little more of it down`() {
        File(folder.root, "photos/big.jpg").writeBytes(Random(9).nextBytes(WHOLE))
        sftp().use { files ->
            runBlocking { files.read("/photos/big.jpg") }
                .use { input ->
                    // As a photo's start is read for the thumbnail in it: a marker, then the rest
                    // of its start, a few kilobytes at a time.
                    input.read()
                    input.read()
                    val piece = ByteArray(HEAD_PIECE)
                    repeat(HEAD / HEAD_PIECE) { input.readNBytes(piece, 0, piece.size) }
                }
            assertTrue(served.get() < 4 * HEAD)
        }
    }

    @Test
    fun `a picture left part-way had no more than half a megabyte on its way`() {
        File(folder.root, "photos/big.jpg").writeBytes(Random(9).nextBytes(WHOLE))
        sftp().use { files ->
            val piece = ByteArray(SMALL_PIECE)
            runBlocking { files.read("/photos/big.jpg") }
                .use { input -> repeat(4) { input.readNBytes(piece, 0, piece.size) } }

            assertTrue(
                "${served.get()}",
                served.get() <= 4 * SMALL_PIECE + MEGABYTE / 2 + SMALL_PIECE,
            )
        }
    }

    @Test
    fun `a file whose connection drops as it's read reads on where it broke, on a new one`() {
        val bytes = Random(7).nextBytes(WHOLE)
        File(folder.root, "photos/film.mp4").writeBytes(bytes)
        dropsAt.set(MEGABYTE.toLong())
        sftp().use { files ->
            assertArrayEquals(bytes, readOn(files, "/photos/film.mp4"))
            assertEquals(NEVER, dropsAt.get())
        }
    }

    @Test
    fun `a file whose connection breaks before sshj sees it end reads on, on a new one`() {
        val bytes = Random(8).nextBytes(WHOLE)
        File(folder.root, "photos/film.mp4").writeBytes(bytes)
        // What tansu sends fails, while what the server sent still comes in: sshj says it's
        // connected until it reads the connection's end.
        val sockets = BreakingSockets()
        drops = { sockets.breakAll() }
        dropsAt.set(MEGABYTE.toLong())
        sftp(sockets = sockets).use { files ->
            assertArrayEquals(bytes, readOn(files, "/photos/film.mp4"))
            assertEquals(NEVER, dropsAt.get())
        }
    }

    @Test
    fun `sshj tripping over itself as it connects says what it was, rather than out of reach`() {
        val sockets = BreakingSockets(trips = true)
        sftp(sockets = sockets).use { files ->
            val thrown = refusal<FileSystemException.Unexpected>(files)

            assertEquals("IllegalStateException: Tripped over itself", thrown.detail)
            // Not tried again, as a connection that dropped would be.
            assertEquals(1, sockets.count)
        }
    }

    @Test
    fun `a connection a stream lost fails every stream on it, and is made anew for what's next`() {
        val sockets = BreakingSockets()
        sftp(sockets = sockets).use { files ->
            val (notes, copy) =
                runBlocking { files.read("/notes.txt") to files.write("/photos/copy.txt") }
            sockets.breakAll()

            assertThrows(IOException::class.java) { notes.read() }
            // A write that trips over what the lost read left half-written.
            assertThrows(IOException::class.java) { copy.use { it.write(ByteArray(10)) } }
            assertEquals(
                setOf("notes.txt", "photos"),
                runBlocking { files.list("/") }.map { it.name }.toSet(),
            )
        }
    }

    @Test
    fun `a call tried only once goes through on a new connection, not the one a stream lost`() {
        val sockets = BreakingSockets()
        sftp(sockets = sockets).use { files ->
            val notes = runBlocking { files.read("/notes.txt") }
            sockets.breakAll()
            assertThrows(IOException::class.java) { notes.read() }

            // sshj still says the connection's up, and a rename isn't tried again on a new one.
            runBlocking { files.rename("/notes.txt", "/kept.txt") }

            assertEquals("hello", File(folder.root, "kept.txt").readText())
            assertEquals(2, sockets.count)
        }
    }

    @Test
    fun `fingerprints read the way ssh-keygen prints them`() {
        val blob = Base64.getDecoder().decode(CLIENT_PUBLIC_KEY)
        val key = Buffer.PlainBuffer(blob).readPublicKey()

        assertEquals(HostKey("ssh-ed25519", CLIENT_FINGERPRINT), hostKeyOf(key))
        assertEquals("ED25519", hostKeyOf(key).type)
    }

    /**
     * All of [path], read 256 KiB at a time as jobs read it. When the connection breaks, it's read
     * on from where it got to, once, as a job does.
     */
    private fun readOn(files: SftpFileSystem, path: String): ByteArray {
        val read = ByteArrayOutputStream()
        var broke = false
        while (true) {
            try {
                runBlocking { files.read(path, read.size().toLong()) }
                    .use { it.copyTo(read, CHUNK) }
                return read.toByteArray()
            } catch (e: IOException) {
                if (broke) throw e
                broke = true
            }
        }
    }

    /** All of [input], read 256 KiB at a time as jobs read it, and how much each read gave. */
    private fun readThrough(input: InputStream): Pair<ByteArray, List<Int>> {
        val read = ByteArrayOutputStream()
        val counts = mutableListOf<Int>()
        val buffer = ByteArray(CHUNK)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return read.toByteArray() to counts
            counts += count
            read.write(buffer, 0, count)
        }
    }

    /**
     * Counts the bytes the server reads out of its files into [served], to send, and drops the
     * connection, as [drop] does, once they reach [dropsAt].
     */
    private class Serving(
        private val served: AtomicLong,
        private val dropsAt: AtomicLong,
        private val drop: (ServerSession) -> Unit,
    ) : SftpEventListener {
        override fun read(
            session: ServerSession,
            remoteHandle: String,
            localHandle: FileHandle,
            offset: Long,
            data: ByteArray,
            dataOffset: Int,
            dataLen: Int,
            readLen: Int,
            thrown: Throwable?,
        ) {
            // Less than none at the file's end.
            if (readLen > 0) served.addAndGet(readLen.toLong())
            val at = dropsAt.get()
            if (at != NEVER && served.get() >= at && dropsAt.compareAndSet(at, NEVER)) {
                drop(session)
            }
        }
    }

    /**
     * Makes sockets as the system does, whose writes [breakAll] makes fail, as a connection's do
     * once the server's gone, while what was on its way still comes in.
     */
    private class BreakingSockets(private val trips: Boolean = false) : SocketFactory() {
        private val made = CopyOnWriteArrayList<BreakingSocket>()

        /** How many sockets were made. */
        val count: Int
            get() = made.size

        /** Breaks the sockets made so far; the next ones are whole. */
        fun breakAll() = made.forEach { it.broken = true }

        override fun createSocket(): Socket = BreakingSocket(trips).also { made += it }

        // sshj makes its sockets unconnected, and connects them itself.
        override fun createSocket(host: String?, port: Int): Socket = unconnectedOnly()

        override fun createSocket(host: InetAddress?, port: Int): Socket = unconnectedOnly()

        override fun createSocket(
            host: String?,
            port: Int,
            localHost: InetAddress?,
            localPort: Int,
        ): Socket = unconnectedOnly()

        override fun createSocket(
            address: InetAddress?,
            port: Int,
            localAddress: InetAddress?,
            localPort: Int,
        ): Socket = unconnectedOnly()

        private fun unconnectedOnly(): Nothing =
            throw UnsupportedOperationException("Only unconnected sockets are made")
    }

    /**
     * A socket whose writes fail once it's [broken]; one that [trips] fails to connect as no socket
     * would, as a library's own bug does.
     */
    private class BreakingSocket(private val trips: Boolean) : Socket() {
        @Volatile var broken = false

        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            check(!trips) { "Tripped over itself" }
            super.connect(endpoint, timeout)
        }

        override fun getOutputStream(): OutputStream {
            val sending = super.getOutputStream()
            return object : FilterOutputStream(sending) {
                override fun write(b: Int) {
                    checkWhole()
                    out.write(b)
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    checkWhole()
                    out.write(b, off, len)
                }
            }
        }

        private fun checkWhole() {
            if (broken) throw SocketException("Broken pipe")
        }
    }

    /**
     * OpenSSH speaks SFTP 3, which has no word for "already there": it answers with a plain
     * failure, where MINA would say more.
     */
    private object LikeOpenSsh : SftpErrorStatusDataHandler {
        override fun resolveSubStatus(
            sftpSubsystem: SftpSubsystemEnvironment,
            cmd: Int,
            e: Throwable,
            id: Int,
            vararg args: Any?,
        ): Int =
            if (e is FileAlreadyExistsException) SftpConstants.SSH_FX_FAILURE
            else
                SftpErrorStatusDataHandler.DEFAULT.resolveSubStatus(
                    sftpSubsystem,
                    cmd,
                    e,
                    id,
                    *args,
                )
    }

    private companion object {
        private const val HALF = 400_000
        const val NEVER = -1L
        const val MEGABYTE = 1024 * 1024

        /** What jobs read at a time. */
        const val CHUNK = 256 * 1024

        /** Three megabytes and a little, so the last piece the server sends is a short one. */
        const val WHOLE = 3 * MEGABYTE + 1000

        /** The most data OpenSSH's sftp-server takes in one write, near enough. */
        const val OPENSSH_MAX_WRITE = 256 * 1024 - 1024

        /** The most OpenSSH's sftp-server sends for one read: asked for more, it sends that. */
        const val OPENSSH_MAX_READ = 256 * 1024 - 1024

        /** The start of a photo read for its thumbnail, and the pieces it's read in. */
        const val HEAD = 64 * 1024
        const val HEAD_PIECE = 8 * 1024

        /** How many pieces of a file to write, more than may be on their way at once. */
        const val PIECES = 40
        const val STALL_MILLIS = 1_000L

        // A throwaway key made for this test with `ssh-keygen -t ed25519`; it guards nothing.
        val CLIENT_KEY =
            listOf(
                    "-----BEGIN OPENSSH PRIVATE KEY-----",
                    "b3BlbnNzaC1rZXktdjEAAAAABG5vbmUAAAAEbm9uZQAAAAAAAAABAAAAMwAAAAtzc2gtZW",
                    "QyNTUxOQAAACDk4vVgms1qvcRjV/yrUZRNzGVOiUVXCNuAFRc+/0c/jAAAAIhjcA21Y3AN",
                    "tQAAAAtzc2gtZWQyNTUxOQAAACDk4vVgms1qvcRjV/yrUZRNzGVOiUVXCNuAFRc+/0c/jA",
                    "AAAEDlEVj44bzkO0RFcuRy/Wi5A8DMlGoWADYZo8XIbmx77uTi9WCazWq9xGNX/KtRlE3M",
                    "ZU6JRVcI24AVFz7/Rz+MAAAAAAECAwQF",
                    "-----END OPENSSH PRIVATE KEY-----",
                )
                .joinToString("\n", postfix = "\n")
        const val CLIENT_PUBLIC_KEY =
            "AAAAC3NzaC1lZDI1NTE5AAAAIOTi9WCazWq9xGNX/KtRlE3MZU6JRVcI24AVFz7/Rz+M"
        // What `ssh-keygen -lf` prints for that key.
        const val CLIENT_FINGERPRINT = "SHA256:3+YdfCd7VxYj6vTHGfSg8y/dauFOlslggxoxhQQNZgw"

        const val KEY_LINE = 70
        const val RSA_BITS = 2048
        const val CHECK = 0x5eed_5eedL
        const val KEY_HANDLE = 64
        const val PAD_TO = 8

        /** The public key of RFC 8032's first Ed25519 test vector. */
        val RFC_8032_KEY =
            "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
                .chunked(2)
                .map { it.toInt(16).toByte() }
                .toByteArray()

        /**
         * An Ed25519 key kept on a security key, as `ssh-keygen -t ed25519-sk` writes one: the file
         * holds only a handle, and the key itself never leaves the security key.
         */
        fun securityKeyText(): String {
            val type = "sk-ssh-ed25519@openssh.com"
            val public =
                Buffer.PlainBuffer().putString(type).putBytes(RFC_8032_KEY).putString("ssh:")
            val private =
                Buffer.PlainBuffer()
                    .putUInt32(CHECK)
                    .putUInt32(CHECK)
                    .putString(type)
                    .putBytes(RFC_8032_KEY)
                    .putString("ssh:")
                    .putByte(1)
                    .putBytes(Random(8).nextBytes(KEY_HANDLE))
                    .putString("")
                    .putString("test")
            var pad = 1
            while (private.available() % PAD_TO != 0) private.putByte((pad++).toByte())
            val file =
                Buffer.PlainBuffer()
                    .putRawBytes("openssh-key-v1\u0000".toByteArray(Charsets.US_ASCII))
                    .putString("none")
                    .putString("none")
                    .putString("")
                    .putUInt32(1L)
                    .putBytes(public.compactData)
                    .putBytes(private.compactData)
            return keyFile(file.compactData)
        }

        /** [keys] as an OpenSSH private key file says them, locked with [passphrase]. */
        fun privateKeyText(keys: KeyPair, passphrase: String): String {
            val lock =
                OpenSSHKeyEncryptionContext().apply {
                    password = passphrase
                    cipherName = "AES"
                    cipherMode = "CTR"
                    cipherType = "256"
                }
            val out = ByteArrayOutputStream()
            OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(keys, "test", lock, out)
            return out.toString(Charsets.US_ASCII.name())
        }

        /** [key], an OpenSSH private key file, with [from] in it changed to [to], as long. */
        fun rewritten(key: String, from: String, to: String): String {
            val lines = key.lines().filter { it.isNotBlank() }
            val body = Base64.getMimeDecoder().decode(lines.drop(1).dropLast(1).joinToString(""))
            val text = String(body, Charsets.ISO_8859_1)
            check(from in text && from.length == to.length)
            return keyFile(text.replace(from, to).toByteArray(Charsets.ISO_8859_1))
        }

        /** An OpenSSH private key file holding [body]. */
        fun keyFile(body: ByteArray): String =
            (listOf("-----BEGIN OPENSSH PRIVATE KEY-----") +
                    Base64.getEncoder().encodeToString(body).chunked(KEY_LINE) +
                    "-----END OPENSSH PRIVATE KEY-----")
                .joinToString("\n", postfix = "\n")
    }
}
