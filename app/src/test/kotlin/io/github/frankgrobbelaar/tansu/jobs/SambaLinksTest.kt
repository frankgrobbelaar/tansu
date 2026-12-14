package io.github.frankgrobbelaar.tansu.jobs

import io.github.frankgrobbelaar.tansu.files.FileSystemException
import io.github.frankgrobbelaar.tansu.files.SambaShare
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Links on a Samba share, which shows a link to a folder as the folder itself: a walk can tell one
 * that leads back up only by its id.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SambaLinksTest : JobsFixture() {
    private var samba = SambaShare(share)

    init {
        share.file("/Media/Album/a.jpg", "a")
        useSamba(samba)
    }

    @Test
    fun `copying a folder with a link back up to itself in it copies it once`() = runTest {
        samba.link("/Media/Album/again", "/Media/Album")
        val jobs = jobs()

        val id = jobs.copy(listOf(album()), media, photos, emptyMap())
        advanceUntilIdle()

        assertEquals(setOf("/Photos", "/Photos/Album", "/Photos/Album/a.jpg"), nas.paths())
        assertEquals(linkFailed("/Media/Album/again"), failures(jobs.job(id)))
    }

    @Test
    fun `deleting a folder with a link back up to itself in it keeps the link, saying why`() =
        runTest {
            samba.link("/Media/Album/again", "/Media/Album")
            val jobs = jobs()

            val id = jobs.delete(listOf(album()), media)
            advanceUntilIdle()

            // Samba wouldn't delete the link: it sees the folder it leads to isn't empty.
            assertEquals(linkFailed("/Media/Album/again"), failures(jobs.job(id)))
            assertEquals(setOf("/Media", "/Media/Album", "/Media/Album/again"), samba.paths())
        }

    @Test
    fun `deleting a folder with a link in it to the share's top deletes nothing above it`() =
        runTest {
            linkToTheTop()
            val jobs = jobs()

            val id = jobs.delete(listOf(album()), media)
            advanceUntilIdle()

            assertEquals(linkFailed("/Media/Album/Day/top"), failures(jobs.job(id)))
            assertEquals(above + kept, samba.paths())
        }

    @Test
    fun `copying a folder with a link in it to the share's top copies nothing above it`() =
        runTest {
            linkToTheTop()
            val jobs = jobs()

            val id = jobs.copy(listOf(album()), media, photos, emptyMap())
            advanceUntilIdle()

            assertEquals(linkFailed(TOP), failures(jobs.job(id)))
            assertEquals(copied, nas.paths())
        }

    @Test
    fun `moving a folder with a link in it to the share's top moves nothing above it`() = runTest {
        linkToTheTop()
        val jobs = jobs()

        val id = jobs.move(listOf(album()), media, photos, emptyMap())
        advanceUntilIdle()

        assertEquals(linkFailed(TOP), failures(jobs.job(id)))
        assertEquals(copied, nas.paths())
        assertEquals(above + kept, samba.paths())
    }

    @Test
    fun `a folder whose folders above can't be looked at isn't walked without them`() = runTest {
        linkToTheTop()
        share.failures["/Media"] = FileSystemException.AccessDenied("/Media")
        val jobs = jobs()

        val id = jobs.delete(listOf(album()), media)
        advanceUntilIdle()

        val failures = failures(jobs.job(id))
        assertEquals(listOf("/Media/Album" to Failure.Reason.AccessDenied), failures)
        assertEquals(
            above + kept + setOf("/Media/Album/a.jpg", "/Media/Album/Day/b.jpg"),
            samba.paths(),
        )
    }

    @Test
    fun `a link back up on a server that gives no ids is gone round only so far`() = runTest {
        samba = SambaShare(share, ids = false).link("/Media/Album/again", "/Media/Album")
        useSamba(samba)
        val jobs = jobs()

        val id = jobs.copy(listOf(album()), media, photos, emptyMap())
        advanceUntilIdle()

        val deepest = "/Media/Album" + "/again".repeat(JobRun.DEEPEST + 1)
        assertEquals(linkFailed(deepest), failures(jobs.job(id)))
        assertEquals(Job.Status.Done, jobs.job(id).status)
    }

    @Test
    fun `a folder deeper than that on the phone, which shows links, copies and deletes whole`() =
        runTest {
            val deep = "/Deep" + "/in".repeat(JobRun.DEEPEST + 8)
            phone.file("/DCIM/Camera$deep/a.jpg", "a")
            val jobs = jobs()
            val picks = listOf(entry(phone, "/DCIM/Camera/Deep"))

            val copy = jobs.copy(picks, camera, photos, emptyMap())
            advanceUntilIdle()
            val delete = jobs.delete(picks, camera)
            advanceUntilIdle()

            assertEquals(emptyList<Failure>(), jobs.job(copy).failures)
            assertEquals("a", nas.text("/Photos$deep/a.jpg"))
            assertEquals(emptyList<Failure>(), jobs.job(delete).failures)
            assertFalse(phone.exists("/DCIM/Camera/Deep"))
        }

    /** What's above Album on the share, which a link to the top leads back to. */
    private val above = setOf("/Media", "/Media/keep.jpg", "/Other", "/Other/keep.txt")

    /** What of Album stays when what's in it goes: the link to the top, and the folders it's in. */
    private val kept = setOf("/Media/Album", "/Media/Album/Day", TOP)

    /** Album as it comes to the Photos folder, without the link. */
    private val copied =
        setOf(
            "/Photos",
            "/Photos/Album",
            "/Photos/Album/a.jpg",
            "/Photos/Album/Day",
            "/Photos/Album/Day/b.jpg",
        )

    /** Puts a link to the share's top, two folders above Album, in a folder in Album. */
    private fun linkToTheTop() {
        share.file("/Media/Album/Day/b.jpg", "b").file("/Media/keep.jpg", "keep")
        share.file("/Other/keep.txt", "keep")
        samba.link(TOP, "/")
    }

    private fun useSamba(samba: SambaShare) {
        drawers.value =
            drawers.value.map { if (it.id == "share") it.copy(fileSystem = samba) else it }
    }

    /** The share's Album, as the drawer lists it, with its id. */
    private suspend fun album() = checkNotNull(samba.stat("/Media/Album"))

    private fun failures(job: Job) = job.failures.map { it.path to it.reason }

    private fun linkFailed(path: String) = listOf(path to Failure.Reason.Link)

    private companion object {
        /** A link to the share's top, in a folder in Album. */
        const val TOP = "/Media/Album/Day/top"
    }
}
