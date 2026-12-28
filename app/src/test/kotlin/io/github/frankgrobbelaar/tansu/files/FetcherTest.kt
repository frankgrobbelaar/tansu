package io.github.frankgrobbelaar.tansu.files

import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FetcherTest {
    @get:Rule val folder = TemporaryFolder()

    private val nas = MemoryFileSystem()

    /** What was read from the server, in order. */
    private val read = mutableListOf<String>()
    private val counted =
        object : FileSystem by nas {
            override suspend fun read(path: String, offset: Long): InputStream {
                read += path
                return nas.read(path, offset)
            }
        }

    private fun drawer(files: FileSystem = counted) =
        Drawer("nas", "NAS", Drawer.Kind.Smb, "/", files)

    /** Puts [text] at [path] on the server, and says how it's listed. */
    private fun put(path: String, text: String, modified: Long = 1_000): Entry {
        nas.file(path, text).dated(path, modified)
        return runBlocking { checkNotNull(nas.stat(path)) }
    }

    @Test
    fun `a name too long for the phone is cut to fit, keeping its extension and whole characters`() {
        // 104 characters a Windows share takes, but 304 bytes.
        val long = "写".repeat(100) + ".jpg"

        assertEquals("写".repeat(83) + ".jpg", fitted(long))
        assertTrue(fitted(long).toByteArray().size <= NAME_BYTES)
        assertEquals("IMG_1.jpg", fitted("IMG_1.jpg"))
        // A character in two halves, as an emoji is, is never cut between them.
        assertEquals("😀".repeat(63), fitted("😀".repeat(70)))
    }

    @Test
    fun `files whose names come out the same once cut are each fetched whole`() {
        val stem = "写".repeat(100)
        val entries = listOf(put("/Photos/${stem}1.jpg", "one"), put("/Photos/${stem}2.jpg", "two"))

        val got = runBlocking { Fetcher(folder.root).fetch(drawer(), entries) {} }

        assertEquals(listOf("one", "two"), got.map { it.readText() })
        assertEquals(setOf("写".repeat(83) + ".jpg"), got.map { it.name }.toSet())
    }

    @Test
    fun `a read that fails as it closes is a failure Browse can say, not one that closes tansu`() {
        val entry = put("/Photos/IMG_1.jpg", "one")
        // As an SFTP file whose connection drops as it's closed.
        val dropping =
            object : FileSystem by nas {
                override suspend fun read(path: String, offset: Long): InputStream {
                    val stream = nas.read(path, offset)
                    return object : FilterInputStream(stream) {
                        override fun close() = throw IOException("Connection lost")
                    }
                }
            }

        assertThrows(FileSystemException.Unreadable::class.java) {
            runBlocking { Fetcher(folder.root).fetch(drawer(dropping), listOf(entry)) {} }
        }
    }

    @Test
    fun `a read the server turns down says why`() {
        val entry = put("/Photos/IMG_1.jpg", "one")
        // As an SMB file this login may list, but not read.
        val refusing =
            object : FileSystem by nas {
                override suspend fun read(path: String, offset: Long): InputStream =
                    object : InputStream() {
                        override fun read(): Int =
                            throw StreamRefused(FileSystemException.AccessDenied(path))
                    }
            }

        assertThrows(FileSystemException.AccessDenied::class.java) {
            runBlocking { Fetcher(folder.root).fetch(drawer(refusing), listOf(entry)) {} }
        }
    }

    @Test
    fun `a big file for another app comes over the connection for transfers, and no other does`() {
        val transfers = mutableListOf<String>()
        val files =
            RememberingFileSystem(
                counted,
                transfers =
                    object : FileSystem by nas {
                        override suspend fun read(path: String, offset: Long): InputStream =
                            nas.read(path, offset).also { transfers += path }
                    },
            )
        val film = put("/film.mkv", "f".repeat(5 * 1024 * 1024))
        val plan = put("/plan.pdf", "plan")
        val photo = put("/photo.jpg", "p".repeat(5 * 1024 * 1024))
        val fetcher = Fetcher(folder.root)

        runBlocking {
            fetcher.fetch(drawer(files), listOf(film, plan))
            fetcher.fetchPicture(drawer(files), photo)
        }

        assertEquals(listOf("/film.mkv"), transfers)
        assertEquals(listOf("/plan.pdf", "/photo.jpg"), read)
    }

    @Test
    fun `a file fetched before is there at once, for as long as the server's hasn't changed`() =
        runBlocking {
            val fetcher = Fetcher(folder.root)
            val plan = put("/plan.pdf", "draft")
            val first = fetcher.fetch(drawer(), listOf(plan)) {}
            val progress = mutableListOf<Long>()

            assertEquals(first, fetcher.fetch(drawer(), listOf(plan)) { progress += it })
            assertEquals(listOf("/plan.pdf"), read)
            assertEquals(listOf(5L), progress)

            // Changed since it was listed, though only its date says so.
            val final = put("/plan.pdf", "final", modified = 2_000)
            assertEquals(listOf("final"), fetcher.fetch(drawer(), listOf(plan)) {}.texts())
            assertEquals(listOf("final"), fetcher.fetch(drawer(), listOf(final)) {}.texts())
            // A copy from before tansu was last started is as good.
            assertEquals(
                listOf("final"),
                Fetcher(folder.root).fetch(drawer(), listOf(final)) {}.texts(),
            )
            assertEquals(listOf("/plan.pdf", "/plan.pdf"), read)
        }

    @Test
    fun `a file that can't be told from its next version is fetched each time`() = runBlocking {
        val fetcher = Fetcher(folder.root)
        val undated = put("/plan.pdf", "draft", modified = 0)
        fetcher.fetch(drawer(), listOf(undated)) {}
        put("/plan.pdf", "final", modified = 0)
        assertEquals(listOf("final"), fetcher.fetch(drawer(), listOf(undated)) {}.texts())

        // Grown since it was listed, then put back as it was.
        val listed = put("/notes.txt", "old")
        put("/notes.txt", "newer", modified = 2_000)
        assertEquals(listOf("newer"), fetcher.fetch(drawer(), listOf(listed)) {}.texts())
        put("/notes.txt", "old")
        assertEquals(listOf("old"), fetcher.fetch(drawer(), listOf(listed)) {}.texts())
    }

    @Test
    fun `there's room for so much, and what was wanted longest ago makes way`() = runBlocking {
        val fetcher = Fetcher(folder.root, room = 10)
        val (a, b, c) = listOf("a", "b", "c").map { put("/$it.txt", it.repeat(4)) }
        val keptA = fetcher.fetch(drawer(), listOf(a)) {}.single().wanted(secondsAgo = 30)
        val keptB = fetcher.fetch(drawer(), listOf(b)) {}.single().wanted(secondsAgo = 20)
        // Wanted again, it's no longer the first to go.
        fetcher.fetch(drawer(), listOf(a)) {}

        fetcher.fetch(drawer(), listOf(c)) {}
        assertTrue(keptA.exists())
        assertFalse(keptB.exists())

        // Those fetched together don't make way for each other, however much room that takes.
        val all = fetcher.fetch(drawer(), listOf(a, b, c)) {}
        assertEquals(listOf("aaaa", "bbbb", "cccc"), all.texts())

        fetcher.clear()
        assertTrue(all.none { it.exists() })
    }

    @Test
    fun `looking at pictures leaves alone what another app may still be sending`() = runBlocking {
        val fetcher = Fetcher(folder.root, room = 10)
        val films = listOf("a", "b", "c").map { put("/$it.mkv", it.repeat(4)) }
        val pictures = listOf("d", "e", "f").map { put("/$it.jpg", it.repeat(4)) }
        val shared = fetcher.fetch(drawer(), films).onEach { it.wanted(secondsAgo = 60) }

        // They have all the room to themselves, though what's shared is over it already.
        val shown = pictures.mapIndexed { at, picture ->
            fetcher.fetchPicture(drawer(), picture).wanted(secondsAgo = 30L - at)
        }
        assertTrue(shared.all { it.exists() })
        assertEquals(listOf(false, true, true), shown.map { it.exists() })

        // Until something else is fetched for another app.
        val plan = fetcher.fetch(drawer(), listOf(put("/plan.pdf", "plan"))).single()
        assertTrue(plan.exists())
        assertTrue(shared.none { it.exists() })
    }

    @Test
    fun `a fetch that's cut short leaves nothing behind`() = runBlocking {
        val film = put("/film.mkv", "film")
        val begun = CompletableDeferred<Unit>()
        val slow =
            object : FileSystem by nas {
                override suspend fun read(path: String, offset: Long): InputStream {
                    begun.complete(Unit)
                    awaitCancellation()
                }
            }
        // One that tansu's process ended in the middle of.
        val left = folder.root.resolve("fetching/1/half.mkv")
        left.parentFile!!.mkdirs()
        left.writeText("fi")

        val fetching = launch { Fetcher(folder.root).fetch(drawer(slow), listOf(film)) {} }
        begun.await()
        fetching.cancelAndJoin()

        assertEquals(emptyList<File>(), folder.root.walk().filter { it.isFile }.toList())
    }

    private fun List<File>.texts() = map { it.readText() }

    /** Has this copy last wanted that long ago. */
    private fun File.wanted(secondsAgo: Long) = also {
        checkNotNull(parentFile).setLastModified(System.currentTimeMillis() - secondsAgo * 1000)
    }

    private companion object {
        const val NAME_BYTES = 255
    }
}
