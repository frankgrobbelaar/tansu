package io.github.frankgrobbelaar.tansu.ui

import android.content.res.Resources
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalResources
import io.github.frankgrobbelaar.tansu.R
import io.github.frankgrobbelaar.tansu.jobs.Failure
import io.github.frankgrobbelaar.tansu.jobs.Job
import io.github.frankgrobbelaar.tansu.jobs.Jobs
import io.github.frankgrobbelaar.tansu.ui.format.JobWords
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine

/** Something for a screen to say once. */
sealed interface Notice {
    /** [job] ended; [saved] if it was to save a file, and where that went is what to say. */
    data class JobEnded(val job: Job, val saved: Boolean = false) : Notice

    /** Something asked for there and then, such as a rename in [drawer], didn't happen, and why. */
    data class Refused(val reason: Failure.Reason, val drawer: String) : Notice
}

/**
 * What there is to say on one screen, a thing at a time: why something asked for there wasn't done,
 * and how the last of the [jobs] ended, which any screen may have said by then.
 */
class Notices(private val jobs: Jobs) {
    private val refused = MutableStateFlow<Notice.Refused?>(null)

    val next: Flow<Notice?> =
        combine(refused, jobs.finished) { refused, job -> refused ?: job?.let(Notice::JobEnded) }

    fun refuse(notice: Notice.Refused) {
        refused.value = notice
    }

    /** [notice] has been said. */
    fun said(notice: Notice) {
        when (notice) {
            is Notice.JobEnded -> jobs.finishedSaid(notice.job)
            is Notice.Refused -> refused.compareAndSet(notice, null)
        }
    }
}

/**
 * Says [notice] on [snackbar], and only once it's been said tells [onShow]: that ends the saying.
 */
@Composable
internal fun NoticeEffect(
    notice: Notice?,
    snackbar: SnackbarHostState,
    onShow: (Notice) -> Unit,
) {
    val resources = LocalResources.current
    val shown by rememberUpdatedState(onShow)
    LaunchedEffect(notice) {
        if (notice != null) {
            snackbar.showSnackbar(notice.text(resources))
            shown(notice)
        }
    }
}

/** What [this] says, in the words the boards use. */
internal fun Notice.text(res: Resources): String =
    when (this) {
        is Notice.JobEnded ->
            if (saved && job.failures.isEmpty())
                res.getString(R.string.saved_to, checkNotNull(job.to).label)
            else JobWords.title(job, res) + " · " + JobWords.detail(job, res)
        is Notice.Refused -> JobWords.reason(reason, drawer, res)
    }
