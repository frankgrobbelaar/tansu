package io.github.frankgrobbelaar.tansu.ui.browse

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import io.github.frankgrobbelaar.tansu.files.Drawer
import io.github.frankgrobbelaar.tansu.files.Entry
import io.github.frankgrobbelaar.tansu.files.FakeFileSystem.Companion.file
import io.github.frankgrobbelaar.tansu.files.FakeFileSystem.Companion.folder
import io.github.frankgrobbelaar.tansu.jobs.Clash
import io.github.frankgrobbelaar.tansu.jobs.Held
import io.github.frankgrobbelaar.tansu.jobs.Where
import io.github.frankgrobbelaar.tansu.ui.kit.Crumb
import io.github.frankgrobbelaar.tansu.ui.kit.DrawerTab
import io.github.frankgrobbelaar.tansu.ui.theme.TansuTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Where Browse's list stands, and what its dialogs say, as what's in the folder changes. */
@RunWith(RobolectricTestRunner::class)
class BrowseScreenTest {
    @get:Rule val compose = createComposeRule()

    private val folders = (10..59).map { folder("", "Folder $it") }
    private val nas = DrawerTab("nas", "NAS", Drawer.Kind.Smb)
    private var state by
        mutableStateOf(
            BrowseUiState(
                drawers = listOf(nas),
                drawer = nas,
                crumbs = listOf(Crumb("NAS", "/")),
                entries = folders,
                listed = true,
                loading = false,
                address = "smb://nas/Media",
            )
        )
    private val seen = mutableListOf<IntRange>()

    private fun showBrowse() {
        val nothing = {}
        val actions =
            BrowseActions(
                onSelectDrawer = {},
                onAddServer = nothing,
                onEditServer = nothing,
                onRemoveServer = nothing,
                onNewFolder = nothing,
                onSortAndView = nothing,
                onSearch = {},
                onDismissOffer = nothing,
                onOpen = {},
                onPick = {},
                onCrumb = {},
                onUp = nothing,
                onRetry = nothing,
                onGrantAccess = nothing,
                onTrustKey = nothing,
                onKeepBlocked = nothing,
                onUseShare = {},
                onAllowLocalNetwork = nothing,
                onClearSelection = nothing,
                onSelectAll = nothing,
                onPaste = nothing,
                onDropHeld = nothing,
                onOpenTransfers = nothing,
                onSee = { seen += it.rows },
            )
        val selection =
            SelectionActions(nothing, nothing, nothing, nothing, nothing, nothing, nothing)
        compose.setContent { TansuTheme { BrowseScreen(state, actions, selection) } }
    }

    private fun scrollTo(row: Int) =
        compose
            .onNode(hasScrollToIndexAction() and hasAnyDescendant(hasText("Folder", true)))
            .performScrollToIndex(row)

    private fun assertShown(name: String) = compose.onNodeWithText(name).assertIsDisplayed()

    private fun change(to: BrowseUiState) {
        state = to
        compose.waitForIdle()
    }

    @Test
    fun `what a search finds starts at its top, and the folder's where it was after`() {
        showBrowse()
        scrollTo(20)
        change(state.copy(search = ""))
        assertShown("Folder 30")

        val found = folders.filter { "5" in it.name }
        change(state.copy(search = "5", entries = found, onlyFound = true))
        assertShown("Folder 15")

        // The bar goes at once, and what the search left out is back a moment later.
        change(state.copy(search = null))
        change(state.copy(entries = folders, onlyFound = false))
        assertShown("Folder 30")
    }

    @Test
    fun `the same folder in another share starts at its top`() {
        showBrowse()
        scrollTo(20)

        change(state.copy(address = "smb://nas/Backup"))

        assertShown("Folder 10")
    }

    @Test
    fun `it says which rows are in sight as they're scrolled past`() {
        showBrowse()
        compose.waitForIdle()
        assertEquals(0, seen.last().first)
        assertTrue("${seen.last()}", seen.last().last in 1..20)

        scrollTo(30)
        compose.waitForIdle()
        assertEquals(30, seen.last().first)
    }

    @Test
    fun `nothing's pasted into a folder before it says which names are taken`() {
        val from = Where("phone", "/", "Phone", "Phone")
        val held = Held(listOf(file("", "a.jpg")), from, cut = false)
        val opening = state.copy(held = held, entries = emptyList(), listed = false, loading = true)
        state = opening
        showBrowse()
        compose.onNodeWithText("Paste here").assertIsNotEnabled()

        change(opening.copy(entries = folders, listed = true))

        compose.onNodeWithText("Paste here").assertIsEnabled()
    }

    private val pasted = mutableListOf<Map<Clashing, Clash>>()

    private fun showDialog(asked: BrowseDialog) {
        val decisions = DialogDecisions({}, {}, {}, { _, _ -> }, { pasted += it }, {}, {}, {})
        var dialog by mutableStateOf<BrowseDialog?>(asked)
        compose.setContent {
            TansuTheme { BrowseDialogHost(dialog, state, decisions) { dialog = it } }
        }
    }

    @Test
    fun `asking to delete goes once there's nothing left of what was picked`() {
        state = state.copy(selected = setOf("/Folder 10"))
        showDialog(BrowseDialog.Delete)
        compose.onNodeWithText("Delete").assertIsDisplayed()

        change(state.copy(entries = folders.drop(1), selected = emptySet()))
        compose.onNodeWithText("Delete").assertDoesNotExist()
    }

    @Test
    fun `clashes are settled one by one, each with what's there by now`() {
        val there = listOf("a.txt", "b.txt", "c.txt").map { file("", it) }
        val clashes = there.map { Clashing(it, it.copy(path = "/Old/${it.name}")) }
        state = state.copy(entries = there)
        showDialog(BrowseDialog.Clashes(clashes))
        compose.onNodeWithText("Skip").performClick()

        // Someone else changes b.txt, which the folder's next listing says.
        val changed = there[1].copy(size = 9_000)
        change(state.copy(entries = there.map { if (it.name == "b.txt") changed else it }))
        compose.onNodeWithText("9.0 KB", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Do this", substring = true).performClick()
        compose.onNodeWithText("Replace").performClick()

        assertEquals(
            listOf(there[0] to Clash.Skip, changed to Clash.Replace, there[2] to Clash.Replace),
            pasted.single().map { (clash, choice) -> clash.here to choice },
        )
        compose.onNodeWithText("Replace").assertDoesNotExist()
    }

    @Test
    fun `a clash with a folder nothing's known of says it's a folder`() {
        val unknown = Entry("Trip", "/Trip", isFolder = true, size = 0, modified = 0)
        val incoming = unknown.copy(path = "/Old/Trip", childCount = 3)
        showDialog(BrowseDialog.Clashes(listOf(Clashing(unknown, incoming))))

        compose.onNodeWithText("Folder").assertIsDisplayed()
    }

    @Test
    fun `Details says when a folder changed once that's known`() {
        showDialog(BrowseDialog.Details(folders.first()))
        compose.onNodeWithText("Folder 10").assertIsDisplayed()
        compose.onNodeWithText("Changed").assertDoesNotExist()

        val known = folders.map { it.copy(newest = 1_700_000_000_000) }
        change(state.copy(entries = known))
        compose.onNodeWithText("Changed").assertExists()
    }
}
