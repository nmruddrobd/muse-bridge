package com.musebridge.muse_bridge

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject

/** Unified view of app-saved Muse keys and live Termux authorized_keys
 *  synced via Watcher v2 over 127.0.0.1:8766. */
class KeyListActivity : Activity() {

    private lateinit var root: LinearLayout
    private val handler = Handler(Looper.getMainLooper())
    private var pendingVerifyFp: String? = null
    private var pendingVerifyMode: String? = null // "remove" | "dedupe" | "add"
    private val syncListener: () -> Unit = {
        handler.post {
            checkPendingVerification()
            render()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = Ui.screen(this, "CONNECT", "SSH keys")
        render()
    }

    override fun onResume() {
        super.onResume()
        WatcherSync.addListener(syncListener)
        render()
    }

    override fun onPause() {
        super.onPause()
        WatcherSync.removeListener(syncListener)
    }

    private fun checkPendingVerification() {
        val fp = pendingVerifyFp ?: return
        val mode = pendingVerifyMode ?: return
        val entries = WatcherSync.termuxEntries(this)
        val match = entries.firstOrNull { !it.malformed && it.fingerprint == fp }
        val done = when (mode) {
            "remove" -> match == null
            "dedupe" -> match != null && match.count == 1
            "add" -> match != null
            else -> false
        }
        if (done) {
            pendingVerifyFp = null
            pendingVerifyMode = null
            val msg = when (mode) {
                "remove" -> "Removed from Termux ✓"
                "dedupe" -> "Duplicates cleaned ✓"
                else -> "Key active in Termux ✓"
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun render() {
        root.removeAllViews()
        val p = Ui.palette(this)
        val warnColor = Color.rgb(251, 191, 36)

        val bridgeOn = BridgeService.isRunning() && BridgeService.isOn(this)
        val termuxSynced = bridgeOn && WatcherSync.isSynced(this)
        val termuxEntries = WatcherSync.termuxEntries(this)
        val cleanTermuxCount = termuxEntries.count { !it.malformed }

        // 1. Sync status card
        val statusCard = Ui.card(root)
        Ui.label(statusCard, "TERMUX SYNC STATUS")
        when {
            !bridgeOn -> {
                Ui.text(statusCard, "Bridge is OFF", 15f, warnColor, bold = true)
                Ui.text(
                    statusCard,
                    "Turn Bridge ON to sync Termux authorized_keys. Showing app-saved keys only.",
                    13f, p.textDim
                )
            }
            !termuxSynced -> {
                Ui.text(statusCard, "Termux list unavailable", 15f, warnColor, bold = true)
                Ui.text(
                    statusCard,
                    "Watcher v2 hasn't synced yet (or an older watcher is running). Paste the update command in Termux once.",
                    13f, p.textDim
                )
                Ui.ghostButton(statusCard, "Copy watcher update command") {
                    copyText("Watcher v2 update", WatcherScript.updateCommand(this))
                    Toast.makeText(
                        this,
                        "Copied — paste in Termux until WATCHER-V2-READY",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            else -> {
                val dupCount = termuxEntries.count { !it.malformed && it.count > 1 }
                Ui.text(
                    statusCard,
                    "Termux synced · $cleanTermuxCount unique key(s)",
                    15f, p.success, bold = true
                )
                if (dupCount > 0) {
                    Ui.text(
                        statusCard,
                        "$dupCount duplicate key group(s) found in authorized_keys.",
                        13f, warnColor
                    )
                    Ui.ghostButton(statusCard, "Dedupe authorized_keys") {
                        confirmDedupe(null)
                    }
                }
            }
        }

        // 2. Merged inventory
        val savedKeys = loadJsonMap(Store.K_CALLER_KEYS)
        val displayNames = loadJsonMap(Store.K_CALLER_NAMES)
        val activeKey = Store.get(this, Store.K_CALLER_KEY)
        val activeLabel = Store.get(this, Store.K_SELECTED_CALLER)

        val items = KeyInventory.merge(
            savedKeysByLabel = savedKeys,
            activeKey = activeKey,
            activeLabel = activeLabel,
            displayNames = displayNames,
            termuxKeys = if (termuxSynced) termuxEntries else emptyList(),
            termuxSynced = termuxSynced
        )

        if (items.isEmpty()) {
            val emptyCard = Ui.card(root)
            Ui.text(emptyCard, "No SSH keys found yet", 15f, p.text, bold = true)
            Ui.text(
                emptyCard,
                "Add a Muse public key from Connect Muse or Guide step 3.",
                13f, p.textDim
            )
            return
        }

        for (item in items) {
            renderItemCard(item, p, termuxSynced, cleanTermuxCount)
        }
    }

    private fun renderItemCard(
        item: KeyInventory.InventoryItem,
        p: Ui.Palette,
        termuxSynced: Boolean,
        cleanTermuxCount: Int
    ) {
        val warnColor = Color.rgb(251, 191, 36)
        val card = Ui.card(root)

        // Header: Account name / Unknown key
        Ui.text(card, item.displayName, 16f, p.text, bold = true)

        // Badges row
        if (item.badges.isNotEmpty()) {
            val badgeRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, Ui.dp(this@KeyListActivity, 4), 0, Ui.dp(this@KeyListActivity, 6)) }
            }
            for (b in item.badges) {
                badgeRow.addView(makeBadgeView(b, p))
            }
            card.addView(badgeRow)
        }

        // Fingerprint & comment
        Ui.text(card, item.shortFingerprint, 13f, p.accent, bold = true)
        if (item.comment.isNotEmpty()) {
            Ui.text(card, item.comment, 12.5f, p.textDim)
        }

        // Truth / warning hints
        if (item.isActive && item.inTermuxCount == 0 && termuxSynced) {
            Ui.text(
                card,
                "Selected in app, but NOT present in Termux authorized_keys.",
                12.5f, p.error
            )
        }
        if (item.accountLabels.size > 1) {
            Ui.text(
                card,
                "Shared key across multiple accounts (${item.accountLabels.joinToString(", ")}).",
                12.5f, warnColor
            )
        }
        if (item.hasOptions) {
            Ui.text(
                card,
                "Has SSH options prefix — watcher leaves this line untouched.",
                12.5f, warnColor
            )
        }

        // Actions
        val btnWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, Ui.dp(this@KeyListActivity, 6), 0, 0) }
        }
        card.addView(btnWrap)

        if (!item.malformed && item.pubkey != null) {
            val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            btnWrap.addView(row1)

            addSmallBtn(row1, "Copy", p.text) {
                copyText("SSH public key", item.pubkey)
                Toast.makeText(this, "Copied key ✓", Toast.LENGTH_SHORT).show()
            }

            if (!item.isActive || (termuxSynced && item.inTermuxCount == 0)) {
                addSmallBtn(row1, "Make active", p.accent) {
                    makeActive(item)
                }
            }

            if (!item.inApp) {
                addSmallBtn(row1, "Assign to account", p.success) {
                    assignToAccount(item.pubkey)
                }
            }
        }

        if (termuxSynced && item.inTermuxCount > 1 && item.fingerprint != null) {
            addSmallBtn(btnWrap, "Dedupe (keep 1)", warnColor) {
                confirmDedupe(item.fingerprint)
            }
        }

        if (termuxSynced && item.inTermuxCount > 0 && !item.malformed && item.fingerprint != null && !item.hasOptions) {
            addSmallBtn(btnWrap, "Remove from Termux", p.error) {
                confirmRemoveFromTermux(item, cleanTermuxCount)
            }
        }

        if (item.inApp) {
            addSmallBtn(btnWrap, "Forget saved key", p.textDim) {
                confirmForgetSaved(item)
            }
        }
    }

    private fun makeBadgeView(b: KeyInventory.Badge, p: Ui.Palette): TextView {
        val warnColor = Color.rgb(251, 191, 36)
        val color = when (b.kind) {
            KeyInventory.BadgeKind.ACTIVE,
            KeyInventory.BadgeKind.IN_TERMUX -> p.success
            KeyInventory.BadgeKind.DUPLICATE,
            KeyInventory.BadgeKind.UNKNOWN,
            KeyInventory.BadgeKind.SHARED -> warnColor
            KeyInventory.BadgeKind.NOT_IN_TERMUX,
            KeyInventory.BadgeKind.MALFORMED -> p.error
            KeyInventory.BadgeKind.SAVED -> p.textDim
        }
        return TextView(this).apply {
            text = b.label
            textSize = 10.5f
            setTextColor(color)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = Ui.rounded(this@KeyListActivity, Color.TRANSPARENT, 8, color)
            setPadding(
                Ui.dp(this@KeyListActivity, 7), Ui.dp(this@KeyListActivity, 2),
                Ui.dp(this@KeyListActivity, 7), Ui.dp(this@KeyListActivity, 2)
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, Ui.dp(this@KeyListActivity, 6), 0) }
        }
    }

