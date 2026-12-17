package com.musebridge.muse_bridge

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 📁 Muse manager — browse and manage the connected Muse account's VM
 *  files through the watcher (tools/vmfiles.py) running in that VM.
 *  Secret files are view/download only; the watcher enforces that, the
 *  menu here only mirrors it. Delete always goes to quarantine. */
class FilesActivity : Activity() {

    private data class Entry(
        val name: String, val dir: Boolean, val size: Long,
        val mtime: Long, val secret: Boolean
    )

    private lateinit var root: LinearLayout
    private val handler = Handler(Looper.getMainLooper())
    private var path = ""                 // relative to VM home, "" = home
    private var entries: List<Entry> = emptyList()
    private var online: Boolean? = null   // null = checking
    private var statusLine = ""
    private var busy = false

    private var pendingDownload: Entry? = null
    private var pendingUploadUri: Uri? = null
    private var pendingUploadName: String? = null

    companion object {
        private const val REQ_DOWNLOAD = 71
        private const val REQ_UPLOAD = 72
        private const val TEXT_CAP = 262144
        private const val IMAGE_CAP = 2 * 1024 * 1024
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = Ui.screen(this, "MUSE BRIDGE", "📁 Muse manager")
        render()
        refresh()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (path.isNotEmpty()) {
            path = path.substringBeforeLast('/', "")
            refresh()
        } else {
            @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    // ------------------------------------------------------------ helpers --

    private fun bridgeOn(): Boolean =
        Store.get(this, Store.K_BRIDGE_ON) == "1"

    private fun childPath(name: String): String =
        if (path.isEmpty()) name else "$path/$name"

    private fun runAsync(work: () -> Unit, done: () -> Unit = {}) {
        if (busy) return
        busy = true
        render()
        Thread {
            var error: String? = null
            try {
                work()
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            }
            handler.post {
                busy = false
                if (error != null) showError(error!!)
                render()
                if (error == null) done()
            }
        }.start()
    }

    private fun showError(message: String) {
        val friendly = when (message) {
            "secret_read_only" ->
                "That is a secret file — view and download only."
            "changed_since_open" ->
                "The file changed in the VM since you opened it. " +
                "Nothing was overwritten; open it again to see the new copy."
            "exists" -> "A file with that name already exists there."
            else -> message
        }
        Ui.dialog(this, "Muse manager", friendly, "OK", {})
    }

    private fun copyText(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, "Copied — give it to your Muse.",
            Toast.LENGTH_LONG).show()
    }

    private fun setupMessage(key: String): String =
        "Please set up the VM files watcher so I can use 📁 Muse manager " +
        "in the Muse Bridge app:\n" +
        "1. Take tools/vmfiles.py from the Muse Bridge setup package.\n" +
        "2. Save ~/workspace/vmfiles/config.json (mode 600) with fields " +
        "fb_url and token from our pair, and \"key\": \"$key\".\n" +
        "3. Run: python3 tools/vmfiles.py --install, then keep the watcher " +
        "running under the guest service manager.\n" +
        "4. Confirm the heartbeat is fresh, then tell me it is ready."

    private fun fmtSize(size: Long): String = when {
        size < 1024 -> "$size B"
        size < 1024 * 1024 -> "%.1f KB".format(size / 1024.0)
        size < 1024L * 1024 * 1024 -> "%.1f MB".format(size / 1048576.0)
        else -> "%.2f GB".format(size / 1073741824.0)
    }

    private fun fmtDate(mtime: Long): String =
        if (mtime <= 0) "" else SimpleDateFormat("d MMM, HH:mm", Locale.US)
            .format(Date(mtime * 1000))

    private fun isImage(name: String): Boolean =
        name.lowercase().substringAfterLast('.', "") in
            setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")

    // ------------------------------------------------------------- render --

    private fun render() {
        root.removeAllViews()
        val p = Ui.palette(this)
        val head = Ui.card(root)
        val account = VmFilesClient.displayName(this)
        val dot = when (online) {
            true -> "🟢 watcher online"
            false -> "🔴 watcher offline"
            null -> "⚪ checking watcher…"
        }
        Ui.text(head, "$account · $dot", 14.5f, p.text, bold = true)
        Ui.text(head, "VM home" + if (path.isEmpty()) "" else " / $path",
            13.5f, p.accent)
        if (statusLine.isNotEmpty()) Ui.text(head, statusLine, 13f)
        if (busy) Ui.text(head, "Working…", 13f, p.accent)

        when {
            !bridgeOn() -> renderBlocked()
            !VmFilesClient.hasKey(this) -> renderSetup()
            online == false -> renderOffline()
            else -> renderList()
        }
    }

    private fun renderBlocked() {
        val card = Ui.card(root)
        Ui.label(card, "Bridge is OFF")
        Ui.text(card, "Turn the bridge ON on the home screen to use " +
            "Muse manager. Nothing is requested from the VM while OFF.")
    }

    private fun renderSetup() {
        val card = Ui.card(root)
        Ui.label(card, "One-time setup")
        Ui.text(card, "Muse manager needs a watcher running in your " +
            "Muse's VM, with its own key. Generate the key here, then " +
            "give the setup message to your Muse once.")
        Ui.primaryButton(card, "Generate key + copy setup message") {
            val key = VmFilesClient.generateKey(this)
            copyText("VM files setup", setupMessage(key))
            online = null
            render()
        }
        Ui.ghostButton(card, "I gave it — check again") { refresh() }
    }

    private fun renderOffline() {
        val card = Ui.card(root)
        Ui.label(card, "Watcher offline")
        Ui.text(card, "The VM watcher is not answering (no fresh " +
            "heartbeat). It may not be installed yet, or it stopped. " +
            "Give your Muse the setup message, then check again.")
        Ui.primaryButton(card, "Copy setup message") {
            val key = VmFilesClient.keyFor(this)
                ?: VmFilesClient.generateKey(this)
            copyText("VM files setup", setupMessage(key))
        }
        Ui.ghostButton(card, "Check again") { refresh() }
        Ui.ghostButton(card, "Generate a new key") {
            Ui.dialog(this, "New VM files key?",
                "The old key stops working once your Muse saves the " +
                "new one in the watcher config. You will need to give " +
                "the setup message again.",
                "Generate new key", {
                    val key = VmFilesClient.rotateKey(this)
                    copyText("VM files setup", setupMessage(key))
                    online = null
                    render()
                }, "Cancel", {})
        }
    }

    private fun renderList() {
        val p = Ui.palette(this)
        val actions = Ui.card(root)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        actions.addView(row)
        fun action(label: String, weight: Float, onClick: () -> Unit) {
            val b = android.widget.Button(this).apply {
                text = label
                isAllCaps = false
                textSize = Ui.sp(this@FilesActivity, 13.5f)
                setTextColor(p.accent)
                background = Ui.rounded(this@FilesActivity,
                    android.graphics.Color.TRANSPARENT, 12, p.accent)
                minHeight = Ui.cdp(this@FilesActivity, 42)
                minimumHeight = Ui.cdp(this@FilesActivity, 42)
                layoutParams = LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, weight)
                    .apply { setMargins(Ui.dp(this@FilesActivity, 3), 0,
                        Ui.dp(this@FilesActivity, 3), 0) }
                setOnClickListener { onClick() }
            }
            row.addView(b)
        }
        if (path.isNotEmpty()) action("⬆ Up", 0.8f) {
            path = path.substringBeforeLast('/', "")
            refresh()
        }
        action("＋ Folder", 1f) { newFolder() }
        action("⬆ Upload", 1f) { pickUpload() }
        action("↻ Refresh", 1f) { refresh() }

        val list = Ui.card(root)
        if (entries.isEmpty() && !busy) {
            Ui.text(list, "This folder is empty.")
        }
        for (entry in entries) {
            list.addView(entryRow(entry))
        }
        Ui.text(root, "🔒 secret files are view/download only. " +
            "Delete moves files to quarantine in the VM, never permanent.",
            12.5f)
    }

