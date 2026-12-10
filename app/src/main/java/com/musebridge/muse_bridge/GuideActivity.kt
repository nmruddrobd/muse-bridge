package com.musebridge.muse_bridge

import android.app.Activity
import android.os.Bundle
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

/** Termux SSH guide, with a working "Test sshd" button: it opens a
 *  socket to 127.0.0.1:8022 and reads the SSH banner — if sshd is up,
 *  the banner (e.g. "SSH-2.0-OpenSSH_10.6") proves it. */
class GuideActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = Ui.screen(this, "Termux SSH guide")
        val steps = listOf(
            "1.  Install Termux from a trusted source.",
            "2.  In Termux, run:  pkg install openssh",
            "3.  Add the public key you were given to  ~/.ssh/authorized_keys",
            "4.  Start the SSH server:  sshd    (it listens on port 8022)",
            "5.  Come back here and tap \"Test sshd\"."
        )
        steps.forEach { Ui.text(root, it, 16f, Ui.DARK) }

        val result = Ui.text(root, "", 16f, Ui.TEAL)
        Ui.button(root, "Test sshd (127.0.0.1:8022)") {
            result.text = "Testing…"
            thread {
                val answer = try {
                    Socket().use { s ->
                        s.connect(InetSocketAddress("127.0.0.1", 8022), 4000)
                        s.soTimeout = 4000
                        val input: InputStream = s.getInputStream()
                        val buf = ByteArray(128)
                        val n = input.read(buf)
                        if (n > 0) "sshd is UP — banner: " + String(buf, 0, n).trim()
                        else "Connected, but no SSH banner was received."
                    }
                } catch (e: Exception) {
                    "sshd not reachable: ${e.message}"
                }
                runOnUiThread { result.text = answer }
            }
        }
    }
}
