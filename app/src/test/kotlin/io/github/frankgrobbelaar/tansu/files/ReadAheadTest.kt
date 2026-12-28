package io.github.frankgrobbelaar.tansu.files

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadAheadTest {
    /** A file on a server that takes a moment over each piece, and sends at most so much of it. */
    private class Remote(
        val bytes: ByteArray,
        private val sends: Int = Int.MAX_VALUE,
        private val failsAt: Map<Long, IOException> = emptyMap(),
    ) {
        /** Where each read was from, in the order they came. */
        val asked = CopyOnWriteArrayList<Long>()
        var closed = 0
        private val now = AtomicInteger()
        val mostAtOnce = AtomicInteger()

        fun read(at: Long, into: ByteArray): Int {
            asked += at
            mostAtOnce.accumulateAndGet(now.incrementAndGet(), ::maxOf)
            try {
                Thread.sleep(5)
                failsAt[at]?.let { throw it }
                val count = minOf(into.size, sends, bytes.size - at.toInt())
                if (count <= 0) return -1
                bytes.copyInto(into, 0, at.toInt(), at.toInt() + count)
                return count
            } finally {
                now.decrementAndGet()
            }
        }

        fun from(position: Int = 0) =
            ReadAhead(position.toLong(), PIECE, most = 4, end = { closed++ }, readAt = ::read)
    }

    private val film = ByteArray(PIECE * 12 + 123) { (it * 31).toByte() }

    @Test
    fun `a file comes whole and in order from any place in it, with pieces on their way`() {
        for (start in listOf(0, 1, PIECE, film.lastIndex, film.size)) {
            val remote = Remote(film)

            val read = remote.from(start).use { it.readBytes() }

            assertArrayEquals("from $start", film.copyOfRange(start, film.size), read)
            assertEquals(1, remote.closed)
            if (start <= PIECE) assertEquals(4, remote.mostAtOnce.get())
        }
    }

    @Test
    fun `read a byte at a time, it's the same file`() {
        val short = film.copyOf(PIECE * 2 + 1)

        val read =
            Remote(short).from().use { stream ->
                generateSequence { stream.read().takeIf { it >= 0 }?.toByte() }
                    .toList()
                    .toByteArray()
            }

        assertArrayEquals(short, read)
    }

    @Test
    fun `whoever reads only the first piece has nothing more on its way`() {
        val remote = Remote(film)

        remote.from().use { assertEquals(PIECE, it.readNBytes(PIECE).size) }

        assertEquals(listOf(0L), remote.asked)
    }

    @Test
    fun `read a little at a time, as what may be left part-way is, little is on its way`() {
        val remote = Remote(film)
        val sip = ByteArray(PIECE / 4)

        val read =
            remote.from().use { stream ->
                generateSequence { sip.copyOf(maxOf(stream.read(sip), 0)).takeIf { it.any() } }
                    .fold(ByteArray(0), ByteArray::plus)
            }

        assertArrayEquals(film, read)
        assertEquals(2, remote.mostAtOnce.get())
    }

    @Test
    fun `a server that sends less than it's asked for leaves no gaps`() {
        val read = Remote(film, sends = PIECE - 7).from().use { it.readBytes() }

        assertArrayEquals(film, read)
    }

    @Test
    fun `a piece that fails does so once it's reached, just as it failed`() {
        val refused = StreamRefused(FileSystemException.AccessDenied("/film.mkv"))
        val remote = Remote(film, failsAt = mapOf(PIECE * 5L to refused))
        val got = ByteArrayOutputStream()

        val failure = assertThrows(IOException::class.java) { remote.from().use { it.copyTo(got) } }

        assertSame(refused, failure)
        assertArrayEquals(film.copyOf(PIECE * 5), got.toByteArray())
        assertEquals(1, remote.closed)
    }

    @Test
    fun `closing it doesn't wait for what's on its way`() {
        val held = CountDownLatch(1)
        val stream =
            ReadAhead(0, PIECE, end = {}) { at, into ->
                if (at >= PIECE * 2) held.await(10, TimeUnit.SECONDS)
                into.size
            }
        stream.readNBytes(PIECE * 2)

        val began = System.nanoTime()
        stream.close()
        val took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
        held.countDown()

        assertTrue("Took $took ms", took < 1_000)
    }

    private companion object {
        const val PIECE = 1000
    }
}
