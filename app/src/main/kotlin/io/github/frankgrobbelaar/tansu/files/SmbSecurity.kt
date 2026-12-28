package io.github.frankgrobbelaar.tansu.files

import com.hierynomus.security.Mac
import com.hierynomus.security.SecurityProvider
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.security.jce.JceMac

/**
 * The cryptography smbj uses: BouncyCastle's, as smbj has it for Android, but for the signatures on
 * messages, which are the system's. Unless it's a guest, smbj signs all it sends, so a server signs
 * all it answers, and the one thread that reads the answers checks each. BouncyCastle does that in
 * Java, which held files up on a fast network; Android does it on the processor's own instructions.
 */
internal class SmbSecurity(private val rest: SecurityProvider = BCSecurityProvider()) :
    SecurityProvider by rest {

    override fun getMac(name: String): Mac =
        if (name in SIGNED_WITH) JceMac(name, null, null) else rest.getMac(name)

    private companion object {
        /** What messages are signed with before SMB 3 and from it on, as smbj names them. */
        val SIGNED_WITH = setOf("HmacSHA256", "AesCmac")
    }
}
