package io.github.frankgrobbelaar.tansu.files

import com.hierynomus.smbj.SMBClient
import io.github.frankgrobbelaar.tansu.servers.Secret
import io.github.frankgrobbelaar.tansu.servers.Secrets
import io.github.frankgrobbelaar.tansu.servers.Server
import java.security.Security
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.AfterClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.Transferable
import org.testcontainers.utility.DockerImageName

/**
 * SmbFileSystem against a real Samba server in Docker. CI always has Docker; without it, as on a
 * laptop that hasn't got it, these tests are skipped.
 */
class SmbFileSystemTest {
    private class OneSecret(val secret: Secret) : Secrets {
        override suspend fun read(serverId: String) = secret

        override suspend fun write(serverId: String, secret: Secret) = Unit

        override suspend fun forget(serverId: String) = Unit
    }

    private fun smb(share: String = "Media", password: String = "oak") =
        SmbFileSystem(
            Server(
                id = "nas",
                name = "NAS",
                kind = Server.Kind.Smb,
                host = samba.host,
                port = samba.getMappedPort(SMB_PORT),
                share = share,
                username = "sam",
            ),
            OneSecret(Secret(password = password)),
        )

    /** Lists [path], expecting [T] to be thrown. */
    private inline fun <reified T : FileSystemException> refusal(
        files: SmbFileSystem,
        path: String = "/",
    ): T = assertThrows(T::class.java) { runBlocking { files.list(path) } }

    @Test
    fun `lists a share with a username and password`() {
        smb().use { files ->
            val entries = runBlocking { files.list("/") }.associateBy { it.name }

            // Other tests leave files of theirs in the share; these must be there.
            assertTrue(entries.keys.containsAll(setOf("hello.txt", "Films")))
            assertEquals(5L, entries.getValue("hello.txt").size)
            assertEquals("/Films", entries.getValue("Films").path)
            assertTrue(entries.getValue("Films").isFolder)
            assertEquals(1, runBlocking { files.list("/Films") }.size)
        }
    }

    @Test
    fun `a folder listed again shows what the server itself put there meanwhile`() {
        // Samba lets a client keep a folder's listing until it says it changed, and can't say so
        // for a change made behind it. This only tests something while it does let it.
        val offered =
            SMBClient().use { client ->
                client
                    .connect(samba.host, samba.getMappedPort(SMB_PORT))
                    .connectionContext
                    .supportsDirectoryLeasing()
            }
        assertTrue("Samba no longer lets a listing be kept", offered)
        smb().use { files ->
            val before = runBlocking { files.list("/Inbox") }.map { it.name }
            samba.execInContainer("touch", "/media/Inbox/new.txt")
            val after = runBlocking { files.list("/Inbox") }.map { it.name }

            assertEquals(listOf("old.txt"), before)
            assertEquals(setOf("old.txt", "new.txt"), after.toSet())
        }
    }

    @Test
    fun `a file and a folder take the date they're given`() {
        smb().use { files ->
            runBlocking {
                files.createFolder("/Dated")
                files.write("/Dated/film.mkv").use { it.write("film".toByteArray()) }
                files.setModified("/Dated/film.mkv", 1_700_000_000_123)
                files.setModified("/Dated", 1_600_000_000_000)

                assertEquals(1_700_000_000_123, files.list("/Dated").single().modified)
                assertEquals(1_600_000_000_000, files.stat("/Dated")?.modified)
            }
        }
    }

    @Test
    fun `what one connection writes, the other renames, dates and lists at once`() {
        smb().use { browsing ->
            smb().use { transfers ->
                val job = RememberingFileSystem(browsing, transfers = transfers).forTransfer()
                runBlocking {
                    job.createFolder("/Carried")
                    job.write("/Carried/film.part").use { it.write(ByteArray(BIG)) }
                    assertEquals(BIG.toLong(), job.stat("/Carried/film.part")?.size)
                    job.setModified("/Carried/film.part", 1_700_000_000_123)
                    job.rename("/Carried/film.part", "/Carried/film.mkv")
                    val film = job.list("/Carried").single()

                    assertEquals("film.mkv", film.name)
                    assertEquals(BIG.toLong(), film.size)
                    assertEquals(1_700_000_000_123, film.modified)
                    job.read("/Carried/film.mkv").use { assertEquals(BIG, it.readBytes().size) }
                    job.delete("/Carried/film.mkv")
                    assertEquals(emptyList<Entry>(), job.list("/Carried"))
                }
            }
        }
    }

