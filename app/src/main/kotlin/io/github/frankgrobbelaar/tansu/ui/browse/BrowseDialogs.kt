package io.github.frankgrobbelaar.tansu.ui.browse

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.frankgrobbelaar.tansu.R
import io.github.frankgrobbelaar.tansu.files.Entry
import io.github.frankgrobbelaar.tansu.jobs.Clash
import io.github.frankgrobbelaar.tansu.ui.format.Human

/**
 * A pasted name that's already in the folder: both files side by side, and one question. Keep both
 * is the safe answer; the box settles the [rest] of the clashes the same way.
 */
@Composable
internal fun ClashDialog(
    clash: Clashing,
    folder: String,
    moving: Boolean,
    rest: Int,
    onChoose: (Clash, forRest: Boolean) -> Unit,
    onCancel: () -> Unit,
) {
    var forRest by rememberSaveable { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.clash_title, clash.here.name)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Version(stringResource(R.string.clash_here, folder), clash.here)
                Version(
                    stringResource(
                        if (moving) R.string.clash_incoming_move else R.string.clash_incoming_copy
                    ),
                    clash.incoming,
                )
                if (rest > 0) {
                    Row(
                        modifier =
                            Modifier.fillMaxWidth()
                                .toggleable(
                                    value = forRest,
                                    role = Role.Checkbox,
                                    onValueChange = { forRest = it },
                                ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = forRest, onCheckedChange = null)
                        Text(
                            text = pluralStringResource(R.plurals.clash_rest, rest, rest),
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = { onChoose(Clash.Skip, forRest) }) {
                    Text(stringResource(R.string.skip))
                }
                TextButton(onClick = { onChoose(Clash.Replace, forRest) }) {
                    Text(stringResource(R.string.replace))
                }
                TextButton(onClick = { onChoose(Clash.KeepBoth, forRest) }) {
                    Text(stringResource(R.string.keep_both))
                }
            }
        },
    )
}

@Composable
private fun Version(label: String, entry: Entry, modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            // Nothing's known yet of a folder on a server that hasn't been looked into.
            text = Human.meta(entry).ifEmpty { stringResource(R.string.details_kind_folder) },
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}
