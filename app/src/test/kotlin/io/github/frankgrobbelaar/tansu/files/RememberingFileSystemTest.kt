package io.github.frankgrobbelaar.tansu.files

import java.io.Closeable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What's remembered of a drawer's folders, for how long, and what looking into them asks for. */
@OptIn(ExperimentalCoroutinesApi::class)
class RememberingFileSystemTest : RememberingFixture() {
    @Test
    fun `what a folder held is remembered, and asked for again each time it's listed`() = runTest {
        disk.file("/Films/a.mkv", "a")
        val files = remembering()
        assertNull(files.remembered("/Films"))

        files.open("/Films")
        disk.file("/Films/b.mkv", "b")

        assertEquals(listOf("a.mkv"), files.remembered("/Films")?.names())
        assertEquals(listOf("a.mkv", "b.mkv"), files.open("/Films").names())
        assertEquals(listOf("a.mkv", "b.mkv"), files.remembered("/Films")?.names())
        assertEquals(listOf("/Films", "/Films"), disk.listed)
    }

    @Test
    fun `a folder tansu changes is forgotten, and so is one that's gone`() = runTest {
        val files = remembering()
        val changes =
            listOf<suspend () -> Unit>(
                { files.write("/Films/b.mkv").close() },
                { files.writeAt("/Films/b.mkv", 0).close() },
                { files.setModified("/Films/b.mkv", 1) },
                { files.rename("/Films/b.mkv", "/Films/c.mkv") },
                { files.rename("/Films/c.mkv", "/c.mkv") },
                { files.rename("/c.mkv", "/Films/d.mkv") },
                { files.createFolder("/Films/New") },
                { files.delete("/Films/d.mkv") },
            )
        disk.file("/Films/a.mkv", "a")
        for (change in changes) {
            files.open("/Films")
            change()
            assertNull(files.remembered("/Films"))
        }

        files.open("/Films/New")
        files.rename("/Films/New", "/Films/Old")
        assertNull(files.remembered("/Films/New"))

        files.open("/Films/Old")
        disk.delete("/Films/Old")
        assertTrue(failureOf { files.open("/Films/Old") } is FileSystemException.NotFound)
        assertNull(files.remembered("/Films/Old"))
    }

    @Test
    fun `a listing on its way as tansu changes the folder isn't what's remembered`() = runTest {
        disk.file("/Films/a.mkv", "a").file("/Music/a.mp3", "a")
        val files = remembering()
        val onItsWay = CompletableDeferred<Unit>().also { disk.gates["/Films"] = it }
        val listing = launch { files.open("/Films") }
        val elsewhere = CompletableDeferred<Unit>().also { disk.gates["/Music"] = it }
        val other = launch { files.open("/Music") }
        testScheduler.runCurrent()

        files.delete("/Films/a.mkv")
        onItsWay.complete(Unit)
        elsewhere.complete(Unit)
        listing.join()
        other.join()

        assertNull(files.remembered("/Films"))
        assertEquals(listOf("a.mp3"), files.remembered("/Music")?.names())
    }

    @Test
    fun `an answer that took its time doesn't stand in for a later one`() = runTest {
        disk.file("/Films/a.mkv", "a")
        val files = remembering()
        val slow = CompletableDeferred<Unit>().also { disk.gates["/Films"] = it }
        val looking = launch { files.lookedInto("/") }
        testScheduler.runCurrent()

        now = now.plusSeconds(1)
        disk.file("/Films/b.mkv", "b")
        files.open("/Films")
        slow.complete(Unit)
        looking.join()

        assertEquals(listOf("a.mkv", "b.mkv"), files.remembered("/Films")?.names())
    }

    @Test
    fun `a folder pulled down as it's first listed is remembered all the same`() = runTest {
        disk.file("/Films/a.mkv", "a")
        val files = remembering()
        val held = CompletableDeferred<Unit>().also { disk.gates["/Films"] = it }
        val listing = launch { files.open("/Films") }
        testScheduler.runCurrent()

        files.doubt()
        held.complete(Unit)
        listing.join()

        assertEquals(listOf("a.mkv"), files.remembered("/Films")?.names())
    }

    /** Fills each of these folders with so many files. */
    private fun fill(files: Int, vararg folders: String) {
        for (folder in folders) repeat(files) { disk.file("$folder/$it", "") }
    }

    @Test
    fun `only so much is remembered, and what was wanted longest ago goes first`() = runTest {
        fill(7_000, "/A", "/B", "/C", "/D", "/E")
        val files = remembering()

        for (path in listOf("/A", "/B", "/C", "/D")) files.open(path)
        files.remembered("/A")
        files.open("/E")

        assertNull(files.remembered("/B"))
        for (path in listOf("/A", "/C", "/D", "/E")) {
            assertEquals(path, 7_000, files.remembered(path)?.size)
        }
    }

    @Test
    fun `what was opened is remembered longer than what was only looked into`() = runTest {
        fill(7_000, "/Opened", "/Next", "/Next/A", "/Next/B", "/Next/C")
        disk.dated("/Next", daysAgo(1)).dated("/Next/A", daysAgo(2))
        disk.dated("/Next/B", daysAgo(3)).dated("/Next/C", daysAgo(4))
        val files = remembering(reach = 100)

        files.open("/Opened")
        val folders = files.open("/").filter { it.name == "Next" }
        files.lookAhead(flowOf(folders)).collect()
        // Looked into again, it's still one that was opened.
        now = now.plusHours(1)
        files.lookAhead(flowOf(files.open("/").filter { it.name == "Opened" })).collect()

        // The ones further down came last, but the first of them goes before anything else.
        assertNull(files.remembered("/Next/A"))
        for (path in listOf("/Opened", "/Next", "/Next/B", "/Next/C")) {
            assertTrue(path, files.remembered(path) != null)
        }
    }

