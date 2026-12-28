package io.github.frankgrobbelaar.tansu

import android.content.res.Configuration
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.core.view.WindowCompat
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What stays as it was when the phone is turned. */
@RunWith(RobolectricTestRunner::class)
@Config(application = TestTansuApplication::class)
class MainActivityTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun `an open dialog, on its side too`() {
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("New folder").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("Trips")

        compose.activityRule.scenario.recreate()

        compose.onNodeWithText("Trips").assertIsDisplayed()
        compose.onNodeWithText("Create").assertIsDisplayed()
    }

    @Test
    fun `the clock's light letters over a picture, right round too`() {
        val phone = (compose.activity.application as TansuApplication).container.phone
        File(phone.root, "a.jpg").writeText("a")
        compose.activityRule.scenario.recreate()
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText("a.jpg").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("a.jpg").performClick()
        compose.onNodeWithContentDescription("Share").assertIsDisplayed()

        // As wide and as high as before, so Android makes no new activity: it only says that
        // something changed.
        val window = compose.activity.window
        val turned = Configuration(compose.activity.resources.configuration)
        turned.keyboardHidden = Configuration.KEYBOARDHIDDEN_YES
        compose.runOnUiThread { window.decorView.dispatchConfigurationChanged(turned) }
        compose.waitForIdle()

        val bars = WindowCompat.getInsetsController(window, window.decorView)
        assertFalse(bars.isAppearanceLightStatusBars)
    }
}
