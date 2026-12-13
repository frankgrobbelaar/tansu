package io.github.frankgrobbelaar.tansu.files

import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * What an SFTP listing's files become, from their attributes, as links can't be made everywhere.
 */
class SftpEntriesTest {
    private fun attributes(type: FileMode.Type, size: Long = 0, modified: Long = 0) =
        FileAttributes.Builder()
            .withType(type)
            .withSize(size)
            .withAtimeMtime(modified, modified)
            .build()

    private val link = attributes(FileMode.Type.SYMLINK, size = 12, modified = 9)

    /** The link itself, as it shows when what it points to can't be. */
    private val itself = Entry("Private", "/Photos/Private", false, 12, 9000, isLink = true)

    @Test
    fun `a folder and a file are as listed, and a link shows as what it points to`() {
        val folder = attributes(FileMode.Type.DIRECTORY, size = 4096, modified = 5)
        val file = attributes(FileMode.Type.REGULAR, size = 1000, modified = 7)
        val notLinks: (String) -> FileAttributes? = { error("Asked what $it points to") }

        assertEquals(
            Entry("Trip", "/Photos/Trip", true, 0, 5000),
            sftpEntryOf("Trip", "/Photos/Trip", folder, notLinks),
        )
        assertEquals(
            Entry("IMG_1.jpg", "/Photos/IMG_1.jpg", false, 1000, 7000),
            sftpEntryOf("IMG_1.jpg", "/Photos/IMG_1.jpg", file, notLinks),
        )
        assertEquals(
            Entry("media", "/Photos/media", true, 0, 5000, isLink = true),
            sftpEntryOf("media", "/Photos/media", link) { folder },
        )
    }

    @Test
    fun `a link to nothing, or to where tansu may not look, shows as the link, not failing its folder`() {
        val denied: (String) -> FileAttributes? = {
            throw SFTPException(Response.StatusCode.PERMISSION_DENIED, "Permission denied")
        }
        // A link that leads round to itself, which OpenSSH can only call a failure.
        val looped: (String) -> FileAttributes? = {
            throw SFTPException(Response.StatusCode.FAILURE, "Failure")
        }

        assertEquals(itself, sftpEntryOf("Private", "/Photos/Private", link) { null })
        assertEquals(itself, sftpEntryOf("Private", "/Photos/Private", link, denied))
        assertEquals(itself, sftpEntryOf("Private", "/Photos/Private", link, looped))
    }

    @Test
    fun `a link that loses the connection still fails its folder`() {
        val lost: (String) -> FileAttributes? = {
            throw SFTPException(Response.StatusCode.CONNECITON_LOST, "Lost")
        }

        assertThrows(SFTPException::class.java) {
            sftpEntryOf("Private", "/Photos/Private", link, lost)
        }
    }
}
