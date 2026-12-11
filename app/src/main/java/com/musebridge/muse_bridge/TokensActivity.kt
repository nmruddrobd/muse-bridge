package com.musebridge.muse_bridge

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

/** Token list — one token per caller, each with a human label.
 *  Rows live in the Tokens tab of the owner's sheet; only SHA-256
 *  hashes are stored there. A plain token is shown exactly once,
 *  at creation (the Muse token also stays in encrypted on-device
 *  storage so the owner can hand it over again). */
class TokensActivity : Activity() {

    private lateinit var body: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = Ui.screen(this, "Connect", "Connect Muse")
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(body)
        Ui.animateIn(root)
    }

    override fun onResume() {
        super.onResume()
        load()
    }

    private fun copyText(label: String, value: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
    }

    private fun showPair() {
        val p = Ui.palette(this)
        // The Muse pair, always available here (not just at setup).
        val pair = Ui.card(body)
        Ui.label(pair, "Your Muse pair — always here")
        val url = Store.get(this, Store.K_SCRIPT_URL) ?: ""
        val token = Store.get(this, Store.K_MUSE_TOKEN) ?: ""
        Ui.text(pair, "Bridge URL", 13f, p.text, bold = true)
        Ui.text(pair, url, 13f)
        Ui.ghostButton(pair, "Copy URL") { copyText("Bridge URL", url) }
        Ui.text(pair, "Muse token", 13f, p.text, bold = true)
        Ui.text(pair, token, 13f)
        Ui.ghostButton(pair, "Copy token") { copyText("Muse token", token) }
        Ui.text(pair, "Connect Muse in 3 steps: ① Copy the message " +
            "below  ② Paste it in your Muse  ③ Muse connects " +
            "by itself.", 14f, p.text)
        Ui.primaryButton(pair, "Copy message for Muse") {
            copyText("Muse Bridge pair",
                "Connect to my phone with Muse Bridge. First read the guide at " +
                "https://gist.github.com/nmruddrobd/475e1c95d347bf0c5c25f55670e39aaf and follow it. " +
                "My pair:\n" +
                "URL: $url\nToken: $token")
        }
    }

    private fun load() {
        body.removeAllViews()
        val p = Ui.palette(this)
        if (!Store.isSetUp(this)) {
            val card = Ui.card(body)
            Ui.text(card, "No tokens yet", 18f, p.text, bold = true)
                .apply { gravity = Gravity.CENTER }
            Ui.text(card, "Finish setup first — it creates your bridge and the " +
                "first token, labelled “Muse”.", 14.5f)
                .apply { gravity = Gravity.CENTER }
            return
        }
        val loading = Ui.card(body)
        Ui.text(loading, "Loading tokens from your sheet…", 14.5f)
        thread {
            try {
                val access = Auth.accessToken(this)
                    ?: throw IllegalStateException("Sign-in expired — sign in again from Home.")
                val sheetId = Store.get(this, Store.K_SHEET_ID)!!
                val rows = GoogleApi.readRange(access, sheetId, "Tokens!A2:D200")
                runOnUiThread { showRows(rows) }
            } catch (e: Exception) {
                runOnUiThread {
                    body.removeAllViews()
                    showPair()
                    val card = Ui.card(body)
                    Ui.text(card, "Could not load the token list: " +
                        "${e.message}\nYour pair above still works — " +
                        "copy the message and send it to Muse.", 14.5f, p.error)
                }
            }
        }
    }

    private fun showRows(rows: List<List<String>>) {
        body.removeAllViews()
        showPair()
        val p = Ui.palette(this)
        if (rows.isEmpty()) {
            val card = Ui.card(body)
            Ui.text(card, "No tokens in the sheet.", 15f, p.text, bold = true)
        }
        rows.forEachIndexed { i, row ->
            val label = row.getOrElse(0) { "" }
            val created = row.getOrElse(2) { "" }
            val revoked = row.getOrElse(3) { "" }.uppercase() == "TRUE"
            val card = Ui.card(body)
            val head = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            Ui.text(head, label, 17f, p.text, bold = true)
            Ui.chip(head, if (revoked) "REVOKED" else "ACTIVE",
                if (revoked) p.error else p.success)
            card.addView(head)
            Ui.text(card, "Created $created", 13f)
            if (!revoked) {
                Ui.ghostButton(card, "Revoke this token") {
                    confirmRevoke(label, i + 2) // sheet row (header is row 1)
                }
            }
        }
        Ui.primaryButton(body, "+  New token") { askLabel() }
        Ui.ghostButton(body, "Add a caller's public key") { askPublicKey() }
        Ui.text(body, "A caller needs two things: a token (above) and their " +
            "public key installed in Termux. The caller gives you the key; " +
            "paste it here and the app prepares the Termux command.", 13.5f)
    }

    private fun confirmRevoke(label: String, sheetRow: Int) {
        Ui.dialog(this, "Revoke “$label”?",
            "This caller will no longer be able to use the bridge. " +
                "Other tokens keep working.", "Revoke", {
                thread {
                    try {
                        val access = Auth.accessToken(this) ?: return@thread
                        val sheetId = Store.get(this, Store.K_SHEET_ID) ?: return@thread
                        GoogleApi.writeCell(access, sheetId, "Tokens!D$sheetRow", "TRUE")
                        runOnUiThread { load() }
                    } catch (e: Exception) {
                        runOnUiThread {
                            Toast.makeText(this, "Revoke failed: ${e.message}",
                                Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }, "Cancel", null)
    }

    private fun askPublicKey() {
        val input = EditText(this).apply {
            hint = "ssh-ed25519 AAAA… caller-name"
            minLines = 3
        }
        Ui.dialog(this, "Caller's public key",
            "Paste the public key the caller gave you. " +
                "It is safe to share — the private key never leaves the caller.",
            "Prepare command", {
                val key = input.text.toString().trim()
                if (!key.startsWith("ssh-") || key.length < 60) {
                    Toast.makeText(this, "That does not look like a public key.",
                        Toast.LENGTH_LONG).show()
                } else {
                    val cmd = "mkdir -p ~/.ssh && echo '" + key +
                        "' >> ~/.ssh/authorized_keys && chmod 700 ~/.ssh && " +
                        "chmod 600 ~/.ssh/authorized_keys && echo KEY-ADDED"
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("termux command", cmd))
                    BridgeLog.add(this, "Public key prepared for Termux install")
                    Ui.dialog(this, "Command copied",
                        "Open Termux, paste, press Enter. " +
                            "When you see KEY-ADDED, this caller can log in " +
                            "through the bridge.", "OK", null)
                }
            }, "Cancel", null, input)
    }

    private fun askLabel() {
        val input = EditText(this).apply { hint = "Caller name, e.g. Muse" }
        Ui.dialog(this, "New token",
            "Name the caller. Whoever uses this token appears in " +
                "Usage under this name.", "Create", {
                val label = input.text.toString().trim()
                if (label.isEmpty()) {
                    Toast.makeText(this, "Give the caller a name first.",
                        Toast.LENGTH_SHORT).show()
                } else {
                    createToken(label)
                }
            }, "Cancel", null, input)
    }

    private fun createToken(label: String) {
        thread {
            try {
                val access = Auth.accessToken(this)
                    ?: throw IllegalStateException("Sign-in expired — sign in again from Home.")
                val sheetId = Store.get(this, Store.K_SHEET_ID)!!
                val token = GoogleApi.newToken()
                GoogleApi.appendRow(access, sheetId, "Tokens!A:D", listOf(
                    label, GoogleApi.sha256Hex(token), GoogleApi.nowIso(), "FALSE"))
                runOnUiThread {
                    Ui.dialog(this, "Token for “$label”",
                        "Copy it now — it is shown only once:\n\n$token",
                        "Copy token", {
                            val cm = getSystemService(Context.CLIPBOARD_SERVICE)
                                as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("token", token))
                            Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
                            load()
                        }, "Done", { load() })
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Create failed: ${e.message}",
                        Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