    @Test
    fun `folders are looked into many at a time, over the one connection`() {
        val made = "2024-03-01 10:00:00"
        val script =
            "for i in $(seq 40); do mkdir -p /media/Tree/${'$'}i/deep && cd /media/Tree/${'$'}i && " +
                "touch -d '$made' deep/new.txt && touch -d '2020-01-01 10:00:00' deep .; done"
        assertEquals(0, samba.execInContainer("sh", "-c", script).exitCode)
        smb().use { smb ->
            val files = RememberingFileSystem(smb)
            val found = runBlocking {
                val folders = files.list("/Tree")
                files.lookAhead(flowOf(folders)).collect()
                files.filledIn(folders)
            }

            assertEquals(40, found.size)
            assertEquals(setOf(1), found.map { it.childCount }.toSet())
            val changed = LocalDateTime.parse(made.replace(' ', 'T')).toInstant(ZoneOffset.UTC)
            assertEquals(setOf(changed.toEpochMilli()), found.map { it.changed }.toSet())
        }
    }

    @Test
    fun `a wrong password is turned down`() {
        smb(password = "elm").use { files -> refusal<FileSystemException.AuthFailed>(files) }
    }

    @Test
    fun `a share that isn't there says so`() {
        smb(share = "Gone").use { files -> refusal<FileSystemException.ShareMissing>(files) }
    }

    @Test
    fun `a share that isn't there can still say which shares there are`() {
        smb(share = "Gone").use { files ->
            val shares = runBlocking { files.shares() }

            assertTrue("Media" in shares)
            // IPC$ is a share of pipes, not of files.
            assertFalse(shares.any { it.endsWith("$") })
        }
    }

    @Test
    fun `a wrong password can't list the shares either`() {
        smb(share = "Gone", password = "elm").use { files ->
            assertThrows(FileSystemException.AuthFailed::class.java) {
                runBlocking { files.shares() }
            }
        }
    }

    @Test
    fun `a folder that isn't there says so`() {
        smb().use { files -> refusal<FileSystemException.NotFound>(files, "/Gone") }
    }

    @Test
    fun `a link back up lists as the folder it leads to, with the id that folder's stat gives`() {
        smb().use { files ->
            val loop = checkNotNull(runBlocking { files.stat("/Loop") })
            val up = runBlocking { files.list("/Loop") }.single { it.name == "up" }

            assertTrue(up.isFolder)
            assertFalse(up.isLink)
            assertNotNull(loop.id)
            assertEquals(loop.id, up.id)
        }
    }

    @Test
    fun `what's in a link to a folder elsewhere says so, and what's in that folder doesn't`() {
        smb().use { files ->
            fun list(path: String) = runBlocking { files.list(path) }
            list("/")

            assertFalse(list("/Films").areBehindLink)
            assertFalse(list("/Shelf").areBehindLink)
            assertFalse(list("/Shelf/Plain").areBehindLink)
            assertTrue(list("/Shelf/films").areBehindLink)
            assertTrue(list("/Shelf/top").areBehindLink)
            // What's in the folder is in it, by way of the link too.
            assertFalse(list("/Shelf/top/Films").areBehindLink)
        }
    }

    @Test
    fun `a new file never writes over one that's there, in any case, unless told to replace it`() {
        smb().use { files ->
            runBlocking { files.write("/notes.txt").use { it.write("mine".toByteArray()) } }
            assertThrows(FileSystemException.Exists::class.java) {
                runBlocking { files.write("/NOTES.TXT").close() }
            }
            runBlocking {
                files.write("/notes.txt", replace = true).use { it.write("new".toByteArray()) }
            }
            val text = runBlocking {
                files.read("/notes.txt").use { it.readBytes().decodeToString() }
            }
            assertEquals("new", text)
        }
    }

    @Test
    fun `a rename replaces the file there only when told to, in any case`() {
        smb().use { files ->
            runBlocking {
                files.write("/first.txt").use { it.write("first".toByteArray()) }
                files.write("/second.txt").use { it.write("second".toByteArray()) }
            }
            assertThrows(FileSystemException.Exists::class.java) {
                runBlocking { files.rename("/second.txt", "/FIRST.TXT") }
            }
            runBlocking { files.rename("/second.txt", "/first.txt", replace = true) }
            val text = runBlocking {
                files.read("/first.txt").use { it.readBytes().decodeToString() }
            }
            assertEquals("second", text)
        }
    }

