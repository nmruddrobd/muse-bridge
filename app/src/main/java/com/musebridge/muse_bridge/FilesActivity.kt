package com.musebridge.muse_bridge

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/** 📁 Muse manager — browse and manage the connected Muse account's VM
 *  files through the watcher (tools/vmfiles.py) in that VM. Secret files
 *  are view/download only (watcher enforces it); delete is quarantine.
 *  Lists preload one level of subfolders for instant navigation. */
class FilesActivity : Activity() {

    private data class Entry(
        val name: String, val dir: Boolean, val size: Long,
        val mtime: Long, val secret: Boolean, val fullPath: String
    )

    private lateinit var root: LinearLayout
    private val handler = Handler(Looper.getMainLooper())
    private var path = ""
    private var entries: List<Entry> = emptyList()
    private val cache = mutableMapOf<String, List<Entry>>()
    private var online: Boolean? = null
    private var statusLine = ""
    private var busy = false
    private var loading = false
    private var refreshGen = 0
    private var listError: String? = null
    private var sortMode = "name"          // name | date | size

    private var searchQuery = ""
    private var searchResults: List<Entry>? = null
    private var searchError: String? = null
    private var searchBusy = false
    private var searchToken = 0

    private val selected = mutableSetOf<String>()   // full paths
    private var selecting = false

    private val thumbs = mutableMapOf<String, Bitmap>()
    private val thumbLoading = mutableSetOf<String>()

    private var pendingDownload: Entry? = null
    private var pendingUploadUri: Uri? = null
    private var pendingUploadName: String? = null
    private var pendingBatchDownload: List<Entry> = emptyList()

    companion object {
        private const val REQ_DOWNLOAD = 71
        private const val REQ_UPLOAD = 72
        private const val REQ_PICKER = 73
        private const val REQ_BATCH_TREE = 74
        private const val TEXT_CAP = 262144
        private const val IMAGE_CAP = 2 * 1024 * 1024
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = Ui.screen(this, "MUSE BRIDGE", "📁 Muse manager",
            onBack = { handleBack() })
        registerBackCallback()
        render()
        refresh()
    }

