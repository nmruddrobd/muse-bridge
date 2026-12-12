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


    /** Pair card always on top — even when the bridge is not
     *  answering, the owner can still copy the pair for Muse. */
    private fun pairCard() {
        val url = Store.get(this, Store.K_SCRIPT_URL) ?: return
        val token = Store.get(this, Store.K_MUSE_TOKEN) ?: return
        val p = Ui.palette(this)
        val card = Ui.card(body)
        Ui.label(card, "Your Muse pair — always here")
        Ui.text(card, "Give this pair to Muse personally — never post " +
            "it anywhere.", 14f)
        Ui.primaryButton(card, "Copy message for Muse") {
            copyText("Muse Bridge pair",
                "Connect to my Muse Bridge. Guide: " +
                "https://gist.github.com/nmruddrobd/" +
                "475e1c95d347bf0c5c25f55670e39aaf\n$url\n$token")
        }
        Ui.ghostButton(card, "Copy pair only") {
            copyText("Muse Bridge pair", "$url\n$token")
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
        pairCard()
        val loading = Ui.card(body)
        Ui.text(loading, "Loading tokens from your bridge…", 14.5f)
        thread {
            try {
                val url = Store.get(this, Store.K_SCRIPT_URL)!!
                val token = Store.get(this, Store.K_MUSE_TOKEN)!!
                val res = BridgeClient.call(url, token, "tokens_list")
                val arr = res.optJSONArray("tokens")
                val rows = mutableListOf<List<String>>()
                if (arr != null) for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    rows.add(listOf(o.optString("label"), "",
                        o.optString("created"),
                        if (o.optBoolean("revoked")) "TRUE" else "FALSE"))
                }
                runOnUiThread { showRows(rows) }
            } catch (e: Exception) {
                runOnUiThread {
                    body.removeAllViews()
                    pairCard()
                    val card = Ui.card(body)
                    Ui.text(card, "Could not load the token list: " +
                        "${e.message}", 14.5f, p.error)
                }
            }
        }
    }

    private fun showRows(rows: List<List<String>>) {
        body.removeAllViews()
        pairCard()
        val p = Ui.palette(this)
        if (rows.isEmpty()) {
            val card = Ui.card(body)
            Ui.text(card, "No tokens in the bridge.", 15f, p.text, bold = true)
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
                    confirmRevoke(label, i + 2)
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
                        val url = Store.get(this, Store.K_SCRIPT_URL) ?: return@thread
                        val token = Store.get(this, Store.K_MUSE_TOKEN) ?: return@thread
                        BridgeClient.call(url, token, "token_revoke",
                            org.json.JSONObject().put("label", label))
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
                val url = Store.get(this, Store.K_SCRIPT_URL)!!
                val mine = Store.get(this, Store.K_MUSE_TOKEN)!!
                val token = BridgeClient.newToken()
                val res = BridgeClient.call(url, mine, "token_add",
                    org.json.JSONObject().put("label", label)
                        .put("token_hash", BridgeClient.sha256Hex(token)))
                if (!res.optBoolean("ok")) throw IllegalStateException(
                    res.optString("error", "token_add refused"))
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
