package io.github.frankgrobbelaar.tansu.ui.format

import androidx.compose.ui.test.junit4.v2.createComposeRule
import io.github.frankgrobbelaar.tansu.TestTansuApplication
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = TestTansuApplication::class)
class DayTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun `the day moves on at midnight while the screen shows`() {
        var now = Instant.parse("2026-12-28T23:59:30Z")
        var today: Day? = null
        compose.setContent { today = rememberToday { Clock.fixed(now, ZoneOffset.UTC) } }
        compose.waitForIdle()
        assertEquals(LocalDate.of(2026, 12, 28), today?.date)

        now = Instant.parse("2026-12-29T00:00:01Z")
        compose.mainClock.advanceTimeBy(31_000)
        compose.waitForIdle()

        assertEquals(LocalDate.of(2026, 12, 29), today?.date)
    }
}
