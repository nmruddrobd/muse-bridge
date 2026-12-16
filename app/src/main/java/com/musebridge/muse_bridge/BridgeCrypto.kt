package com.musebridge.muse_bridge

import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** End-to-end encryption for session bytes on EVERY transport
 *  (owner's rule 2026-12-13): the transport only ever sees
 *  ciphertext.
 *  Key = SHA-256("muse-bridge-enc-v1:" + token). Envelope:
 *  "enc1:" + Base64(iv || AES-256-GCM ciphertext). The caller
 *  (Muse) decrypts with the same token from the pair; the
 *  protocol is documented in the setup package / CONNECT guide. */
object BridgeCrypto {

    private fun key(token: String): SecretKeySpec {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("muse-bridge-enc-v1:$token"
                .toByteArray(Charsets.UTF_8))
        return SecretKeySpec(digest, "AES")
    }

    fun encrypt(token: String, plain: ByteArray): String {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(token),
            GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(plain)
        return "enc1:" + Base64.encodeToString(iv + ct, Base64.NO_WRAP)
    }

    /** Decrypt an enc1: envelope. Plain (unencrypted) values are
     *  refused: anyone who learns the Firebase space address
     *  could otherwise inject bytes into a live session. */
    fun decrypt(token: String, value: String): ByteArray {
        if (!value.startsWith("enc1:"))
            throw IllegalArgumentException("unencrypted chunk refused")
        val packed = Base64.decode(value.removePrefix("enc1:"),
            Base64.DEFAULT)
        val iv = packed.copyOfRange(0, 12)
        val ct = packed.copyOfRange(12, packed.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(token),
            GCMParameterSpec(128, iv))
        return cipher.doFinal(ct)
    }
}
