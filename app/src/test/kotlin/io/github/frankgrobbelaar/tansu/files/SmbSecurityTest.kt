package io.github.frankgrobbelaar.tansu.files

import com.hierynomus.security.Mac
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.security.jce.JceMac
import java.security.Security
import kotlin.random.Random
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SmbSecurityTest {
    private val security = SmbSecurity()
    private val smbjs = BCSecurityProvider()

    /** As tansu does when it starts, for what the system can't do itself. */
    @Before
    fun addBouncyCastle() {
        Security.addProvider(BouncyCastleProvider())
    }

    @Test
    fun `messages are signed by the system, and just as smbj would`() {
        // SMB 3's, whose name smbj spells its own way, and the one before it.
        for (name in listOf("AesCmac", "HmacSHA256")) {
            val signing = security.getMac(name)

            assertTrue(signing is JceMac)
            assertArrayEquals(signed(smbjs.getMac(name)), signed(signing))
        }
    }

    @Test
    fun `signing in is left to smbj's own`() {
        val name = "HMACT64"
        assertArrayEquals(signed(smbjs.getMac(name)), signed(security.getMac(name)))
    }

    /** What [mac] says of a message given a little at a time, as smbj does. */
    private fun signed(mac: Mac): ByteArray {
        val random = Random(SEED)
        mac.init(random.nextBytes(KEY_BYTES))
        mac.update(1)
        mac.update(random.nextBytes(KEY_BYTES))
        mac.update(random.nextBytes(MESSAGE_BYTES), 1, MESSAGE_BYTES - 1)
        return mac.doFinal()
    }

    private companion object {
        const val SEED = 7
        const val KEY_BYTES = 16
        const val MESSAGE_BYTES = 100_000
    }
}