    /** Back = selection/search first, then one folder up, then exit.
     *  targetSdk 36 predictive back bypasses onBackPressed, so the
     *  OnBackInvokedCallback below is the real path on Android 13+;
     *  the ← arrow routes here too. */
    private fun handleBack() {
        when {
            selecting -> { selecting = false; selected.clear(); render() }
            searchResults != null || searchQuery.isNotEmpty() -> {
                searchResults = null; searchQuery = ""
                searchError = null; render()
            }
            path.isNotEmpty() -> {
                path = path.substringBeforeLast('/', "")
                showCachedOrRefresh()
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

    // ------------------------------------------------------------ helpers --

    private fun bridgeOn(): Boolean = Store.get(this, Store.K_BRIDGE_ON) == "1"

    private fun childPath(name: String): String =
        if (path.isEmpty()) name else "$path/$name"

    private fun runAsync(work: () -> Unit, done: () -> Unit = {},
                         onError: ((String) -> Unit)? = null) {
        if (busy) return
        busy = true
        render()
        Thread {
            var error: String? = null
            try { work() } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            }
            handler.post {
                busy = false
                if (error != null) {
                    if (onError != null) onError(error!!) else showError(error!!)
                }
                render()
                if (error == null) done()
            }
        }.start()
    }

    private fun friendly(message: String): String = when (message) {
        "secret_read_only" -> "That is a secret file — view and download only."
        "changed_since_open" ->
            "The file changed in the VM since you opened it. Nothing was " +
            "overwritten; open it again to see the new copy."
        "exists" -> "A file with that name already exists there."
        "bad_signature" ->
            "The watcher rejected this app's key. The key in the watcher " +
            "config does not match — give your Muse the setup message again."
        else -> message
    }

    private fun showError(message: String) {
        Ui.dialog(this, "Muse manager", friendly(message), "OK", {})
    }

    private fun copyText(label: String, text: String, toast: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, toast, Toast.LENGTH_LONG).show()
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

    private fun sorted(list: List<Entry>): List<Entry> {
        val byName = compareBy<Entry> { it.name.lowercase() }
        val cmp = when (sortMode) {
            "date" -> compareByDescending<Entry> { it.mtime }.then(byName)
            "size" -> compareByDescending<Entry> { it.size }.then(byName)
            else -> byName
        }
        return list.sortedWith(
            compareByDescending<Entry> { it.dir }.then(cmp))
    }

    private fun parseEntries(arr: org.json.JSONArray?,
                             parent: String): List<Entry> {
        val list = mutableListOf<Entry>()
        if (arr != null) for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name")
            list.add(Entry(name, o.optBoolean("dir"), o.optLong("size"),
                o.optLong("mtime"), o.optBoolean("secret"),
                if (parent.isEmpty()) name else "$parent/$name"))
        }
        return sorted(list)
    }

    // ------------------------------------------------------------- render --

    private fun render() {
        root.removeAllViews()
        val p = Ui.palette(this)
        val head = Ui.card(root)
        val dot = when (online) {
            true -> "🟢 watcher online"
            false -> "🔴 watcher offline"
            null -> "⚪ checking watcher…"
        }
        Ui.text(head, "${VmFilesClient.displayName(this)} · $dot",
            14.5f, p.text, bold = true)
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
            copyText("VM files setup", setupMessage(key),
                "Copied — give it to your Muse.")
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
        if (listError != null) {
            Ui.text(card, "⚠ ${friendly(listError!!)}", 13.5f,
                Ui.palette(this).error)
        }
        Ui.primaryButton(card, "Copy setup message") {
            val key = VmFilesClient.keyFor(this)
                ?: VmFilesClient.generateKey(this)
            copyText("VM files setup", setupMessage(key),
                "Copied — give it to your Muse.")
        }
        Ui.ghostButton(card, "Check again") { refresh() }
        Ui.ghostButton(card, "Generate a new key") {
            Ui.dialog(this, "New VM files key?",
                "The old key stops working once your Muse saves the " +
                "new one in the watcher config. You will need to give " +
                "the setup message again.",
                "Generate new key", {
                    val key = VmFilesClient.rotateKey(this)
                    copyText("VM files setup", setupMessage(key),
                        "Copied — give it to your Muse.")
                    online = null
                    render()
                }, "Cancel", {})
        }
    }

    private fun smallAction(label: String, weight: Float = 1f,
                            onClick: () -> Unit): Button {
        val p = Ui.palette(this)
        return Button(this).apply {
            text = label; isAllCaps = false
            textSize = Ui.sp(this@FilesActivity, 13f)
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
    }

    private fun renderList() {
        val p = Ui.palette(this)
        // Search box
        val searchCard = Ui.card(root)
        val searchBox = EditText(this).apply {
            hint = "🔍 Search files and folders…"
            setText(searchQuery)
            setSelection(searchQuery.length)
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = Ui.sp(this@FilesActivity, 14.5f)
            setTextColor(p.text)
            setHintTextColor(p.textDim)
            background = Ui.rounded(this@FilesActivity,
                android.graphics.Color.TRANSPARENT, 12, p.surfaceStroke)
            setPadding(Ui.cdp(this@FilesActivity, 14),
                Ui.cdp(this@FilesActivity, 10),
                Ui.cdp(this@FilesActivity, 14),
                Ui.cdp(this@FilesActivity, 10))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int,
                                               b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int,
                                           b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val q = s?.toString()?.trim() ?: ""
                    if (q == searchQuery) return
                    searchQuery = q
                    scheduleSearch()
                }
            })
        }
        searchCard.addView(searchBox)
        if (searchBusy) Ui.text(searchCard, "Searching…", 13f, p.accent)
        if (searchResults != null) {
            Ui.ghostButton(searchCard, "✕ Clear search") {
                searchResults = null
                searchQuery = ""
                searchError = null
                render()
            }
        }

