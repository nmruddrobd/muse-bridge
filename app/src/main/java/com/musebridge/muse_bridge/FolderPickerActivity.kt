package com.musebridge.muse_bridge

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch

/** Copy/Move destination picker for Muse manager: Muse VM tab and
 *  Phone tab (SAF tree, permission remembered). Opens at the folder
 *  the owner is currently in. Also used with no VM source to pick
 *  phone files first, then a destination (phone→VM / phone→phone). */
class FolderPickerActivity : Activity() {

    private data class Source(
        val kind: String,           // "vm" or "phone"
        val name: String,
        val vmPath: String = "",
        val phoneUri: Uri? = null,
        val size: Long = 0,
        val dir: Boolean = false,
        val secret: Boolean = false
    )

    private data class PhoneDoc(
        val id: String, val name: String, val dir: Boolean,
        val size: Long, val mtime: Long, val mime: String
    )

    private data class VmEntry(
        val name: String, val dir: Boolean, val size: Long,
        val mtime: Long, val secret: Boolean
    )

    private lateinit var root: LinearLayout
    private val handler = Handler(Looper.getMainLooper())
    private var move = false
    private var sources: List<Source> = emptyList()
    // Aggregate lane for the whole batch (500 KB Drive rule):
    // total > 500 KB or any unknown/dir size -> Drive for all.
    private var batchForceDrive = false
    private var pickingSource = false          // phone source selection phase
    private var tab = "vm"                     // destination tab
    private var vmPath = ""
    private var vmEntries: List<VmEntry> = emptyList()
    private val vmCache = mutableMapOf<String, List<VmEntry>>()
    private var vmError: String? = null
    private var busy = false

    private var treeUri: Uri? = null
    private var phoneStack: MutableList<Pair<String, String>> = mutableListOf()
    private var phoneDocs: List<PhoneDoc> = emptyList()
    private var phoneError: String? = null
    private val phoneSelected = mutableSetOf<String>()   // document ids
    private val phoneSelectedDocs = mutableMapOf<String, PhoneDoc>()

    @Volatile private var cancelled = false

    companion object {
        private const val REQ_TREE = 81
        private const val DIR_MIME = "vnd.android.document/directory"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        move = intent.getBooleanExtra("move", false)
        vmPath = intent.getStringExtra("startPath") ?: ""
        val names = intent.getStringArrayExtra("names") ?: emptyArray()
        val paths = intent.getStringArrayExtra("paths") ?: emptyArray()
        val sizes = intent.getLongArrayExtra("sizes") ?: LongArray(0)
        val dirs = intent.getBooleanArrayExtra("dirs") ?: BooleanArray(0)
        val secrets = intent.getBooleanArrayExtra("secrets") ?: BooleanArray(0)
        sources = paths.indices.map { i ->
            Source("vm", names.getOrElse(i) { paths[i].substringAfterLast('/') },
                vmPath = paths[i],
                size = sizes.getOrElse(i) { 0L },
                dir = dirs.getOrElse(i) { false },
                secret = secrets.getOrElse(i) { false })
        }.filter { !it.secret }
        pickingSource = sources.isEmpty()
        if (pickingSource) tab = "phone"
        treeUri = Store.get(this, Store.K_PHONE_TREE_URI)
            ?.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
        root = Ui.screen(this, "MUSE BRIDGE",
            if (pickingSource) "Pick from phone"
            else if (move) "Move to…" else "Copy to…",
            onBack = { handleBack() })
        registerBackCallback()
        render()
        if (tab == "vm") loadVm(vmPath) else loadPhone()
    }

    /** Back = one folder up in the active tab, then exit.
     *  Predictive back (targetSdk 36) bypasses onBackPressed,
     *  so register the callback on Android 13+; the header back routes here. */
    private fun handleBack() {
        when {
            tab == "vm" && vmPath.isNotEmpty() -> {
                vmPath = vmPath.substringBeforeLast('/', "")
                loadVm(vmPath)
            }
            tab == "phone" && phoneStack.size > 1 -> {
                phoneStack.removeAt(phoneStack.lastIndex)
                loadPhone()
            }
            else -> finish()
        }
    }

    private fun registerBackCallback() {
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
            ) { handleBack() }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = handleBack()

    // ------------------------------------------------------------- render --

    private fun verb(): String = if (move) "Move" else "Copy"

