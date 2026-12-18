package com.musebridge.muse_bridge

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Muse manager — browse and manage the connected Muse account's VM
 *  files through the watcher (tools/vmfiles.py) in that VM. Secret files
 *  are view/download only (watcher enforces it); delete is quarantine.
 *
 *  v3: compact chrome (slim top bar, sticky clickable breadcrumb,
 *  icon-only actions), server-side pagination (100/page, next_offset, ListView row
 *  recycling — no RecyclerView dependency in this app), persisted
 *  snapshot for instant re-entry with background refresh diffing rows
 *  in place, skeleton/spinner loading that always stops on error. */
class FilesActivity : Activity() {

    private data class Entry(
        val name: String, val dir: Boolean, val size: Long,
        val mtime: Long, val secret: Boolean, val fullPath: String
    )

    private data class PageData(val entries: List<Entry>, val total: Int, val etag: String? = null)

    // Views (built once; render() updates in place, never rebuilds the
    // list, so scroll position survives refreshes).
    private lateinit var statusDot: View
    private lateinit var accountLabel: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var crumbScroll: HorizontalScrollView
    private lateinit var crumbRow: LinearLayout
    private lateinit var searchRow: LinearLayout
    private lateinit var searchBox: EditText
    private lateinit var selectionBar: LinearLayout
    private lateinit var infoLine: TextView
    private lateinit var listView: ListView
    private lateinit var messageScroll: ScrollView
    private lateinit var messageBox: LinearLayout
    private lateinit var adapter: EntryAdapter
    private lateinit var actionBar: FilesUi.OverflowBar

    private val handler = Handler(Looper.getMainLooper())
    private var path = ""
    private val entries = mutableListOf<Entry>()
    private var total = -1                 // -1 = unknown yet
    private var baseOffset = 0             // entries dropped from window head
    private var nextOffset: Int? = null    // server next_offset; null = derive/complete
    private val cache = mutableMapOf<String, PageData>()
    private var online: Boolean? = null
    private var statusLine = ""
    private var busy = false
    private var loading = false            // first-page load / refresh
    private var pageLoading = false
    private var pageError: String? = null
    private var refreshGen = 0
    private var listError: String? = null
    private var sortMode = "name"          // name | date | size
    private var showHidden = false  // secret + dotfiles; reset every entry
    private var currentEtag: String? = null  // first-page etag, current path+sort
    private var storage: FilesUi.StorageInfo? = null  // VM storage, top bar
    private val scrollMemory = FilesUi.ScrollMemory()
    private var pendingScroll: Pair<String, Pair<Int, Int>>? = null
    private fun scrollKey() = "$path|$sortMode|$showHidden"
    private fun restorePendingScroll() { // Back/breadcrumb: exact row, no jump
        val (key, pos) = pendingScroll ?: return
        if (key != scrollKey() || entries.isEmpty()) return
        val target = (pos.first - baseOffset).coerceIn(0, entries.lastIndex)
        listView.setSelectionFromTop(target, pos.second)
        if (pos.first >= baseOffset + entries.size) { maybeLoadNextPage(); return }
        // Do not clear until layout confirms the row is really shown:
        // clearing synchronously let the following refresh capture
        // firstVisible=0 and pin the list back to the top.
        listView.post {
            val cur = pendingScroll ?: return@post
            if (cur.first != key) return@post
            val want = (cur.second.first - baseOffset)
                .coerceIn(0, entries.lastIndex.coerceAtLeast(0))
            if (kotlin.math.abs(listView.firstVisiblePosition - want) <= 1) {
                pendingScroll = null
            } else {
                listView.setSelectionFromTop(want, cur.second.second)
                listView.post {
                    if (pendingScroll?.first == key &&
                        kotlin.math.abs(listView.firstVisiblePosition - want) <= 1)
                        pendingScroll = null
                }
            }
        }
    }
    private fun pendingOrCurrentScroll(): Pair<Int, Int> {
        val pend = pendingScroll
        if (pend != null && pend.first == scrollKey())
            return (pend.second.first - baseOffset).coerceAtLeast(0) to pend.second.second
        return listView.firstVisiblePosition to (listView.getChildAt(0)?.top ?: 0)
    }
    private var lastCrumbPath: String? = null
    private var searchOpen = false
    private val changedPaths = mutableSetOf<String>()

    private var searchQuery = ""
    private var searchResults: List<Entry>? = null
    private var searchError: String? = null
    private var searchBusy = false
    private var searchToken = 0

