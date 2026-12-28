package io.github.frankgrobbelaar.tansu.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.frankgrobbelaar.tansu.files.Entry
import io.github.frankgrobbelaar.tansu.jobs.Failure
import io.github.frankgrobbelaar.tansu.jobs.Job
import io.github.frankgrobbelaar.tansu.jobs.Progress
import io.github.frankgrobbelaar.tansu.jobs.Where
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** What's said of a job that ended. */
@RunWith(RobolectricTestRunner::class)
class NoticeTest {
    private val res = ApplicationProvider.getApplicationContext<Context>().resources
    private val photos = Where("nas", "/Photos", "NAS", "NAS › Photos")
    private val phone = Where("phone", "/Download", "Phone", "Phone › Download")

    private fun entry(name: String, isFolder: Boolean = false) =
        Entry(name, "/Photos/$name", isFolder, size = 2_000, modified = 1)

    private fun ended(kind: Job.Kind, picks: List<Entry>, failed: List<String> = emptyList()) =
        Job(
            id = 1,
            kind = kind,
            picks = picks,
            from = photos,
            to = phone.takeIf { kind != Job.Kind.Delete },
            status = Job.Status.Done,
            progress = Progress(bytesDone = 2_000, itemsDone = 1),
            failures = failed.map { Failure(it, "/Photos/$it", Failure.Reason.AccessDenied, true) },
        )

    private fun said(job: Job) = Notice.JobEnded(job).text(res)

    @Test
    fun `a file that couldn't be deleted says why`() {
        val refused = ended(Job.Kind.Delete, listOf(entry("a.jpg")), failed = listOf("a.jpg"))

        assertEquals("NAS said no: this login isn't allowed to.", said(refused))
    }

    @Test
    fun `of several, or a folder, it says how many couldn't be done`() {
        val picks = listOf(entry("a.jpg"), entry("b.jpg"))
        val some = ended(Job.Kind.Delete, picks, failed = listOf("a.jpg"))
        val folder =
            ended(Job.Kind.Delete, listOf(entry("Trip", isFolder = true)), listOf("Trip/a.jpg"))

        assertEquals(true, said(some).endsWith("1 couldn't be done"))
        assertEquals(true, said(folder).endsWith("1 couldn't be done"))
    }

    @Test
    fun `a download says where it went, and a copy what was copied`() {
        val copied = ended(Job.Kind.Copy, listOf(entry("a.jpg")))

        assertEquals("Saved to Phone › Download", said(copied.copy(download = true)))
        assertEquals("Copied 1 file to Phone · 2.0 KB", said(copied))
    }
}
