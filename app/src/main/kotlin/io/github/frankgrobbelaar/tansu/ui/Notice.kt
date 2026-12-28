package io.github.frankgrobbelaar.tansu.ui

import android.content.res.Resources
import io.github.frankgrobbelaar.tansu.jobs.Failure
import io.github.frankgrobbelaar.tansu.jobs.Job
import io.github.frankgrobbelaar.tansu.ui.format.JobWords

/** Something for a screen to say once. */
sealed interface Notice {
    data class JobEnded(val job: Job) : Notice

    /** Something asked for there and then, such as a rename in [drawer], didn't happen, and why. */
    data class Refused(val reason: Failure.Reason, val drawer: String) : Notice
}

/** What [this] says, in the words the boards use. */
internal fun Notice.text(res: Resources): String =
    when (this) {
        is Notice.JobEnded -> JobWords.title(job, res) + " · " + JobWords.detail(job, res)
        is Notice.Refused -> JobWords.reason(reason, drawer, res)
    }
