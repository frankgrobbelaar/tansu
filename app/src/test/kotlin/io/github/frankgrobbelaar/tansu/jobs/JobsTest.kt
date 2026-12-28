package io.github.frankgrobbelaar.tansu.jobs

import io.github.frankgrobbelaar.tansu.files.Drawer
import io.github.frankgrobbelaar.tansu.files.FileSystem
import io.github.frankgrobbelaar.tansu.files.FileSystemException
import io.github.frankgrobbelaar.tansu.files.RememberingFileSystem
import io.github.frankgrobbelaar.tansu.files.nameOf
import io.github.frankgrobbelaar.tansu.files.parentOf
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class JobsTest : JobsFixture() {
    @Test
    fun `a copy puts files and folders in the other drawer and counts every byte`() = runTest {
        val jobs = jobs()
        val picks = listOf("IMG_1.jpg", "Trip").map { entry(phone, "/DCIM/Camera/$it") }

        val id = jobs.copy(picks, camera, photos, emptyMap())
        advanceUntilIdle()

        val job = jobs.job(id)
        assertEquals(Job.Status.Done, job.status)
        assertEquals("one", nas.text("/Photos/IMG_1.jpg"))
        assertEquals("three", nas.text("/Photos/Trip/IMG_3.jpg"))
        assertEquals(8L, job.progress.bytesTotal)
        assertEquals(job.progress.bytesTotal, job.progress.bytesDone)
        assertEquals(2, job.progress.itemsDone)
        assertTrue(phone.exists("/DCIM/Camera/IMG_1.jpg"))
    }

    @Test
    fun `what a job copies goes over the server's connection for transfers`() = runTest {
        val carried = mutableListOf<String>()
        val transfers =
            object : FileSystem by nas {
                override suspend fun write(path: String, replace: Boolean): OutputStream =
                    nas.write(path, replace).also { carried += parentOf(path) }
            }
        val io = UnconfinedTestDispatcher(testScheduler)
        val files = RememberingFileSystem(nas, io = io, transfers = transfers)
        drawers.value =
            drawers.value.map { if (it.id == "nas") it.copy(fileSystem = files) else it }
        val jobs = jobs()

        jobs.copy(listOf(entry(phone, "/DCIM/Camera/Trip")), camera, photos, emptyMap())
        advanceUntilIdle()

        assertEquals("three", nas.text("/Photos/Trip/IMG_3.jpg"))
        assertEquals(listOf("/Photos/Trip"), carried)
    }

    @Test
    fun `a clash keeps both, replaces or skips, as chosen`() = runTest {
        nas.file("/Photos/IMG_1.jpg", "old one").file("/Photos/IMG_2.jpg", "old two")
        nas.file("/Photos/Trip/IMG_0.jpg", "zero")
        val jobs = jobs()
        val picks =
            listOf("IMG_1.jpg", "IMG_2.jpg", "Trip").map { entry(phone, "/DCIM/Camera/$it") }
        val clashes =
            mapOf("IMG_1.jpg" to Clash.KeepBoth, "IMG_2.jpg" to Clash.Skip, "Trip" to Clash.Replace)

        val job = jobs.job(jobs.copy(picks, camera, photos, clashes)).also { advanceUntilIdle() }

        assertEquals("old one", nas.text("/Photos/IMG_1.jpg"))
        assertEquals("one", nas.text("/Photos/IMG_1 (1).jpg"))
        assertEquals("old two", nas.text("/Photos/IMG_2.jpg"))
        // Replacing a folder merges into it.
        assertEquals("zero", nas.text("/Photos/Trip/IMG_0.jpg"))
        assertEquals("three", nas.text("/Photos/Trip/IMG_3.jpg"))
        val done = jobs.job(job.id)
        assertEquals(1, done.keptBoth)
        assertEquals(1, done.skipped)
    }

    @Test
    fun `a move to another drawer removes each original once its copy checks out`() = runTest {
        val jobs = jobs()
        val picks = listOf("IMG_1.jpg", "Trip").map { entry(phone, "/DCIM/Camera/$it") }

        jobs.move(picks, camera, photos, emptyMap())
        advanceUntilIdle()

        assertEquals("three", nas.text("/Photos/Trip/IMG_3.jpg"))
        assertFalse(phone.exists("/DCIM/Camera/IMG_1.jpg"))
        assertFalse(phone.exists("/DCIM/Camera/Trip"))
        assertTrue(phone.exists("/DCIM/Camera/IMG_2.jpg"))
    }

    @Test
    fun `a move within a drawer is a rename`() = runTest {
        phone.folderAt("/Pictures")
        val jobs = jobs()
        val pictures = Where("phone", "/Pictures", "Phone", "Phone › Pictures")

        val id = jobs.move(listOf(entry(phone, "/DCIM/Camera/Trip")), camera, pictures, emptyMap())
        advanceUntilIdle()

        assertEquals(Job.Status.Done, jobs.job(id).status)
        assertEquals("three", phone.text("/Pictures/Trip/IMG_3.jpg"))
        assertFalse(phone.exists("/DCIM/Camera/Trip"))
    }

    @Test
    fun `a folder can't go into itself`() = runTest {
        val jobs = jobs()
        val inside = Where("phone", "/DCIM/Camera/Trip", "Phone", "Phone › Trip")

        val id = jobs.copy(listOf(entry(phone, "/DCIM/Camera/Trip")), camera, inside, emptyMap())
        advanceUntilIdle()

        assertEquals(Failure.Reason.IntoItself, jobs.job(id).failures.single().reason)
        assertEquals(
            setOf(
                "/DCIM",
                "/DCIM/Camera",
                "/DCIM/Camera/IMG_1.jpg",
                "/DCIM/Camera/IMG_2.jpg",
                "/DCIM/Camera/Trip",
                "/DCIM/Camera/Trip/IMG_3.jpg",
            ),
            phone.paths(),
        )
    }

    @Test
    fun `a delete goes deepest first, and a file it can't delete is listed while the rest go`() =
        runTest {
            val jobs = jobs()
            val picks =
                listOf("IMG_1.jpg", "IMG_2.jpg", "Trip").map { entry(phone, "/DCIM/Camera/$it") }
            phone.failures["/DCIM/Camera/IMG_2.jpg"] = FileSystemException.AccessDenied("IMG_2.jpg")

            val id = jobs.delete(picks, camera)
            advanceUntilIdle()

            val job = jobs.job(id)
            assertEquals(Job.Status.Done, job.status)
            assertEquals(listOf("IMG_2.jpg"), job.failures.map { it.name })
            assertEquals(Failure.Reason.AccessDenied, job.failures.single().reason)
            assertFalse(phone.exists("/DCIM/Camera/Trip"))
            assertFalse(phone.exists("/DCIM/Camera/IMG_1.jpg"))
        }

    @Test
    fun `cancelling keeps what arrived and leaves nothing half copied`() = runTest {
        val jobs = jobs()
        val held = CompletableDeferred<Unit>()
        phone.gates["/DCIM/Camera/IMG_2.jpg"] = held
        val picks = listOf("IMG_1.jpg", "IMG_2.jpg").map { entry(phone, "/DCIM/Camera/$it") }

        val id = jobs.copy(picks, camera, photos, emptyMap())
        runCurrent()
        jobs.cancel(id)
        advanceUntilIdle()

        assertEquals(Job.Status.Cancelled, jobs.job(id).status)
        assertEquals("one", nas.text("/Photos/IMG_1.jpg"))
        assertNull(nas.text("/Photos/IMG_2.jpg"))
    }

    @Test
    fun `tells where each pick has come to on the phone, a folder once it's through`() = runTest {
        nas.file("/Photos/beach.jpg", "sand")
        nas.file("/Photos/Trip/IMG_8.jpg", "eight").file("/Photos/Trip/Day 2/IMG_9.jpg", "nine")
        nas.gates["/Photos/Trip/Day 2/IMG_9.jpg"] = CompletableDeferred()
        val jobs = jobs()
        val picks = listOf("beach.jpg", "Trip").map { entry(nas, "/Photos/$it") }

        val id = jobs.copy(picks, photos, camera, mapOf("Trip" to Clash.KeepBoth))
        runCurrent()
        assertEquals("eight", phone.text("/DCIM/Camera/Trip (1)/IMG_8.jpg"))
        assertEquals(listOf("/DCIM/Camera/beach.jpg"), arrived)

        // Stopped part-way into the folder, what's come of it so far is there to be seen.
        jobs.cancel(id)
        advanceUntilIdle()
        assertEquals(listOf("/DCIM/Camera/beach.jpg", "/DCIM/Camera/Trip (1)"), arrived)
    }

    @Test
    fun `what goes to a server, or is renamed on the phone, isn't told of`() = runTest {
        phone.folderAt("/Pictures")
        val jobs = jobs()
        val pictures = Where("phone", "/Pictures", "Phone", "Phone › Pictures")

        jobs.copy(listOf(entry(phone, "/DCIM/Camera/IMG_1.jpg")), camera, photos, emptyMap())
        // Android follows it to its new place by itself.
        jobs.move(listOf(entry(phone, "/DCIM/Camera/Trip")), camera, pictures, emptyMap())
        advanceUntilIdle()

        assertTrue(nas.exists("/Photos/IMG_1.jpg") && phone.exists("/Pictures/Trip/IMG_3.jpg"))
        assertEquals(emptyList<String>(), arrived)
    }

    @Test
    fun `pausing and resuming carries on without doing anything twice`() = runTest {
        val jobs = jobs()
        val held = CompletableDeferred<Unit>()
        phone.gates["/DCIM/Camera/IMG_2.jpg"] = held
        val picks = listOf("IMG_1.jpg", "IMG_2.jpg").map { entry(phone, "/DCIM/Camera/$it") }

        val id = jobs.copy(picks, camera, photos, emptyMap())
        runCurrent()
        jobs.pause(id)
        advanceUntilIdle()
        assertEquals(Job.Status.Paused(), jobs.job(id).status)

        nas.file("/Photos/IMG_1.jpg", "changed since")
        jobs.resume(id)
        advanceUntilIdle()

        val job = jobs.job(id)
        assertEquals(Job.Status.Done, job.status)
        assertEquals("changed since", nas.text("/Photos/IMG_1.jpg"))
        assertEquals("two!", nas.text("/Photos/IMG_2.jpg"))
        assertFalse(nas.exists("/Photos/IMG_1 (1).jpg"))
    }

    @Test
    fun `a server that stops answering pauses the job after half a minute, naming it`() = runTest {
        val jobs = jobs()
        nas.failures["/Photos"] = FileSystemException.Unreachable("nas")

        val id =
            jobs.copy(listOf(entry(phone, "/DCIM/Camera/IMG_1.jpg")), camera, photos, emptyMap())
        advanceUntilIdle()

        assertEquals(Job.Status.Paused(lost = "NAS"), jobs.job(id).status)
        assertTrue(testScheduler.currentTime >= JobRun.RETRY_FOR_MILLIS)

        nas.failures.clear()
        jobs.resume(id)
        advanceUntilIdle()
        assertEquals("one", nas.text("/Photos/IMG_1.jpg"))
    }

    @Test
    fun `retry runs just what failed again`() = runTest {
        nas.failures["/Photos/IMG_2.jpg"] = FileSystemException.NoSpace("IMG_2.jpg")
        val jobs = jobs()
        val picks = listOf("IMG_1.jpg", "IMG_2.jpg").map { entry(phone, "/DCIM/Camera/$it") }

        val id = jobs.copy(picks, camera, photos, emptyMap())
        advanceUntilIdle()
        assertEquals(Failure.Reason.NoSpace, jobs.job(id).failures.single().reason)

        nas.failures.clear()
        nas.file("/Photos/IMG_1.jpg", "kept as it arrived")
        jobs.retry(id)
        advanceUntilIdle()

        val job = jobs.job(id)
        assertTrue(job.failures.isEmpty())
        assertEquals("two!", nas.text("/Photos/IMG_2.jpg"))
        assertEquals("kept as it arrived", nas.text("/Photos/IMG_1.jpg"))
    }

    @Test
    fun `jobs run one at a time, in order`() = runTest {
        val jobs = jobs()
        val held = CompletableDeferred<Unit>()
        phone.gates["/DCIM/Camera/IMG_1.jpg"] = held

        val first =
            jobs.copy(listOf(entry(phone, "/DCIM/Camera/IMG_1.jpg")), camera, photos, emptyMap())
        val second =
            jobs.copy(listOf(entry(phone, "/DCIM/Camera/IMG_2.jpg")), camera, photos, emptyMap())
        runCurrent()

        assertEquals(Job.Status.Running, jobs.job(first).status)
        assertEquals(Job.Status.Queued, jobs.job(second).status)
        held.complete(Unit)
        advanceUntilIdle()
        assertEquals(Job.Status.Done, jobs.job(second).status)
    }

    @Test
    fun `the last job to finish is there to be said, once`() = runTest {
        val jobs = jobs()
        val picture = entry(phone, "/DCIM/Camera/IMG_1.jpg")

        val copied = jobs.copy(listOf(picture), camera, photos, emptyMap())
        advanceUntilIdle()
        val first = jobs.finished.value
        assertEquals(jobs.job(copied), first)

        // One cancelled isn't said, as whoever cancelled it knows; and a later one stands.
        phone.gates["/DCIM/Camera/IMG_1.jpg"] = CompletableDeferred()
        val cancelled = jobs.copy(listOf(picture), camera, photos, emptyMap())
        runCurrent()
        jobs.cancel(cancelled)
        advanceUntilIdle()
        assertEquals(first, jobs.finished.value)
        val deleted = jobs.delete(listOf(picture), camera)
        advanceUntilIdle()
        jobs.finishedSaid(checkNotNull(first))
        assertEquals(deleted, jobs.finished.value?.id)

        jobs.finishedSaid(checkNotNull(jobs.finished.value))
        assertNull(jobs.finished.value)
    }

    @Test
    fun `an ending said as soon as it's known isn't said again, unless it ends again`() = runTest {
        val jobs = jobs()
        val saying =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                jobs.all.collect { all ->
                    all.filter { it.status == Job.Status.Done }.forEach(jobs::finishedSaid)
                }
            }
        val picture = entry(phone, "/DCIM/Camera/IMG_1.jpg")
        nas.full = true
        val id = jobs.copy(listOf(picture), camera, photos, emptyMap())
        advanceUntilIdle()
        assertEquals(1, jobs.job(id).failures.size)
        assertNull(jobs.finished.value)
        saying.cancel()

        nas.full = false
        advanceTimeBy(1_000)
        jobs.retry(id)
        advanceUntilIdle()

        assertEquals(id, jobs.finished.value?.id)
    }

    @Test
    fun `an ending that went well leaves the one before that didn't to be said`() = runTest {
        val jobs = jobs()
        val first = entry(phone, "/DCIM/Camera/IMG_1.jpg")
        val second = entry(phone, "/DCIM/Camera/IMG_2.jpg")
        phone.deleteFailures[first.path] = FileSystemException.AccessDenied(first.path)

        val refused = jobs.delete(listOf(first), camera)
        val done = jobs.delete(listOf(second), camera)
        advanceUntilIdle()

        assertEquals(Job.Status.Done, jobs.job(done).status)
        assertEquals(refused, jobs.finished.value?.id)

        // Tried again, it went well: that's what there is to say of it now.
        phone.deleteFailures.clear()
        jobs.retry(refused)
        advanceUntilIdle()
        assertEquals(emptyList<Failure>(), jobs.finished.value?.failures)
    }

    @Test
    fun `free names count up before the extension`() {
        assertEquals("IMG (1).jpg", freeName("IMG.jpg", isFolder = false, taken = setOf("IMG.jpg")))
        assertEquals(
            "IMG (2).jpg",
            freeName("IMG.jpg", isFolder = false, taken = setOf("img.jpg", "img (1).jpg")),
        )
        assertEquals("Trip.2025 (1)", freeName("Trip.2025", isFolder = true, taken = emptySet()))
    }

    // What the review of iterations 3 to 5 found

    @Test
    fun `a retried delete passes over a folder that's gone, and the queue goes on`() = runTest {
        val jobs = jobs()
        val picks = listOf("Trip", "IMG_2.jpg").map { entry(phone, "/DCIM/Camera/$it") }
        phone.failures["/DCIM/Camera/IMG_2.jpg"] = FileSystemException.AccessDenied("IMG_2.jpg")
        val id = jobs.delete(picks, camera)
        advanceUntilIdle()
        assertFalse(phone.exists("/DCIM/Camera/Trip"))

        phone.failures.clear()
        jobs.retry(id)
        val next =
            jobs.copy(listOf(entry(phone, "/DCIM/Camera/IMG_1.jpg")), camera, photos, emptyMap())
        advanceUntilIdle()

        assertTrue(jobs.job(id).failures.isEmpty())
        assertFalse(phone.exists("/DCIM/Camera/IMG_2.jpg"))
        assertEquals(Job.Status.Done, jobs.job(next).status)
    }

    @Test
    fun `a folder that can't be read or made fails on its own, and the queue goes on`() = runTest {
        phone.file("/DCIM/Camera/Locked/secret.jpg", "no")
        val jobs = jobs()
        val picks = listOf("IMG_1.jpg", "Locked", "Trip").map { entry(phone, "/DCIM/Camera/$it") }
        phone.failures["/DCIM/Camera/Locked"] = FileSystemException.AccessDenied("Locked")
        nas.failures["/Photos/Trip"] = FileSystemException.AccessDenied("Trip")

        val id = jobs.copy(picks, camera, photos, emptyMap())
        val next =
            jobs.copy(listOf(entry(phone, "/DCIM/Camera/IMG_2.jpg")), camera, photos, emptyMap())
        advanceUntilIdle()

        val job = jobs.job(id)
        assertEquals(Job.Status.Done, job.status)
        assertEquals("one", nas.text("/Photos/IMG_1.jpg"))
        assertEquals(setOf("Locked", "Trip", "IMG_3.jpg"), job.failures.map { it.name }.toSet())
        assertTrue(job.failures.all { it.reason == Failure.Reason.AccessDenied })
        assertEquals(Job.Status.Done, jobs.job(next).status)
        assertEquals("two!", nas.text("/Photos/IMG_2.jpg"))
    }

    @Test
    fun `a folder to paste into that's gone fails every pick`() = runTest {
        val jobs = jobs()
        val gone = Where("nas", "/Gone", "NAS", "NAS › Gone")

        val id = jobs.copy(listOf(entry(phone, "/DCIM/Camera/IMG_1.jpg")), camera, gone, emptyMap())
        advanceUntilIdle()

        assertEquals(Job.Status.Done, jobs.job(id).status)
        assertEquals(Failure.Reason.NotFound, jobs.job(id).failures.single().reason)
    }

    @Test
    fun `names that differ only in case clash where case is ignored`() = runTest {
        share.file("/Media/img_1.JPG", "theirs")
        nas.file("/Photos/Pair/a.jpg", "lower").file("/Photos/Pair/A.jpg", "upper")
        val jobs = jobs()

        jobs.copy(listOf(entry(phone, "/DCIM/Camera/IMG_1.jpg")), camera, media, emptyMap())
        jobs.copy(listOf(entry(nas, "/Photos/Pair")), photos, media, emptyMap())
        advanceUntilIdle()

        assertEquals("theirs", share.text("/Media/img_1.JPG"))
        assertEquals("one", share.text("/Media/IMG_1 (1).jpg"))
        // Two names that only SFTP tells apart both arrive, one kept under a new name.
        val pair = share.paths().filter { it.startsWith("/Media/Pair/") }
        assertEquals(setOf("lower", "upper"), pair.map { share.text(it) }.toSet())
    }

    @Test
    fun `a refused write leaves the file that was there, even after a cancel`() = runTest {
        nas.file("/Photos/IMG_1.jpg", "theirs")
        nas.readOnly += "/Photos"
        val held = CompletableDeferred<Unit>()
        phone.gates["/DCIM/Camera/IMG_2.jpg"] = held
        val jobs = jobs()
        val picks = listOf("IMG_1.jpg", "IMG_2.jpg").map { entry(phone, "/DCIM/Camera/$it") }

        val id = jobs.copy(picks, camera, photos, mapOf("IMG_1.jpg" to Clash.Replace))
        runCurrent()
        jobs.cancel(id)
        advanceUntilIdle()

        assertEquals(Job.Status.Cancelled, jobs.job(id).status)
        assertEquals("theirs", nas.text("/Photos/IMG_1.jpg"))
        assertEquals(setOf("/Photos", "/Photos/IMG_1.jpg"), nas.paths())
    }

    @Test
    fun `a file that changed after Replace was chosen is kept, beside the copy`() = runTest {
        nas.file("/Photos/IMG_1.jpg", "theirs")
        val held = CompletableDeferred<Unit>()
        phone.gates["/DCIM/Camera/IMG_1.jpg"] = held
        val jobs = jobs()

        val pick = entry(phone, "/DCIM/Camera/IMG_1.jpg")
        jobs.copy(listOf(pick), camera, photos, mapOf("IMG_1.jpg" to Clash.Replace))
        runCurrent()
        // Saved again on the server as the copy was on its way, as days later can't be ruled out.
        nas.file("/Photos/IMG_1.jpg", "theirs, newer")
        held.complete(Unit)
        advanceUntilIdle()

        assertEquals("theirs, newer", nas.text("/Photos/IMG_1.jpg"))
        assertEquals("one", nas.text("/Photos/IMG_1 (1).jpg"))
    }

    @Test
    fun `a replace keeps the original until the new copy is whole`() = runTest {
        nas.file("/Photos/IMG_1.jpg", "theirs")
        val jobs = jobs()
        val pick = entry(phone, "/DCIM/Camera/IMG_1.jpg")
        phone.broken = true

        val id = jobs.copy(listOf(pick), camera, photos, mapOf("IMG_1.jpg" to Clash.Replace))
        advanceUntilIdle()
        assertEquals(Job.Status.Paused(lost = "NAS"), jobs.job(id).status)
        assertEquals("theirs", nas.text("/Photos/IMG_1.jpg"))

        phone.broken = false
        jobs.resume(id)
        advanceUntilIdle()
        assertEquals("one", nas.text("/Photos/IMG_1.jpg"))
        assertEquals(setOf("/Photos", "/Photos/IMG_1.jpg"), nas.paths())
    }

    @Test
    fun `cancelling a paused job removes what it half wrote, and only that`() = runTest {
        nas.file("/Photos/IMG_2.jpg", "theirs")
        val jobs = jobs()
        val picks = listOf("IMG_1.jpg", "IMG_2.jpg").map { entry(phone, "/DCIM/Camera/$it") }
        phone.broken = true

        val id = jobs.copy(picks, camera, photos, mapOf("IMG_2.jpg" to Clash.Replace))
        advanceUntilIdle()
        assertEquals(Job.Status.Paused(lost = "NAS"), jobs.job(id).status)
        // Half written under a hidden name of the job's own, never under the real one.
        assertFalse(nas.exists("/Photos/IMG_1.jpg"))
        assertTrue(nas.paths().any { it.startsWith("/Photos/.tansu-") })

        jobs.cancel(id)
        advanceUntilIdle()
        assertEquals(setOf("/Photos", "/Photos/IMG_2.jpg"), nas.paths())
        assertEquals("theirs", nas.text("/Photos/IMG_2.jpg"))
    }

    @Test
    fun `a move within a drawer is still a rename after a pause`() = runTest {
        phone.folderAt("/Pictures")
        val pictures = Where("phone", "/Pictures", "Phone", "Phone › Pictures")
        val jobs = jobs()
        val pick = entry(phone, "/DCIM/Camera/Trip")
        phone.failures["/DCIM/Camera/Trip"] = FileSystemException.Unreachable("phone")

        val id = jobs.move(listOf(pick), camera, pictures, emptyMap())
        advanceUntilIdle()
        assertEquals(Job.Status.Paused(lost = "Phone"), jobs.job(id).status)

        phone.failures.clear()
        jobs.resume(id)
        advanceUntilIdle()
        assertEquals("three", phone.text("/Pictures/Trip/IMG_3.jpg"))
        assertFalse(phone.exists("/DCIM/Camera/Trip"))
        assertTrue(phone.writes.isEmpty())
    }

    @Test
    fun `a file whose name is too long for the phone fails at once, saying so, and the rest go on`() =
        runTest {
            nas.file("/Photos/$LONG", "long").file("/Photos/IMG_4.jpg", "four")
            val jobs = jobs()
            val picks = listOf(LONG, "IMG_4.jpg").map { entry(nas, "/Photos/$it") }

            val id = jobs.copy(picks, photos, camera, emptyMap())
            advanceUntilIdle()

            val failure = jobs.job(id).failures.single()
            assertEquals(LONG, failure.name)
            assertEquals(Failure.Reason.NameTooLong, failure.reason)
            assertFalse(jobs.job(id).canRetry)
            assertEquals("four", phone.text("/DCIM/Camera/IMG_4.jpg"))
            // Only the other file came down: the long one wasn't read at all.
            assertEquals(listOf(0L), nas.readOffsets)
            // Not kept under another name either.
            assertEquals(setOf("IMG_1.jpg", "IMG_2.jpg", "IMG_4.jpg", "Trip"), inCamera())
        }

    @Test
    fun `a name too long where that can't be told ahead fails as it's given, leaving nothing`() =
        runTest {
            nas.file("/Photos/$LONG", "long")
            val blind =
                object : FileSystem by phone {
                    override suspend fun nameLimit(folder: String): Int? = null
                }
            drawers.value =
                drawers.value.map { if (it.id == "phone") it.copy(fileSystem = blind) else it }
            val jobs = jobs()

            val id = jobs.copy(listOf(entry(nas, "/Photos/$LONG")), photos, camera, emptyMap())
            advanceUntilIdle()

            assertEquals(Failure.Reason.NameTooLong, jobs.job(id).failures.single().reason)
            // Nor its hidden half left behind.
            assertEquals(setOf("IMG_1.jpg", "IMG_2.jpg", "Trip"), inCamera())
        }

    private fun inCamera() =
        phone.paths().filter { parentOf(it) == "/DCIM/Camera" }.map(::nameOf).toSet()

    @Test
    fun `deleting a link leaves what it points to`() = runTest {
        nas.file("/Library/film.mkv", "film").file("/Photos/Old/a.jpg", "a")
        nas.link("/Photos/media", "/Library").link("/Photos/Old/also", "/Library")
        val jobs = jobs()
        val picks = listOf("media", "Old").map { entry(nas, "/Photos/$it") }

        val id = jobs.delete(picks, photos)
        advanceUntilIdle()

        assertTrue(jobs.job(id).failures.isEmpty())
        assertEquals(setOf("/Library", "/Library/film.mkv", "/Photos"), nas.paths())
    }

    @Test
    fun `moving a link to another drawer copies what's in it and keeps the originals`() = runTest {
        nas.file("/Library/film.mkv", "film").link("/Photos/media", "/Library")
        phone.folderAt("/Movies")
        val movies = Where("phone", "/Movies", "Phone", "Phone › Movies")
        val jobs = jobs()

        jobs.move(listOf(entry(nas, "/Photos/media")), photos, movies, emptyMap())
        advanceUntilIdle()

        assertEquals("film", phone.text("/Movies/media/film.mkv"))
        assertEquals("film", nas.text("/Library/film.mkv"))
        assertFalse(nas.exists("/Photos/media"))
    }

    @Test
    fun `a big file that breaks minutes in is tried again, not paused at once`() = runTest {
        // Its stream breaks as Tailscale moves from Wi-Fi to mobile data, long after it began.
        var broke = false
        val slow =
            object : FileSystem by phone {
                override suspend fun read(path: String, offset: Long): InputStream {
                    if (broke) return phone.read(path, offset)
                    broke = true
                    delay(MINUTES_IN)
                    return object : InputStream() {
                        override fun read(): Int = throw IOException("Connection reset")
                    }
                }
            }
        drawers.value += Drawer("slow", "Slow", Drawer.Kind.Phone, "/", slow)
        val from = Where("slow", "/DCIM/Camera", "Slow", "Slow › DCIM › Camera")
        val jobs = jobs()

        val id = jobs.copy(listOf(entry(phone, "/DCIM/Camera/IMG_1.jpg")), from, photos, emptyMap())
        advanceUntilIdle()

        assertEquals(Job.Status.Done, jobs.job(id).status)
        assertEquals("one", nas.text("/Photos/IMG_1.jpg"))
    }

    @Test
    fun `a picked folder's files are listed in its job, each done as it goes`() = runTest {
        phone.file("/DCIM/Camera/Trip/Day 2/IMG_4.jpg", "four")
        val jobs = jobs()

        val id = jobs.copy(listOf(entry(phone, "/DCIM/Camera/Trip")), camera, photos, emptyMap())
        advanceUntilIdle()

        val job = jobs.job(id)
        val inside = job.inside.getValue("/DCIM/Camera/Trip").map { it.path }
        val expected = listOf("/DCIM/Camera/Trip/Day 2/IMG_4.jpg", "/DCIM/Camera/Trip/IMG_3.jpg")
        assertEquals(expected, inside.sorted())
        assertTrue(inside.all { it in job.done })
    }

    @Test
    fun `a full disk fails the file at once, without waiting it out`() = runTest {
        nas.full = true
        val jobs = jobs()

        val id =
            jobs.copy(listOf(entry(phone, "/DCIM/Camera/IMG_1.jpg")), camera, photos, emptyMap())
        advanceUntilIdle()

        val job = jobs.job(id)
        assertEquals(Job.Status.Done, job.status)
        assertEquals(Failure.Reason.NoSpace, job.failures.single().reason)
        assertTrue(testScheduler.currentTime < JobRun.RETRY_FOR_MILLIS)
        assertEquals(setOf("/Photos"), nas.paths())
    }

    private companion object {
        const val MINUTES_IN = 3 * 60_000L

        /** A Japanese name a Windows share takes: 104 characters, but 304 bytes. */
        val LONG = "写".repeat(100) + ".jpg"
    }
}
