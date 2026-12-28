package io.github.frankgrobbelaar.tansu.files

import java.io.File
import java.io.IOException
import kotlin.io.invariantSeparatorsPath
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalFileSystemTest {
    @get:Rule val folder = TemporaryFolder()

    private val files = LocalFileSystem()

    @Test
    fun `a folder takes names as long as statvfs says`() = runTest {
        val asked = mutableListOf<String>()
        val files = LocalFileSystem(namemax = { folder -> 255L.also { asked += folder } })

        assertEquals(255, files.nameLimit("/storage/emulated/0/DCIM"))
        assertEquals(listOf("/storage/emulated/0/DCIM"), asked)
    }

    @Test
    fun `lists files and folders with their sizes, dates and counts`() = runTest {
        val photos = folder.newFolder("Photos")
        File(photos, "a.jpg").writeText("a")
        File(photos, "b.jpg").writeText("b")
        val notes = folder.newFile("notes.txt").apply { writeText("hello") }
        notes.setLastModified(1_700_000_000_000)

        val entries = files.list(folder.root.path).associateBy { it.name }

        val listedPhotos = entries.getValue("Photos")
        assertTrue(listedPhotos.isFolder)
        assertEquals(2, listedPhotos.childCount)
        assertEquals(photos.invariantSeparatorsPath, listedPhotos.path)
        val listedNotes = entries.getValue("notes.txt")
        assertEquals(5L, listedNotes.size)
        assertEquals(1_700_000_000_000, listedNotes.modified)
        assertNull(listedNotes.childCount)
    }

    @Test
    fun `a name too long for the phone, or a full phone, is said as one`() {
        // As java.nio words ENAMETOOLONG and ENOSPC on Android, which has no type for either.
        val tooLong = java.nio.file.FileSystemException("/a", "/b", "File name too long")
        val full = IOException("write failed: ENOSPC (No space left on device)")

        assertTrue(localFailureOf(tooLong, "/b") is FileSystemException.NameTooLong)
        assertTrue(localFailureOf(full, "/b") is FileSystemException.NoSpace)
        assertTrue(localFailureOf(IOException("I/O error"), "/b") is FileSystemException.Unreadable)
    }

    @Test
    fun `carries on writing a file part-way, keeping what's before`() = runTest {
        val path = folder.newFile("film.part").apply { writeText("0123xxxx") }.path

        files.writeAt(path, offset = 4).use { it.write("4567".toByteArray()) }

        assertEquals("01234567", File(path).readText())
    }

    @Test
    fun `a file and a folder take the date they're given`() = runTest {
        val file = folder.newFile("film.mkv").path
        val made = folder.newFolder("Films").path

        for (path in listOf(file, made)) files.setModified(path, 1_700_000_000_000)

        assertEquals(1_700_000_000_000, files.stat(file)?.modified)
        assertEquals(1_700_000_000_000, files.stat(made)?.modified)
    }

    @Test
    fun `a file that takes another's place keeps its own date`() = runTest {
        val there = folder.newFile("beach.jpg").apply { setLastModified(1_600_000_000_000) }
        val copy = folder.newFile(".half").apply { writeText("new") }
        copy.setLastModified(1_700_000_000_000)

        files.rename(copy.path, there.path, replace = true)

        assertEquals("new", there.readText())
        assertEquals(1_700_000_000_000, files.stat(there.path)?.modified)
    }

    @Test
    fun `a name changes from small letters to big ones, and what's in a folder goes along`() =
        runTest {
            val photos = folder.newFolder("photos")
            File(photos, "a.jpg").writeText("a")

            files.rename("${photos.path}/a.jpg", "${photos.path}/A.jpg")
            files.rename(photos.path, "${photos.parent}/Photos")

            val renamed = files.list(folder.root.path).single()
            assertEquals("Photos", renamed.name)
            assertEquals(listOf("A.jpg"), files.list(renamed.path).map { it.name })
            assertEquals("a", File(renamed.path, "A.jpg").readText())
        }

    @Test
    fun `marks names that start with a dot as hidden`() = runTest {
        folder.newFile(".nomedia")

        assertTrue(files.list(folder.root.path).single().isHidden)
    }

    @Test
    fun `a folder that isn't there is not found`() {
        val missing = File(folder.root, "gone").path

        assertThrows(FileSystemException.NotFound::class.java) {
            kotlinx.coroutines.runBlocking { files.list(missing) }
        }
    }

    @Test
    fun `a file is not a folder to list`() {
        val file = folder.newFile("plain.txt").path

        assertThrows(FileSystemException.NotFound::class.java) {
            kotlinx.coroutines.runBlocking { files.list(file) }
        }
    }
}
