package io.github.frankgrobbelaar.tansu.ui.share

import io.github.frankgrobbelaar.tansu.files.FakeFileSystem.Companion.file
import io.github.frankgrobbelaar.tansu.files.FakeFileSystem.Companion.folder
import io.github.frankgrobbelaar.tansu.files.FileSystemException
import io.github.frankgrobbelaar.tansu.files.MemoryFileSystem
import io.github.frankgrobbelaar.tansu.ui.browse.BrowseFixture
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Picking where what's shared goes: the folders offered, and what's known of them. */
class SaveToViewModelTest : BrowseFixture() {
    private val shelf =
        MemoryFileSystem()
            .file("/Photos/2026/a.jpg", "a")
            .dated("/Photos", 1_000)
            .dated("/Photos/2026/a.jpg", 9_000)
            .file("/notes.txt", "n")

    private fun saveTo(): SaveToViewModel {
        drawers.value = listOf(phone, nas.copy(fileSystem = remembering(shelf)))
        return SaveToViewModel(
            drawers = drawers,
            access = { granted },
            jobs = jobs,
            settings = settings,
            shared = MemoryFileSystem(),
            read = { listOf(file("", "shared.jpg")) },
            from = "Gallery",
            compute = main.dispatcher,
        )
    }

    private val SaveToUiState.names
        get() = folders.map { it.name }

    @Test
    fun `it opens where the last share was saved`() = runTest {
        settings.rememberSave("nas", "/Photos")
        val state = saveTo().state.value

        assertEquals("nas", state.drawer.id)
        assertEquals("/Photos", state.folder)
        assertEquals(listOf("2026"), state.names)
        assertTrue(state.ready)
    }

    @Test
    fun `a folder says what's in it, and when anything in it last changed`() {
        val saveTo = saveTo()
        saveTo.select("nas")

        val photos = saveTo.state.value.folders.single()
        assertEquals(1, photos.childCount)
        assertEquals(9_000L, photos.changed)
    }

    @Test
    fun `a folder listed before shows at once, but nothing's saved there till it's listed again`() {
        val saveTo = saveTo()
        saveTo.select("nas")
        saveTo.open(folder("", "Photos"))

        val again = CompletableDeferred<Unit>().also { shelf.gates["/"] = it }
        saveTo.jumpTo(saveTo.state.value.crumbs.first())
        val shown = saveTo.state.value
        assertEquals(listOf("Photos"), shown.names)
        assertTrue(shown.listed && shown.loading)
        assertFalse(shown.ready)

        again.complete(Unit)
        assertTrue(saveTo.state.value.ready)
    }

    @Test
    fun `a listing moved on from doesn't land on the folder picked since`() {
        val saveTo = saveTo()
        val first = CompletableDeferred<Unit>().also { shelf.gates["/"] = it }
        saveTo.select("nas")
        saveTo.open(folder("", "Photos"))
        first.complete(Unit)

        assertEquals("/Photos", saveTo.state.value.folder)
        assertEquals(listOf("2026"), saveTo.state.value.names)
    }

    @Test
    fun `a server that can't be reached is said so, whatever it held before`() {
        val saveTo = saveTo()
        saveTo.select("nas")
        shelf.failures["/"] = FileSystemException.Unreachable("nas")
        saveTo.select("nas")

        assertTrue(saveTo.state.value.unreachable)
        assertFalse(saveTo.state.value.ready)
    }
}
