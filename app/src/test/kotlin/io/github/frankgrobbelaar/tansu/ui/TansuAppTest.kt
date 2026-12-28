package io.github.frankgrobbelaar.tansu.ui

import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import io.github.frankgrobbelaar.tansu.TestTansuApplication
import io.github.frankgrobbelaar.tansu.ui.theme.TansuTheme
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = TestTansuApplication::class)
class TansuAppTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun `the navigation bar offers the three places`() {
        compose.setContent { TansuTheme { TansuApp() } }

        compose.onNodeWithText("Transfers").assertIsDisplayed()
        compose.onNodeWithText("Settings").assertIsDisplayed()
    }

    @Test
    fun `Transfers says nothing is moving when there are no jobs`() {
        compose.setContent { TansuTheme { TansuApp() } }

        compose.onNodeWithText("Transfers").performClick()

        compose.onNodeWithText("Nothing moving").assertIsDisplayed()
    }

    @Test
    fun `a button tapped twice opens its screen once`() {
        compose.setContent { TansuTheme { TansuApp() } }

        tapTwice(compose.onAllNodesWithText("Add a server").onFirst())
        compose.onNodeWithContentDescription("Back").performClick()

        compose.onNodeWithText("Transfers").assertIsDisplayed()
    }

    @Test
    fun `Back tapped twice goes back once`() {
        compose.setContent { TansuTheme { TansuApp() } }
        compose.onAllNodesWithText("Add a server").onFirst().performClick()

        tapTwice(compose.onNodeWithContentDescription("Back"))

        compose.onNodeWithText("Transfers").assertIsDisplayed()
    }

    /** Taps where [button] is, and there again with its screen on its way out. */
    private fun tapTwice(button: SemanticsNodeInteraction) {
        val there = button.fetchSemanticsNode().boundsInRoot.center
        compose.mainClock.autoAdvance = false
        repeat(2) {
            compose.onRoot().performTouchInput { click(there) }
            compose.mainClock.advanceTimeByFrame()
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
    }

    @Test
    fun `Browse is still in the same folder after a visit to Transfers`() {
        val app = ApplicationProvider.getApplicationContext<TestTansuApplication>()
        File(app.container.phone.root, "Music").mkdir()
        compose.setContent { TansuTheme { TansuApp() } }
        // The phone is listed off the main thread: wait for the folder to show up.
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText("Music").fetchSemanticsNodes().isNotEmpty()
        }

        compose.onNodeWithText("Music").performClick()
        compose.onNodeWithText("Transfers").performClick()
        compose.onNodeWithText("Browse").performClick()

        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
    }
}
