package io.github.frankgrobbelaar.tansu.ui.share

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import io.github.frankgrobbelaar.tansu.files.Drawer
import io.github.frankgrobbelaar.tansu.files.FakeFileSystem.Companion.folder
import io.github.frankgrobbelaar.tansu.ui.kit.Crumb
import io.github.frankgrobbelaar.tansu.ui.kit.DrawerTab
import io.github.frankgrobbelaar.tansu.ui.theme.TansuTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Where Save to's list of folders stands as what's there changes. */
@RunWith(RobolectricTestRunner::class)
class SaveToScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun `a folder that's come first since last time shows, rather than hiding above the list`() {
        val nas = DrawerTab("nas", "NAS", Drawer.Kind.Smb)
        val folders = (10..59).map { folder("", "Folder $it") }
        var state by
            mutableStateOf(
                SaveToUiState(
                    from = "Gallery",
                    drawers = listOf(nas),
                    drawer = nas,
                    crumbs = listOf(Crumb("NAS", "/")),
                    folders = folders,
                    listed = true,
                )
            )
        val actions = SaveToActions({}, {}, {}, {}, {}, {}, {})
        compose.setContent { TansuTheme { SaveToScreen(state, actions) } }
        compose.onNodeWithText("Folder 10").assertIsDisplayed()

        state = state.copy(folders = listOf(folder("", "Album")) + folders, loading = false)

        compose.onNodeWithText("Album").assertIsDisplayed()
    }
}
