package io.github.frankgrobbelaar.tansu.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.webkit.MimeTypeMap
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import io.github.frankgrobbelaar.tansu.R
import java.io.File
import kotlinx.coroutines.launch

/** Handing files to other apps, saying so on [snackbar] when no app takes one. */
@Composable
internal fun rememberOutside(snackbar: SnackbarHostState): Outside {
    val scope = rememberCoroutineScope()
    return Outside(
        context = LocalContext.current,
        say = { text -> scope.launch { snackbar.showSnackbar(text) } },
        noApp = stringResource(R.string.browse_no_app),
        chooser = stringResource(R.string.share_chooser),
    )
}

/** Handing files to other apps, and what to say when that can't be done. */
internal class Outside(
    val context: Context,
    val say: (String) -> Unit,
    val noApp: String,
    val chooser: String,
) {
    fun open(file: File) {
        if (!openOutside(context, file)) say(noApp)
    }

    fun share(files: List<File>) {
        shareOutside(context, files, chooser)
    }
}

/** Hands a file on the phone to the app Android picks for it. False when no app takes it. */
fun openOutside(context: Context, file: File): Boolean {
    val view =
        Intent(Intent.ACTION_VIEW)
            .setDataAndType(uriOf(context, file), typeOf(file))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    return try {
        context.startActivity(view)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
}

/**
 * Hands a downloaded update to Android's own installer, rather than to any app that says it takes
 * APKs. False when there's none to take it.
 */
fun installUpdate(context: Context, apk: File): Boolean {
    val install =
        Intent(Intent.ACTION_VIEW)
            .setDataAndType(uriOf(context, apk), APK)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.packageManager
        .queryIntentActivities(install, PackageManager.MATCH_SYSTEM_ONLY)
        .firstOrNull()
        ?.activityInfo
        ?.let { install.setClassName(it.packageName, it.name) }
    return try {
        context.startActivity(install)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
}

/** Offers files on the phone to any app that takes them, through Android's share sheet. */
fun shareOutside(context: Context, files: List<File>, chooserTitle: String) {
    if (files.isEmpty()) return
    val uris = files.map { uriOf(context, it) }
    val share =
        if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris.single())
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE)
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        }
    share.type = files.map(::typeOf).distinct().singleOrNull() ?: "*/*"
    share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(share, chooserTitle))
}

private const val APK = "application/vnd.android.package-archive"

private fun uriOf(context: Context, file: File) =
    FileProvider.getUriForFile(context, "${context.packageName}.files", file)

private fun typeOf(file: File): String =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"

/**
 * Opens Android's screen for giving tansu All files access: tansu's own page, or the list of apps
 * on phones that don't have one.
 */
fun openAllFilesAccess(context: Context) {
    val ownPage =
        Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            "package:${context.packageName}".toUri(),
        )
    try {
        context.startActivity(ownPage)
    } catch (_: ActivityNotFoundException) {
        context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
    }
}
