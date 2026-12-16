package com.musebridge.muse_bridge

import android.util.Base64
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** End-to-end encryption for session bytes on EVERY transport
 *  (owner's rule 2026-12-13): the transport only ever sees
 *  ciphertext.
 *  Key = SHA-256("muse-bridge-enc-v1:" + token). Envelope:
 *  "enc1:" + Base64(iv || AES-256-GCM ciphertext).
 *  Large bulk chunks use "enc2": 4-byte magic "enc2" followed by
 *  1 MB AEAD frames [uint32 len][12B IV][ct+16B tag] with AAD
 *  "$transferId:$chunkIdx:$frameIdx", ending with uint32 0. */
object BridgeCrypto {

    const val ENC2_FRAME_SIZE = 1024 * 1024 // 1 MB
    private val ENC2_MAGIC = byteArrayOf('e'.code.toByte(), 'n'.code.toByte(),
        'c'.code.toByte(), '2'.code.toByte())

    private fun key(token: String): SecretKeySpec {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("muse-bridge-enc-v1:$token"
                .toByteArray(Charsets.UTF_8))
        return SecretKeySpec(digest, "AES")
    }

    /** Exact encrypted byte length for an enc2 stream of [plainSize] bytes. */
    fun enc2TotalLength(plainSize: Long, frameSize: Int = ENC2_FRAME_SIZE): Long {
        if (plainSize <= 0L) return 8L
        val fullFrames = plainSize / frameSize
        val rem = plainSize % frameSize
        val frameCount = fullFrames + if (rem > 0L) 1L else 0L
        return 4L + plainSize + frameCount * 32L + 4L
    }

    fun encryptStream(
        token: String,
        transferId: String,
        chunkIdx: Int,
        input: InputStream,
        output: OutputStream,
        frameSize: Int = ENC2_FRAME_SIZE
    ): Long {
        val k = key(token)
        val rng = SecureRandom()
        val dos = DataOutputStream(output)
        dos.write(ENC2_MAGIC)
        val buf = ByteArray(frameSize)
        var frameIdx = 0L
        var totalWritten = 4L
        while (true) {
            var read = 0
            while (read < frameSize) {
                val n = input.read(buf, read, frameSize - read)
                if (n < 0) break
                read += n
            }
            if (read == 0) break
            val iv = ByteArray(12).also { rng.nextBytes(it) }
            val aad = "$transferId:$chunkIdx:$frameIdx".toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, k, GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            val ct = cipher.doFinal(buf, 0, read)
            val frameLen = 12 + ct.size
            dos.writeInt(frameLen)
            dos.write(iv)
            dos.write(ct)
            totalWritten += 4L + frameLen
            frameIdx++
        }
        dos.writeInt(0)
        dos.flush()
        return totalWritten + 4L
    }

    fun decryptStream(
        token: String,
        transferId: String,
        chunkIdx: Int,
        input: InputStream,
        output: OutputStream
    ): Long {
        val k = key(token)
        val dis = DataInputStream(input)
        val magic = ByteArray(4)
        dis.readFully(magic)
        if (!magic.contentEquals(ENC2_MAGIC)) {
            throw IllegalStateException("Not an enc2 stream")
        }
        var frameIdx = 0L
        var totalPlain = 0L
        while (true) {
            val frameLen = try {
                dis.readInt()
            } catch (e: EOFException) {
                throw IllegalStateException("Truncated enc2 stream at frame $frameIdx", e)
            }
            if (frameLen == 0) break
            if (frameLen < 28 || frameLen > 2 * 1024 * 1024) {
                throw IllegalStateException("Invalid enc2 frame size: $frameLen")
            }
            val iv = ByteArray(12)
            dis.readFully(iv)
            val ct = ByteArray(frameLen - 12)
            dis.readFully(ct)
            val aad = "$transferId:$chunkIdx:$frameIdx".toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            val plain = cipher.doFinal(ct)
            output.write(plain)
            totalPlain += plain.size
            frameIdx++
        }
        output.flush()
        return totalPlain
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
