package io.github.frankgrobbelaar.tansu.files

import java.io.IOException
import java.net.SocketException
import java.util.concurrent.atomic.AtomicBoolean
import net.schmizz.sshj.common.DisconnectReason
import net.schmizz.sshj.common.SSHException
import net.schmizz.sshj.connection.ConnectionException
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPException
import net.schmizz.sshj.transport.TransportException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What sshj's failures in a file being read or written mean, for those a real server can't show.
 */
class SftpFailuresTest {
    @Test
    fun `a stream that loses the connection fails to be tried again, and marks it lost`() {
        val failures =
            listOf(
                ConnectionException("Closed"),
                TransportException("Broken transport; encountered EOF"),
                SFTPException(Response.StatusCode.CONNECITON_LOST, "Lost"),
                SFTPException(Response.StatusCode.NO_CONNECTION, "None"),
                // sshj's words for a request that timed out.
                SFTPException("Timeout expired"),
                // A connection reset or aborted, as when the phone moves from Wi-Fi to mobile data.
                SSHException(SocketException("Connection reset")),
            )
        for (failure in failures) {
            val lost = AtomicBoolean()
            val thrown = failing(failure, lost)

            assertFalse(thrown is StreamRefused)
            assertTrue(lost.get())
        }
    }

    @Test
    fun `a stream the server turns down is refused, keeping the connection`() {
        val refusals =
            mapOf(
                Response.StatusCode.NO_SPACE_ON_FILESYSTEM to FileSystemException.NoSpace::class,
                Response.StatusCode.QUOTA_EXCEEDED to FileSystemException.NoSpace::class,
                Response.StatusCode.PERMISSION_DENIED to FileSystemException.AccessDenied::class,
                // OpenSSH's word for anything else, as a disk that can't be read.
                Response.StatusCode.FAILURE to FileSystemException.Unreadable::class,
            )
        for ((status, refusal) in refusals) {
            val lost = AtomicBoolean()
            val thrown = failing(SFTPException(status, "No"), lost)

            assertTrue(refusal.isInstance((thrown as StreamRefused).refusal))
            assertFalse(lost.get())
        }
    }

    @Test
    fun `sshj tripping over itself fails as I-O, never escaping as its own, and marks it lost`() {
        val trips =
            listOf(
                IllegalStateException("Could not retrieve data for pending read request"),
                ArrayIndexOutOfBoundsException("arraycopy: destination index -4"),
            )
        for (trip in trips) {
            val lost = AtomicBoolean()
            val thrown = failing(trip, lost)

            assertFalse(thrown is StreamRefused)
            assertTrue(lost.get())
        }
    }

    @Test
    fun `only finding nothing in common with the server is said as such`() {
        val settlement =
            TransportException(
                "Unable to reach a settlement of Client2ServerCompressionAlgorithms: [none] and [zlib]"
            )
        val signature =
            TransportException(
                DisconnectReason.KEY_EXCHANGE_FAILED,
                "KeyExchange signature verification failed",
            )

        assertTrue(transportFailureOf(settlement, "home") is FileSystemException.Incompatible)
        assertTrue(transportFailureOf(signature, "home") is FileSystemException.Unexpected)
        val dropped =
            transportFailureOf(TransportException("Broken transport; encountered EOF"), "home")
        assertTrue(dropped is FileSystemException.Unreachable)
    }

    /** What a stream fails with when sshj fails with [e]. */
    private fun failing(e: Exception, lost: AtomicBoolean): IOException =
        assertThrows(IOException::class.java) { sftpIo("/film.mp4", lost) { throw e } }
}
