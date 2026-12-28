package io.github.frankgrobbelaar.tansu.ui.kit

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import io.github.frankgrobbelaar.tansu.files.Entry
import io.github.frankgrobbelaar.tansu.files.FakeFileSystem.Companion.folder
import io.github.frankgrobbelaar.tansu.files.join
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Where a folder's list stands as folders are opened and left, and as what's in them moves. */
@RunWith(RobolectricTestRunner::class)
class FolderListTest {
    @get:Rule val compose = createComposeRule()

    private var folder by mutableStateOf("/")
    private var names by mutableStateOf((10..59).map { "Folder $it" })

    private var sight = Sight(0..0)

    private fun show() {
        compose.setContent {
            PlaceKept("nas", folder) {
                val list = rememberLazyListState()
                val entries: List<Entry> = names.map { folder(folder.trimEnd('/'), it) }
                StaysPut(entries, list)
                InSight(list) { sight = it }
                LazyColumn(Modifier.height(200.dp).testTag("list"), list) {
                    items(entries, key = { it.path }) { Text(it.name, Modifier.height(50.dp)) }
                }
            }
        }
    }

    private fun goTo(path: String) {
        folder = path
        compose.waitForIdle()
    }

    private fun scrollTo(row: Int) = compose.onNodeWithTag("list").performScrollToIndex(row)

    private fun seen(name: String) = compose.onNodeWithText(name).assertIsDisplayed()

    @Test
    fun `coming back up finds each folder where it was, and one that was left starts at its top`() {
        show()
        scrollTo(20)
        goTo("/Folder 31")
        seen("Folder 10")
        scrollTo(10)
        goTo(join("/Folder 31", "Folder 22"))

        goTo("/Folder 31")
        seen("Folder 20")
        goTo("/")
        seen("Folder 30")

        goTo("/Folder 31")
        seen("Folder 10")
    }

    @Test
    fun `a list at its top stays there as rows come above, and one further down stays put`() {
        show()
        names = listOf("Newest") + names
        seen("Newest")

        scrollTo(20)
        names = listOf("Newer still") + names
        compose.waitForIdle()
        seen("Folder 29")
    }

    @Test
    fun `it says what's in sight, and that it's being scrolled till that's done`() {
        show()
        compose.waitForIdle()
        assertEquals(Sight(0..3), sight)

        compose.onNodeWithTag("list").performTouchInput {
            down(center)
            moveBy(Offset(0f, -height.toFloat()))
        }
        compose.waitForIdle()
        assertTrue(sight.scrolling)

        compose.onNodeWithTag("list").performTouchInput { up() }
        compose.waitForIdle()
        assertFalse(sight.scrolling)
        assertTrue("$sight", sight.rows.first > 0)
    }

    @Test
    fun `rows put in another order move under the list, not the list with them`() {
        show()
        scrollTo(20)
        // The row in sight first goes to the other end, as a folder does once it's dated.
        names = names.filter { it != "Folder 30" } + "Folder 30"
        compose.waitForIdle()
        seen("Folder 31")

        // One that's gone from above isn't that: the rows in sight stay.
        names = names.drop(1)
        compose.waitForIdle()
        seen("Folder 31")
    }
}
