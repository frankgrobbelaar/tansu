package io.github.frankgrobbelaar.tansu.files

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.common.SMBRuntimeException
import com.hierynomus.smbj.session.SMB2GuestSigningRequiredException
import io.github.frankgrobbelaar.tansu.servers.Server
import java.io.IOException
import java.util.concurrent.TimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** What smbj's failures mean, for the ones a Samba container can't easily show. */
class SmbFailuresTest {
    private val nas =
        Server(
            id = "nas",
            name = "NAS",
            kind = Server.Kind.Smb,
            host = "nas",
            port = 445,
            share = "Media",
            username = "sam",
        )
    private val asGuest = nas.copy(username = "", signIn = Server.SignIn.Guest)

    @Test
    fun `a server that signs every connection turns a guest away, and a login let in as one`() {
        val signing = SMB2GuestSigningRequiredException()

        assertTrue(smbFailureOf(signing, asGuest) is FileSystemException.GuestRefused)
        assertTrue(smbFailureOf(signing, nas) is FileSystemException.LetInAsGuest)
        assertTrue(
            smbFailureOf(SMBRuntimeException("Connection lost"), nas)
                is FileSystemException.Unreachable
        )
        assertTrue(
            smbFailureOf(IllegalStateException("Unexpected state"), nas)
                is FileSystemException.Unreachable
        )
    }

    @Test
    fun `while connecting, smbj's own failure is out of reach only with the network's behind it`() {
        val dropped = SMBRuntimeException(TransportException("Socket closed"))
        val timedOut = SMBRuntimeException(TimeoutException("Timeout expired"))

        for (failure in listOf(dropped, timedOut)) {
            val connecting = smbFailureOf(failure, nas, connecting = true)
            assertTrue(connecting is FileSystemException.Unreachable)
        }
        val tripped =
            smbFailureOf(IllegalStateException("Unexpected state"), nas, connecting = true)
        val detail = (tripped as FileSystemException.Unexpected).detail
        assertEquals("IllegalStateException: Unexpected state", detail)
    }

    @Test
    fun `a login turned down is the login's, or for a guest, that guests aren't let in`() {
        val disabled = status(NtStatus.STATUS_ACCOUNT_DISABLED)

        assertTrue(nas.loginRefused(disabled) is FileSystemException.AuthFailed)
        assertTrue(asGuest.loginRefused(disabled) is FileSystemException.GuestRefused)
    }

    @Test
    fun `a login let in only as a guest, or anonymously, wasn't the one typed`() {
        assertTrue(nas.letInAsGuest(guest = true, anonymous = false))
        assertTrue(nas.letInAsGuest(guest = false, anonymous = true))
        assertFalse(nas.letInAsGuest(guest = false, anonymous = false))
        assertFalse(asGuest.letInAsGuest(guest = true, anonymous = false))
    }

    @Test
    fun `a folder is known by its file id, unless the server gives none`() {
        assertEquals("281474976710677", smbFolderIdOf(281_474_976_710_677L))
        assertNull(smbFolderIdOf(0))
        assertNull(smbFolderIdOf(-1))
    }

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
