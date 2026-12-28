package io.github.frankgrobbelaar.tansu.ui.kit

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.github.frankgrobbelaar.tansu.R
import io.github.frankgrobbelaar.tansu.files.Entry
import io.github.frankgrobbelaar.tansu.ui.format.Human

/** Deleting asks once: what, how much and where, and that there's no undo. */
@Composable
internal fun DeleteDialog(
    picked: List<Entry>,
    drawer: String,
    folder: String,
    onDelete: () -> Unit,
    onCancel: () -> Unit,
) {
    val bytes = picked.sumOf { it.size }
    val size = Human.size(bytes)
    // A folder's size isn't known without going through it: say what's known, honestly.
    val body =
        when {
            picked.none { it.isFolder } -> stringResource(R.string.delete_body, size, folder)
            bytes > 0 -> stringResource(R.string.delete_body_folders, size, folder)
            else -> stringResource(R.string.delete_body_only_folders, folder)
        }
    AlertDialog(
        onDismissRequest = onCancel,
        title = {
            Text(pluralStringResource(R.plurals.delete_title, picked.size, picked.size, drawer))
        },
        text = { Text(body) },
        confirmButton = {
            TextButton(onClick = onDelete) {
                Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/**
 * Asks for a name: a new folder's, or a new one for a file, whose [extension] stays as it is. A
 * name with a slash, or none at all, can't be used.
 */
@Composable
internal fun NameDialog(
    title: String,
    confirm: String,
    onConfirm: (String) -> Unit,
    onCancel: () -> Unit,
    initial: String = "",
    extension: String = "",
) {
    var name by rememberSaveable { mutableStateOf(initial) }
    val usable = name.isNotBlank() && '/' !in name && '\\' !in name
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(title) },
        text = {
            TansuField(
                label = stringResource(R.string.rename_name),
                value = name,
                onValueChange = { name = it },
                hint =
                    when {
                        name.isNotEmpty() && !usable -> stringResource(R.string.name_not_allowed)
                        extension.isNotEmpty() -> stringResource(R.string.rename_keeps_extension)
                        else -> null
                    },
                suffix = extension,
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(name.trim() + extension) }, enabled = usable) {
                Text(confirm)
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/** A new name for [entry]; a file keeps its extension. */
@Composable
internal fun RenameDialog(entry: Entry, onRename: (String) -> Unit, onCancel: () -> Unit) {
    val dot = if (entry.isFolder) -1 else entry.name.lastIndexOf('.')
    NameDialog(
        title = stringResource(R.string.rename_title),
        confirm = stringResource(R.string.rename),
        initial = if (dot > 0) entry.name.take(dot) else entry.name,
        extension = if (dot > 0) entry.name.drop(dot) else "",
        onConfirm = onRename,
        onCancel = onCancel,
    )
}

/** Size, where it lives and when it changed, with the full path for when it's needed. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DetailsSheet(entry: Entry, folder: String, address: String, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    // Sideways, or with big letters, there's more than fits.
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(text = entry.name, style = MaterialTheme.typography.headlineSmall)
            Fact(
                stringResource(R.string.details_size),
                if (entry.isFolder) stringResource(R.string.details_kind_folder)
                else Human.size(entry.size),
            )
            Fact(stringResource(R.string.details_where), folder)
            entry.changed
                ?.takeIf { it > 0 }
                ?.let { changed ->
                    Fact(
                        stringResource(R.string.details_changed),
                        // A folder is only looked into as far as it takes to know the day.
                        Human.date(changed, withTime = !entry.isFolder),
                    )
                }
            Fact(stringResource(R.string.details_path), address + entry.path, monospace = true)
        }
    }
}

@Composable
private fun Fact(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    monospace: Boolean = false,
) {
    Column(modifier = modifier) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = if (monospace) FontFamily.Monospace else null,
        )
    }
}
