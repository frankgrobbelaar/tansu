package io.github.frankgrobbelaar.tansu.jobs

import io.github.frankgrobbelaar.tansu.files.Drawer
import io.github.frankgrobbelaar.tansu.files.FileSystem
import io.github.frankgrobbelaar.tansu.files.FileSystemException
import io.github.frankgrobbelaar.tansu.files.MemoryFileSystem
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What's copied or moved says when its original last changed, not when it was put there. */
@OptIn(ExperimentalCoroutinesApi::class)
class KeptDatesTest : JobsFixture() {
    init {
        phone.dated("/DCIM/Camera/IMG_1.jpg", MARCH).dated("/DCIM/Camera/Trip/IMG_3.jpg", MAY)
        phone.dated("/DCIM/Camera/Trip", JUNE)
    }

    /** The server, with setting a date done by [set] instead. */
    private fun nasDating(set: suspend (path: String, modified: Long) -> Unit) {
        val files =
            object : FileSystem by nas {
                override suspend fun setModified(path: String, modified: Long) = set(path, modified)
            }
        drawers.update { all ->
            all.map { if (it.id == "nas") Drawer("nas", "NAS", it.kind, "/", files) else it }
        }
    }

    private fun dateOf(files: MemoryFileSystem, path: String) = entry(files, path).modified

    @Test
    fun `a copied file keeps its date`() = runTest {
        jobs().copy(listOf(entry(phone, "/DCIM/Camera/IMG_1.jpg")), camera, photos, emptyMap())
        advanceUntilIdle()

        assertEquals("one", nas.text("/Photos/IMG_1.jpg"))
        assertEquals(MARCH, dateOf(nas, "/Photos/IMG_1.jpg"))
    }

    @Test
    fun `a folder moved to a server keeps its date and those of what's in it`() = runTest {
        jobs().move(listOf(entry(phone, "/DCIM/Camera/Trip")), camera, photos, emptyMap())
        advanceUntilIdle()

        assertEquals("three", nas.text("/Photos/Trip/IMG_3.jpg"))
        assertEquals(MAY, dateOf(nas, "/Photos/Trip/IMG_3.jpg"))
        assertEquals(JUNE, dateOf(nas, "/Photos/Trip"))
    }

    @Test
    fun `a folder merged into changed today, whatever the date of the one copied`() = runTest {
        nas.file("/Photos/Trip/IMG_0.jpg", "zero").dated("/Photos/Trip", MARCH)
        val picks = listOf(entry(phone, "/DCIM/Camera/Trip"))

        jobs().copy(picks, camera, photos, mapOf("Trip" to Clash.Replace))
        advanceUntilIdle()

        assertEquals(MAY, dateOf(nas, "/Photos/Trip/IMG_3.jpg"))
        assertEquals(NOW, dateOf(nas, "/Photos/Trip"))
    }

    @Test
    fun `a folder made before a pause gets its date once the job's through`() = runTest {
        nas.failures["/Photos/Trip/IMG_3.jpg"] = FileSystemException.Unreachable("nas")
        val jobs = jobs()
        val id = jobs.copy(listOf(entry(phone, "/DCIM/Camera/Trip")), camera, photos, emptyMap())
        advanceUntilIdle()
        assertTrue(jobs.job(id).status is Job.Status.Paused)
        assertTrue(nas.exists("/Photos/Trip"))

        nas.failures.clear()
        jobs.resume(id)
        advanceUntilIdle()

        assertEquals(JUNE, dateOf(nas, "/Photos/Trip"))
    }

    @Test
    fun `a file whose date nobody knows is left with the day it came`() = runTest {
        nasDating { path, _ -> error("Dated $path") }
        val jobs = jobs()

        val id =
            jobs.copy(
                listOf(entry(phone, "/DCIM/Camera/IMG_2.jpg")),
                camera,
                photos,
                emptyMap(),
            )
        advanceUntilIdle()

        assertTrue(jobs.job(id).failures.isEmpty())
        assertEquals("two!", nas.text("/Photos/IMG_2.jpg"))
    }

    @Test
    fun `a server that won't have dates set gets the files all the same`() = runTest {
        nasDating { path, _ -> throw FileSystemException.AccessDenied(path) }
        val jobs = jobs()

        val id = jobs.copy(listOf(entry(phone, "/DCIM/Camera/Trip")), camera, photos, emptyMap())
        advanceUntilIdle()

        assertTrue(jobs.job(id).failures.isEmpty())
        assertEquals("three", nas.text("/Photos/Trip/IMG_3.jpg"))
    }

    @Test
    fun `a server that stops answering as a date is set is waited out`() = runTest {
        var asked = 0
        nasDating { path, modified ->
            if (asked++ == 0) throw FileSystemException.Unreachable("nas")
            nas.setModified(path, modified)
        }
        val jobs = jobs()

        jobs.copy(listOf(entry(phone, "/DCIM/Camera/IMG_1.jpg")), camera, photos, emptyMap())
        runCurrent()
        advanceUntilIdle()

        assertEquals(MARCH, dateOf(nas, "/Photos/IMG_1.jpg"))
        assertEquals(setOf("/Photos", "/Photos/IMG_1.jpg"), nas.paths())
    }

    private companion object {
        const val MARCH = 1_772_000_000_000
        const val MAY = 1_778_000_000_000
        const val JUNE = 1_781_000_000_000

        /** What the file system in memory gives for anything changed since. */
        const val NOW = 0L
    }
}
