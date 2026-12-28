package io.github.frankgrobbelaar.tansu.files

import java.io.InputStream
import java.io.InterruptedIOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor

/**
 * A server's file read from [position] on, [pieceBytes] at a time, where every piece is a trip
 * there and back. The first is asked for alone, so whoever wants only the start, as for a photo's
 * thumbnail, leaves nothing on its way. Whoever reads on past it wants the rest, so from then on
 * the next pieces are asked for before they're wanted: two at once, then up to [most] for whoever
 * reads whole pieces at a time, as a copy does. One read a little at a time, as a picture is, may
 * be left part-way, and two is all that's on its way then. A piece that fails does so once it's
 * reached, after all that came before it.
 *
 * @param end closes the file.
 * @param readAt fills the bytes it's given from a place in the file on, and says how many it
 *   filled: none at the file's end.
 */
internal class ReadAhead(
    private var position: Long,
    private val pieceBytes: Int,
    private val most: Int = MOST,
    private val executor: Executor = readers,
    private val end: () -> Unit,
    private val readAt: (Long, ByteArray) -> Int,
) : InputStream() {
    private inner class Piece(val at: Long) {
        val bytes = spare.removeLastOrNull() ?: ByteArray(pieceBytes)
        val read = FutureTask { readAt(at, bytes) }
    }

    /** The pieces asked for after the one being read, in order. */
    private val asked = ArrayDeque<Piece>()
    private var atOnce = 1

    /** The most to have on their way, by how much is read at a time. */
    private var limit = FEW

    /** What pieces read through came in, for others to come in. */
    private val spare = ArrayDeque<ByteArray>()

    /** The piece being read: [held] bytes, of which [next] is the next. */
    private var bytes = ByteArray(0)
    private var next = 0
    private var held = 0
    private var ended = false

    override fun read(): Int = if (fill()) bytes[next++].toInt() and BYTE else -1

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (length >= pieceBytes) limit = most
        if (!fill()) return -1
        val count = minOf(length, held - next)
        bytes.copyInto(buffer, offset, next, next + count)
        next += count
        return count
    }

    override fun available(): Int = held - next

    override fun close() {
        // Those not sent yet needn't be, and nobody waits for the rest.
        asked.forEach { it.read.cancel(false) }
        end()
    }

    /** Whether there's more to read, waiting for the next piece if need be. */
    private fun fill(): Boolean {
        if (next < held) return true
        if (ended) return false
        ask()
        val piece = asked.removeFirst()
        val read = piece.read.await()
        if (read <= 0) {
            ended = true
            return false
        }
        if (bytes.isNotEmpty()) spare += bytes
        bytes = piece.bytes
        next = 0
        held = read
        position = piece.at + read
        if (read < pieceBytes) {
            // The file ends here, or the server sends less at a time: either way, what was asked
            // for past this piece doesn't follow on from it.
            asked.clear()
            atOnce = 1
        }
        return true
    }

    /** Asks for as many pieces as should be on their way, less those that are. */
    private fun ask() {
        while (asked.size < atOnce) {
            val piece = Piece(asked.lastOrNull()?.let { it.at + pieceBytes } ?: position)
            asked += piece
            // One that's waited for in any case is read right here.
            if (atOnce == 1) piece.read.run() else executor.execute(piece.read)
        }
        atOnce = minOf(atOnce * 2, limit)
    }

    private fun FutureTask<Int>.await(): Int =
        try {
            get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Nobody's waiting for it any more").apply { initCause(e) }
        }

    private companion object {
        /** Of 256 KiB each, enough to fill a link of 200 Mbit/s to a server 40 ms away. */
        const val MOST = 4
        const val FEW = 2

        /** What pieces wait for the server on, apart from the threads of whoever reads them. */
        val readers = Dispatchers.IO.limitedParallelism(16).asExecutor()

        const val BYTE = 0xFF
    }
}
