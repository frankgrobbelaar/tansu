package io.github.frankgrobbelaar.tansu.ui.kit

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import io.github.frankgrobbelaar.tansu.files.Entry
import io.github.frankgrobbelaar.tansu.files.isWithin
import kotlinx.coroutines.delay

/**
 * Shows [folder] in [drawer], keeping its place, how far down it is, while a folder inside it is on
 * show, so coming back up finds it as it was. One that was left opens at its top.
 */
@Composable
fun PlaceKept(drawer: String, folder: String, content: @Composable () -> Unit) {
    val places = rememberSaveableStateHolder()
    val kept = rememberSaveable { arrayListOf<String>() }
    val here = "$drawer:$folder"
    places.SaveableStateProvider(here, content)
    LaunchedEffect(here) {
        val left = kept.filter { it.startsWith("$drawer:") && !here.isWithin(it) }.toSet()
        left.forEach(places::removeState)
        kept -= left
        if (here !in kept) kept += here
    }
}

/** The [rows] of a folder in sight, by where they come in it, and whether they're [scrolling]. */
data class Sight(val rows: IntRange, val scrolling: Boolean = false)

/** Says what's in sight of [list] as that changes. */
@Composable
fun InSight(list: LazyListState, onSee: (Sight) -> Unit) {
    val see by rememberUpdatedState(onSee)
    LaunchedEffect(list) {
        snapshotFlow {
            val rows = list.layoutInfo.visibleItemsInfo
            val first = rows.firstOrNull()?.index ?: 0
            Sight(first..(rows.lastOrNull()?.index ?: first), list.isScrollInProgress)
        }
            .collect { see(it) }
    }
}

/** As the other, for the tiles of a [grid]. */
@Composable
fun InSight(grid: LazyGridState, onSee: (Sight) -> Unit) {
    val see by rememberUpdatedState(onSee)
    LaunchedEffect(grid) {
        snapshotFlow {
            val tiles = grid.layoutInfo.visibleItemsInfo
            val first = tiles.firstOrNull()?.index ?: 0
            Sight(first..(tiles.lastOrNull()?.index ?: first), grid.isScrollInProgress)
        }
            .collect { see(it) }
    }
}

/**
 * Keeps [list] at its top, if that's where it is, whatever changes in its [entries], and where it
 * is if they're only put in another order, as folders sorted by date are as their dates are found
 * out. Left to itself it follows the row that was first in sight to wherever that goes.
 */
@Composable
fun StaysPut(entries: List<Entry>, list: LazyListState) {
    var before by remember(list) { mutableIntStateOf(entries.size) }
    DisposableEffect(entries) {
        // Before it's laid out this says where it's about to be, as when it's come back to.
        val first = list.firstVisibleItemIndex
        val offset = list.firstVisibleItemScrollOffset
        val row = list.layoutInfo.visibleItemsInfo.find { it.index == first }?.key
        if (first + offset == 0 || (entries.size == before && entries.isElsewhere(row, first)))
            list.requestScrollToItem(first, offset)
        before = entries.size
        onDispose {}
    }
}

/** As the other, for a [grid]. */
@Composable
fun StaysPut(entries: List<Entry>, grid: LazyGridState) {
    var before by remember(grid) { mutableIntStateOf(entries.size) }
    DisposableEffect(entries) {
        val first = grid.firstVisibleItemIndex
        val offset = grid.firstVisibleItemScrollOffset
        val tile = grid.layoutInfo.visibleItemsInfo.find { it.index == first }?.key
        if (first + offset == 0 || (entries.size == before && entries.isElsewhere(tile, first)))
            grid.requestScrollToItem(first, offset)
        before = entries.size
        onDispose {}
    }
}

/** Whether the row for [path] was at [index] and no longer is. */
private fun List<Entry>.isElsewhere(path: Any?, index: Int): Boolean =
    path != null && getOrNull(index)?.path != path

/** Whether listing [folder] has gone on long enough to say so: one that's through at once isn't. */
@Composable
fun rememberTakesAWhile(loading: Boolean, folder: String): Boolean {
    var aWhile by remember { mutableStateOf(false) }
    LaunchedEffect(loading, folder) {
        aWhile = false
        if (loading) {
            delay(A_WHILE_MILLIS)
            aWhile = true
        }
    }
    return loading && aWhile
}

private const val A_WHILE_MILLIS = 300L
