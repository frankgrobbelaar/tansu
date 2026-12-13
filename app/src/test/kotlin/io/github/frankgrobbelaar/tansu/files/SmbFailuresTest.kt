package io.github.frankgrobbelaar.tansu.files

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.common.SMBRuntimeException
import java.io.IOException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** What smbj's failures mean, for the ones a Samba container can't easily show. */
class SmbFailuresTest {
    @Test
    fun `a stream that loses the connection or the session fails to be tried again`() {
        val failures =
            listOf(
                SMBRuntimeException("Timeout"),
                TransportException("Socket closed"),
                status(NtStatus.STATUS_NETWORK_NAME_DELETED),
                status(NtStatus.STATUS_USER_SESSION_DELETED),
                // smbj tripping over itself, its failures otherwise being its own exceptions.
                IllegalStateException("Unexpected state"),
            )
        for (failure in failures) assertFalse(failing(failure) is StreamRefused)
    }

    @Test
    fun `a stream the server turns down is refused, saying why`() {
        val refusals =
            mapOf(
                NtStatus.STATUS_DISK_FULL to FileSystemException.NoSpace::class,
                NtStatus.STATUS_ACCESS_DENIED to FileSystemException.AccessDenied::class,
                NtStatus.STATUS_FILE_LOCK_CONFLICT to FileSystemException.Unreadable::class,
            )
        for ((status, refusal) in refusals) {
            val thrown = failing(status(status))

            assertTrue(refusal.isInstance((thrown as StreamRefused).refusal))
        }
    }

    private fun status(status: NtStatus) =
        SMBApiException(status.value, SMB2MessageCommandCode.SMB2_READ, null)

    /** What a stream fails with when smbj fails with [e]. */
    private fun failing(e: Exception): IOException =
        assertThrows(IOException::class.java) { smbIo("/Media/film.mkv") { throw e } }
}