    private fun addSmallBtn(
        parent: ViewGroup,
        label: String,
        color: Int,
        onClick: () -> Unit
    ) {
        val btn = TextView(this).apply {
            text = label
            textSize = 12.5f
            setTextColor(color)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = Ui.rounded(this@KeyListActivity, Color.TRANSPARENT, 10, color)
            setPadding(
                Ui.dp(this@KeyListActivity, 10), Ui.dp(this@KeyListActivity, 6),
                Ui.dp(this@KeyListActivity, 10), Ui.dp(this@KeyListActivity, 6)
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, Ui.dp(this@KeyListActivity, 4), Ui.dp(this@KeyListActivity, 8), 0)
            }
            setOnClickListener { onClick() }
        }
        parent.addView(btn)
    }

    private fun makeActive(item: KeyInventory.InventoryItem) {
        val key = item.pubkey ?: return
        Store.put(this, Store.K_CALLER_KEY, key)
        if (item.accountLabels.size == 1) {
            Store.put(this, Store.K_SELECTED_CALLER, item.accountLabels.first())
        }
        if (BridgeService.isRunning() && WatcherSync.isSynced(this)) {
            pendingVerifyFp = item.fingerprint
            pendingVerifyMode = "add"
            WatcherSync.enqueueAdd(key)
            Toast.makeText(this, "Syncing active key to Termux…", Toast.LENGTH_SHORT).show()
            scheduleVerifyTimeout()
            render()
        } else {
            val cmd = "mkdir -p ~/.ssh && chmod 700 ~/.ssh && touch ~/.ssh/authorized_keys && " +
                "chmod 600 ~/.ssh/authorized_keys && " +
                "(grep -qxF '${key.replace("'", "'\"'\"'")}' ~/.ssh/authorized_keys || " +
                "printf '%s\\n' '${key.replace("'", "'\"'\"'")}' >> ~/.ssh/authorized_keys) && " +
                "echo KEY-ACTIVE"
            copyText("Termux key command", cmd)
            val termuxIntent = packageManager.getLaunchIntentForPackage("com.termux")
            val msg = "Command copied!\n\n" +
                "1. Open Termux\n" +
                "2. Paste and press Enter\n" +
                "3. Come back here — done!"
            if (termuxIntent != null) {
                Ui.dialog(this, "Paste command in Termux", msg,
                    "Open Termux", { startActivity(termuxIntent) }, "Close", null)
            } else {
                Ui.dialog(this, "Paste command in Termux", msg, "OK", null)
            }
            render()
        }
    }

    private fun confirmDedupe(fp: String?) {
        Ui.dialog(
            this,
            "Deduplicate authorized_keys?",
            "Keeps one copy of each SSH key and removes duplicate lines. Options-prefixed and malformed lines stay untouched; a .bak backup is saved in ~/.ssh.",
            "Dedupe",
            {
                pendingVerifyFp = fp
                pendingVerifyMode = if (fp != null) "dedupe" else null
                WatcherSync.enqueueDedupe()
                Toast.makeText(this, "Cleaning duplicates in Termux…", Toast.LENGTH_SHORT).show()
                if (fp != null) scheduleVerifyTimeout()
            },
            "Cancel", null
        )
    }

    private fun confirmRemoveFromTermux(
        item: KeyInventory.InventoryItem,
        cleanTermuxCount: Int
    ) {
        val fp = item.fingerprint ?: return
        val blob = item.blob ?: return
        val isLast = cleanTermuxCount <= 1
        val title = if (isLast) "⚠ Last SSH key in Termux!" else "Remove key from Termux?"
        val msg = if (isLast) {
            "This is the ONLY key left in ~/.ssh/authorized_keys. Removing it will block ALL SSH logins until you add a key again in Termux!\n\nFingerprint: ${item.shortFingerprint}"
        } else {
            "Removes ${item.shortFingerprint} from Termux ~/.ssh/authorized_keys. Saved account keys in the app and Muse tokens are NOT deleted."
        }
        Ui.dialog(
            this, title, msg,
            if (isLast) "Remove anyway" else "Remove from Termux",
            {
                pendingVerifyFp = fp
                pendingVerifyMode = "remove"
                WatcherSync.enqueueRemove(blob)
                Toast.makeText(
                    this,
                    "Removing from Termux — verifying…",
                    Toast.LENGTH_SHORT
                ).show()
                scheduleVerifyTimeout()
            },
            "Cancel", null
        )
    }

    private fun confirmForgetSaved(item: KeyInventory.InventoryItem) {
        Ui.dialog(
            this,
            "Forget saved key?",
            "Removes this saved public key from the app's memory (${item.accountLabels.joinToString(", ")}). It does NOT remove the key from Termux and does NOT revoke any Muse token.",
            "Forget",
            {
                val map = loadJsonMap(Store.K_CALLER_KEYS).toMutableMap()
                for (lbl in item.accountLabels) map.remove(lbl)
                val obj = JSONObject()
                for ((k, v) in map) obj.put(k, v)
                Store.put(this, Store.K_CALLER_KEYS, obj.toString())
                val curActive = Store.get(this, Store.K_CALLER_KEY)
                if (curActive != null && curActive == item.pubkey) {
                    Store.remove(this, Store.K_CALLER_KEY)
                }
                Toast.makeText(this, "Saved key forgotten", Toast.LENGTH_SHORT).show()
                render()
            },
            "Cancel", null
        )
    }

    private fun assignToAccount(pubkey: String) {
        val names = loadJsonMap(Store.K_CALLER_NAMES)
        val keys = loadJsonMap(Store.K_CALLER_KEYS)
        val labels = LinkedHashSet<String>().apply {
            Store.get(this@KeyListActivity, Store.K_SELECTED_CALLER)
                ?.takeIf { it.isNotEmpty() }?.let { add(it) }
            addAll(names.keys)
            addAll(keys.keys)
            if (isEmpty()) add("Muse")
        }.toList()

        val display = labels.map { lbl ->
            names[lbl]?.takeIf { it.isNotEmpty() } ?: lbl
        }.toTypedArray()

        android.app.AlertDialog.Builder(this)
            .setTitle("Assign key to account")
            .setItems(display) { _, which ->
                val chosen = labels[which]
                val map = keys.toMutableMap()
                map[chosen] = pubkey
                val obj = JSONObject()
                for ((k, v) in map) obj.put(k, v)
                Store.put(this, Store.K_CALLER_KEYS, obj.toString())
                Store.put(this, Store.K_CALLER_KEY, pubkey)
                Toast.makeText(
                    this,
                    "Assigned to ${display[which]} ✓",
                    Toast.LENGTH_SHORT
                ).show()
                render()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun scheduleVerifyTimeout() {
        val fp = pendingVerifyFp ?: return
        handler.postDelayed({
            if (pendingVerifyFp == fp) {
                pendingVerifyFp = null
                pendingVerifyMode = null
                Toast.makeText(
                    this,
                    "Termux did not confirm yet — check that Watcher v2 is running",
                    Toast.LENGTH_LONG
                ).show()
            }
        }, 7000L)
    }

    private fun loadJsonMap(storeKey: String): Map<String, String> {
        val raw = Store.get(this, storeKey) ?: return emptyMap()
        return try {
            val obj = JSONObject(raw)
            val out = LinkedHashMap<String, String>()
            val it = obj.keys()
            while (it.hasNext()) {
                val k = it.next()
                val v = obj.optString(k)
                if (v.isNotEmpty()) out[k] = v
            }
            out
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun copyText(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }
}
