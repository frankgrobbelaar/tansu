package io.github.frankgrobbelaar.tansu.ui.viewer

import io.github.frankgrobbelaar.tansu.files.FileSystemException
import io.github.frankgrobbelaar.tansu.files.MemoryFileSystem
import io.github.frankgrobbelaar.tansu.ui.browse.BrowseFixture
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pictures to swipe through: as Browse has just listed them, or listed anew. */
class PicturesViewModelTest : BrowseFixture() {
    private val shelf =
        MemoryFileSystem()
            .file("/Photos/b.jpg", "b")
            .file("/Photos/a.jpg", "a")
            .file("/Photos/notes.txt", "n")
            .file("/Photos/.hidden.jpg", "h")
    private val shared = remembering(shelf)

    private fun opened(path: String): PicturesUiState {
        drawers.value = listOf(phone, nas.copy(fileSystem = shared))
        val key = Viewer.Picture("nas", "/Photos", path)
        return PicturesViewModel(drawers, settings, key, compute = main.dispatcher).state.value
    }

    private val PicturesUiState.names
        get() = pictures.map { it.name }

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
}
