package io.github.frankgrobbelaar.tansu.ui.browse

import app.cash.turbine.Event
import app.cash.turbine.test
import io.github.frankgrobbelaar.tansu.files.Entry
import io.github.frankgrobbelaar.tansu.files.FakeFileSystem.Companion.folder
import io.github.frankgrobbelaar.tansu.files.FileSystem
import io.github.frankgrobbelaar.tansu.files.FileSystemException
import io.github.frankgrobbelaar.tansu.files.MemoryFileSystem
import io.github.frankgrobbelaar.tansu.files.Sort
import io.github.frankgrobbelaar.tansu.files.SortBy
import io.github.frankgrobbelaar.tansu.files.parentOf
import io.github.frankgrobbelaar.tansu.jobs.Clash
import io.github.frankgrobbelaar.tansu.jobs.Job
import io.github.frankgrobbelaar.tansu.jobs.JobRun
import io.github.frankgrobbelaar.tansu.jobs.Jobs
import io.github.frankgrobbelaar.tansu.jobs.Where
import io.github.frankgrobbelaar.tansu.ui.kit.Sight
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What Browse shows of folders listed before, and of those it looks into ahead. */
@OptIn(ExperimentalCoroutinesApi::class)
class RememberedFoldersTest : BrowseFixture() {
    private val shelf = MemoryFileSystem()

    /** Browse, with the NAS's [files] in a drawer that remembers them. */
    private fun browsing(files: FileSystem = shelf, jobs: Jobs = this.jobs): BrowseViewModel {
        drawers.value = listOf(phone, nas.copy(fileSystem = remembering(files)))
        return viewModel(jobs = jobs)
    }

    /** Holds the next listing of the folder at [path] back until it's let go. */
    private fun hold(path: String) = CompletableDeferred<Unit>().also { shelf.gates[path] = it }

    private val BrowseUiState.names
        get() = entries.map { it.name }

    @Test
    fun `a folder listed before shows at once, with its path, while it's listed again`() = runTest {
        shelf.file("/Films/a.mkv", "a").file("/b.mkv", "b")
        val browse = browsing()
        browse.state.test {
            browse.select("nas")
            browse.open(folder("", "Films"))
            assertEquals(listOf("a.mkv"), expectMostRecentItem().names)

            shelf.file("/c.mkv", "c")
            val again = hold("/")
            browse.up()
            val shown = expectMostRecentItem()
            assertTrue(shown.listed && shown.loading && shown.atRoot)
            assertEquals(listOf("Films", "b.mkv"), shown.names)

            again.complete(Unit)
            val now = expectMostRecentItem()
            assertFalse(now.loading)
            assertEquals(listOf("Films", "b.mkv", "c.mkv"), now.names)
        }
    }

    @Test
    fun `where Browse is and what's there never disagree`() = runTest {
        shelf.file("/Films/a.mkv", "a").file("/Music/b.mp3", "b")
        val browse = browsing()
        browse.state.test {
            browse.select("nas")
            repeat(2) {
                browse.open(folder("", "Films"))
                browse.up()
                browse.open(folder("", "Music"))
                browse.up()
            }
            val states =
                cancelAndConsumeRemainingEvents().filterIsInstance<Event.Item<BrowseUiState>>()
            for (state in states.map { it.value }.filter { it.drawer.id == "nas" }) {
                val inside = state.entries.map { parentOf(it.path) }.toSet()
                assertTrue("$inside in ${state.folder}", inside.all { it == state.folder })
            }
        }
    }

    @Test
    fun `an empty folder says so again at once, and one never listed says nothing yet`() = runTest {
        shelf.folderAt("/Empty")
        val browse = browsing()
        browse.state.test {
            val lookingAhead = hold("/Empty")
            browse.select("nas")
            val opened = hold("/Empty")
            browse.open(folder("", "Empty"))
            assertFalse(expectMostRecentItem().listed)

            opened.complete(Unit)
            lookingAhead.complete(Unit)
            assertTrue(expectMostRecentItem().run { listed && !loading && entries.isEmpty() })

            browse.up()
            hold("/Empty")
            browse.open(folder("", "Empty"))
            assertTrue(expectMostRecentItem().run { listed && loading && entries.isEmpty() })
        }
    }

    @Test
    fun `a folder's row says what's in it, and when anything in it last changed`() = runTest {
        shelf
            .file("/Photos/2026/a.jpg", "a")
            .dated("/Photos", 1_000)
            .dated("/Photos/2026/a.jpg", 9_000)
        val browse = browsing()
        browse.state.test {
            browse.select("nas")
            advanceTimeBy(FILLED_IN_BY)
            val photos = expectMostRecentItem().entries.single()
            assertEquals(1, photos.childCount)
            assertEquals(9_000L, photos.changed)

            // Another computer adds one: pulling down finds it, though it was just looked into.
            shelf.file("/Photos/2026/b.jpg", "b").dated("/Photos/2026/b.jpg", 12_000)
            browse.refresh(anew = true)
            advanceTimeBy(FILLED_IN_BY)
            assertEquals(12_000L, expectMostRecentItem().entries.single().changed)
        }
    }