    private val selected = mutableSetOf<String>()   // full paths
    private var selecting = false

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
        private const val PAGE = 100
        private const val MAX_PAGES_IN_MEMORY = 20
        private const val SNAPSHOT_CAP_BYTES = 20L * 1024 * 1024
        private const val SNAPSHOT_MAX_ENTRIES = 5000
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showHidden = false  // always start hidden, never persisted
        buildChrome()
        registerBackCallback()
        // Instant re-entry: show the persisted snapshot (if any) right
        // away, then refresh in the background.
        loadSnapshot(path)?.let { snap ->
            entries.addAll(snap.entries)
            total = snap.total
            currentEtag = snap.etag
        }
        render()
        refresh(background = entries.isNotEmpty())
    }

    /** Back = selection/search first, then one folder up, then exit.
     *  targetSdk 36 predictive back bypasses onBackPressed, so the
     *  OnBackInvokedCallback below is the real path on Android 13+;
     *  the system back routes here too. */
    private fun handleBack() {
        when {
            selecting -> { selecting = false; selected.clear(); render() }
            searchResults != null || searchQuery.isNotEmpty() || searchOpen -> {
                searchResults = null; searchQuery = ""
                searchError = null; searchOpen = false
                if (::searchBox.isInitialized) searchBox.setText("")
                render()
            }
            path.isNotEmpty() -> navigateTo(path.substringBeforeLast('/', ""))
            else -> finish()
        }
    }

    /** Top-left Home: VM root from anywhere; at root, exit manager. */
    private fun goHome() { if (path.isEmpty()) finish() else navigateTo("") }

    /** Action-row Back: one folder up, hidden at root. System Back
     *  keeps its selection/search-first behaviour. */
    private fun folderBack() {
        if (path.isNotEmpty()) navigateTo(path.substringBeforeLast('/', ""))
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

    private fun childPath(name: String): String = if (path.isEmpty()) name else "$path/$name"

    private fun showingEntries(): List<Entry> = searchResults ?: entries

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
        "Please set up the VM files watcher so I can use Muse manager " +
        "in the Muse Bridge app:\n" +
        "1. Take tools/vmfiles.py from the Muse Bridge setup package.\n" +
        "2. Save ~/workspace/vmfiles/config.json (mode 600) with fields " +
        "fb_url and token from our pair, and \"key\": \"$key\".\n" +
        "3. Run: python3 tools/vmfiles.py --install, then keep the watcher " +
        "running under the guest service manager.\n" +
        "4. Confirm the heartbeat is fresh, then tell me it is ready."

    private fun parseEntries(arr: JSONArray?, parent: String): List<Entry> {
        // Order is the watcher's (dirs first, then the chosen sort);
        // pages must keep it exactly, so no local re-sorting.
        val list = mutableListOf<Entry>()
        if (arr != null) for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name")
            if (!showHidden && (o.optBoolean("secret") || name.startsWith("."))) continue
            list.add(Entry(name, o.optBoolean("dir"), o.optLong("size"),
                o.optLong("mtime"), o.optBoolean("secret"),
                if (parent.isEmpty()) name else "$parent/$name"))
        }
        return list
    }

    private fun invalidateCache() {
        cache.clear()
        currentEtag = null
        // Snapshots of other folders may now be stale; the background
        // refresh on entry corrects them, but drop the current one so
        // a write is never masked by our own snapshot.
        snapshotFile(path).delete()
    }

    // ------------------------------------------------------------- chrome --
    private fun buildChrome() {
        val p = Ui.palette(this)
        window.statusBarColor = p.bgTop
        window.navigationBarColor = p.bgBottom
        val statusH = resources.getIdentifier(
            "status_bar_height", "dimen", "android")
            .let { if (it > 0) resources.getDimensionPixelSize(it) else 0 }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT)
            weightSum = 1f
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(p.bgTop, p.bgBottom))
            setPadding(0, statusH, 0, 0)
        }

        // Slim top bar: [Home] folder-icon Muse manager (account pill)
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(p.bgTop)
            setPadding(Ui.cdp(this@FilesActivity, 8),
                Ui.cdp(this@FilesActivity, 7),
                Ui.cdp(this@FilesActivity, 12),
                Ui.cdp(this@FilesActivity, 3))
        }
        top.addView(FilesUi.iconButton(this, R.drawable.ic_vm_home,
            "Home") { goHome() }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    Ui.cdp(this@FilesActivity, 38),
                    Ui.cdp(this@FilesActivity, 38)).apply {
                    setMargins(0, 0, Ui.cdp(this@FilesActivity, 8), 0)
                }
            })
        top.addView(FilesUi.iconView(this, R.drawable.ic_vm_folder, 22)
            .apply { (layoutParams as LinearLayout.LayoutParams)
                .setMargins(0, 0, Ui.cdp(this@FilesActivity, 7), 0) })
        top.addView(TextView(this).apply {
            text = "Muse manager"
            textSize = Ui.sp(this@FilesActivity, 17f)
            setTextColor(p.text)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        statusDot = View(this).apply {
            background = Ui.rounded(this@FilesActivity, p.textDim, 999)
            layoutParams = LinearLayout.LayoutParams(
                Ui.cdp(this@FilesActivity, 9),
                Ui.cdp(this@FilesActivity, 9)).apply {
                setMargins(0, 0, Ui.cdp(this@FilesActivity, 6), 0)
            }
        }
        accountLabel = TextView(this).apply {
            text = VmFilesClient.displayName(this@FilesActivity)
            textSize = Ui.sp(this@FilesActivity, 12.5f)
            setTextColor(p.textDim)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        top.addView(FilesUi.pill(this).apply {
            addView(statusDot)
            addView(accountLabel)
        })
        page.addView(top)

        // Sticky clickable breadcrumb.
        crumbRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Ui.cdp(this@FilesActivity, 12),
                Ui.cdp(this@FilesActivity, 3),
                Ui.cdp(this@FilesActivity, 12),
                Ui.cdp(this@FilesActivity, 3))
        }
        crumbScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(p.bgTop)
            addView(crumbRow)
        }
        page.addView(crumbScroll)

        // Icon-only action row, responsive: buttons that do not fit
        // on narrow screens move behind a chevron arrow (vertical menu);
        // priority keeps search, hide toggle and refresh in the row.
        // Right side: [spinner] size, always visible, space reserved
        // so the row never jumps.
        spinner = ProgressBar(this).apply {
            isIndeterminate = true
            visibility = View.INVISIBLE
            contentDescription = "Loading"
            layoutParams = LinearLayout.LayoutParams(
                Ui.cdp(this@FilesActivity, 18),
                Ui.cdp(this@FilesActivity, 18)).apply {
                setMargins(0, 0, Ui.cdp(this@FilesActivity, 6), 0)
            }
        }
        infoLine = TextView(this).apply {
            textSize = Ui.sp(this@FilesActivity, 11.5f)
            setTextColor(p.textDim)
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        actionBar = FilesUi.OverflowBar(this, listOf(
            FilesUi.BarAction({ R.drawable.ic_vm_back }, { "Back" }, 0,
                visible = { path.isNotEmpty() }) { folderBack() },
            FilesUi.BarAction({ R.drawable.ic_vm_search }, { "Search" }, 1) {
                searchOpen = !searchOpen
                if (!searchOpen) {
                    searchResults = null; searchQuery = ""
                    searchError = null; searchBox.setText("")
                }
                render()
                if (searchOpen) searchBox.requestFocus()
            },
            FilesUi.BarAction({ R.drawable.ic_vm_folder_plus }, { "New folder" }, 4) { newFolder() },
            FilesUi.BarAction({ R.drawable.ic_vm_upload }, { "Upload" }, 5) { pickUpload() },
            FilesUi.BarAction({ R.drawable.ic_vm_phone }, { "Phone folders" }, 6) {
                openPicker(emptyList(), false)
            },
            FilesUi.BarAction({ R.drawable.ic_vm_refresh }, { "Refresh" }, 3) {
                cache.remove(path); refresh()
            },
            FilesUi.BarAction({ R.drawable.ic_vm_sort }, { "Sort: $sortMode" }, 7) { sortMenu() },
            FilesUi.BarAction(
                { if (showHidden) R.drawable.ic_vm_eye
                  else R.drawable.ic_vm_eye_off },
                { if (showHidden) "Hidden files shown"
                  else "Hidden files hidden" }, 2) { toggleHidden() }
        ), listOf(spinner, infoLine))
        page.addView(actionBar)
        page.addView(View(this).apply {
            setBackgroundColor(p.surfaceStroke)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this@FilesActivity, 1))
                .apply { setMargins(Ui.cdp(this@FilesActivity, 12),
                    Ui.cdp(this@FilesActivity, 5),
                    Ui.cdp(this@FilesActivity, 12), 0) }
        })

        // Expanding search field.
        searchBox = EditText(this).apply {
            hint = "Search files and folders…"
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = Ui.sp(this@FilesActivity, 14f)
            setTextColor(p.text)
            setHintTextColor(p.textDim)
            background = Ui.rounded(this@FilesActivity,
                Color.TRANSPARENT, 12, p.surfaceStroke)
            setPadding(Ui.cdp(this@FilesActivity, 12),
                Ui.cdp(this@FilesActivity, 7),
                Ui.cdp(this@FilesActivity, 12),
                Ui.cdp(this@FilesActivity, 7))
            layoutParams = LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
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
        searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(Ui.cdp(this@FilesActivity, 12),
                Ui.cdp(this@FilesActivity, 4),
                Ui.cdp(this@FilesActivity, 12),
                Ui.cdp(this@FilesActivity, 4))
            addView(searchBox)
            addView(iconAction(R.drawable.ic_vm_close, "Clear search") {
                searchResults = null; searchQuery = ""; searchError = null
                searchOpen = false; searchBox.setText(""); render()
            })
        }
        page.addView(searchRow)

        // Compact selection bar (hidden unless selecting).
        selectionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(Ui.cdp(this@FilesActivity, 12),
                Ui.cdp(this@FilesActivity, 2),
                Ui.cdp(this@FilesActivity, 12),
                Ui.cdp(this@FilesActivity, 2))
        }
        page.addView(selectionBar)

        // Message area (blocked / setup / offline / error / empty).
        messageBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.cdp(this@FilesActivity, 16),
                Ui.cdp(this@FilesActivity, 14),
                Ui.cdp(this@FilesActivity, 16),
                Ui.cdp(this@FilesActivity, 14))
        }
        messageScroll = ScrollView(this).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            addView(messageBox)
        }
        page.addView(messageScroll)

        // The list itself: framework ListView recycles row views, so a
        // folder with crores of entries only ever draws ~15 rows.
        adapter = EntryAdapter()
        listView = ListView(this).apply {
            setAdapter(adapter)
            divider = null
            dividerHeight = 0
            isFastScrollEnabled = true
            setPadding(Ui.cdp(this@FilesActivity, 8), 0,
                Ui.cdp(this@FilesActivity, 8),
                Ui.cdp(this@FilesActivity, 16))
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            setOnItemClickListener { _, _, position, _ ->
                val entry = this@FilesActivity.adapter.entryAt(position) ?: return@setOnItemClickListener
                if (selecting) toggleSelect(entry) else openEntry(entry)
            }
            setOnItemLongClickListener { _, _, position, _ ->
                val entry = this@FilesActivity.adapter.entryAt(position)
                    ?: return@setOnItemLongClickListener true
                if (!selecting) {
                    selecting = true
                    selected.add(entry.fullPath)
                    render()
                } else entryMenu(entry)
                true
            }
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(
                    view: AbsListView?, state: Int) {
                    if (state == AbsListView.OnScrollListener.SCROLL_STATE_IDLE &&
                        searchResults == null && entries.isNotEmpty() &&
                        pendingScroll?.first != scrollKey()) {
                        scrollMemory.save(scrollKey(),
                            baseOffset + listView.firstVisiblePosition,
                            listView.getChildAt(0)?.top ?: 0)
                    }
                }
                override fun onScroll(view: AbsListView?, first: Int,
                                      visible: Int, count: Int) {
                    if (searchResults != null) return
                    // Near the end: fetch the next page.
                    if (first + visible >= count - 20) maybeLoadNextPage()
                    // Scrolled back near the top after window drops:
                    // restore the head from the snapshot.
                    if (first <= 5 && baseOffset > 0) restoreWindowHead()
                    trimWindow(first)
                }
            })
        }
        page.addView(listView)
        setContentView(page)
    }

    private fun iconAction(icon: Int, description: String,
                           onClick: () -> Unit): ImageView =
        FilesUi.iconButton(this, icon, description, onClick)

    private fun renderBreadcrumb() {
        val p = Ui.palette(this)
        crumbRow.removeAllViews()
        val segments = if (path.isEmpty()) emptyList() else path.split('/')
        fun crumb(label: String, target: String, current: Boolean) {
            crumbRow.addView(TextView(this).apply {
                text = label
                textSize = Ui.sp(this@FilesActivity, 13.5f)
                maxLines = 1
                setTextColor(if (current) p.accent else p.textDim)
                if (current) {
                    typeface = Typeface.create("sans-serif-medium",
                        Typeface.BOLD)
                    background = Ui.rounded(this@FilesActivity,
                        p.surface, 999, p.surfaceStroke)
                }
                setPadding(Ui.cdp(this@FilesActivity, 8),
                    Ui.cdp(this@FilesActivity, 3),
                    Ui.cdp(this@FilesActivity, 8),
                    Ui.cdp(this@FilesActivity, 3))
                isClickable = true
                setOnClickListener { if (!current) navigateTo(target) }
            })
        }
        crumb("VM home", "", segments.isEmpty())
        var acc = ""
        segments.forEachIndexed { i, seg ->
            crumbRow.addView(FilesUi.iconView(this,
                R.drawable.ic_vm_chevron_right, 14, p.textDim))
            acc = if (acc.isEmpty()) seg else "$acc/$seg"
            crumb(seg, acc, i == segments.lastIndex)
        }
        // Keep the current end visible on long paths.
        crumbScroll.post { crumbScroll.fullScroll(View.FOCUS_RIGHT) }
    }

    // ------------------------------------------------------------- render --
    private fun render(notifyList: Boolean = true) {
        if (!::listView.isInitialized) return
        val p = Ui.palette(this)
        statusDot.background = Ui.rounded(this, when (online) {
            true -> p.success
            false -> p.error
            null -> p.textDim
        }, 999)
        statusDot.contentDescription = when (online) {
            true -> "Watcher online"
            false -> "Watcher offline"
            null -> "Checking watcher"
        }
        accountLabel.text = VmFilesClient.displayName(this)
        if (::actionBar.isInitialized) actionBar.refreshLabels()
        // Spinner only while something is actually in flight; every
        // path that sets these flags clears them on success AND error,
        // and refresh() has a watchdog, so it can never spin forever.
        // INVISIBLE (not GONE): reserved slot left of the size text.
        spinner.visibility = if (loading || pageLoading || searchBusy || busy)
            View.VISIBLE else View.INVISIBLE
        if (lastCrumbPath != path) { lastCrumbPath = path; renderBreadcrumb() }
        searchRow.visibility = if (searchOpen) View.VISIBLE else View.GONE
        renderSelectionBar()
        // Count (load) + VM storage size, updated in place.
        val countText = when {
            searchResults != null ->
                "${searchResults!!.size} match(es)"
            total > 0 -> "${baseOffset + entries.size}/${"%,d".format(total)}"
            entries.isNotEmpty() -> "${entries.size} shown"
            else -> ""
        }
        infoLine.text = listOfNotNull(countText.ifEmpty { null },
            FilesUi.fmtStorage(storage)).joinToString(" · ")
        infoLine.contentDescription = storage?.let {
            "VM storage: ${FilesUi.fmtSize(it.used.coerceAtLeast(0))} used" +
                " of ${FilesUi.fmtSize(it.total.coerceAtLeast(0))}," +
                " ${FilesUi.fmtSize(it.free.coerceAtLeast(0))} free"
        }
        infoLine.setTextColor(p.textDim)

        // Defensive: an empty search result with no query must never
        // mask loaded entries (blank list with a correct count line).
        if (searchResults != null && searchResults!!.isEmpty() &&
            searchQuery.isEmpty() && entries.isNotEmpty()) {
            searchResults = null
        }
        val blocked = !bridgeOn()
        val setup = !blocked && !VmFilesClient.hasKey(this)
        val offline = !blocked && !setup && online == false &&
            entries.isEmpty() && searchResults == null
        val hardError = !blocked && !setup && !offline &&
            searchResults == null && listError != null && entries.isEmpty() &&
            !loading
        val searchFailed = searchResults != null && searchError != null
        val empty = !blocked && !setup && !offline && !hardError &&
            !searchFailed && showingEntries().isEmpty() &&
            !loading && !searchBusy
        when {
            blocked -> showMessage { renderBlocked(it) }
            setup -> showMessage { renderSetup(it) }
            offline -> showMessage { renderOffline(it) }
            hardError -> showMessage { box ->
                val card = Ui.card(box)
                Ui.label(card, "Could not load this folder")
                Ui.text(card, friendly(listError!!), 14f, p.error)
                Ui.primaryButton(card, "Retry") { refresh() }
            }
            searchFailed -> showMessage { box ->
                val card = Ui.card(box)
                Ui.label(card, "Search failed")
                Ui.text(card, friendly(searchError!!), 14f, p.error)
                Ui.primaryButton(card, "Retry search") { runSearch() }
            }
            empty -> showMessage { box ->
                Ui.text(box, if (searchResults != null)
                    "Nothing matches “$searchQuery”."
                else "This folder is empty.", 14f)
            }
            else -> {
                messageScroll.visibility = View.GONE
                listView.visibility = View.VISIBLE
                if (listView.adapter !== adapter) listView.adapter = adapter
                if (notifyList) adapter.notifyDataSetChanged()
                // Rows exist but viewport may sit past the end after a
                // window trim/refresh: pull it back into range.
                if (pendingScroll == null && adapter.count > 0 &&
                    listView.firstVisiblePosition >= adapter.count) {
                    listView.setSelection(0)
                }
                if (notifyList) listView.requestLayout()
            }
        }
        // Soft error / status share the count line's neighbour: put
        // them in the info line when present (list stays visible).
        val softIsError = pageError != null ||
            (searchResults == null && listError != null &&
                entries.isNotEmpty())
        val soft = when {
            pageError != null -> "Page failed — tap to retry"
            searchResults == null && listError != null &&
                entries.isNotEmpty() -> friendly(listError!!)
            statusLine.isNotEmpty() -> statusLine
            else -> null
        }
        if (soft != null) {
            infoLine.text = if (infoLine.text.isEmpty()) soft
                else "$soft · ${infoLine.text}"
            infoLine.setTextColor(
                if (softIsError) p.error else p.accent)
            infoLine.isClickable = pageError != null
            infoLine.setOnClickListener {
                if (pageError != null) { pageError = null; maybeLoadNextPage() }
            }
        } else {
            infoLine.isClickable = false
            infoLine.setOnClickListener(null)
        }
    }

    private fun showMessage(build: (LinearLayout) -> Unit) {
        messageBox.removeAllViews()
        build(messageBox)
        messageScroll.visibility = View.VISIBLE
        listView.visibility = View.GONE
    }

    private fun renderBlocked(box: LinearLayout) {
        val card = Ui.card(box)
        Ui.label(card, "Bridge is OFF")
        Ui.text(card, "Turn the bridge ON on the home screen to use " +
            "Muse manager. Nothing is requested from the VM while OFF.")
    }

    private fun renderSetup(box: LinearLayout) {
        val card = Ui.card(box)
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
            refresh()
        }
        Ui.ghostButton(card, "I gave it — check again") { refresh() }
    }

    private fun renderOffline(box: LinearLayout) {
        val card = Ui.card(box)
        Ui.label(card, "Watcher offline")
        Ui.text(card, "The VM watcher is not answering (no fresh " +
            "heartbeat). It may not be installed yet, or it stopped. " +
            "Give your Muse the setup message, then check again.")
        if (listError != null) {
            Ui.text(card, friendly(listError!!), 13.5f,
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

    private fun renderSelectionBar() {
        selectionBar.removeAllViews()
        if (!selecting) {
            selectionBar.visibility = View.GONE
            return
        }
        selectionBar.visibility = View.VISIBLE
        val p = Ui.palette(this)
        selectionBar.addView(TextView(this).apply {
            text = "${selected.size} selected"
            textSize = Ui.sp(this@FilesActivity, 13.5f)
            setTextColor(p.text)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        selectionBar.addView(iconAction(R.drawable.ic_vm_download, "Download selected") {
            batchDownload()
        })
        selectionBar.addView(iconAction(R.drawable.ic_vm_copy, "Copy selected") {
            batchCopyMove(move = false)
        })
        selectionBar.addView(iconAction(R.drawable.ic_vm_move, "Move selected") {
            batchCopyMove(move = true)
        })
        selectionBar.addView(iconAction(R.drawable.ic_vm_trash, "Delete selected") {
            batchDelete()
        })
        selectionBar.addView(iconAction(R.drawable.ic_vm_close, "Cancel selection") {
            selecting = false; selected.clear(); render()
        })
    }

    // -------------------------------------------------------------- adapter --

    private inner class EntryAdapter : BaseAdapter() {
        private val skeleton: Boolean
            get() = showingEntries().isEmpty() && loading

        fun entryAt(position: Int): Entry? =
            if (skeleton) null else showingEntries().getOrNull(position)

        override fun getCount(): Int {
            val showing = showingEntries().size
            // Defensive: loaded entries must always produce rows.
            if (showing > 0) return showing
            return if (skeleton) 8 else 0
        }

        override fun getItem(position: Int): Any? = entryAt(position)

        override fun getItemId(position: Int): Long =
            entryAt(position)?.fullPath?.hashCode()?.toLong() ?: position.toLong()

        override fun hasStableIds(): Boolean = true

        override fun getView(position: Int, convertView: View?,
                             parent: ViewGroup?): View {
            val p = Ui.palette(this@FilesActivity)
            val row = (convertView as? LinearLayout) ?: buildRow()
            val check = row.getChildAt(0) as CheckBox
            val icon = row.getChildAt(1) as ImageView
            val lock = row.getChildAt(2) as ImageView
            val texts = row.getChildAt(3) as LinearLayout
            val nameView = texts.getChildAt(0) as TextView
            val metaView = texts.getChildAt(1) as TextView
            val dots = row.getChildAt(4) as ImageView
            row.animate().cancel()
            row.animate().withEndAction(null)
            row.clearAnimation()
            row.visibility = View.VISIBLE
            if (skeleton) {
                // Pulsing placeholder rows while the first page loads.
                check.visibility = View.GONE
                icon.visibility = View.INVISIBLE
                lock.visibility = View.GONE
                nameView.text = "▬▬▬▬▬▬▬▬▬▬"
                nameView.setTextColor(p.surfaceStroke)
                metaView.text = "▬▬▬▬▬"
                metaView.setTextColor(p.surfaceStroke)
                dots.visibility = View.INVISIBLE
                row.setBackgroundColor(Color.TRANSPARENT)
                row.alpha = 0.35f
                row.animate().alpha(0.9f).setDuration(650)
                    .withEndAction {
                        if (skeleton) row.animate().alpha(0.35f)
                            .setDuration(650).start()
                    }.start()
                return row
            }
            row.alpha = 1f
            nameView.visibility = View.VISIBLE
            metaView.visibility = View.VISIBLE
            dots.visibility = View.VISIBLE
            val entry = showingEntries()[position]
            check.visibility = if (selecting) View.VISIBLE else View.GONE
            check.isChecked = entry.fullPath in selected
            check.setOnClickListener { toggleSelect(entry) }
            // Type icon only — no thumbnail preview downloads in the
            // list (bandwidth); tapping opens with an external app.
            icon.visibility = View.VISIBLE
            icon.setImageResource(FilesUi.iconFor(entry.name, entry.dir,
                entry.secret))
            icon.imageTintList =
                android.content.res.ColorStateList.valueOf(p.accent)
            lock.visibility = if (entry.secret) View.VISIBLE else View.GONE
            nameView.text = entry.name
            nameView.setTextColor(p.text)
            metaView.text = buildString {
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
            metaView.setTextColor(p.textDim)
            dots.setOnClickListener { entryMenu(entry) }
            // Rows changed by a background refresh flash briefly.
            row.setBackgroundColor(
                if (entry.fullPath in changedPaths)
                    Color.argb(46, Color.red(p.accent),
                        Color.green(p.accent), Color.blue(p.accent))
                else Color.TRANSPARENT)
            return row
        }

        private fun buildRow(): LinearLayout {
            val p = Ui.palette(this@FilesActivity)
            val row = LinearLayout(this@FilesActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = Ui.cdp(this@FilesActivity, 44)
                setPadding(Ui.cdp(this@FilesActivity, 6),
                    Ui.cdp(this@FilesActivity, 3),
                    Ui.cdp(this@FilesActivity, 2),
                    Ui.cdp(this@FilesActivity, 3))
                layoutParams = AbsListView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            row.addView(CheckBox(this@FilesActivity).apply {
                isFocusable = false
            })
            row.addView(FilesUi.iconView(this@FilesActivity,
                R.drawable.ic_vm_file, 34).apply {
                (layoutParams as LinearLayout.LayoutParams)
                    .setMargins(0, 0, Ui.cdp(this@FilesActivity, 4), 0)
                val pad = Ui.cdp(this@FilesActivity, 5)
                setPadding(pad, pad, pad, pad)
            })
            row.addView(FilesUi.iconView(this@FilesActivity,
                R.drawable.ic_vm_lock, 18, p.error).apply {
                visibility = View.GONE
                (layoutParams as LinearLayout.LayoutParams)
                    .setMargins(0, 0, Ui.cdp(this@FilesActivity, 4), 0)
            })
            val texts = LinearLayout(this@FilesActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            texts.addView(TextView(this@FilesActivity).apply {
                textSize = Ui.sp(this@FilesActivity, 14.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            texts.addView(TextView(this@FilesActivity).apply {
                textSize = Ui.sp(this@FilesActivity, 11.5f)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            row.addView(texts)
            row.addView(FilesUi.iconView(this@FilesActivity,
                R.drawable.ic_vm_dots, 22, p.textDim).apply {
                layoutParams = LinearLayout.LayoutParams(
                    Ui.cdp(this@FilesActivity, 38),
                    Ui.cdp(this@FilesActivity, 40))
                setPadding(Ui.cdp(this@FilesActivity, 8),
                    Ui.cdp(this@FilesActivity, 9),
                    Ui.cdp(this@FilesActivity, 8),
                    Ui.cdp(this@FilesActivity, 9))
                contentDescription = "More"
                isClickable = true
                isFocusable = false
            })
            return row
        }
    }

    private fun toggleSelect(entry: Entry) {
        if (entry.fullPath in selected) selected.remove(entry.fullPath)
        else selected.add(entry.fullPath)
        if (selected.isEmpty()) selecting = false
        render()
    }

    // ------------------------------------------------------------- snapshot --

    private fun snapshotDir(): File =
        File(filesDir, "vmfiles-snapshots").apply { mkdirs() }

    private fun snapshotFile(forPath: String): File {
        val key = VmFilesClient.activeLabel(this) + "|" + sortMode +
            "|" + showHidden + "|" + forPath
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(snapshotDir(), "$hash.json")
    }

    private fun saveSnapshot(forPath: String, page: PageData) {
        try {
            val arr = JSONArray()
            for (e in page.entries.take(SNAPSHOT_MAX_ENTRIES)) {
                arr.put(JSONObject()
                    .put("name", e.name).put("dir", e.dir)
                    .put("size", e.size).put("mtime", e.mtime)
                    .put("secret", e.secret))
            }
            snapshotFile(forPath).writeText(JSONObject()
                .put("path", forPath).put("total", page.total)
                .put("at", System.currentTimeMillis())
                .put("etag", page.etag ?: JSONObject.NULL).put("storage", storage?.let { JSONObject()
                    .put("total", it.total).put("used", it.used).put("free", it.free) } ?: JSONObject.NULL)
                .put("entries", arr).toString())
            evictSnapshots()
        } catch (_: Exception) { }
    }

    private fun loadSnapshot(forPath: String): PageData? {
        return try {
            val f = snapshotFile(forPath)
            if (!f.exists()) return null
            val o = JSONObject(f.readText())
            if (o.optString("path") != forPath) return null
            f.setLastModified(System.currentTimeMillis())  // LRU touch
            if (storage == null) FilesUi.parseStorage(o)?.let { storage = it }
            PageData(parseEntries(o.optJSONArray("entries"), forPath),
                o.optInt("total", -1),
                o.optString("etag").ifEmpty { null })
        } catch (_: Exception) { null }
    }

    private fun evictSnapshots() {
        try {
            val files = snapshotDir().listFiles()?.toMutableList()
                ?: return
            var size = files.sumOf { it.length() }
            files.sortBy { it.lastModified() }   // oldest first
            for (f in files) {
                if (size <= SNAPSHOT_CAP_BYTES) break
                size -= f.length()
                f.delete()
            }
        } catch (_: Exception) { }
    }

    // -------------------------------------------------------------- loading --

    private fun navigateTo(target: String) {
        if (searchResults == null && entries.isNotEmpty() &&
            pendingScroll?.first != scrollKey()) scrollMemory.save(scrollKey(),
            baseOffset + listView.firstVisiblePosition, listView.getChildAt(0)?.top ?: 0)
        path = target
        searchResults = null
        searchQuery = ""
        searchError = null
        if (::searchBox.isInitialized) searchBox.setText("")
        selecting = false
        selected.clear()
        baseOffset = 0; nextOffset = null
        pageError = null
        val cached = cache[path] ?: loadSnapshot(path)
        entries.clear()
        if (cached != null) {
            entries.addAll(cached.entries)
            total = cached.total
            currentEtag = cached.etag
            listError = null
        } else {
            total = -1
            currentEtag = null
        }
        pendingScroll = scrollMemory.get(scrollKey())?.let { scrollKey() to it }
        if (pendingScroll == null) listView.setSelection(0)
        render(); restorePendingScroll()
        refresh(background = cached != null)
    }

    private fun listParams(offset: Int, depth: Int): JSONObject =
        JSONObject().put("offset", offset).put("limit", PAGE)
            .put("sort", sortMode).put("show_hidden", showHidden).put("depth", depth)

    /** First page (offset 0) + depth-2 preload of subfolders. When a
     *  snapshot/cache is already on screen this runs in the background
     *  and diffs rows in place; scroll never jumps. */
    private fun refresh(background: Boolean = false) {
        if (!bridgeOn() || !VmFilesClient.hasKey(this)) {
            loading = false
            render()
            return
        }
        val forPath = path
        val etagAtStart = currentEtag
        val manifestEntries = if (baseOffset == 0) entries.take(PAGE).toList() else emptyList()
        val gen = ++refreshGen
        loading = true
        if (!background) listError = null
        render()
        // Watchdog: animation is time-boxed if something wedges.
        handler.postDelayed({
            if (gen == refreshGen && loading) {
                loading = false
                if (entries.isEmpty()) {
                    listError = "Timed out waiting for the watcher."
                } else {
                    statusLine = "Refresh timed out — showing saved list."
                }
                render()
            }
        }, 95_000)
        Thread {
            var error: String? = null
            try {
                val fresh = VmFilesClient.presenceFresh(this)
                handler.post {
                    if (gen == refreshGen) { online = fresh; render() }
                }
                if (fresh) {
                    var r: JSONObject? = null
                    var handled = false
                    // Delta first: unchanged = touch nothing; changed = only
                    // named rows move. Paginated delta is partial: skip it,
                    // the list pages below are the fallback.
                    if (etagAtStart != null && baseOffset == 0 &&
                        (manifestEntries.isNotEmpty() || total == 0)) {
                        try {
                            val manifest = JSONArray()
                            for (e in manifestEntries) manifest.put(
                                JSONObject().put("name", e.name)
                                    .put("dir", e.dir).put("size", e.size)
                                    .put("mtime", e.mtime))
                            val d = VmFilesClient.request(this, "delta",
                                forPath, JSONObject()
                                    .put("sort", sortMode).put("offset", 0)
                                    .put("show_hidden", showHidden)
                                    .put("limit", PAGE)
                                    .put("etag", etagAtStart)
                                    .put("manifest", manifest),
                                timeoutMs = 30_000)
                            val dEtag = d.optString("etag").ifEmpty { etagAtStart }
                            val dTotal = d.optInt("total", total)
                            FilesUi.parseStorage(d)?.let { storage = it }
                            when {
                                d.optBoolean("unchanged") -> {
                                    handled = true
                                    handler.post {
                                        if (gen == refreshGen) {
                                            loading = false
                                            if (path == forPath) {
                                                listError = null
                                                statusLine = ""
                                            }
                                            render(notifyList = false); restorePendingScroll()
                                        }
                                    }
                                }
                                (d.has("added") || d.has("removed") || d.has("changed")) &&
                                    !VmFilesClient.isPaginated(d) -> {
                                    handled = true
                                    val added = parseEntries(
                                        d.optJSONArray("added"), forPath)
                                    val changed = parseEntries(
                                        d.optJSONArray("changed"), forPath)
                                    val removed = mutableListOf<String>()
                                    val ra = d.optJSONArray("removed")
                                    if (ra != null) for (k in 0 until ra.length())
                                        removed.add(ra.optString(k))
                                    handler.post {
                                        if (gen == refreshGen) {
                                            loading = false
                                            if (path == forPath) {
                                                applyDelta(added, removed,
                                                    changed, dTotal, dEtag)
                                                listError = null
                                                pageError = null
                                                statusLine = ""
                                            }
                                            render(); restorePendingScroll()
                                        }
                                    }
                                }
                                d.has("entries") -> r = d  // full page
                            }
                        } catch (_: Exception) {
                            // Old watcher without delta: fall through
                            // to list, still diffed in place below.
                            r = null
                        }
                    }
                    if (!handled) {
                    if (r == null) {
                    try {
                        r = VmFilesClient.request(this, "list", forPath,
                            listParams(0, 2), timeoutMs = 45_000)
                        if ((r.optJSONArray("entries")?.length() ?: 0) == 0 &&
                            (r.optInt("total", 0) > 0)) {
                            r = VmFilesClient.request(this, "list", forPath,
                                listParams(0, 1), timeoutMs = 30_000)
                        }
                    } catch (e: Exception) {
                        r = VmFilesClient.request(this, "list", forPath,
                            listParams(0, 1), timeoutMs = 30_000)
                    }
                    }
                    val firstPage = parseEntries(
                        r.optJSONArray("entries"), forPath)
                    val newTotal = r.optInt("total",
                        if (r.optBoolean("truncated")) -1 else firstPage.size)
                    val newEtag = r.optString("etag").ifEmpty { null }
                    val firstNext = VmFilesClient.nextOffset(r, firstPage.size)
                    FilesUi.parseStorage(r)?.let { storage = it }
                    val children = r.optJSONObject("children")
                    val childEtags = r.optJSONObject("children_etags")
                        ?: r.optJSONObject("etags")
                    if (children != null) {
                        val keys = children.keys()
                        while (keys.hasNext()) {
                            val name = keys.next()
                            val childPath = if (forPath.isEmpty()) name else "$forPath/$name"
                            val childEntries = parseEntries(children.optJSONArray(name), childPath)
                            cache[childPath] = PageData(childEntries,
                                if (childEntries.size < PAGE) childEntries.size else -1,
                                childEtags?.optString(name)?.ifEmpty { null })
                        }
                    }
                    handler.post {
                        if (gen == refreshGen) {
                            loading = false
                            if (path == forPath) {
                                applyFirstPage(firstPage, newTotal, newEtag, firstNext)
                                listError = null
                                pageError = null
                                statusLine = ""
                            }
                            render(); restorePendingScroll()
                        }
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

    /** Merge a fresh first page into what is on screen: rows are
     *  diffed by full path, changed/new rows flash, already-loaded
     *  later pages stay, and the ListView keeps its scroll. */
    private fun applyFirstPage(firstPage: List<Entry>, newTotal: Int,
                               newEtag: String? = null, next: Int? = null) {
        val (firstVisible, topOffset) = pendingOrCurrentScroll()
        val oldByPath = entries.associateBy { it.fullPath }
        changedPaths.clear()
        for (e in firstPage) {
            val old = oldByPath[e.fullPath]
            if (old == null || old.size != e.size ||
                old.mtime != e.mtime || old.dir != e.dir) {
                changedPaths.add(e.fullPath)
            }
        }
        val firstPaths = firstPage.map { it.fullPath }.toSet()
        val tail = if (baseOffset == 0)
            entries.drop(firstPage.size)
                .filter { it.fullPath !in firstPaths }
        else emptyList()
        entries.clear()
        entries.addAll(firstPage)
        entries.addAll(tail)
        baseOffset = 0
        total = newTotal
        if (total >= 0 && entries.size > total) {
            while (entries.size > total) entries.removeAt(entries.lastIndex)
        }
        currentEtag = newEtag
        // Continue from next_offset (trimmed page is short), but kept
        // tail rows already cover past it: fetch beyond the screen only.
        nextOffset = next?.let { if (entries.size <= it) it
            else entries.size.takeIf { sz -> total < 0 || sz < total } }
        cache[path] = PageData(entries.toList(), total, currentEtag)
        saveSnapshot(path, PageData(entries.toList(), total, currentEtag))
        if (::adapter.isInitialized) adapter.notifyDataSetChanged()
        listView.setSelectionFromTop(firstVisible, topOffset)
        flashChanged()
    }

    private fun flashChanged() {
        if (changedPaths.isEmpty()) return
        handler.postDelayed({
            changedPaths.clear()
            if (::adapter.isInitialized) adapter.notifyDataSetChanged()
        }, 1400)
    }

    private fun entryOrder(): Comparator<Entry> = compareByDescending<Entry>
        { it.dir }.then(
        when (sortMode) {
            "date" -> compareByDescending<Entry> { it.mtime }
            "size" -> compareByDescending<Entry> { it.size }
            else -> compareBy<Entry> { it.name.lowercase() }
        })

    /** Apply a watcher delta in place: only the named rows are
     *  removed/inserted/updated, new+changed flash, scroll stays
     *  exactly where it was. No full rebuild. */
    private fun applyDelta(added: List<Entry>, removed: List<String>,
                           changed: List<Entry>, newTotal: Int,
                           newEtag: String?) {
        val (firstVisible, topOffset) = pendingOrCurrentScroll()
        changedPaths.clear()
        if (removed.isNotEmpty()) {
            val gone = removed.toSet()
            entries.removeAll { it.name in gone }
            selected.removeAll { it.substringAfterLast('/') in gone }
        }
        for (e in changed) {
            val idx = entries.indexOfFirst { it.name == e.name }
            if (idx >= 0) entries[idx] = e else entries.add(e)
            changedPaths.add(e.fullPath)
        }
        val order = entryOrder()
        for (e in added) {
            val idx = entries.indexOfFirst { it.name == e.name }
            if (idx >= 0) { entries[idx] = e }
            else {
                var at = entries.indexOfFirst { order.compare(e, it) < 0 }
                if (at < 0) at = entries.size
                entries.add(at, e)
            }
            changedPaths.add(e.fullPath)
        }
        if (newTotal >= 0) total = newTotal
        if (total >= 0 && entries.size > total) {
            while (entries.size > total) entries.removeAt(entries.lastIndex)
        }
        currentEtag = newEtag; nextOffset = null  // boundary shifted; derive
        cache[path] = PageData(entries.toList(), total, currentEtag)
        saveSnapshot(path, PageData(entries.toList(), total, currentEtag))
        if (::adapter.isInitialized) adapter.notifyDataSetChanged()
        listView.setSelectionFromTop(firstVisible, topOffset)
        flashChanged()
    }

    private fun maybeLoadNextPage() {
        if (pageLoading || loading || searchResults != null) return
        if (!bridgeOn() || !VmFilesClient.hasKey(this)) return
        val offset = nextOffset ?: (baseOffset + entries.size)
        if (total >= 0 && offset >= total) return
        if (entries.isEmpty()) return
        pageLoading = true
        render()
        val forPath = path
        val gen = refreshGen
        Thread {
            var error: String? = null
            var page: List<Entry> = emptyList()
            var newTotal = total; var pageNext: Int? = null
            try {
                val r = VmFilesClient.request(this, "list", forPath,
                    listParams(offset, 1), timeoutMs = 30_000)
                page = parseEntries(r.optJSONArray("entries"), forPath)
                newTotal = r.optInt("total", total)
                pageNext = VmFilesClient.nextOffset(r, page.size)
                FilesUi.parseStorage(r)?.let { storage = it }
            } catch (e: Exception) {
                error = e.message ?: "watcher_error"
            }
            handler.post {
                pageLoading = false
                if (gen == refreshGen && path == forPath) {
                    if (error != null) {
                        // Keep shown rows; error line + tap to retry.
                        pageError = error
                    } else {
                        pageError = null
                        val have = entries.map { it.fullPath }.toSet()
                        entries.addAll(page.filter { it.fullPath !in have })
                        if (newTotal >= 0) total = newTotal
                        nextOffset = pageNext
                        if (page.isEmpty()) total = baseOffset + entries.size
                        cache[path] = PageData(entries.toList(), total,
                            currentEtag)
                        saveSnapshot(path, PageData(entries.toList(),
                            total, currentEtag))
                    }
                }
                render(); restorePendingScroll()
            }
        }.start()
    }

    /** Bounded memory window: beyond 20 pages, drop the head pages
     *  far above the viewport. They stay in the snapshot and come
     *  back instantly on scroll-up (restoreWindowHead). */
    private fun trimWindow(firstVisible: Int) {
        if (entries.size <= PAGE * MAX_PAGES_IN_MEMORY) return
        val drop = PAGE * 10
        if (firstVisible < drop + PAGE) return
        val topOffset = listView.getChildAt(0)?.top ?: 0
        repeat(drop) { if (entries.isNotEmpty()) entries.removeAt(0) }
        baseOffset += drop
        adapter.notifyDataSetChanged()
        listView.setSelectionFromTop(firstVisible - drop, topOffset)
        render()
    }

    private fun restoreWindowHead() {
        val snap = loadSnapshot(path) ?: return
        val head = snap.entries.take(baseOffset)
        if (head.isEmpty()) { baseOffset = 0; return }
        val firstVisible = listView.firstVisiblePosition
        val topOffset = listView.getChildAt(0)?.top ?: 0
        entries.addAll(0, head)
        baseOffset = 0
        adapter.notifyDataSetChanged()
        listView.setSelectionFromTop(firstVisible + head.size, topOffset)
        render()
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
            var truncated = false
            try {
                val r = VmFilesClient.request(this, "search", "",
                    JSONObject().put("query", q).put("max", 200).put("show_hidden", showHidden),
                    timeoutMs = 30_000)
                val arr = r.optJSONArray("results")
                val list = mutableListOf<Entry>()
                if (arr != null) for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (!showHidden && (o.optBoolean("secret") || o.optString("name").startsWith("."))) continue
                    list.add(Entry(o.optString("name"),
                        o.optBoolean("dir"), o.optLong("size"),
                        o.optLong("mtime"), o.optBoolean("secret"),
                        o.optString("path")))
                }
                results = list
                truncated = r.optBoolean("truncated") || VmFilesClient.isPaginated(r)
            } catch (e: Exception) {
                error = e.message ?: "search_failed"
            }
            handler.post {
                searchBusy = false
                if (searchQuery == q) {
                    searchResults = results ?: emptyList()
                    searchError = error
                    statusLine = if (truncated)
                        "Search shows the first ${results?.size ?: 0} matches." else ""
                }
                render()
            }
        }.start()
    }

    private fun toggleHidden() {
        showHidden = !showHidden; cache.clear()  // pages are flag-specific
        entries.clear(); total = -1; baseOffset = 0; nextOffset = null
        pageError = null; currentEtag = null
        loadSnapshot(path)?.let { snap -> entries.addAll(snap.entries)
            total = snap.total; currentEtag = snap.etag }
        listView.setSelection(0); render()
        refresh(background = entries.isNotEmpty())
        if (searchQuery.length >= 2) runSearch()
    }

    private fun setSort(mode: String) {
        if (mode == sortMode) return
        sortMode = mode
        // Server-side sort: pagination restarts from page one.
        entries.clear()
        total = -1
        baseOffset = 0; nextOffset = null
        pageError = null
        currentEtag = null
        loadSnapshot(path)?.let { snap ->
            entries.addAll(snap.entries)
            total = snap.total
            currentEtag = snap.etag
        }
        listView.setSelection(0)
        render()
        refresh(background = entries.isNotEmpty())
    }

    private fun sortMenu() {
        FilesUi.bottomSheet(this, "Sort by", null, listOf(
            FilesUi.MenuItem(R.drawable.ic_vm_sort_name, "Name") { setSort("name") },
            FilesUi.MenuItem(R.drawable.ic_vm_clock, "Date, newest first") {
                setSort("date") },
            FilesUi.MenuItem(R.drawable.ic_vm_ruler, "Size, largest first") {
                setSort("size") }))
    }

    // -------------------------------------------------------------- actions --

    private fun openEntry(entry: Entry) {
        if (entry.dir) navigateTo(entry.fullPath) else viewEntry(entry)
    }

    private fun entryMenu(entry: Entry) {
        val items = mutableListOf(
            FilesUi.MenuItem(R.drawable.ic_vm_eye, "View") { viewEntry(entry) },
            FilesUi.MenuItem(R.drawable.ic_vm_download, "Download") { pickDownload(entry) })
        if (!entry.dir) items += FilesUi.MenuItem(R.drawable.ic_vm_open_with, "Open with") {
            viewEntry(entry)
        }
        if (!entry.secret) {
            items += FilesUi.MenuItem(R.drawable.ic_vm_rename, "Rename") { renameEntry(entry) }
            items += FilesUi.MenuItem(R.drawable.ic_vm_copy, "Copy") {
                openPicker(listOf(entry), move = false)
            }
            items += FilesUi.MenuItem(R.drawable.ic_vm_move, "Move") {
                openPicker(listOf(entry), move = true)
            }
            if (!entry.dir) items += FilesUi.MenuItem(R.drawable.ic_vm_edit, "Edit") {
                editEntry(entry)
            }
            items += FilesUi.MenuItem(R.drawable.ic_vm_trash, "Delete", danger = true) {
                deleteEntries(listOf(entry))
            }
        }
        items += FilesUi.MenuItem(R.drawable.ic_vm_details, "Details") { detailsEntry(entry) }
        FilesUi.bottomSheet(this, entry.name,
            if (entry.secret)
                "Secret file — view and download only."
            else entry.fullPath,
            items,
            headerIcon = FilesUi.iconFor(entry.name, entry.dir,
                entry.secret))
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
                if (entry.secret) append(" · secret")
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

    /** Tap a file: no in-app viewer — download it plus neighbouring
     *  same-extension files from this folder into cache, then open
     *  it in an external app (chooser by MIME type) so Next/Prev
     *  works inside that app over the cached neighbours. */
    private fun viewEntry(entry: Entry) {
        if (entry.dir) { openEntry(entry); return }
        val parent = entry.fullPath.substringBeforeLast('/', "")
        val ext = FilesUi.ext(entry.name)
        val siblings = showingEntries().filter {
            !it.dir && FilesUi.ext(it.name) == ext &&
                it.fullPath.substringBeforeLast('/', "") == parent
        }.ifEmpty { listOf(entry) }
        val idx = siblings.indexOfFirst { it.fullPath == entry.fullPath }
            .coerceAtLeast(0)
        startActivity(Intent(this, OpenWithActivity::class.java).apply {
            putExtra("names", siblings.map { it.name }.toTypedArray())
            putExtra("paths", siblings.map { it.fullPath }.toTypedArray())
            putExtra("sizes", siblings.map { it.size }.toLongArray())
            putExtra("index", idx)
            putExtra("folder", parent)
            putExtra("account", VmFilesClient.activeLabel(this@FilesActivity))
        })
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
                        invalidateCache()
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
                invalidateCache()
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
                invalidateCache()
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
                    invalidateCache()
                }) {
                    selecting = false
                    selected.clear()
                    refresh()
                }
            }, "Cancel", {})
    }

    // ------------------------------------------------------------ selection --

    private fun selectedEntries(): List<Entry> {
        val showing = showingEntries()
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
            invalidateCache()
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
                        var lane = ""
                        VmFilesClient.downloadToStream(
                            this, entry.fullPath, it,
                            onStatus = { lane = " ($it)" }) { done, total ->
                            handler.post {
                                statusLine = "Downloading ${entry.name}$lane: " +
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
                            var lane = ""
                            VmFilesClient.downloadToStream(
                                this, entry.fullPath, it,
                                onStatus = { lane = " ($it)" },
                                forceDrive = VmFilesClient.aggregateForceDrive(files.map { f -> f.size })) { done, total ->
                                handler.post {
                                    statusLine =
                                        "Downloading ${entry.name}$lane: " +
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
                    onStatus = { lane ->
                        handler.post {
                            statusLine = "Uploading $name ($lane)…"
                            render()
                        }
                    },
                    onProgress = { done, total ->
                        handler.post {
                            statusLine = "Uploading $name: " +
                                FilesUi.fmtSize(done) + " / " +
                                FilesUi.fmtSize(total)
                            render()
                        }
                    })
                statusLine = "Uploaded $name."
                invalidateCache()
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