        if (selecting) renderSelectionBar()

        val actions = Ui.card(root)
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        actions.addView(row1)
        if (path.isNotEmpty()) row1.addView(smallAction("⬆ Up", 0.8f) {
            path = path.substringBeforeLast('/', "")
            showCachedOrRefresh()
        })
        row1.addView(smallAction("＋ Folder") { newFolder() })
        row1.addView(smallAction("⬆ Upload") { pickUpload() })
        row1.addView(smallAction("📱 Phone") { openPicker(emptyList(), false) })
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, Ui.dp(this@FilesActivity, 6), 0, 0)
        }
        actions.addView(row2)
        row2.addView(smallAction("↻ Refresh") {
            cache.clear(); refresh()
        })
        row2.addView(smallAction("⇅ Sort: ${sortMode}") { sortMenu() })

        val list = Ui.card(root)
        val showing = searchResults ?: entries
        when {
            searchResults != null && searchError != null -> {
                Ui.text(list, "⚠ Search failed: ${friendly(searchError!!)}",
                    14f, p.error)
                Ui.ghostButton(list, "Retry search") { runSearch() }
            }
            searchResults == null && listError != null && entries.isEmpty() -> {
                Ui.text(list, "⚠ Could not load this folder: " +
                    friendly(listError!!), 14f, p.error)
                Ui.ghostButton(list, "Retry") { refresh() }
            }
            showing.isEmpty() && (loading || busy || searchBusy) ->
                Ui.text(list, "Loading…", 14f, p.accent)
            showing.isEmpty() -> Ui.text(list,
                if (searchResults != null)
                    "Nothing matches “$searchQuery”."
                else "This folder is empty.")
            else -> {
                if (searchResults == null && listError != null) {
                    Ui.text(list, "⚠ ${friendly(listError!!)} " +
                        "(showing the last loaded list)", 13f, p.error)
                }
                for (entry in showing) list.addView(entryRow(entry))
            }
        }
        Ui.text(root, "🔒 secret files are view/download only. " +
            "Delete moves files to quarantine in the VM, never permanent. " +
            "Long-press to select several.", 12.5f)
    }

    private fun renderSelectionBar() {
        val card = Ui.card(root)
        Ui.text(card, "${selected.size} selected", 14.5f,
            Ui.palette(this).text, bold = true)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        card.addView(row)
        row.addView(smallAction("⬇ Download") { batchDownload() })
        row.addView(smallAction("📋 Copy") { batchCopyMove(move = false) })
        row.addView(smallAction("📦 Move") { batchCopyMove(move = true) })
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, Ui.dp(this@FilesActivity, 6), 0, 0)
        }
        card.addView(row2)
        row2.addView(smallAction("🗑 Delete") { batchDelete() })
        row2.addView(smallAction("✕ Cancel") {
            selecting = false; selected.clear(); render()
        })
    }

    private fun entryRow(entry: Entry): LinearLayout {
        val p = Ui.palette(this)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, Ui.cdp(this@FilesActivity, 7), 0,
                Ui.cdp(this@FilesActivity, 7))
            isClickable = true
            setOnClickListener {
                if (selecting) toggleSelect(entry) else openEntry(entry)
            }
            setOnLongClickListener {
                if (!selecting) {
                    selecting = true
                    selected.add(entry.fullPath)
                    render()
                } else entryMenu(entry)
                true
            }
        }
        if (selecting) {
            row.addView(CheckBox(this).apply {
                isChecked = entry.fullPath in selected
                setOnClickListener { toggleSelect(entry) }
            })
        }
        val thumb = thumbs[entry.fullPath]
        if (thumb != null) {
            row.addView(ImageView(this).apply {
                setImageBitmap(thumb)
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = LinearLayout.LayoutParams(
                    Ui.cdp(this@FilesActivity, 42),
                    Ui.cdp(this@FilesActivity, 42))
                    .apply { setMargins(0, 0,
                        Ui.cdp(this@FilesActivity, 10), 0) }
            })
        } else {
            row.addView(TextView(this).apply {
                text = FilesUi.iconFor(entry.name, entry.dir, entry.secret)
                textSize = Ui.sp(this@FilesActivity, 20f)
                setPadding(0, 0, Ui.cdp(this@FilesActivity, 10), 0)
            })
            maybeLoadThumb(entry)
        }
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
            maxLines = 2
        })
        val meta = buildString {
            if (searchResults != null) {
                append(entry.fullPath.substringBeforeLast('/', "VM home"))
                append(" · ")
            }
            if (entry.dir) append("folder")
            else {
                append(FilesUi.fmtSize(entry.size))
                if (entry.mtime > 0) append(" · " +
                    FilesUi.fmtDate(entry.mtime))
            }
            if (entry.secret) append(" · secret, view only")
        }
        texts.addView(TextView(this).apply {
            text = meta
            textSize = Ui.sp(this@FilesActivity, 12.5f)
            setTextColor(p.textDim)
            maxLines = 2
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

    private fun toggleSelect(entry: Entry) {
        if (entry.fullPath in selected) selected.remove(entry.fullPath)
        else selected.add(entry.fullPath)
        if (selected.isEmpty()) selecting = false
        render()
    }

    private fun maybeLoadThumb(entry: Entry) {
        if (entry.dir || !FilesUi.isImage(entry.name)) return
        if (entry.size <= 0 || entry.size > IMAGE_CAP) return
        if (entry.fullPath in thumbs || entry.fullPath in thumbLoading) return
        if (thumbLoading.size >= 4) return
        thumbLoading.add(entry.fullPath)
        Thread {
            try {
                val out = ByteArrayOutputStream()
                VmFilesClient.downloadToStream(this, entry.fullPath, out)
                val bytes = out.toByteArray()
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (bmp != null) {
                    val scaled = Bitmap.createScaledBitmap(bmp, 96, 96, true)
                    handler.post {
                        thumbs[entry.fullPath] = scaled
                        thumbLoading.remove(entry.fullPath)
                        render()
                    }
                    return@Thread
                }
            } catch (_: Exception) { }
            handler.post { thumbLoading.remove(entry.fullPath) }
        }.start()
    }

    // -------------------------------------------------------------- loading --

    private fun showCachedOrRefresh() {
        val cached = cache[path]
        if (cached != null) {
            entries = sorted(cached)
            listError = null
            render()
        } else {
            // Never show the previous folder's list as this one.
            entries = emptyList()
            loading = true
            render()
        }
        refresh(background = cached != null)
    }

    private fun refresh(background: Boolean = false) {
        if (!bridgeOn() || !VmFilesClient.hasKey(this)) {
            render()
            return
        }
        val forPath = path
        val gen = ++refreshGen
        if (!background) {
            online = null
            loading = true
            render()
        }
        Thread {
            var error: String? = null
            try {
                val fresh = VmFilesClient.presenceFresh(this)
                handler.post {
                    if (gen == refreshGen) { online = fresh; render() }
                }
                if (fresh) {
                    // Depth-2 preload payload can be huge at VM home
                    // (20 subfolders x up to 1000 entries): give it
                    // longer, and if it fails or comes back empty,
                    // retry once at depth 1 before believing empty.
                    var r: JSONObject? = null
                    var depthError: String? = null
                    try {
                        r = VmFilesClient.request(this, "list", forPath,
                            JSONObject().put("depth", 2), timeoutMs = 45_000)
                        if ((r.optJSONArray("entries")?.length() ?: 0) == 0 &&
                            !r.optBoolean("truncated")) {
                            r = VmFilesClient.request(this, "list", forPath,
                                JSONObject(), timeoutMs = 30_000)
                        }
                    } catch (e: Exception) {
                        depthError = e.message
                        r = VmFilesClient.request(this, "list", forPath,
                            JSONObject(), timeoutMs = 30_000)
                    }
                    val list = parseEntries(
                        r.optJSONArray("entries"), forPath)
                    cache[forPath] = list
                    val children = r.optJSONObject("children")
                    if (children != null) {
                        val keys = children.keys()
                        while (keys.hasNext()) {
                            val name = keys.next()
                            val childPath = if (forPath.isEmpty()) name
                                else "$forPath/$name"
                            cache[childPath] = parseEntries(
                                children.optJSONArray(name), childPath)
                        }
                    }
                    handler.post {
                        if (gen == refreshGen) {
                            loading = false
                            if (path == forPath) {
                                entries = list
                                listError = null
                                statusLine = if (r.optBoolean("truncated"))
                                    "Showing the first 1000 entries." else ""
                            }
                            render()
                        }
                    }
                } else {
                    handler.post {
                        if (gen == refreshGen) { loading = false; render() }
                    }
                }
            } catch (e: Exception) {
                error = e.message ?: "watcher_error"
            }
            if (error != null) handler.post {
                if (gen == refreshGen) {
                    loading = false
                    if (path == forPath) listError = error
                    render()
                }
            }
        }.start()
    }

    private fun scheduleSearch() {
        val token = ++searchToken
        if (searchQuery.length < 2) {
            searchResults = null
            searchError = null
            render()
            return
        }
        handler.postDelayed({
            if (token == searchToken) runSearch()
        }, 500)
    }

    private fun runSearch() {
        val q = searchQuery
        if (q.length < 2) return
        searchBusy = true
        render()
        Thread {
            var error: String? = null
            var results: List<Entry>? = null
            try {
                val r = VmFilesClient.request(this, "search", "",
                    JSONObject().put("query", q).put("max", 200))
                val arr = r.optJSONArray("results")
                val list = mutableListOf<Entry>()
                if (arr != null) for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    list.add(Entry(o.optString("name"),
                        o.optBoolean("dir"), o.optLong("size"),
                        o.optLong("mtime"), o.optBoolean("secret"),
                        o.optString("path")))
                }
                results = list
                if (r.optBoolean("truncated")) {
                    handler.post {
                        statusLine = "Search shows the first 200 matches."
                    }
                }
            } catch (e: Exception) {
                error = e.message ?: "search_failed"
            }
            handler.post {
                searchBusy = false
                if (searchQuery == q) {
                    searchResults = results ?: emptyList()
                    searchError = error
                }
                render()
            }
        }.start()
    }

    private fun sortMenu() {
        FilesUi.bottomSheet(this, "⇅ Sort by", null, listOf(
            FilesUi.MenuItem("🔤", "Name") {
                sortMode = "name"; entries = sorted(entries); render()
            },
            FilesUi.MenuItem("🕒", "Date, newest first") {
                sortMode = "date"; entries = sorted(entries); render()
            },
            FilesUi.MenuItem("📏", "Size, largest first") {
                sortMode = "size"; entries = sorted(entries); render()
            }))
    }

    // -------------------------------------------------------------- actions --

    private fun openEntry(entry: Entry) {
        if (entry.dir) {
            path = entry.fullPath
            searchResults = null
            searchQuery = ""
            cache[path]?.let { entries = sorted(it) }
            showCachedOrRefresh()
        } else {
            viewEntry(entry)
        }
    }

    private fun entryMenu(entry: Entry) {
        val items = mutableListOf(
            FilesUi.MenuItem("👁", "View") { viewEntry(entry) },
            FilesUi.MenuItem("⬇", "Download") { pickDownload(entry) })
        if (!entry.secret) {
            items += FilesUi.MenuItem("✏", "Rename") { renameEntry(entry) }
            items += FilesUi.MenuItem("📋", "Copy") {
                openPicker(listOf(entry), move = false)
            }
            items += FilesUi.MenuItem("📦", "Move") {
                openPicker(listOf(entry), move = true)
            }
            if (!entry.dir) items += FilesUi.MenuItem("📝", "Edit") {
                editEntry(entry)
            }
            items += FilesUi.MenuItem("🗑", "Delete", danger = true) {
                deleteEntries(listOf(entry))
            }
        }
        items += FilesUi.MenuItem("ℹ", "Details") { detailsEntry(entry) }
        FilesUi.bottomSheet(this,
            "${FilesUi.iconFor(entry.name, entry.dir, entry.secret)} " +
                entry.name,
            if (entry.secret)
                "🔒 Secret file — view and download only."
            else entry.fullPath,
            items)
    }

    private fun detailsEntry(entry: Entry) {
        var sha = ""
        var size = entry.size
        var mtime = entry.mtime
        runAsync({
            val r = VmFilesClient.request(this, "stat", entry.fullPath)
            sha = r.optString("sha256")
            size = r.optLong("size", size)
            mtime = r.optLong("mtime", mtime)
        }) {
            val msg = buildString {
                append("Path: ").append(entry.fullPath).append('\n')
                append("Type: ").append(
                    if (entry.dir) "folder" else "file")
                if (entry.secret) append(" · 🔒 secret")
                append('\n')
                if (!entry.dir) append("Size: ")
                    .append(FilesUi.fmtSize(size))
                    .append(" (").append(size).append(" bytes)\n")
                if (mtime > 0) append("Modified: ")
                    .append(FilesUi.fmtDate(mtime)).append('\n')
                if (sha.isNotBlank()) append("SHA-256: ").append(sha)
            }
            Ui.dialog(this, entry.name, msg, "OK", {},
                neutral = "Copy path",
                onNeutral = {
                    copyText("VM path", entry.fullPath, "Path copied.")
                })
        }
    }

    private fun viewEntry(entry: Entry) {
        if (entry.dir) { openEntry(entry); return }
        val full = entry.fullPath
        if (FilesUi.isImage(entry.name)) {
            if (entry.size > IMAGE_CAP) {
                Ui.dialog(this, entry.name,
                    "This image is ${FilesUi.fmtSize(entry.size)} — too " +
                    "large to preview here. Download it instead.", "OK", {})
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
                    FilesUi.contentDialog(this, entry.name, iv)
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
        if (entry.dir) { showError("Folders cannot be edited."); return }
        if (entry.size > TEXT_CAP) {
            Ui.dialog(this, entry.name,
                "This file is larger than 256 KB, so it cannot be edited " +
                "here. Download it, edit it, then upload it back.",
                "OK", {})
            return
        }
        val full = entry.fullPath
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
                        cache.clear()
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
                cache.clear()
            }) { refresh() }
        }
    }

    private fun renameEntry(entry: Entry) {
        val parent = entry.fullPath.substringBeforeLast('/', "")
        inputDialog("Rename", "New name for ${entry.name}:",
            entry.name, "Rename") { name ->
            runAsync({
                VmFilesClient.request(this, "rename", entry.fullPath,
                    JSONObject().put("to",
                        if (parent.isEmpty()) name else "$parent/$name"))
                statusLine = "Renamed to $name."
                cache.clear()
            }) { refresh() }
        }
    }

    private fun deleteEntries(list: List<Entry>) {
        val deletable = list.filter { !it.secret }
        val skipped = list.size - deletable.size
        if (deletable.isEmpty()) {
            showError("Secret files cannot be deleted from here.")
            return
        }
        val what = if (deletable.size == 1) deletable[0].name
            else "${deletable.size} items"
        Ui.dialog(this, "Delete $what?",
            "It moves to the quarantine delete folder in the VM and can " +
            "be restored from there. It is not permanently deleted." +
            if (skipped > 0)
                "\n\n$skipped secret item(s) will be skipped." else "",
            "Delete", {
                runAsync({
                    for (e in deletable) {
                        VmFilesClient.request(this, "delete", e.fullPath)
                    }
                    statusLine = "$what moved to quarantine."
                    cache.clear()
                }) {
                    selecting = false
                    selected.clear()
                    refresh()
                }
            }, "Cancel", {})
    }

    // ------------------------------------------------------------ selection --

    private fun selectedEntries(): List<Entry> {
        val showing = searchResults ?: entries
        val byPath = showing.associateBy { it.fullPath }
        return selected.mapNotNull { byPath[it] }
    }

    private fun batchDelete() = deleteEntries(selectedEntries())

    private fun batchCopyMove(move: Boolean) {
        val all = selectedEntries()
        val usable = all.filter { !it.secret }
        val skipped = all.size - usable.size
        if (usable.isEmpty()) {
            showError("Secret files cannot be copied or moved from here.")
            return
        }
        if (skipped > 0) {
            Toast.makeText(this,
                "$skipped secret item(s) skipped — view/download only.",
                Toast.LENGTH_LONG).show()
        }
        openPicker(usable, move)
    }

    private fun batchDownload() {
        val files = selectedEntries().filter { !it.dir }
        if (files.isEmpty()) {
            showError("Select at least one file to download.")
            return
        }
        pendingBatchDownload = files
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_BATCH_TREE)
    }

    private fun openPicker(list: List<Entry>, move: Boolean) {
        val intent = Intent(this, FolderPickerActivity::class.java).apply {
            putExtra("move", move)
            putExtra("startPath", path)
            putExtra("names", list.map { it.name }.toTypedArray())
            putExtra("paths", list.map { it.fullPath }.toTypedArray())
            putExtra("sizes", list.map { it.size }.toLongArray())
            putExtra("dirs", list.map { it.dir }.toBooleanArray())
            putExtra("secrets", list.map { it.secret }.toBooleanArray())
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_PICKER)
    }

    // --------------------------------------------------------- SAF transfer --

    private fun pickDownload(entry: Entry) {
        if (entry.dir) {
            showError("Use Copy and pick a phone folder to download " +
                "a whole folder.")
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
        if (requestCode == REQ_PICKER) {
            cache.clear()
            selecting = false
            selected.clear()
            refresh()
            return
        }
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
                            this, entry.fullPath, it) { done, total ->
                            handler.post {
                                statusLine = "Downloading ${entry.name}: " +
                                    FilesUi.fmtSize(done) +
                                    if (total > 0) " / " +
                                        FilesUi.fmtSize(total) else ""
                                render()
                            }
                        }
                    }
                    statusLine = "Downloaded ${entry.name}."
                })
            }
            REQ_BATCH_TREE -> {
                try {
                    contentResolver.takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                } catch (_: Exception) { }
                Store.put(this, Store.K_PHONE_TREE_URI, uri.toString())
                val files = pendingBatchDownload
                pendingBatchDownload = emptyList()
                val rootId = DocumentsContract.getTreeDocumentId(uri)
                runAsync({
                    for (entry in files) {
                        val parent = DocumentsContract
                            .buildDocumentUriUsingTree(uri, rootId)
                        val dest = DocumentsContract.createDocument(
                            contentResolver, parent,
                            "application/octet-stream", entry.name)
                            ?: throw VmFilesClient.VmFilesException(
                                "Could not create ${entry.name}.")
                        val out = contentResolver.openOutputStream(dest)
                            ?: throw VmFilesClient.VmFilesException(
                                "Could not open ${entry.name}.")
                        out.use {
                            VmFilesClient.downloadToStream(
                                this, entry.fullPath, it) { done, total ->
                                handler.post {
                                    statusLine =
                                        "Downloading ${entry.name}: " +
                                        FilesUi.fmtSize(done) +
                                        if (total > 0) " / " +
                                            FilesUi.fmtSize(total) else ""
                                    render()
                                }
                            }
                        }
                    }
                    statusLine = "Downloaded ${files.size} file(s)."
                }) {
                    selecting = false
                    selected.clear()
                    render()
                }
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
                                FilesUi.fmtSize(done) + " / " +
                                FilesUi.fmtSize(total)
                            render()
                        }
                    })
                statusLine = "Uploaded $name."
                cache.clear()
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