    @Test
    fun `a pull while the folder's being listed lists it once more`() = runTest {
        shelf.file("/a.jpg", "a")
        val browse = browsing()
        browse.state.test {
            val first = hold("/")
            browse.select("nas")
            browse.refresh()
            shelf.file("/b.jpg", "b")
            browse.refresh(anew = true)
            first.complete(Unit)

            assertEquals(listOf("a.jpg", "b.jpg"), expectMostRecentItem().names)
            assertEquals(listOf("/", "/"), shelf.listed)
        }
    }

    /** Three folders, by their own dates the other way round than by what's in them. */
    private fun fillByDate() {
        for ((name, own, inside) in
            listOf(Triple("A", 3L, 3L), Triple("B", 2L, 8L), Triple("C", 1L, 9L))) {
            shelf.file("/$name/x", "").dated("/$name", own).dated("/$name/x", inside)
        }
    }

    @Test
    fun `sorted by date, folders move once all of them are looked into, or every so often`() =
        runTest {
            fillByDate()
            val (b, c) = hold("/B") to hold("/C")
            settings.setSort(Sort(SortBy.Modified, descending = true))
            val browse = browsing()
            browse.state.test {
                browse.select("nas")
                b.complete(Unit)
                advanceTimeBy(1_000)
                assertEquals(listOf("A", "B", "C"), expectMostRecentItem().names)

                // C is taking its time: B needn't wait for it for ever.
                advanceTimeBy(1_500)
                assertEquals(listOf("B", "A", "C"), expectMostRecentItem().names)

                c.complete(Unit)
                assertEquals(listOf("C", "B", "A"), expectMostRecentItem().names)
            }
        }

    @Test
    fun `sorted by date, folders from today are in order among themselves too`() = runTest {
        val today = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        shelf.file("/A/early/x", "").dated("/A", 1).dated("/A/early", today + 1)
        shelf.file("/A/late/x", "").dated("/A/late", 1).dated("/A/late/x", today + 3)
        shelf.file("/B/x", "").dated("/B", 1).dated("/B/x", today + 2)
        val (late, b) = hold("/A/late") to hold("/B")
        settings.setSort(Sort(SortBy.Modified, descending = true))
        val browse = browsing()
        browse.state.test {
            browse.select("nas")
            b.complete(Unit)
            // Something from today does for a start; which came last takes a look further down.
            assertEquals(listOf("B", "A"), expectMostRecentItem().names)

            late.complete(Unit)
            assertEquals(listOf("A", "B"), expectMostRecentItem().names)
        }
    }

    @Test
    fun `sorted by date, folders don't move while they're being scrolled past`() = runTest {
        fillByDate()
        settings.setSort(Sort(SortBy.Modified, descending = true))
        val browse = browsing()
        browse.see(Sight(0..2, scrolling = true))
        browse.state.test {
            browse.select("nas")
            advanceTimeBy(5_000)
            assertEquals(listOf("A", "B", "C"), expectMostRecentItem().names)

            browse.see(Sight(0..2))
            assertEquals(listOf("C", "B", "A"), expectMostRecentItem().names)
        }
    }

