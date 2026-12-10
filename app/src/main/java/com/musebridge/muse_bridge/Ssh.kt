package com.musebridge.muse_bridge

import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket

/** Shared sshd probe: opens a socket to 127.0.0.1:8022 and reads the
 *  SSH banner. Returns the banner line when sshd answers, else null. */
object SshCheck {
    fun banner(): String? = try {
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", 8022), 3500)
            s.soTimeout = 3500
            val input: InputStream = s.getInputStream()
            val buf = ByteArray(128)
            val n = input.read(buf)
            if (n > 0) String(buf, 0, n).trim() else null
        }
    } catch (e: Exception) {
        null
    }
}