    @Test
    fun `what's come in sight is remembered longer than what was only passed through`() = runTest {
        val tree = (0 until 4).map { "/Backup/$it" }.toTypedArray()
        fill(7_000, "/Trip/Day 1", *tree)
        val files = remembering()
        val job: FileSystem = files

        job.list("/Trip/Day 1")
        files.lookedInto("/Trip")
        assertEquals(listOf("/Trip/Day 1", "/Trip"), disk.listed)
        tree.forEach { job.list(it) }

        assertEquals(7_000, files.remembered("/Trip/Day 1")?.size)
        assertEquals(tree.drop(1), tree.filter { files.remembered(it) != null })
    }

    @Test
    fun `folders opened long ago make way for those looked into now, but not the last ones`() =
        runTest {
            val opened = (0 until 8).map { "/$it" }.toTypedArray().also { fill(5_000, *it) }
            val next = (0 until 3).map { "/Next/$it" }.toTypedArray().also { fill(5_000, *it) }
            val files = remembering()
            opened.forEach { files.open(it) }
            files.lookedInto("/Next")

            fun kept(folders: Array<String>) = folders.filter { files.remembered(it) != null }
            assertEquals(next.toList(), kept(next))
            assertEquals(listOf("/6", "/7"), kept(opened))
        }

    @Test
    fun `a job's way through a big tree doesn't push out what was opened`() = runTest {
        disk.file("/Films/a.mkv", "a")
        val tree = (0 until 5).map { "/Backup/$it" }.toTypedArray().also { fill(9_000, *it) }
        val files = remembering()
        files.open("/")
        files.open("/Films")

        val job: FileSystem = files
        tree.forEach { job.list(it) }

        assertEquals(listOf("a.mkv"), files.remembered("/Films")?.names())
        assertEquals(listOf("Backup", "Films"), files.remembered("/")?.names()?.sorted())
    }

    @Test
    fun `however big, one folder leaves room for the others`() = runTest {
        fill(1, "/P/A", "/P/B", "/P/C")
        fill(35_000, "/P/Camera")
        val files = remembering()

        files.open("/")
        files.lookedInto("/P")
        files.open("/P/Camera")

        for (folder in listOf("/", "/P", "/P/A", "/P/B", "/P/C", "/P/Camera")) {
            assertTrue(folder, files.remembered(folder) != null)
        }
        assertEquals(disk.listed.toSet().size + 1, disk.listed.size)
    }

    @Test
    fun `a server that's lost ends the look`() = runTest {
        repeat(30) { disk.folderAt("/$it") }
        disk.failures["/3"] = FileSystemException.Unreachable("nas")
        val files = remembering()

        assertTrue(failureOf { files.lookedInto("/") } is FileSystemException.Unreachable)
        assertTrue("Asked for ${disk.listed.size}", disk.listed.size < 30)
    }

    @Test
    fun `what comes in sight is looked into next, and nothing twice`() = runTest {
        repeat(40) { disk.folderAt("/$it").dated("/$it", daysAgo(9)) }
        // Eight are on their way at a time: these hold every one of them up.
        val gates = (0 until 40).associate { "/$it" to CompletableDeferred<Unit>() }
        disk.gates += gates
        val files = remembering()
        val folders = (0 until 40).map { disk.stat("/$it")!! }
        val wanted = MutableStateFlow(folders.take(20))
        val looking = launch { files.lookAhead(wanted).collect() }
        testScheduler.runCurrent()
        assertEquals((0 until 8).map { "/$it" }, disk.listed)

        wanted.value = folders.drop(30)
        gates.values.forEach { it.complete(Unit) }
        testScheduler.runCurrent()

        assertEquals(((0 until 8) + (30 until 40)).map { "/$it" }, disk.listed)
        looking.cancel()
    }

    @Test
    fun `the folders to look into are those in sight, then the next few`() {
        val folders = (0 until 50).map { Entry("$it", "/$it", true, 0, 0) }
        val links = listOf(Entry("link", "/link", true, 0, 0, isLink = true))
        val files = (0 until 50).map { Entry("$it.txt", "/$it.txt", false, 0, 0) }

        fun ahead(rows: IntRange) = foldersAhead(folders + links + files, rows).names()

        assertEquals((0 until 22).map { "$it" }, ahead(0..11))
        assertEquals((45 until 50).map { "$it" }, ahead(45..56))
        assertEquals(emptyList<String>(), ahead(60..71))
    }

    @Test
    fun `the drawer still says what it says of itself, and closes`() = runTest {
        var closed = 0
        val samba =
            object : FileSystem by disk, ListsShares, Closeable {
                override val linksLookLikeFolders = true

                override suspend fun shares() = listOf("Media")

                override fun close() {
                    closed++
                }
            }
        val files = remembering(files = samba)

        // Without this, a job would follow a Samba link back up and take everything in its way.
        assertTrue(files.linksLookLikeFolders)
        assertEquals(255, files.nameLimit("/"))
        assertEquals(listOf("Media"), files.shares())
        files.close()
        assertEquals(1, closed)
    }
}
