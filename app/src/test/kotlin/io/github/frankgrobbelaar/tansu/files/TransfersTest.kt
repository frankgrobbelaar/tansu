package io.github.frankgrobbelaar.tansu.files

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a transfer's own connection carries, and what it does without one. */
class TransfersTest : RememberingFixture() {
    /** One of the connections to the server that has the [files], which says what went over it. */
    private class Connection(private val files: FileSystem) : FileSystem, Closeable {
        val carried = mutableListOf<String>()

        /** Has it fail as it's next used, as when the server turns it away. */
        var failure: FileSystemException? = null
        var closed = false

        private suspend fun <T> carrying(what: String, call: suspend () -> T): T {
            carried += what
            failure?.let { throw it }
            return call()
        }

        override suspend fun list(path: String) = carrying("list") { files.list(path) }

        override suspend fun stat(path: String) = carrying("stat") { files.stat(path) }

        override suspend fun read(path: String, offset: Long): InputStream =
            carrying("read") { files.read(path, offset) }

        override suspend fun write(path: String, replace: Boolean): OutputStream =
            carrying("write") { files.write(path, replace) }

        override suspend fun writeAt(path: String, offset: Long): OutputStream =
            carrying("writeAt") { files.writeAt(path, offset) }

        override suspend fun createFolder(path: String) =
            carrying("createFolder") { files.createFolder(path) }

        override suspend fun rename(from: String, to: String, replace: Boolean) =
            carrying("rename") { files.rename(from, to, replace) }

        override suspend fun delete(path: String) = carrying("delete") { files.delete(path) }

        override suspend fun setModified(path: String, modified: Long) =
            carrying("setModified") { files.setModified(path, modified) }

        override fun close() {
            closed = true
        }
    }

    private val browsing = Connection(disk)
    private val own = Connection(disk)

    @Test
    fun `what's in files goes over the transfer's own connection, and the rest over the drawer's`() =
        runTest {
            val job = remembering(files = browsing, transfers = own).forTransfer()

            job.createFolder("/Films")
            job.write("/Films/a.part").use { it.write("film".toByteArray()) }
            job.writeAt("/Films/a.part", 4).use { it.write("s".toByteArray()) }
            job.stat("/Films/a.part")
            job.setModified("/Films/a.part", 1)
            job.rename("/Films/a.part", "/Films/a.mkv")
            assertEquals("films", job.read("/Films/a.mkv").use { it.reader().readText() })
            job.list("/Films")
            job.delete("/Films/a.mkv")

            assertEquals(listOf("write", "writeAt", "read"), own.carried)
            assertEquals(
                listOf("createFolder", "stat", "setModified", "rename", "list", "delete"),
                browsing.carried,
            )
        }

    @Test
    fun `a folder a transfer writes in is forgotten, as with any change`() = runTest {
        disk.file("/Films/a.mkv", "a")
        val files = remembering(files = browsing, transfers = own)
        files.open("/Films")

        files.forTransfer().write("/Films/b.mkv").close()

        assertNull(files.remembered("/Films"))
    }

    @Test
    fun `a transfer whose own connection is turned away shares the drawer's, asking once`() =
        runTest {
            disk.file("/a.txt", "a").file("/b.txt", "b")
            val refusals =
                listOf(
                    FileSystemException.AuthFailed("nas"),
                    FileSystemException.Unreachable("nas"),
                    // As a Windows PC with as many connections as it takes says it.
                    FileSystemException.Unreadable(""),
                )
            for (refusal in refusals) {
                own.carried.clear()
                own.failure = refusal
                val job = remembering(files = browsing, transfers = own).forTransfer()

                assertEquals("a", job.read("/a.txt").use { it.reader().readText() })
                assertEquals("b", job.read("/b.txt").use { it.reader().readText() })
                assertEquals(listOf("read"), own.carried)
            }
        }

    @Test
    fun `a transfer waits for its own connection to come back once it has had one`() = runTest {
        disk.file("/a.txt", "a")
        val job = remembering(files = browsing, transfers = own).forTransfer()
        job.read("/a.txt").close()

        own.failure = FileSystemException.Unreachable("nas")
        assertTrue(failureOf { job.read("/a.txt") } is FileSystemException.Unreachable)
        own.failure = null
        job.read("/a.txt").close()

        assertEquals(emptyList<String>(), browsing.carried)
    }

    @Test
    fun `a file that isn't there says so, and the next one still has the connection`() = runTest {
        disk.file("/a.txt", "a")
        val job = remembering(files = browsing, transfers = own).forTransfer()

        assertTrue(failureOf { job.read("/gone.txt") } is FileSystemException.NotFound)
        job.read("/a.txt").close()
        assertTrue(failureOf { job.read("/gone.txt") } is FileSystemException.NotFound)

        assertEquals(listOf("read", "read", "read"), own.carried)
        assertEquals(listOf("read"), browsing.carried)
    }

    @Test
    fun `a drawer with the one connection uses that, and each is closed with its drawer`() =
        runTest {
            val phone = remembering(files = browsing)
            assertSame(phone, phone.forTransfer())
            assertSame(disk, disk.forTransfer())

            remembering(files = browsing, transfers = own).close()
            assertTrue(browsing.closed && own.closed)
        }
}