    @Test
    fun `sorted by date, folders a job puts here are looked into as it goes on`() = runTest {
        shelf.file("/Old/x", "").dated("/Old", 1).dated("/Old/x", 1)
        val source = MemoryFileSystem().file("/a/x", "x").file("/b", "b").dated("/a/x", 9_000)
        val held = CompletableDeferred<Unit>().also { source.gates["/b"] = it }
        settings.setSort(Sort(SortBy.Modified, descending = true))
        // A job says how far it got every so often: here, every time.
        var now = 0L
        val jobs =
            Jobs(
                drawers,
                CoroutineScope(SupervisorJob() + main.dispatcher),
                io = main.dispatcher,
                clock = { now.also { now += JobRun.REPORT_EVERY_MILLIS } },
            )
        val browse = browsing(jobs = jobs)
        drawers.value += nas.copy(id = "other", name = "Other", fileSystem = source)
        browse.state.test {
            browse.select("nas")
            jobs.copy(
                source.list("/").sortedByDescending { it.isFolder },
                Where("other", "/", "Other", "Other"),
                Where("nas", "/", "NAS", "NAS"),
                emptyMap(),
            )
            advanceTimeBy(FILLED_IN_BY)
            val landed = expectMostRecentItem()
            assertEquals(Job.Status.Running, landed.job?.status)
            assertEquals(listOf(1, 1), landed.entries.map { it.childCount })
            assertEquals(listOf("a", "Old"), landed.names)
            held.complete(Unit)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `sorted by date, folders a search leaves out are in their place once it ends`() = runTest {
        fillByDate()
        val listing = hold("/")
        settings.setSort(Sort(SortBy.Modified, descending = true))
        val browse = browsing()
        browse.state.test {
            browse.select("nas")
            browse.search("a")
            listing.complete(Unit)
            assertEquals(listOf("A"), expectMostRecentItem().names)

            browse.search(null)
            assertEquals(listOf("C", "B", "A"), expectMostRecentItem().names)
        }
    }

    @Test
    fun `folders on a server that's lost as they're looked into go by their own dates`() = runTest {
        shelf.file("/Photos/a.jpg", "a").dated("/Photos", 1_000)
        shelf.failures["/Photos"] = FileSystemException.Unreachable("nas")
        val browse = browsing()
        browse.state.test {
            browse.select("nas")
            val shown = expectMostRecentItem()
            assertNull(shown.problem)
            assertEquals(1_000L, shown.entries.single().changed)
        }
    }

    @Test
    fun `what was found before the server was lost stands`() = runTest {
        fillByDate()
        val c = hold("/C")
        settings.setSort(Sort(SortBy.Modified, descending = true))
        val browse = browsing()
        browse.state.test {
            browse.select("nas")
            c.completeExceptionally(FileSystemException.Unreachable("nas"))
            assertEquals(listOf(8L, 3L, 1L), expectMostRecentItem().entries.map { it.changed })
        }
    }

    @Test
    fun `a server that goes quiet as it's looked into doesn't hold up another`() = runTest {
        shelf.file("/Films/a.mkv", "a").also { hold("/Films") }
        // What's been asked of a server can't be stopped, only given up on.
        val quiet =
            object : FileSystem by shelf {
                override suspend fun list(path: String): List<Entry> =
                    withContext(NonCancellable) { shelf.list(path) }
            }
        val other = MemoryFileSystem().file("/Books/b.epub", "b")
        val books = nas.copy(id = "books", name = "Books", fileSystem = remembering(other))
        val browse = browsing(quiet)
        drawers.value += books
        browse.state.test {
            browse.select("nas")
            browse.select("books")
            advanceTimeBy(FILLED_IN_BY)
            assertEquals(1, expectMostRecentItem().entries.single().childCount)
        }
        shelf.gates.clear()
    }

    @Test
    fun `folders aren't looked into while Browse isn't on screen`() = runTest {
        shelf.file("/Photos/a.jpg", "a")
        val browse = browsing()
        browse.select("nas")
        advanceUntilIdle()
        assertEquals(listOf("/"), shelf.listed)

        browse.state.test { cancelAndIgnoreRemainingEvents() }
        assertEquals(listOf("/", "/Photos"), shelf.listed)
    }

    @Test
    fun `a paste replaces only the file they were shown, not one that's changed since`() = runTest {
        shelf.file("/Films/a.mkv", "old").file("/Films/b.mkv", "old")
        shelf.file("/a.mkv", "new").file("/b.mkv", "new")
        val browse = browsing()
        browse.state.test {
            browse.select("nas")
            browse.open(folder("", "Films"))
            browse.up()
            val files = expectMostRecentItem().entries.filterNot { it.isFolder }
            files.forEach(browse::toggle)
            expectMostRecentItem()
            browse.hold(cut = false)

            // The folder shows as it was last time, with b.mkv as it was before this.
            shelf.file("/Films/b.mkv", "changed")
            hold("/Films")
            browse.open(folder("", "Films"))
            assertTrue(expectMostRecentItem().loading)
            val clashes = browse.clashes()
            assertEquals(listOf("a.mkv", "b.mkv"), clashes.map { it.here.name })
            browse.paste(clashes.associateWith { Clash.Replace })
            shelf.gates.remove("/Films")?.complete(Unit)
            advanceUntilIdle()

            assertEquals("new", shelf.text("/Films/a.mkv"))
            assertEquals("changed", shelf.text("/Films/b.mkv"))
            assertEquals("new", shelf.text("/Films/b (1).mkv"))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `deleting what's gone by itself meanwhile starts no job`() = runTest {
        shelf.file("/a.mkv", "a")
        val browse = browsing()
        browse.state.test {
            browse.select("nas")
            browse.toggle(expectMostRecentItem().entries.single())
            assertTrue(expectMostRecentItem().selecting)

            shelf.delete("/a.mkv")
            browse.refresh()
            assertFalse(expectMostRecentItem().selecting)
            browse.delete()
            assertEquals(emptyList<Job>(), jobs.all.value)
        }
    }

    private companion object {
        /** Rows are filled in at once, then a few times a second. */
        const val FILLED_IN_BY = 200L
    }
}
