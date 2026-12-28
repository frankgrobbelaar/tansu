package io.github.frankgrobbelaar.tansu.files

import com.hierynomus.sshj.transport.cipher.GcmCipher
import net.schmizz.sshj.Config
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.common.Factory
import net.schmizz.sshj.transport.cipher.Cipher

private const val AES_GCM = "AES/GCM/NoPadding"
private const val IV_BYTES = 12
private const val TAG_BYTES = 16
private val KEY_BITS = listOf(128, 256)

/**
 * What tansu can speak over SSH: all that sshj can, but asking for AES-GCM first, worked out by
 * Android. That uses the processor's own AES instructions, where sshj's first choice, ChaCha20, is
 * worked out in Java by BouncyCastle, which held copies up on a fast network.
 *
 * Every connection shares it, so nothing may change it once it's made. Making it takes about half a
 * second the first time, as BouncyCastle goes through all it can do again for each thing it hasn't
 * been asked for before.
 */
internal val sshConfig: Config by lazy {
    DefaultConfig().apply {
        val quick = KEY_BITS.map(::QuickGcmFactory)
        val rest = cipherFactories.filter { sshjs -> quick.none { it.name == sshjs.name } }
        cipherFactories = quick + rest
    }
}

private class QuickGcmFactory(private val keyBits: Int) : Factory.Named<Cipher> {
    override fun getName() = "aes$keyBits-gcm@openssh.com"

    override fun create(): Cipher = QuickGcm(keyBits / Byte.SIZE_BITS)
}

/** AES-GCM as sshj speaks it, on the cipher the system would choose, not BouncyCastle's. */
private class QuickGcm(private val keyBytes: Int) :
    GcmCipher(IV_BYTES, TAG_BYTES, keyBytes, "AES", AES_GCM) {

    override fun init(mode: Cipher.Mode, key: ByteArray, iv: ByteArray) {
        cipher = javax.crypto.Cipher.getInstance(AES_GCM)
        initCipher(cipher, mode, key.copyOf(keyBytes), iv.copyOf(IV_BYTES))
    }
}
