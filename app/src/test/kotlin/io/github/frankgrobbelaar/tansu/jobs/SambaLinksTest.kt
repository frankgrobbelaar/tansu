package io.github.frankgrobbelaar.tansu.jobs

import io.github.frankgrobbelaar.tansu.files.FileSystem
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
 * that leads back up only by its id, and one that leads elsewhere only from the inside.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SambaLinksTest : JobsFixture() {
    private var samba = SambaShare(share)

    init {
        share.file("/Media/Album/a.jpg", "a")
        use(samba)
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
    fun `deleting a folder with a link in it to a folder elsewhere deletes nothing there`() =
        runTest {
            linkElsewhere()
            val jobs = jobs()

            val id = jobs.delete(listOf(album()), media)
            advanceUntilIdle()

            assertEquals(linkFailed(ELSEWHERE), failures(jobs.job(id)))
            assertEquals(
                setOf("/Media", "/Media/Album", ELSEWHERE, "/Other", "/Other/keep.txt"),
                samba.paths(),
            )
        }

    @Test
    fun `moving a folder with a link in it to a folder elsewhere moves nothing from there`() =
        runTest {
            linkElsewhere()
            val jobs = jobs()

            val id = jobs.move(listOf(album()), media, photos, emptyMap())
            advanceUntilIdle()

            assertEquals(linkFailed(ELSEWHERE), failures(jobs.job(id)))
            assertEquals(setOf("/Photos", "/Photos/Album", "/Photos/Album/a.jpg"), nas.paths())
            assertEquals(
                setOf("/Media", "/Media/Album", ELSEWHERE, "/Other", "/Other/keep.txt"),
                samba.paths(),
            )
        }

    @Test
    fun `copying a folder with a link in it to a folder elsewhere copies what it shows`() =
        runTest {
            linkElsewhere()
            val jobs = jobs()

            val id = jobs.copy(listOf(album()), media, photos, emptyMap())
            advanceUntilIdle()

            assertEquals(emptyList<Failure>(), jobs.job(id).failures)
            assertEquals("keep", nas.text("/Photos/Album/other/keep.txt"))
        }

    @Test
    fun `a link to a folder elsewhere picked itself stays, with all it leads to`() = runTest {
        linkElsewhere()
        val picks = listOf(checkNotNull(samba.stat(ELSEWHERE)))
        val from = Where("share", "/Media/Album", "Share", "Share › Media › Album")
        val before = samba.paths()
        val jobs = jobs()

        val delete = jobs.delete(picks, from)
        val move = jobs.move(picks, from, photos, emptyMap())
        advanceUntilIdle()

        assertEquals(linkFailed(ELSEWHERE), failures(jobs.job(delete)))
        assertEquals(linkFailed(ELSEWHERE), failures(jobs.job(move)))
        assertEquals(before, samba.paths())
        assertEquals(setOf("/Photos"), nas.paths())
    }

    @Test
    fun `a server that can takes the links away alone, leaving all they lead to`() = runTest {
        takeLinksAlone()
        linkElsewhere()
        samba.link("/Media/Album/again", "/Media/Album")
        val jobs = jobs()

        val id = jobs.delete(listOf(album()), media)
        advanceUntilIdle()

        assertEquals(emptyList<Failure>(), jobs.job(id).failures)
        assertEquals(setOf("/Media", "/Other", "/Other/keep.txt"), samba.paths())
    }

    @Test
    fun `a link picked itself goes alone from a server that can take one away`() = runTest {
        takeLinksAlone()
        linkElsewhere()
        val from = Where("share", "/Media/Album", "Share", "Share › Media › Album")
        val jobs = jobs()

        val id = jobs.delete(listOf(checkNotNull(samba.stat(ELSEWHERE))), from)
        advanceUntilIdle()

        assertEquals(emptyList<Failure>(), jobs.job(id).failures)
        assertEquals(
            setOf("/Media", "/Media/Album", "/Media/Album/a.jpg", "/Other", "/Other/keep.txt"),
            samba.paths(),
        )
    }

    @Test
    fun `a folder and a link to it right beside it both stay, as nothing tells them apart`() =
        runTest {
            samba.link(LATEST, "/Media/Album")
            val latest = checkNotNull(samba.stat(LATEST))
            val before = samba.paths()
            val jobs = jobs()

            val folder = jobs.delete(listOf(album()), media)
            val link = jobs.delete(listOf(latest), media)
            val move = jobs.move(listOf(latest), media, photos, emptyMap())
            advanceUntilIdle()

            assertEquals(listOf("/Media/Album" to Failure.Reason.Twin), failures(jobs.job(folder)))
            assertEquals(listOf(LATEST to Failure.Reason.Twin), failures(jobs.job(link)))
            assertEquals(listOf(LATEST to Failure.Reason.Twin), failures(jobs.job(move)))
            assertEquals(before, samba.paths())
            assertEquals(setOf("/Photos"), nas.paths())
        }

    @Test
    fun `a link to the folder beside it goes alone from a server that can take one away`() =
        runTest {
            takeLinksAlone()
            samba.link(LATEST, "/Media/Album")
            val jobs = jobs()

            val id = jobs.delete(listOf(checkNotNull(samba.stat(LATEST))), media)
            advanceUntilIdle()

            assertEquals(emptyList<Failure>(), jobs.job(id).failures)
            assertEquals(setOf("/Media", "/Media/Album", "/Media/Album/a.jpg"), samba.paths())
        }

    @Test
    fun `a folder deleted along with the link to it beside it goes, whichever comes first`() =
        runTest {
            samba.link(LATEST, "/Media/Album")
            val picks = listOf(checkNotNull(samba.stat(LATEST)), album())
            val jobs = jobs()

            val id = jobs.delete(picks, media)
            advanceUntilIdle()

            assertEquals(emptyList<Failure>(), jobs.job(id).failures)
            assertEquals(setOf("/Media"), samba.paths())
        }

    @Test
    fun `a folder moved along with the link to it beside it stays, and so does the link`() =
        runTest {
            samba.link(LATEST, "/Media/Album")
            val picks = listOf(checkNotNull(samba.stat(LATEST)), album())
            val before = samba.paths()
            val jobs = jobs()

            val id = jobs.move(picks, media, photos, emptyMap())
            advanceUntilIdle()

            assertEquals(picks.map { it.path to Failure.Reason.Twin }, failures(jobs.job(id)))
            assertEquals(before, samba.paths())
            assertEquals(setOf("/Photos"), nas.paths())
        }

    @Test
    fun `a folder is moved without one in it that has a link to it beside it`() = runTest {
        share.file("/Media/Album/2026/b.jpg", "b")
        samba.link("/Media/Album/latest", "/Media/Album/2026")
        val jobs = jobs()

        val id = jobs.move(listOf(album()), media, photos, emptyMap())
        advanceUntilIdle()

        val both = setOf("/Media/Album/2026", "/Media/Album/latest")
        assertEquals(both.associateWith { Failure.Reason.Twin }, failures(jobs.job(id)).toMap())
        assertEquals(
            both + setOf("/Media", "/Media/Album", "/Media/Album/2026/b.jpg"),
            samba.paths(),
        )
        assertEquals(setOf("/Photos", "/Photos/Album", "/Photos/Album/a.jpg"), nas.paths())
    }

    @Test
    fun `a folder copies with a link to it right beside it`() = runTest {
        samba.link(LATEST, "/Media/Album")
        val jobs = jobs()

        val id = jobs.copy(listOf(album()), media, photos, emptyMap())
        advanceUntilIdle()

        assertEquals(emptyList<Failure>(), jobs.job(id).failures)
        assertEquals("a", nas.text("/Photos/Album/a.jpg"))
    }

    @Test
    fun `a link that shows as one is still followed when it's picked to move, and only it goes`() =
        runTest {
            // A junction on a Windows share: what's in it says so from the inside too.
            share.file("/Other/keep.txt", "keep").link("/Media/Album/other", "/Other")
            val windows =
                object : FileSystem by share {
                    override suspend fun list(path: String) =
                        share.list(path).map { it.copy(isBehindLink = path == ELSEWHERE) }
                }
            use(windows)
            val link = windows.list("/Media/Album").single { it.isLink }
            val from = Where("share", "/Media/Album", "Share", "Share › Media › Album")
            val jobs = jobs()

            val id = jobs.move(listOf(link), from, photos, emptyMap())
            advanceUntilIdle()

            assertEquals(emptyList<Failure>(), jobs.job(id).failures)
            assertEquals("keep", nas.text("/Photos/other/keep.txt"))
            assertEquals("keep", share.text("/Other/keep.txt"))
            assertFalse(share.exists(ELSEWHERE))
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
        use(samba)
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

    /** Puts a link to a folder outside Album, with a file in it, in Album. */
    private fun linkElsewhere() {
        share.file("/Other/keep.txt", "keep")
        samba.link(ELSEWHERE, "/Other")
    }

    /** Has the share be one whose server takes a link away on its own. */
    private fun takeLinksAlone() {
        samba = SambaShare(share, takesLinks = true)
        use(samba)
    }

    /** Has the share's drawer show [files]. */
    private fun use(files: FileSystem) {
        drawers.value =
            drawers.value.map { if (it.id == "share") it.copy(fileSystem = files) else it }
    }

    /** The share's Album, as the drawer lists it, with its id. */
    private suspend fun album() = checkNotNull(samba.stat("/Media/Album"))

    private fun failures(job: Job) = job.failures.map { it.path to it.reason }

    private fun linkFailed(path: String) = listOf(path to Failure.Reason.Link)

    private companion object {
        /** A link to the share's top, in a folder in Album. */
        const val TOP = "/Media/Album/Day/top"

        /** A link to a folder outside Album, in it. */
        const val ELSEWHERE = "/Media/Album/other"

        /** A link to Album, right beside it. */
        const val LATEST = "/Media/latest"
    }
}
