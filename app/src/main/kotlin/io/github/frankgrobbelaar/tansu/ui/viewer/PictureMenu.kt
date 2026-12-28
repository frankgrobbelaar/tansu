package io.github.frankgrobbelaar.tansu.ui.viewer

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import io.github.frankgrobbelaar.tansu.R
import io.github.frankgrobbelaar.tansu.files.Entry
import io.github.frankgrobbelaar.tansu.ui.kit.DeleteDialog
import io.github.frankgrobbelaar.tansu.ui.kit.DetailsSheet
import io.github.frankgrobbelaar.tansu.ui.kit.MenuItem
import io.github.frankgrobbelaar.tansu.ui.kit.RenameDialog
import io.github.frankgrobbelaar.tansu.ui.kit.TansuIcons

/** What can be done with the picture on show. */
class PictureActions(
    val onShare: (Entry) -> Unit,
    /** Copies a server's picture to the phone. */
    val onDownload: (Entry) -> Unit,
    val onOpenOutside: (Entry) -> Unit,
    val onRename: (Entry) -> Unit,
    val onDetails: (Entry) -> Unit,
    val onDelete: (Entry) -> Unit,
    val onOpenTransfers: () -> Unit,
)

/** The bar over [picture]: its name, Share as it's wanted most, and More for the rest. */
@Composable
internal fun PictureBar(
    picture: Entry,
    state: PicturesUiState,
    actions: PictureActions,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // One that's getting another name can't be found by the one it has.
    val enabled = picture.path !in state.renaming
    ViewerTopBar(name = picture.name, label = state.label, onBack = onBack, modifier = modifier) {
        BarButton(
            TansuIcons.Share,
            R.string.action_share,
            enabled,
            onClick = { actions.onShare(picture) },
        )
        MoreMenu(picture, state.onServer, enabled, actions)
    }
}

@Composable
private fun BarButton(
    icon: ImageVector,
    @StringRes label: Int,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        colors =
            IconButtonDefaults.iconButtonColors(
                contentColor = Light,
                disabledContentColor = Light.copy(alpha = DISABLED),
            ),
        modifier = modifier,
    ) {
        Icon(icon, contentDescription = stringResource(label))
    }
}

/** How much shows of a button that can't be tapped, as in Material's own. */
private const val DISABLED = 0.38f

@Composable
private fun MoreMenu(
    picture: Entry,
    onServer: Boolean,
    enabled: Boolean,
    actions: PictureActions,
    modifier: Modifier = Modifier,
) {
    var open by remember { mutableStateOf(false) }
    val choose: ((Entry) -> Unit) -> () -> Unit = { action ->
        {
            open = false
            action(picture)
        }
    }
    Box(modifier = modifier) {
        BarButton(TansuIcons.More, R.string.more_options, enabled, onClick = { open = true })
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (onServer) {
                MenuItem(TansuIcons.Download, R.string.action_download, choose(actions.onDownload))
            }
            MenuItem(
                TansuIcons.OpenOutside,
                R.string.action_open_outside,
                choose(actions.onOpenOutside),
            )
            MenuItem(TansuIcons.Rename, R.string.action_rename, choose(actions.onRename))
            MenuItem(TansuIcons.Info, R.string.action_details, choose(actions.onDetails))
            MenuItem(TansuIcons.Delete, R.string.action_delete, choose(actions.onDelete))
        }
    }
}

/** What's asked about [picture] before it's done, or shown of it. */
internal sealed interface PictureDialog {
    val picture: Entry

    data class Rename(override val picture: Entry) : PictureDialog

    data class Details(override val picture: Entry) : PictureDialog

    data class Delete(override val picture: Entry) : PictureDialog
}

/** Shows the viewer's open [dialog], and passes on what it decides. */
@Composable
internal fun PictureDialogHost(
    dialog: PictureDialog?,
    state: PicturesUiState,
    onRename: (Entry, String) -> Unit,
    onDelete: (Entry) -> Unit,
    onClose: () -> Unit,
) {
    when (dialog) {
        null -> Unit
        is PictureDialog.Rename ->
            RenameDialog(
                entry = dialog.picture,
                onRename = { name ->
                    onClose()
                    onRename(dialog.picture, name)
                },
                onCancel = onClose,
            )
        is PictureDialog.Details ->
            DetailsSheet(
                entry = dialog.picture,
                folder = state.label,
                address = state.address,
                onDismiss = onClose,
            )
        is PictureDialog.Delete ->
            DeleteDialog(
                picked = listOf(dialog.picture),
                drawer = state.drawer,
                folder = state.label,
                onDelete = {
                    onClose()
                    onDelete(dialog.picture)
                },
                onCancel = onClose,
            )
    }
}
