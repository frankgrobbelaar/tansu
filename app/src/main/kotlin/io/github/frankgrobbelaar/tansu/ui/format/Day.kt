package io.github.frankgrobbelaar.tansu.ui.format

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.delay

/** A day somewhere: as long as a date worded as "Today" stays right. */
data class Day(val date: LocalDate, val zone: ZoneId)

/**
 * The day it is. It moves on at midnight while the screen shows, and as the screen shows again on
 * another day or in another time zone, so what's worded for it is worded again.
 */
@Composable
fun rememberToday(clock: () -> Clock = Clock::systemDefaultZone): Day {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val time by rememberUpdatedState(clock)
    val today by
        produceState(dayOf(ZonedDateTime.now(clock())), lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    val now = ZonedDateTime.now(time())
                    value = dayOf(now)
                    delay(untilTomorrow(now).toMillis())
                }
            }
        }
    return today
}

private fun dayOf(now: ZonedDateTime) = Day(now.toLocalDate(), now.zone)

/** From [now] to just past the midnight ahead. */
private fun untilTomorrow(now: ZonedDateTime): Duration =
    Duration.between(now, now.toLocalDate().plusDays(1).atStartOfDay(now.zone)).plusMillis(1)
