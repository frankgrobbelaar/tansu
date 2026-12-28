package io.github.frankgrobbelaar.tansu.ui.settings

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.frankgrobbelaar.tansu.ui.theme.TansuTheme
import io.github.frankgrobbelaar.tansu.updates.Release
import io.github.frankgrobbelaar.tansu.updates.Update
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** What the card for a new version shows of what's in it. */
@RunWith(RobolectricTestRunner::class)
class UpdateCardTest {
    @get:Rule val compose = createComposeRule()

    private var downloads = 0

    @Test
    fun `Download and install is in sight however much is new, and the rest is a tap away`() {
        show((1..13).map { "Change $it" })

        compose.onNodeWithText("Change 3").assertIsDisplayed()
        compose.onNodeWithText("Change 4").assertDoesNotExist()
        compose.onNodeWithText("Download and install").assertIsDisplayed().performClick()
        assertEquals(1, downloads)

        compose.onNodeWithText("10 more changes").performClick()

        compose.onNodeWithText("Change 13").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("10 more changes").assertDoesNotExist()
    }

    @Test
    fun `a few changes all show`() {
        show(listOf("Change 1", "Change 2", "Change 3"))

        compose.onNodeWithText("Change 3").assertIsDisplayed()
        compose.onNodeWithText("more change", substring = true).assertDoesNotExist()
    }

    private fun show(changes: List<String>) {
        val release = Release("9.0.0", changes, "", 11_000_000, "")
        val state = SettingsUiState(version = "0.6.0", update = Update.Available(release))
        val actions = SettingsActions({}, {}, {}, {}, {}, {}, { downloads++ }, {}, {}, {}, {}, {})
        compose.setContent { TansuTheme { SettingsScreen(state, actions) } }
    }
}
