package io.github.frankgrobbelaar.tansu.ui.browse

import app.cash.turbine.test
import io.github.frankgrobbelaar.tansu.files.MemoryFileSystem
import io.github.frankgrobbelaar.tansu.ui.fetch.Purpose
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What Browse says of a server's files on their way to the phone. */
@OptIn(ExperimentalCoroutinesApi::class)
class FetchingTest : BrowseFixture() {
    private val films = MemoryFileSystem().file("/a.mkv", "film").file("/b.mkv", "other")

    @Test
    fun `a file that takes a moment says it's coming, and one that's there at once doesn't`() =
        runTest(main.dispatcher) {
            drawers.value = listOf(phone, nas.copy(fileSystem = films))
            val browse = viewModel()
            browse.state.test {
                browse.select("nas")
                val (a, b) = expectMostRecentItem().entries
                val gate = CompletableDeferred<Unit>()
                films.gates["/a.mkv"] = gate

                browse.fetch(listOf(a), Purpose.Open)
                advanceTimeBy(AT_ONCE_MILLIS)
                assertNull(browse.state.value.fetching)
                advanceTimeBy(AT_ONCE_MILLIS)
                assertEquals("a.mkv", expectMostRecentItem().fetching?.name)

                gate.complete(Unit)
                runCurrent()
                val fetched = expectMostRecentItem()
                assertNull(fetched.fetching)
                assertEquals("film", fetched.fetched?.files?.single()?.readText())

                browse.fetchedHandled()
                browse.fetch(listOf(b), Purpose.Open)
                runCurrent()
                assertEquals("other", expectMostRecentItem().fetched?.files?.single()?.readText())
            }
        }

    private companion object {
        const val AT_ONCE_MILLIS = 200L
    }
}