    private fun render() {
        root.removeAllViews()
        val p = Ui.palette(this)
        if (!pickingSource) {
            val head = Ui.card(root)
            val what = if (sources.size == 1) sources[0].name
                else "${sources.size} items"
            Ui.text(head, "${verb()} $what", 15f, p.text, bold = true)
            Ui.text(head, if (move)
                "Move keeps nothing behind: VM sources go to quarantine, " +
                "phone sources are deleted only after the copy verifies."
                else "Pick the destination folder.", 13f)
            // Tabs
            val tabs = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            head.addView(tabs)
            tabs.addView(tabButton("Muse VM", R.drawable.ic_vm_cloud, tab == "vm") {
                tab = "vm"; render(); loadVm(vmPath)
            })
            tabs.addView(tabButton("Phone", R.drawable.ic_vm_phone, tab == "phone") {
                tab = "phone"; render(); loadPhone()
            })
        } else {
            val head = Ui.card(root)
            Ui.text(head, "Pick phone files or folders, then choose " +
                "where they go — Muse VM or another phone folder.",
                13.5f, p.text, bold = true)
            if (phoneSelected.isNotEmpty()) {
                Ui.text(head, "${phoneSelected.size} selected", 13f, p.accent)
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                head.addView(row)
                row.addView(smallButton("Copy selected", R.drawable.ic_vm_copy) {
                    beginPhoneSource(move = false)
                })
                row.addView(smallButton("Move selected", R.drawable.ic_vm_move) {
                    beginPhoneSource(move = true)
                })
            }
        }
        if (tab == "vm") renderVm() else renderPhone()
    }

    private fun tabButton(label: String, iconRes: Int, active: Boolean,
                          onClick: () -> Unit): Button {
        val p = Ui.palette(this)
        return Button(this).apply {
            text = label; isAllCaps = false
            setCompoundDrawablesWithIntrinsicBounds(iconRes, 0, 0, 0)
            compoundDrawablePadding = Ui.cdp(this@FolderPickerActivity, 6)
            compoundDrawableTintList = android.content.res.ColorStateList
                .valueOf(if (active) p.onAccent else p.accent)
            textSize = Ui.sp(this@FolderPickerActivity, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(if (active) p.onAccent else p.accent)
            background = if (active) Ui.rounded(this@FolderPickerActivity,
                p.accent, 12, p.accent)
            else Ui.rounded(this@FolderPickerActivity,
                Color.TRANSPARENT, 12, p.accent)
            minHeight = Ui.cdp(this@FolderPickerActivity, 44)
            minimumHeight = Ui.cdp(this@FolderPickerActivity, 44)
            layoutParams = LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { setMargins(Ui.dp(this@FolderPickerActivity, 3),
                    Ui.dp(this@FolderPickerActivity, 8),
                    Ui.dp(this@FolderPickerActivity, 3), 0) }
            setOnClickListener { onClick() }
        }
    }

    private fun smallButton(label: String, iconRes: Int? = null,
                            onClick: () -> Unit): Button {
        val p = Ui.palette(this)
        return Button(this).apply {
            text = label; isAllCaps = false
            if (iconRes != null) {
                setCompoundDrawablesWithIntrinsicBounds(iconRes, 0, 0, 0)
                compoundDrawablePadding =
                    Ui.cdp(this@FolderPickerActivity, 5)
                compoundDrawableTintList =
                    android.content.res.ColorStateList.valueOf(p.accent)
            }
            textSize = Ui.sp(this@FolderPickerActivity, 13.5f)
            setTextColor(p.accent)
            background = Ui.rounded(this@FolderPickerActivity,
                Color.TRANSPARENT, 12, p.accent)
            minHeight = Ui.cdp(this@FolderPickerActivity, 42)
            minimumHeight = Ui.cdp(this@FolderPickerActivity, 42)
            layoutParams = LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { setMargins(Ui.dp(this@FolderPickerActivity, 3),
                    Ui.dp(this@FolderPickerActivity, 6),
                    Ui.dp(this@FolderPickerActivity, 3), 0) }
            setOnClickListener { onClick() }
        }
    }

    private fun actionRow(parent: LinearLayout, vararg buttons: Button) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        buttons.forEach { row.addView(it) }
        parent.addView(row)
    }