    private fun entryRow(entry: Entry): LinearLayout {
        val p = Ui.palette(this)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, Ui.cdp(this@FilesActivity, 7), 0,
                Ui.cdp(this@FilesActivity, 7))
            isClickable = true
            setOnClickListener { openEntry(entry) }
            setOnLongClickListener { entryMenu(entry); true }
        }
        val icon = when {
            entry.dir -> "📁"
            isImage(entry.name) -> "🖼"
            else -> "📄"
        }
        row.addView(TextView(this).apply {
            text = icon
            textSize = Ui.sp(this@FilesActivity, 20f)
            setPadding(0, 0, Ui.cdp(this@FilesActivity, 10), 0)
        })
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(this).apply {
            text = entry.name + if (entry.secret) "  🔒" else ""
            textSize = Ui.sp(this@FilesActivity, 15f)
            setTextColor(p.text)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        val meta = if (entry.dir) {
            if (entry.secret) "folder · secret, view only" else "folder"
        } else {
            fmtSize(entry.size) +
                (if (entry.mtime > 0) " · " + fmtDate(entry.mtime) else "") +
                (if (entry.secret) " · secret, view only" else "")
        }
        texts.addView(TextView(this).apply {
            text = meta
            textSize = Ui.sp(this@FilesActivity, 12.5f)
            setTextColor(p.textDim)
        })
        row.addView(texts)
        row.addView(TextView(this).apply {
            text = "⋮"
            textSize = Ui.sp(this@FilesActivity, 20f)
            setTextColor(p.textDim)
            setPadding(Ui.cdp(this@FilesActivity, 10), 0,
                Ui.cdp(this@FilesActivity, 4), 0)
            isClickable = true
            setOnClickListener { entryMenu(entry) }
        })
        return row
    }

    // -------------------------------------------------------------- actions --

    private fun refresh() {
        if (!bridgeOn() || !VmFilesClient.hasKey(this)) {
            render()
            return
        }
        online = null
        render()
        runAsync({
            val fresh = VmFilesClient.presenceFresh(this)
            online = fresh
            if (fresh) {
                val r = VmFilesClient.request(this, "list", path)
                val arr = r.optJSONArray("entries")
                val list = mutableListOf<Entry>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        list.add(Entry(
                            o.optString("name"), o.optBoolean("dir"),
                            o.optLong("size"), o.optLong("mtime"),
                            o.optBoolean("secret")))
                    }
                }
                entries = list.sortedWith(
                    compareByDescending<Entry> { it.dir }
                        .thenBy { it.name.lowercase() })
                statusLine = if (r.optBoolean("truncated"))
                    "Showing the first 1000 entries." else ""
            }
        })
    }

    private fun openEntry(entry: Entry) {
        if (entry.dir) {
            path = childPath(entry.name)
            entries = emptyList()
            refresh()
        } else {
            viewEntry(entry)
        }
    }

    private fun entryMenu(entry: Entry) {
        val items = mutableListOf("View", "Download")
        if (!entry.secret) {
            items += listOf("Rename", "Copy", "Move", "Edit", "Delete")
        }
        val dlg = android.app.AlertDialog.Builder(this)
            .setTitle(entry.name + if (entry.secret) "  🔒" else "")
            .setItems(items.toTypedArray()) { _, which ->
                when (items[which]) {
                    "View" -> viewEntry(entry)
                    "Download" -> pickDownload(entry)
                    "Rename" -> renameEntry(entry)
                    "Copy" -> copyMoveEntry(entry, copy = true)
                    "Move" -> copyMoveEntry(entry, copy = false)
                    "Edit" -> editEntry(entry)
                    "Delete" -> deleteEntry(entry)
                }
            }
            .create()
        dlg.show()
    }

    private fun viewEntry(entry: Entry) {
        if (entry.dir) { openEntry(entry); return }
        val full = childPath(entry.name)
        if (isImage(entry.name)) {
            if (entry.size > IMAGE_CAP) {
                Ui.dialog(this, entry.name,
                    "This image is ${fmtSize(entry.size)} — too large to " +
                    "preview here. Download it instead.", "OK", {})
                return
            }
            var bytes: ByteArray? = null
            runAsync({
                val out = ByteArrayOutputStream()
                VmFilesClient.downloadToStream(this, full, out)
                bytes = out.toByteArray()
            }) {
                val bmp = bytes?.let {
                    BitmapFactory.decodeByteArray(it, 0, it.size)
                }
                if (bmp == null) {
                    showError("Could not decode that image.")
                } else {
                    val iv = ImageView(this).apply {
                        setImageBitmap(bmp)
                        adjustViewBounds = true
                    }
                    android.app.AlertDialog.Builder(this)
                        .setTitle(entry.name)
                        .setView(iv)
                        .setPositiveButton("OK", null)
                        .show()
                }
            }
            return
        }
        var text: String? = null
        var truncated = false
        runAsync({
            val r = VmFilesClient.request(this, "read", full, JSONObject()
                .put("offset", 0).put("len", TEXT_CAP))
            val data = android.util.Base64.decode(
                r.optString("data_b64"), android.util.Base64.DEFAULT)
            if (data.contains(0)) {
                throw VmFilesClient.VmFilesException(
                    "This looks like a binary file — download it instead.")
            }
            text = String(data, Charsets.UTF_8)
            truncated = !r.optBoolean("eof")
        }) {
            Ui.dialog(this, entry.name,
                (text ?: "") + if (truncated)
                    "\n\n… (first 256 KB shown)" else "", "OK", {})
        }
    }

    private fun editEntry(entry: Entry) {
        if (entry.dir) {
            showError("Folders cannot be edited.")
            return
        }
        if (entry.size > TEXT_CAP) {
            Ui.dialog(this, entry.name,
                "This file is larger than 256 KB, so it cannot be edited " +
                "here. Download it, edit it, then upload it back.",
                "OK", {})
            return
        }
        val full = childPath(entry.name)
        var text: String? = null
        var sha = ""
        runAsync({
            val r = VmFilesClient.request(this, "read", full, JSONObject()
                .put("offset", 0).put("len", TEXT_CAP))
            val data = android.util.Base64.decode(
                r.optString("data_b64"), android.util.Base64.DEFAULT)
            if (data.contains(0)) {
                throw VmFilesClient.VmFilesException(
                    "This looks like a binary file — it cannot be edited here.")
            }
            text = String(data, Charsets.UTF_8)
            sha = r.optString("sha256")
        }) {
            val input = EditText(this).apply {
                setText(text ?: "")
                inputType = InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_FLAG_MULTI_LINE
                typeface = Typeface.MONOSPACE
                minLines = 12
                gravity = Gravity.TOP
            }
            Ui.dialog(this, "Edit ${entry.name}",
                "The old copy is backed up to quarantine before saving.",
                "Save", {
                    val content = input.text.toString()
                    runAsync({
                        VmFilesClient.request(this, "edit", full, JSONObject()
                            .put("content_b64", android.util.Base64
                                .encodeToString(
                                    content.toByteArray(Charsets.UTF_8),
                                    android.util.Base64.NO_WRAP))
                            .put("base_sha256", sha))
                        statusLine = "Saved ${entry.name}."
                    }) { refresh() }
                }, "Cancel", {}, input)
        }
    }

    private fun inputDialog(title: String, message: String, initial: String,
                            positive: String, onValue: (String) -> Unit) {
        val input = EditText(this).apply {
            setText(initial)
            setSelection(initial.length)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        Ui.dialog(this, title, message, positive, {
            val v = input.text.toString().trim()
            if (v.isEmpty()) showError("Name cannot be empty.")
            else onValue(v)
        }, "Cancel", {}, input)
    }

    private fun newFolder() {
        inputDialog("New folder", "Folder name in the current folder:",
            "", "Create") { name ->
            runAsync({
                VmFilesClient.request(this, "mkdir", childPath(name))
                statusLine = "Folder $name created."
            }) { refresh() }
        }
    }

    private fun renameEntry(entry: Entry) {
        inputDialog("Rename", "New name for ${entry.name}:",
            entry.name, "Rename") { name ->
            runAsync({
                VmFilesClient.request(this, "rename", childPath(entry.name),
                    JSONObject().put("to", childPath(name)))
                statusLine = "Renamed to $name."
            }) { refresh() }
        }
    }

    private fun copyMoveEntry(entry: Entry, copy: Boolean) {
        val verb = if (copy) "Copy" else "Move"
        inputDialog("$verb ${entry.name}",
            "Destination path in the VM (relative to VM home):",
            childPath(entry.name), verb) { dest ->
            copyMove(entry, dest, copy, overwrite = false)
        }
    }

    private fun copyMove(entry: Entry, dest: String, copy: Boolean,
                         overwrite: Boolean) {
        var exists = false
        runAsync({
            try {
                VmFilesClient.request(this, if (copy) "copy" else "move",
                    childPath(entry.name), JSONObject()
                        .put("to", dest).put("overwrite", overwrite))
                statusLine = "${if (copy) "Copied" else "Moved"} to $dest."
            } catch (e: VmFilesClient.VmFilesException) {
                if (e.message == "exists" && !overwrite) exists = true
                else throw e
            }
        }) {
            if (exists) {
                Ui.dialog(this, "Already exists",
                    "Something already exists at $dest. Replace it? " +
                    "The replaced copy is backed up to quarantine.",
                    "Replace", { copyMove(entry, dest, copy, true) },
                    "Cancel", {})
            } else {
                refresh()
            }
        }
    }

    private fun deleteEntry(entry: Entry) {
        Ui.dialog(this, "Delete ${entry.name}?",
            "It moves to the quarantine delete folder in the VM and can " +
            "be restored from there. It is not permanently deleted.",
            "Delete", {
                runAsync({
                    VmFilesClient.request(this, "delete",
                        childPath(entry.name))
                    statusLine = "${entry.name} moved to quarantine."
                }) { refresh() }
            }, "Cancel", {})
    }

    // --------------------------------------------------------- SAF transfer --

    private fun pickDownload(entry: Entry) {
        if (entry.dir) {
            showError("Folders cannot be downloaded as one file yet.")
            return
        }
        pendingDownload = entry
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_TITLE, entry.name)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_DOWNLOAD)
    }

    private fun pickUpload() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_UPLOAD)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int,
                                  data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_DOWNLOAD -> {
                val entry = pendingDownload ?: return
                pendingDownload = null
                runAsync({
                    val out = contentResolver.openOutputStream(uri)
                        ?: throw VmFilesClient.VmFilesException(
                            "Could not open the destination.")
                    out.use {
                        VmFilesClient.downloadToStream(
                            this, childPath(entry.name), it) { done, total ->
                            handler.post {
                                statusLine = "Downloading ${entry.name}: " +
                                    fmtSize(done) +
                                    if (total > 0) " / " + fmtSize(total) else ""
                                render()
                            }
                        }
                    }
                    statusLine = "Downloaded ${entry.name}."
                })
            }
            REQ_UPLOAD -> {
                var name = "upload.bin"
                contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (i >= 0 && c.moveToFirst()) {
                        c.getString(i)?.takeIf { it.isNotBlank() }
                            ?.let { name = it }
                    }
                }
                pendingUploadUri = uri
                pendingUploadName = name
                attemptUpload(overwrite = false)
            }
        }
    }

    private fun attemptUpload(overwrite: Boolean) {
        val uri = pendingUploadUri ?: return
        val name = pendingUploadName ?: return
        val dest = childPath(name)
        var exists = false
        runAsync({
            // Hash pass, then the client streams the file again.
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            val first = contentResolver.openInputStream(uri)
                ?: throw VmFilesClient.VmFilesException(
                    "Could not open the picked file.")
            first.use { input ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                    size += n
                }
            }
            val sha = digest.digest()
                .joinToString("") { "%02x".format(it) }
            try {
                VmFilesClient.uploadStream(this, dest, size, sha,
                    openStream = {
                        contentResolver.openInputStream(uri)
                            ?: throw VmFilesClient.VmFilesException(
                                "Could not reopen the picked file.")
                    },
                    overwrite = overwrite,
                    onProgress = { done, total ->
                        handler.post {
                            statusLine = "Uploading $name: " +
                                fmtSize(done) + " / " + fmtSize(total)
                            render()
                        }
                    })
                statusLine = "Uploaded $name."
            } catch (e: VmFilesClient.VmFilesException) {
                if (e.message == "exists" && !overwrite) exists = true
                else throw e
            }
        }) {
            if (exists) {
                Ui.dialog(this, "Already exists",
                    "Something already exists at $dest. Replace it? " +
                    "The replaced copy is backed up to quarantine.",
                    "Replace", { attemptUpload(overwrite = true) },
                    "Cancel", {})
            } else {
                pendingUploadUri = null
                pendingUploadName = null
                refresh()
            }
        }
    }
}
