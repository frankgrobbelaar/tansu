package io.github.frankgrobbelaar.tansu.ui.viewer

import androidx.lifecycle.ViewModelStore
import io.github.frankgrobbelaar.tansu.files.Drawer
import io.github.frankgrobbelaar.tansu.files.Entry
import io.github.frankgrobbelaar.tansu.files.Fetcher
import io.github.frankgrobbelaar.tansu.files.FileSystemException
import io.github.frankgrobbelaar.tansu.files.MemoryFileSystem
import io.github.frankgrobbelaar.tansu.jobs.Failure
import io.github.frankgrobbelaar.tansu.jobs.Job
import io.github.frankgrobbelaar.tansu.ui.Notice
import io.github.frankgrobbelaar.tansu.ui.browse.BrowseFixture
import io.github.frankgrobbelaar.tansu.ui.fetch.Purpose
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pictures to swipe through, as Browse has just listed them or listed anew, and their menu. */
class PicturesViewModelTest : BrowseFixture() {
    private val shelf =
        MemoryFileSystem()
            .file("/Photos/b.jpg", "b")
            .file("/Photos/a.jpg", "a")
            .file("/Photos/notes.txt", "n")
            .file("/Photos/.hidden.jpg", "h")
    private val shared = remembering(shelf)
    private val storage = MemoryFileSystem().folderAt("/Pictures")

    /** The viewer open at [path] on the NAS, whose drawer may not be [there] yet. */
    private fun viewer(path: String, there: Boolean = true): PicturesViewModel {
        val phone = Drawer("phone", "Phone", Drawer.Kind.Phone, "/", storage)
        drawers.value = listOfNotNull(phone, nas.copy(fileSystem = shared).takeIf { there })
        return PicturesViewModel(
            drawers = drawers,
            settings = settings,
            jobs = jobs,
            notices = notices,
            fetcher = Fetcher(folder.root, io = main.dispatcher),
            key = Viewer.Picture("nas", "/Photos", path),
            compute = main.dispatcher,
        )
    }

    private fun opened(path: String) = viewer(path).state.value

    private val PicturesUiState.names
        get() = pictures.map { it.name }

    private fun PicturesViewModel.picture(name: String): Entry =
        state.value.pictures.single { it.name == name }

    @Test
    fun `the pictures Browse has just listed aren't listed again`() = runTest {
        shared.open("/Photos")
        val state = opened("/Photos/b.jpg")

        assertEquals(listOf("a.jpg", "b.jpg"), state.names)
        assertEquals(1, state.start)
        assertEquals("NAS › Photos", state.label)
        assertEquals(listOf("/Photos"), shelf.listed)
    }

    @Test
    fun `a folder that isn't remembered is listed, and so is one missing the picture opened`() =
        runTest {
            assertEquals(listOf("a.jpg", "b.jpg"), opened("/Photos/a.jpg").names)
            assertEquals(listOf("/Photos"), shelf.listed)

            shelf.file("/Photos/c.jpg", "c")
            val state = opened("/Photos/c.jpg")
            assertEquals(listOf("a.jpg", "b.jpg", "c.jpg"), state.names)
            assertEquals(2, state.start)
        }

    @Test
    fun `a folder that can't be listed says so`() {
        shelf.failures["/Photos"] = FileSystemException.Unreachable("nas")

        assertTrue(opened("/Photos/a.jpg").failed)
    }

    @Test
    fun `a deleted picture goes at once, and the last one leaves nothing to show`() = runTest {
        val viewer = viewer("/Photos/a.jpg")

        viewer.delete(viewer.picture("a.jpg"))
        assertEquals(listOf("b.jpg"), viewer.state.value.names)
        assertFalse(viewer.state.value.emptied)

        viewer.delete(viewer.picture("b.jpg"))
        assertTrue(viewer.state.value.emptied)
        assertEquals(setOf("/Photos", "/Photos/.hidden.jpg", "/Photos/notes.txt"), shelf.paths())
        // Forgetting the jobs doesn't bring them back.
        jobs.clearFinished()
        assertTrue(viewer.state.value.emptied)
    }

    @Test
    fun `a picture that couldn't be deleted comes back, and why is said`() = runTest {
        shelf.deleteFailures["/Photos/a.jpg"] = FileSystemException.AccessDenied("a.jpg")
        val viewer = viewer("/Photos/a.jpg")

        viewer.delete(viewer.picture("a.jpg"))

        assertEquals(listOf("a.jpg", "b.jpg"), viewer.state.value.names)
        val said = viewer.state.value.notice as Notice.JobEnded
        assertEquals(Failure.Reason.AccessDenied, said.job.failures.single().reason)
        jobs.clearFinished()
        assertEquals(listOf("a.jpg", "b.jpg"), viewer.state.value.names)
    }

    @Test
    fun `a picture whose delete is cancelled as it waits comes back`() = runTest {
        val viewer = viewer("/Photos/a.jpg")
        // Another job has the queue.
        shelf.file("/film.mkv", "film")
        shelf.gates["/film.mkv"] = CompletableDeferred()
        viewer.download(shelf.stat("/film.mkv")!!)

        viewer.delete(viewer.picture("a.jpg"))
        assertEquals(listOf("b.jpg"), viewer.state.value.names)
        jobs.cancel(jobs.all.value.last().id)

        assertEquals(listOf("a.jpg", "b.jpg"), viewer.state.value.names)
        assertTrue(shelf.exists("/Photos/a.jpg"))
    }