    /** Clickable breadcrumb: VM home, then each segment (or phone stack).
     *  Each segment jumps straight there; current is accent/bold. */
    private fun breadcrumb(card: LinearLayout,
                           segments: List<Pair<String, () -> Unit>>) {
        val p = Ui.palette(this)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        segments.forEachIndexed { i, (label, jump) ->
            if (i > 0) row.addView(FilesUi.iconView(this,
                R.drawable.ic_vm_chevron_right, 14, p.textDim))
            val current = i == segments.lastIndex
            row.addView(TextView(this).apply {
                text = label
                textSize = Ui.sp(this@FolderPickerActivity, 13.5f)
                maxLines = 1
                setTextColor(if (current) p.accent else p.textDim)
                if (current) typeface =
                    Typeface.create("sans-serif-medium", Typeface.BOLD)
                setPadding(Ui.cdp(this@FolderPickerActivity, 3),
                    Ui.cdp(this@FolderPickerActivity, 4),
                    Ui.cdp(this@FolderPickerActivity, 3),
                    Ui.cdp(this@FolderPickerActivity, 4))
                isClickable = true
                setOnClickListener { if (!current) jump() }
            })
        }
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        }
        card.addView(scroll)
        scroll.post { scroll.fullScroll(android.view.View.FOCUS_RIGHT) }
    }

    private fun renderVm() {
        val p = Ui.palette(this)
        val card = Ui.card(root)
        val segs = mutableListOf<Pair<String, () -> Unit>>(
            "VM home" to { vmPath = ""; loadVm(vmPath) })
        var acc = ""
        for (seg in vmPath.split('/').filter { it.isNotEmpty() }) {
            acc = if (acc.isEmpty()) seg else "$acc/$seg"
            val target = acc
            segs.add(seg to { vmPath = target; loadVm(vmPath) })
        }
        breadcrumb(card, segs)
        actionRow(card,
            smallButton("Up", R.drawable.ic_vm_up) {
                if (vmPath.isNotEmpty()) {
                    vmPath = vmPath.substringBeforeLast('/', "")
                    loadVm(vmPath)
                }
            },
            smallButton("Folder", R.drawable.ic_vm_folder_plus) { newVmFolder() },
            smallButton("Refresh", R.drawable.ic_vm_refresh) { vmCache.clear(); loadVm(vmPath) })
        when {
            vmError != null -> {
                Ui.text(card, vmError ?: "", 14f, p.error)
                Ui.ghostButton(card, "Retry") { loadVm(vmPath) }
            }
            busy -> Ui.text(card, "Loading…", 13.5f, p.accent)
            else -> {
                val folders = vmEntries.filter { it.dir }
                if (folders.isEmpty()) Ui.text(card, "No subfolders here.")
                for (e in folders) card.addView(folderRow(
                    FilesUi.iconFor(e.name, true, e.secret), e.name,
                    if (e.secret) "secret folder" else "folder") {
                    vmPath = if (vmPath.isEmpty()) e.name else "$vmPath/${e.name}"
                    loadVm(vmPath)
                })
            }
        }
        if (!pickingSource) {
            val sameFolder = sources.all {
                it.kind == "vm" &&
                    it.vmPath.substringBeforeLast('/', "") == vmPath
            }
            val btn = Ui.primaryButton(root, "${verb()} here") {
                startTransfer()
            }
            if (move && sameFolder) {
                btn.isEnabled = false
                btn.alpha = 0.5f
                Ui.text(root, "Already in this folder.", 12.5f)
            }
        }
    }

    private fun renderPhone() {
        val p = Ui.palette(this)
        val card = Ui.card(root)
        if (treeUri == null) {
            Ui.label(card, "Phone folder")
            Ui.text(card, "Android will ask which phone folder Muse " +
                "manager may use. The permission is remembered, so this " +
                "is asked once.")
            Ui.primaryButton(card, "Choose phone folder") { pickTree() }
            return
        }
        val phoneSegs = phoneStack.mapIndexed { i, pair ->
            val label = pair.second
            label to {
                while (phoneStack.size > i + 1) {
                    phoneStack.removeAt(phoneStack.lastIndex)
                }
                loadPhone()
            }
        }
        breadcrumb(card, phoneSegs.ifEmpty {
            listOf("Phone" to {})
        })
        actionRow(card,
            smallButton("Up", R.drawable.ic_vm_up) {
                if (phoneStack.size > 1) {
                    phoneStack.removeAt(phoneStack.lastIndex)
                    loadPhone()
                }
            },
            smallButton("Folder", R.drawable.ic_vm_folder_plus) { newPhoneFolder() },
            smallButton("Change folder") { pickTree() })
        when {
            phoneError != null -> {
                Ui.text(card, phoneError ?: "", 14f, p.error)
                Ui.ghostButton(card, "Retry") { loadPhone() }
                Ui.ghostButton(card, "Choose another folder") { pickTree() }
            }
            busy -> Ui.text(card, "Loading…", 13.5f, p.accent)
            else -> {
                val shown = if (pickingSource) phoneDocs
                    else phoneDocs.filter { it.dir }
                if (shown.isEmpty()) Ui.text(card,
                    if (pickingSource) "This folder is empty."
                    else "No subfolders here.")
                for (doc in shown) card.addView(phoneRow(doc))
            }
        }
        if (!pickingSource) {
            Ui.primaryButton(root, "${verb()} here") { startTransfer() }
        }
    }

    private fun folderRow(icon: Int, name: String, meta: String,
                          onClick: () -> Unit): LinearLayout {
        val p = Ui.palette(this)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, Ui.cdp(this@FolderPickerActivity, 4), 0,
                Ui.cdp(this@FolderPickerActivity, 4))
            isClickable = true
            setOnClickListener { onClick() }
        }
        row.addView(FilesUi.iconView(this, icon, 24).apply {
            layoutParams = LinearLayout.LayoutParams(
                Ui.cdp(this@FolderPickerActivity, 24),
                Ui.cdp(this@FolderPickerActivity, 24)).apply {
                setMargins(0, 0, Ui.cdp(this@FolderPickerActivity, 10), 0)
            }
        })
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(this).apply {
            text = name
            textSize = Ui.sp(this@FolderPickerActivity, 15f)
            setTextColor(p.text)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        texts.addView(TextView(this).apply {
            text = meta
            textSize = Ui.sp(this@FolderPickerActivity, 12.5f)
            setTextColor(p.textDim)
        })
        row.addView(texts)
        row.addView(FilesUi.iconView(this,
            R.drawable.ic_vm_chevron_right, 20))
        return row
    }

    private fun phoneRow(doc: PhoneDoc): LinearLayout {
        val p = Ui.palette(this)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, Ui.cdp(this@FolderPickerActivity, 4), 0,
                Ui.cdp(this@FolderPickerActivity, 4))
            isClickable = true
            setOnClickListener {
                if (doc.dir) {
                    phoneStack.add(doc.id to doc.name)
                    loadPhone()
                } else if (pickingSource) {
                    togglePhoneSelect(doc)
                }
            }
        }
        if (pickingSource) {
            row.addView(CheckBox(this).apply {
                isChecked = doc.id in phoneSelected
                setOnClickListener { togglePhoneSelect(doc) }
            })
        }
        row.addView(FilesUi.iconView(this,
            FilesUi.iconFor(doc.name, doc.dir, false), 24).apply {
            layoutParams = LinearLayout.LayoutParams(
                Ui.cdp(this@FolderPickerActivity, 24),
                Ui.cdp(this@FolderPickerActivity, 24)).apply {
                setMargins(0, 0, Ui.cdp(this@FolderPickerActivity, 10), 0)
            }
        })
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(this).apply {
            text = doc.name
            textSize = Ui.sp(this@FolderPickerActivity, 15f)
            setTextColor(p.text)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        texts.addView(TextView(this).apply {
            text = if (doc.dir) "folder"
                else FilesUi.fmtSize(doc.size) +
                    if (doc.mtime > 0) " · " +
                        FilesUi.fmtDate(doc.mtime / 1000) else ""
            textSize = Ui.sp(this@FolderPickerActivity, 12.5f)
            setTextColor(p.textDim)
        })
        row.addView(texts)
        if (doc.dir) row.addView(FilesUi.iconView(this,
            R.drawable.ic_vm_chevron_right, 20))
        return row
    }

    private fun togglePhoneSelect(doc: PhoneDoc) {
        if (doc.id in phoneSelected) {
            phoneSelected.remove(doc.id)
            phoneSelectedDocs.remove(doc.id)
        } else {
            phoneSelected.add(doc.id)
            phoneSelectedDocs[doc.id] = doc
        }
        render()
    }

    private fun beginPhoneSource(move: Boolean) {
        val tree = treeUri ?: return
        this.move = move
        sources = phoneSelectedDocs.values.map { doc ->
            Source("phone", doc.name,
                phoneUri = DocumentsContract
                    .buildDocumentUriUsingTree(tree, doc.id),
                size = doc.size, dir = doc.dir)
        }
        pickingSource = false
        tab = "vm"
        render()
        loadVm(vmPath)
    }

    // -------------------------------------------------------------- loading --

    private fun parseEntries(arr: org.json.JSONArray?): List<VmEntry> {
        val list = mutableListOf<VmEntry>()
        if (arr != null) for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            list.add(VmEntry(o.optString("name"), o.optBoolean("dir"),
                o.optLong("size"), o.optLong("mtime"),
                o.optBoolean("secret")))
        }
        return list.sortedWith(compareByDescending<VmEntry> { it.dir }
            .thenBy { it.name.lowercase() })
    }

    private fun loadVm(path: String) {
        vmCache[path]?.let {
            vmEntries = it
            vmError = null
            render()
        }
        busy = vmCache[path] == null
        if (busy) render()
        Thread {
            var error: String? = null
            try {
                // Follow next_offset across pages (a budget-trimmed
                // page is short): destinations must not silently
                // vanish past page one. Capped at 5000 entries; dirs
                // sort first, so destinations land well before that.
                val r = VmFilesClient.listAll(this, path,
                    JSONObject().put("offset", 0).put("limit", 500)
                        .put("sort", "name").put("depth", 2),
                    timeoutMs = 45_000, maxEntries = 5000)
                val entries = parseEntries(r.optJSONArray("entries"))
                vmCache[path] = entries
                val children = r.optJSONObject("children")
                if (children != null) {
                    val keys = children.keys()
                    while (keys.hasNext()) {
                        val name = keys.next()
                        val childPath =
                            if (path.isEmpty()) name else "$path/$name"
                        vmCache[childPath] =
                            parseEntries(children.optJSONArray(name))
                    }
                }
                if (vmPath == path) vmEntries = entries
            } catch (e: Exception) {
                error = e.message ?: "watcher_error"
            }
            handler.post {
                busy = false
                if (vmPath == path) {
                    vmError = if (vmCache[path] == null) error else null
                    vmCache[path]?.let { vmEntries = it }
                }
                render()
            }
        }.start()
    }

    private fun pickTree() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_TREE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int,
                                  data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_TREE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            contentResolver.takePersistableUriPermission(uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (_: Exception) { }
        treeUri = uri
        Store.put(this, Store.K_PHONE_TREE_URI, uri.toString())
        phoneStack = mutableListOf(
            DocumentsContract.getTreeDocumentId(uri) to "Phone")
        Store.put(this, Store.K_PHONE_TREE_DOC, phoneStack[0].first)
        phoneError = null
        render()
        loadPhone()
    }

    private fun ensurePhoneStack() {
        val tree = treeUri ?: return
        if (phoneStack.isEmpty()) {
            val rootId = DocumentsContract.getTreeDocumentId(tree)
            phoneStack = mutableListOf(rootId to "Phone")
        }
    }

    private fun queryChildren(tree: Uri, docId: String): List<PhoneDoc> {
        val childrenUri = DocumentsContract
            .buildChildDocumentsUriUsingTree(tree, docId)
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        val docs = mutableListOf<PhoneDoc>()
        contentResolver.query(childrenUri, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val mime = c.getString(2) ?: ""
                docs.add(PhoneDoc(
                    id = c.getString(0) ?: continue,
                    name = c.getString(1) ?: "(unnamed)",
                    dir = mime == DIR_MIME,
                    size = if (c.isNull(3)) 0 else c.getLong(3),
                    mtime = if (c.isNull(4)) 0 else c.getLong(4),
                    mime = mime))
            }
        }
        return docs.sortedWith(compareByDescending<PhoneDoc> { it.dir }
            .thenBy { it.name.lowercase() })
    }

    private fun loadPhone() {
        val tree = treeUri ?: run { render(); return }
        ensurePhoneStack()
        busy = true
        render()
        Thread {
            var error: String? = null
            var docs: List<PhoneDoc> = emptyList()
            try {
                docs = queryChildren(tree, phoneStack.last().first)
            } catch (e: Exception) {
                error = "Could not read that phone folder. " +
                    "Pick it again to renew permission."
            }
            handler.post {
                busy = false
                phoneDocs = docs
                phoneError = error
                if (error == null) Store.put(this,
                    Store.K_PHONE_TREE_DOC, phoneStack.last().first)
                render()
            }
        }.start()
    }

    private fun newVmFolder() {
        inputDialog("New folder", "Folder name in the current VM folder:") {
            name ->
            Thread {
                var error: String? = null
                try {
                    val dest = if (vmPath.isEmpty()) name else "$vmPath/$name"
                    VmFilesClient.request(this, "mkdir", dest)
                    vmCache.clear()
                } catch (e: Exception) {
                    error = e.message
                }
                handler.post {
                    if (error != null) showError(error!!) else loadVm(vmPath)
                }
            }.start()
        }
    }

    private fun newPhoneFolder() {
        val tree = treeUri ?: return
        inputDialog("New folder", "Folder name in the current phone folder:") {
            name ->
            Thread {
                var error: String? = null
                try {
                    val parent = DocumentsContract
                        .buildDocumentUriUsingTree(tree, phoneStack.last().first)
                    DocumentsContract.createDocument(
                        contentResolver, parent, DIR_MIME, name)
                        ?: throw Exception("Could not create the folder.")
                } catch (e: Exception) {
                    error = e.message
                }
                handler.post {
                    if (error != null) showError(error!!) else loadPhone()
                }
            }.start()
        }
    }

    private fun inputDialog(title: String, message: String,
                            onValue: (String) -> Unit) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
        }
        Ui.dialog(this, title, message, "Create", {
            val v = input.text.toString().trim()
            if (v.isEmpty() || v.contains('/')) {
                showError("Give a folder name without slashes.")
            } else onValue(v)
        }, "Cancel", {}, input)
    }

    private fun showError(message: String) {
        Ui.dialog(this, "Muse manager", message, "OK", {})
    }

    // ------------------------------------------------------------- transfer --

    private class Cancelled : Exception("cancelled")

    private fun startTransfer() {
        if (sources.isEmpty()) return
        val doIt = { runTransfer() }
        if (move && sources.any { it.kind == "phone" }) {
            Ui.dialog(this, "Move from phone?",
                "After each copy verifies, the phone original is " +
                "deleted. This cannot be undone from the app.",
                "Move", { doIt() }, "Cancel", {})
        } else doIt()
    }

    private fun runTransfer() {
        cancelled = false
        batchForceDrive = VmFilesClient.aggregateForceDrive(
            sources.map { if (it.dir) -1L else it.size })
        val destTab = tab
        val destVmPath = vmPath
        val destPhoneDoc = phoneStack.lastOrNull()?.first
        val tree = treeUri
        val label = TextView(this).apply {
            text = "Preparing…"
            textSize = Ui.sp(this@FolderPickerActivity, 14f)
            setTextColor(Ui.palette(this@FolderPickerActivity).textDim)
        }
        val bar = ProgressBar(this, null,
            android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(0, Ui.dp(this@FolderPickerActivity, 12), 0, 0) }
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label)
            addView(bar)
        }
        val dlg = FilesUi.contentDialog(this,
            "${verb()} ${sources.size} item(s)", box,
            positive = "Cancel", onPositive = { cancelled = true },
            cancelable = false)
        fun progress(name: String, done: Long, total: Long) {
            if (cancelled) throw Cancelled()
            handler.post {
                label.text = name + if (total > 0)
                    " — ${FilesUi.fmtSize(done)} / ${FilesUi.fmtSize(total)}"
                    else ""
                bar.progress = if (total > 0)
                    (done * 100 / total).toInt() else 0
            }
        }
        Thread {
            var error: String? = null
            var doneCount = 0
            try {
                for (src in sources) {
                    if (cancelled) throw Cancelled()
                    progress(src.name, 0, src.size)
                    if (destTab == "vm") {
                        transferToVm(src, destVmPath, ::progress)
                    } else {
                        val t = tree ?: throw Exception("No phone folder.")
                        val d = destPhoneDoc
                            ?: throw Exception("No phone folder.")
                        transferToPhone(src, t, d, ::progress)
                    }
                    doneCount++
                }
            } catch (e: Cancelled) {
                error = "Cancelled. Anything already copied stays copied."
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            }
            handler.post {
                dlg.dismiss()
                vmCache.clear()
                if (error != null) {
                    showError(error!!)
                    render()
                    if (tab == "vm") loadVm(vmPath) else loadPhone()
                } else {
                    Toast.makeText(this,
                        "${verb()} done: $doneCount item(s).",
                        Toast.LENGTH_LONG).show()
                    setResult(RESULT_OK)
                    finish()
                }
            }
        }.start()
    }

    /** Ask Replace / Keep both / Skip on the UI thread; blocks worker. */
    private fun askExists(name: String): String {
        val latch = CountDownLatch(1)
        var choice = "skip"
        var answered = false
        handler.post {
            FilesUi.bottomSheet(this, "Already exists",
                "“$name” already exists at the destination.",
                listOf(
                    FilesUi.MenuItem(R.drawable.ic_vm_refresh, "Replace") {
                        choice = "replace"; answered = true; latch.countDown()
                    },
                    FilesUi.MenuItem(R.drawable.ic_vm_keep_both, "Keep both") {
                        choice = "keep"; answered = true; latch.countDown()
                    },
                    FilesUi.MenuItem(R.drawable.ic_vm_skip, "Skip") {
                        choice = "skip"; answered = true; latch.countDown()
                    }),
                onDismiss = { if (!answered) latch.countDown() })
        }
        latch.await()
        return choice
    }

    private fun uniqueName(name: String, exists: (String) -> Boolean): String {
        if (!exists(name)) return name
        val base = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.'))
            "." + name.substringAfterLast('.') else ""
        var i = 1
        while (exists("$base ($i)$ext")) i++
        return "$base ($i)$ext"
    }

    private fun vmExists(path: String): Boolean = try {
        VmFilesClient.request(this, "stat", path)
        true
    } catch (_: Exception) {
        false
    }

    private fun joinVm(dir: String, name: String): String =
        if (dir.isEmpty()) name else "$dir/$name"

    private fun transferToVm(src: Source, destDir: String,
                             progress: (String, Long, Long) -> Unit) {
        var name = src.name
        var dest = joinVm(destDir, name)
        var overwrite = false
        if (vmExists(dest)) {
            when (askExists(name)) {
                "skip" -> return
                "replace" -> overwrite = true
                "keep" -> {
                    name = uniqueName(name) { vmExists(joinVm(destDir, it)) }
                    dest = joinVm(destDir, name)
                }
            }
        }
        if (src.kind == "vm") {
            VmFilesClient.request(this, if (move) "move" else "copy",
                src.vmPath, JSONObject().put("to", dest)
                    .put("overwrite", overwrite))
            progress(name, src.size, src.size)
            return
        }
        // phone → VM
        val uri = src.phoneUri ?: throw Exception("Missing phone file.")
        if (src.dir) {
            try {
                VmFilesClient.request(this, "mkdir", dest)
            } catch (_: Exception) { /* may already exist on replace */ }
            val tree = treeUri ?: throw Exception("No phone folder.")
            val docId = DocumentsContract.getDocumentId(uri)
            for (child in queryChildren(tree, docId)) {
                if (cancelled) throw Cancelled()
                transferToVm(Source("phone", child.name,
                    phoneUri = DocumentsContract
                        .buildDocumentUriUsingTree(tree, child.id),
                    size = child.size, dir = child.dir), dest, progress)
            }
        } else {
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            val first = contentResolver.openInputStream(uri)
                ?: throw Exception("Could not open ${src.name}.")
            first.use { input ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                    size += n
                }
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            var lane = ""
            VmFilesClient.uploadStream(this, dest, size, sha,
                forceDrive = batchForceDrive,
                openStream = {
                    contentResolver.openInputStream(uri)
                        ?: throw Exception("Could not reopen ${src.name}.")
                },
                overwrite = overwrite,
                onStatus = { lane = " ($it)" },
                onProgress = { done, total ->
                    progress(name + lane, done, total)
                })
        }
        if (move) {
            // Copy verified by watcher hash on upload; folders reach here
            // only after every child succeeded.
            DocumentsContract.deleteDocument(contentResolver, uri)
        }
    }

    private fun phoneChild(tree: Uri, parentId: String,
                           name: String): PhoneDoc? =
        queryChildren(tree, parentId).firstOrNull { it.name == name }

    private fun createPhoneDoc(tree: Uri, parentId: String, name: String,
                               dir: Boolean): Uri {
        val parent = DocumentsContract
            .buildDocumentUriUsingTree(tree, parentId)
        val mime = if (dir) DIR_MIME else "application/octet-stream"
        return DocumentsContract.createDocument(
            contentResolver, parent, mime, name)
            ?: throw Exception("Could not create $name on the phone.")
    }

    private fun transferToPhone(src: Source, tree: Uri, destDocId: String,
                                progress: (String, Long, Long) -> Unit) {
        var name = src.name
        var existing = phoneChild(tree, destDocId, name)
        var replace = false
        if (existing != null) {
            when (askExists(name)) {
                "skip" -> return
                "replace" -> replace = true
                "keep" -> {
                    name = uniqueName(name) {
                        phoneChild(tree, destDocId, it) != null
                    }
                    existing = null
                }
            }
        }
        if (src.dir) {
            val dirUri = if (replace && existing != null && existing.dir) {
                DocumentsContract.buildDocumentUriUsingTree(tree, existing.id)
            } else {
                if (replace && existing != null) {
                    DocumentsContract.deleteDocument(contentResolver,
                        DocumentsContract.buildDocumentUriUsingTree(
                            tree, existing.id))
                }
                createPhoneDoc(tree, destDocId, name, dir = true)
            }
            val newDocId = DocumentsContract.getDocumentId(dirUri)
            if (src.kind == "vm") {
                // Whole folder, every page: one capped/trimmed page
                // would silently drop children, then move deletes
                // the source folder with them still inside.
                val r = VmFilesClient.listAll(this, src.vmPath,
                    JSONObject().put("limit", 500), timeoutMs = 45_000)
                val arr = r.optJSONArray("entries")
                if (arr != null) for (i in 0 until arr.length()) {
                    if (cancelled) throw Cancelled()
                    val o = arr.optJSONObject(i) ?: continue
                    val childName = o.optString("name")
                    transferToPhone(Source("vm", childName,
                        vmPath = joinVm(src.vmPath, childName),
                        size = o.optLong("size"),
                        dir = o.optBoolean("dir"),
                        secret = o.optBoolean("secret")),
                        tree, newDocId, progress)
                }
                if (move) VmFilesClient.request(this, "delete", src.vmPath)
            } else {
                val uri = src.phoneUri ?: throw Exception("Missing phone folder.")
                val docId = DocumentsContract.getDocumentId(uri)
                for (child in queryChildren(tree, docId)) {
                    if (cancelled) throw Cancelled()
                    transferToPhone(Source("phone", child.name,
                        phoneUri = DocumentsContract
                            .buildDocumentUriUsingTree(tree, child.id),
                        size = child.size, dir = child.dir),
                        tree, newDocId, progress)
                }
                if (move) DocumentsContract
                    .deleteDocument(contentResolver, uri)
            }
            return
        }
        // single file → phone
        val destUri = if (replace && existing != null && !existing.dir) {
            DocumentsContract.buildDocumentUriUsingTree(tree, existing.id)
        } else {
            if (replace && existing != null) {
                DocumentsContract.deleteDocument(contentResolver,
                    DocumentsContract.buildDocumentUriUsingTree(
                        tree, existing.id))
            }
            createPhoneDoc(tree, destDocId, name, dir = false)
        }
        var written = 0L
        val out = contentResolver.openOutputStream(destUri, "wt")
            ?: throw Exception("Could not open $name on the phone.")
        out.use { stream ->
            if (src.kind == "vm") {
                var lane = ""
                written = VmFilesClient.downloadToStream(
                    this, src.vmPath, stream,
                    forceDrive = batchForceDrive,
                    onStatus = { lane = " ($it)" }) { done, total ->
                    progress(name + lane, done, total)
                }
            } else {
                val uri = src.phoneUri
                    ?: throw Exception("Missing phone file.")
                val input = contentResolver.openInputStream(uri)
                    ?: throw Exception("Could not open ${src.name}.")
                input.use { ins ->
                    val buf = ByteArray(65536)
                    while (true) {
                        if (cancelled) throw Cancelled()
                        val n = ins.read(buf)
                        if (n < 0) break
                        stream.write(buf, 0, n)
                        written += n
                        progress(name, written, src.size)
                    }
                }
            }
        }
        if (src.size > 0 && written != src.size) {
            throw Exception("Copy of $name did not verify " +
                "(${FilesUi.fmtSize(written)} of " +
                "${FilesUi.fmtSize(src.size)}). Source kept.")
        }
        if (move) {
            if (src.kind == "vm") {
                VmFilesClient.request(this, "delete", src.vmPath)
            } else {
                src.phoneUri?.let {
                    DocumentsContract.deleteDocument(contentResolver, it)
                }
            }
        }
    }
}