    @Test
    fun `reads a file bigger than a chunk, from part-way, whole`() {
        // Read a chunk at a time with the next asked for ahead, as a server across Tailscale needs.
        val bytes = ByteArray(BIG) { (it % PRIME).toByte() }
        smb().use { files ->
            runBlocking { files.write("/big.bin").use { it.write(bytes) } }
            val tail = runBlocking { files.read("/big.bin", offset = PART).use { it.readBytes() } }
            assertArrayEquals(bytes.copyOfRange(PART.toInt(), BIG), tail)

            // Whoever stops part-way, with more on its way, doesn't get in the next one's.
            repeat(3) {
                val start = runBlocking {
                    files.read("/big.bin").use { it.readNBytes(PART.toInt()) }
                }
                assertArrayEquals(bytes.copyOf(PART.toInt()), start)
            }
            val all = runBlocking { files.read("/big.bin").use { it.readBytes() } }
            assertArrayEquals(bytes, all)
        }
    }

    @Test
    fun `listing the shares leaves a file that's being read open`() {
        val bytes = ByteArray(BIG) { (it % PRIME).toByte() }
        smb().use { files ->
            runBlocking { files.write("/shared.bin").use { it.write(bytes) } }
            val read = runBlocking {
                files.read("/shared.bin").use { input ->
                    val start = input.readNBytes(PART.toInt())
                    // Asked of the drawer's own file system, as Browse asks.
                    files.shares()
                    start + input.readBytes()
                }
            }

            assertArrayEquals(bytes, read)
        }
    }

    @Test
    fun `carries on writing a file part-way, keeping what's before`() {
        val bytes = ByteArray(BIG) { (it % PRIME).toByte() }
        smb().use { files ->
            runBlocking {
                files.write("/film.part").use { it.write(bytes, 0, PART.toInt()) }
                files.writeAt("/film.part", PART).use {
                    it.write(bytes, PART.toInt(), BIG - PART.toInt())
                }
            }
            val all = runBlocking { files.read("/film.part").use { it.readBytes() } }
            assertArrayEquals(bytes, all)
        }
    }

    companion object {
        private const val SMB_PORT = 445
        private const val BIG = 3_000 * 1024
        private const val PART = 300 * 1024L
        private const val PRIME = 251

        /** A user, and a share it can write to: the files copied in are root's. */
        private val CONFIG =
            """
            auth:
              - {user: sam, group: sam, uid: 1000, gid: 1000, password: oak}
            share:
              - name: Media
                path: /media
                readonly: no
                guestok: no
                validusers: sam
                options: ["force user = root"]
            """
                .trimIndent()
        private lateinit var samba: GenericContainer<*>

        @BeforeClass
        @JvmStatic
        fun startSamba() {
            // As tansu does when it starts: Android signs messages itself, and the system here
            // can't without it.
            Security.addProvider(BouncyCastleProvider())
            // CI always has Docker: without it there, these fail rather than quietly not run.
            assumeTrue(
                "Docker isn't available, so the Samba tests are skipped",
                System.getenv("CI") != null || DockerClientFactory.instance().isDockerAvailable,
            )
            samba =
                GenericContainer(DockerImageName.parse("crazymax/samba:4.23.15"))
                    .withExposedPorts(SMB_PORT)
                    .withCopyToContainer(Transferable.of(CONFIG), "/data/config.yml")
                    .withCopyToContainer(Transferable.of("hello"), "/media/hello.txt")
                    .withCopyToContainer(Transferable.of("film"), "/media/Films/a.mkv")
                    .withCopyToContainer(Transferable.of("old"), "/media/Inbox/old.txt")
                    .waitingFor(Wait.forListeningPort())
            samba.start()
            // A link back up to the folder it's in, which Samba follows, as it does by default, and
            // links to folders elsewhere.
            samba.execInContainer(
                "sh",
                "-c",
                "mkdir -p /media/Loop /media/Shelf/Plain && " +
                    "ln -s /media/Loop /media/Loop/up && " +
                    "touch /media/Shelf/Plain/a.txt && " +
                    "ln -s /media/Films /media/Shelf/films && ln -s /media /media/Shelf/top",
            )
        }

        @AfterClass
        @JvmStatic
        fun stopSamba() {
            if (::samba.isInitialized) samba.stop()
        }
    }
}
