package io.github.frankgrobbelaar.tansu.files

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FetcherTest {
    @get:Rule val folder = TemporaryFolder()

    private val nas = MemoryFileSystem()

    @Test
    fun `a name too long for the phone is cut to fit, keeping its extension and whole characters`() {
        // 104 characters a Windows share takes, but 304 bytes.
        val long = "写".repeat(100) + ".jpg"

        assertEquals("写".repeat(83) + ".jpg", fitted(long))
        assertTrue(fitted(long).toByteArray().size <= NAME_BYTES)
        assertEquals("IMG_1.jpg", fitted("IMG_1.jpg"))
        // A character in two halves, as an emoji is, is never cut between them.
        assertEquals("😀".repeat(63), fitted("😀".repeat(70)))
    }

    @Test
    fun `files whose names come out the same once cut are each fetched whole`() {
        val stem = "写".repeat(100)
        nas.file("/Photos/${stem}1.jpg", "one").file("/Photos/${stem}2.jpg", "two")
        val entries =
            listOf(1, 2).map { runBlocking { checkNotNull(nas.stat("/Photos/$stem$it.jpg")) } }

        val got = runBlocking { Fetcher(folder.root).fetch(nas, entries) {} }

        assertEquals(listOf("one", "two"), got.map { it.readText() })
        assertEquals(setOf("写".repeat(83) + ".jpg"), got.map { it.name }.toSet())
    }

    @Test
    fun `a read that fails as it closes is a failure Browse can say, not one that closes tansu`() {
        nas.file("/Photos/IMG_1.jpg", "one")
        val entry = runBlocking { checkNotNull(nas.stat("/Photos/IMG_1.jpg")) }
        // As an SFTP file whose connection drops as it's closed.
        val dropping =
            object : FileSystem by nas {
                override suspend fun read(path: String, offset: Long): InputStream {
                    val stream = nas.read(path, offset)
                    return object : FilterInputStream(stream) {
                        override fun close() = throw IOException("Connection lost")
                    }
                }
            }

        assertThrows(FileSystemException.Unreadable::class.java) {
            runBlocking { Fetcher(folder.root).fetch(dropping, listOf(entry)) {} }
        }
    }

    @Test
    fun `a read the server turns down says why`() {
        nas.file("/Photos/IMG_1.jpg", "one")
        val entry = runBlocking { checkNotNull(nas.stat("/Photos/IMG_1.jpg")) }
        // As an SMB file this login may list, but not read.
        val refusing =
            object : FileSystem by nas {
                override suspend fun read(path: String, offset: Long): InputStream =
                    object : InputStream() {
                        override fun read(): Int =
                            throw StreamRefused(FileSystemException.AccessDenied(path))
                    }
            }

        assertThrows(FileSystemException.AccessDenied::class.java) {
            runBlocking { Fetcher(folder.root).fetch(refusing, listOf(entry)) {} }
        }
    }

    private companion object {
        const val NAME_BYTES = 255
    }
}
