package io.github.frankgrobbelaar.tansu.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.Flow

/**
 * The latest from this flow, null until there is one. As the phone is turned it's the one there was
 * at once, for all that hangs on it to be there in the first frame: what Compose's `retain` keeps,
 * such as an open dialog, is let go of if nobody has asked for it by then.
 */
@Composable
internal fun <T : Any> Flow<T>.collectAsKept(): T? {
    var kept by retain { mutableStateOf<T?>(null) }
    val latest by collectAsStateWithLifecycle(initialValue = kept)
    SideEffect { kept = latest }
    return latest
}
