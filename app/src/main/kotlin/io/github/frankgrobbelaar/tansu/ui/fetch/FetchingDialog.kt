package io.github.frankgrobbelaar.tansu.ui.fetch

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.frankgrobbelaar.tansu.R
import io.github.frankgrobbelaar.tansu.ui.Outside
import io.github.frankgrobbelaar.tansu.ui.format.Human
import java.io.File

/** A server file on its way to the phone: what, how far, and Cancel. */
@Composable
internal fun FetchingDialog(fetching: Fetching, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.fetching_title, fetching.name)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                LinearProgressIndicator(
                    progress = { fetching.fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text =
                        stringResource(
                            R.string.job_size_of,
                            Human.size(fetching.bytesDone),
                            Human.size(fetching.bytesTotal),
                        ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/** Hands over server files as they come, once: to another app, or to [onRead] in tansu. */
@Composable
internal fun FetchedEffect(
    fetched: Fetched?,
    outside: Outside,
    onHandle: () -> Unit,
    onRead: (File) -> Unit = {},
) {
    val handled by rememberUpdatedState(onHandle)
    val read by rememberUpdatedState(onRead)
    val hand by rememberUpdatedState(outside)
    LaunchedEffect(fetched) {
        if (fetched != null) {
            when (fetched.purpose) {
                Purpose.Open -> hand.open(fetched.files.first())
                Purpose.Read -> read(fetched.files.first())
                Purpose.Share -> hand.share(fetched.files)
            }
            handled()
        }
    }
}