    @Test
    fun `a download goes into the phone's Download folder, beside what's there`() = runTest {
        val viewer = viewer("/Photos/a.jpg")

        viewer.download(viewer.picture("a.jpg"))
        assertEquals("a", storage.text("/Download/a.jpg"))
        val said = viewer.state.value.notice as Notice.JobEnded
        assertTrue(said.job.download)
        assertEquals("Phone › Download", said.job.to?.label)

        viewer.noticeShown(said)
        assertNull(viewer.state.value.notice)
        storage.file("/Download/a.jpg", "another")
        viewer.download(viewer.picture("a.jpg"))
        assertEquals("another", storage.text("/Download/a.jpg"))
        assertEquals("a", storage.text("/Download/a (1).jpg"))
        assertTrue(shelf.exists("/Photos/a.jpg"))
    }

    @Test
    fun `a download that the phone won't take says why`() = runTest {
        storage.failures["/Download"] = FileSystemException.AccessDenied("/Download")
        val viewer = viewer("/Photos/a.jpg")

        viewer.download(viewer.picture("a.jpg"))

        val refused = Notice.Refused(Failure.Reason.AccessDenied, "Phone")
        assertEquals(refused, viewer.state.value.notice)
        assertEquals(emptyList<Job>(), jobs.all.value)
    }

    @Test
    fun `a renamed picture stays where it is, unless its new name is taken`() = runTest {
        val viewer = viewer("/Photos/a.jpg")

        viewer.rename(viewer.picture("a.jpg"), "z.jpg")
        assertEquals(listOf("z.jpg", "b.jpg"), viewer.state.value.names)
        assertEquals("a", shelf.text("/Photos/z.jpg"))

        viewer.rename(viewer.picture("z.jpg"), "b.jpg")
        assertEquals(listOf("z.jpg", "b.jpg"), viewer.state.value.names)
        val refused = Notice.Refused(Failure.Reason.Exists, "NAS")
        assertEquals(refused, viewer.state.value.notice)
    }

    @Test
    fun `a picture renamed to the name of one just deleted stays on show`() = runTest {
        val viewer = viewer("/Photos/a.jpg")

        viewer.delete(viewer.picture("a.jpg"))
        viewer.rename(viewer.picture("b.jpg"), "a.jpg")

        assertEquals(listOf("a.jpg"), viewer.state.value.names)
        assertFalse(viewer.state.value.emptied)
        assertEquals("b", shelf.text("/Photos/a.jpg"))
    }

    @Test
    fun `a picture being renamed is left alone until that's through`() = runTest {
        val viewer = viewer("/Photos/a.jpg")
        val slow = CompletableDeferred<Unit>()
        shelf.gates["/Photos/a.jpg"] = slow

        viewer.rename(viewer.picture("a.jpg"), "c.jpg")
        assertEquals(setOf("/Photos/a.jpg"), viewer.state.value.renaming)
        slow.complete(Unit)

        assertEquals(emptySet<String>(), viewer.state.value.renaming)
        assertEquals(listOf("c.jpg", "b.jpg"), viewer.state.value.names)
        viewer.rename(viewer.picture("c.jpg"), "b.jpg")
        assertEquals(emptySet<String>(), viewer.state.value.renaming)
    }

    @Test
    fun `a rename left behind is seen through, and one that's refused is said elsewhere`() =
        runTest {
            val viewer = viewer("/Photos/a.jpg")
            val screen = ViewModelStore().apply { put("viewer", viewer) }
            val slow = CompletableDeferred<Unit>()
            shelf.gates["/Photos/a.jpg"] = slow
            shelf.gates["/Photos/b.jpg"] = slow

            viewer.rename(viewer.picture("a.jpg"), "c.jpg")
            viewer.rename(viewer.picture("b.jpg"), "notes.txt")
            screen.clear()
            slow.complete(Unit)

            assertEquals("a", shelf.text("/Photos/c.jpg"))
            val refused = Notice.Refused(Failure.Reason.Exists, "NAS")
            assertEquals(refused, notices.next.first())
        }

    @Test
    fun `a server's pictures are waited for when tansu's brought back with one open`() = runTest {
        val viewer = viewer("/Photos/a.jpg", there = false)
        assertTrue(viewer.state.value.loading)

        drawers.update { it + nas.copy(fileSystem = shared) }

        assertEquals(listOf("a.jpg", "b.jpg"), viewer.state.value.names)
        viewer.delete(viewer.picture("a.jpg"))
        assertFalse(shelf.exists("/Photos/a.jpg"))
    }

    @Test
    fun `a server's picture comes to the phone to be shared`() = runTest {
        val viewer = viewer("/Photos/a.jpg")

        viewer.fetch(viewer.picture("a.jpg"), Purpose.Share)

        val fetched = viewer.state.value.fetches.fetched
        assertEquals(Purpose.Share, fetched?.purpose)
        assertEquals("a", fetched?.files?.single()?.readText())
        viewer.fetchedHandled()
        assertNull(viewer.state.value.fetches.fetched)
    }
}
