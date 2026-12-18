package com.musebridge.muse_bridge

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.security.MessageDigest

/** Tap a file in Muse manager: NO in-app viewer. The tapped file
 *  plus neighbouring same-extension files from the same folder
 *  (bounded window, cached files reused) download into
 *  cacheDir/vmfiles-open/<account+folder>/ under their real names,
 *  then the tapped file opens via an ACTION_VIEW chooser (apps
 *  suggested by MIME type from the extension). Gallery/player apps
 *  that browse the containing folder or the granted URI list can
 *  then Next/Prev through the cached neighbours inside that app.
 *  Honest limit: an external app that only opens the single URI
 *  and never looks at neighbours will not offer Next — Android has
 *  no API to force playlist behaviour on another app.
 *  Secret files: view/download only, unchanged (this is the view). */
class OpenWithActivity : Activity() {

    private data class Item(val name: String, val path: String,
                            val size: Long)

    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var cancelled = false
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar

    companion object {
        private const val WINDOW = 20  // neighbours each side
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val names = intent.getStringArrayExtra("names") ?: emptyArray()
        val paths = intent.getStringArrayExtra("paths") ?: emptyArray()
        val sizes = intent.getLongArrayExtra("sizes") ?: LongArray(0)
        val items = mutableListOf<Item>()
        for (i in names.indices) {
            if (i >= paths.size) break
            items.add(Item(names[i], paths[i], sizes.getOrElse(i) { 0L }))
        }
        if (items.isEmpty()) { finish(); return }
        val index = intent.getIntExtra("index", 0)
            .coerceIn(0, items.lastIndex)
        val folder = intent.getStringExtra("folder") ?: ""
        val account = intent.getStringExtra("account") ?: "Muse"
        buildUi(items[index].name)
        downloadAndOpen(items, index, folder, account)
    }

    private fun buildUi(name: String) {
        val p = Ui.palette(this)
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(p.bgBottom)
            setPadding(Ui.cdp(this@OpenWithActivity, 28), 0,
                Ui.cdp(this@OpenWithActivity, 28), 0)
        }
        page.addView(FilesUi.iconView(this,
            FilesUi.iconFor(name, false, false), 64).apply {
            layoutParams = LinearLayout.LayoutParams(
                Ui.cdp(this@OpenWithActivity, 64),
                Ui.cdp(this@OpenWithActivity, 64)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        })
        page.addView(TextView(this).apply {
            text = name
            textSize = Ui.sp(this@OpenWithActivity, 16f)
            setTextColor(p.text)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, Ui.cdp(this@OpenWithActivity, 12), 0,
                Ui.cdp(this@OpenWithActivity, 6))
        })
        status = TextView(this).apply {
            text = "Preparing…"
            textSize = Ui.sp(this@OpenWithActivity, 13.5f)
            setTextColor(p.textDim)
            gravity = Gravity.CENTER
        }
        page.addView(status)
        progress = ProgressBar(this, null,
            android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(0, Ui.cdp(this@OpenWithActivity, 16), 0,
                    Ui.cdp(this@OpenWithActivity, 16))
            }
        }
        page.addView(progress)
        page.addView(Button(this).apply {
            text = "Cancel"
            isAllCaps = false
            textSize = Ui.sp(this@OpenWithActivity, 14f)
            setTextColor(p.accent)
            background = Ui.rounded(this@OpenWithActivity,
                p.surface, 12, p.surfaceStroke)
            minHeight = Ui.cdp(this@OpenWithActivity, 44)
            minimumHeight = Ui.cdp(this@OpenWithActivity, 44)
            setPadding(Ui.cdp(this@OpenWithActivity, 22), 0,
                Ui.cdp(this@OpenWithActivity, 22), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
            setOnClickListener {
                cancelled = true
                status.text = "Cancelling…"
            }
        })
        setContentView(page)
    }

    private fun cacheDirFor(account: String, folder: String): File {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest("$account|$folder".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(20)
        return File(File(cacheDir, "vmfiles-open"), hash)
            .apply { mkdirs() }
    }

    private fun downloadAndOpen(items: List<Item>, index: Int,
                                folder: String, account: String) {
        val from = maxOf(0, index - WINDOW)
        val to = minOf(items.lastIndex, index + WINDOW)
        val window = items.subList(from, to + 1)
        val tapped = items[index]
        Thread {
            val dir = cacheDirFor(account, folder)
            val ready = mutableListOf<Pair<Item, File>>()
            var tappedFile: File? = null
            var error: String? = null
            // Tapped file first, then neighbours outward, so Cancel
            // still leaves the main file ready earliest.
            val order = window.sortedBy {
                kotlin.math.abs(items.indexOf(it) - index)
            }
            // Aggregate routing: the whole window's bytes decide
            // the lane, not each file alone (500 KB Drive rule).
            // Cached neighbours travel nowhere, so they do not
            // count; any unknown size forces Drive for all.
            val forceDrive = VmFilesClient.aggregateForceDrive(
                window.filter { item ->
                    val cached = File(dir, item.name)
                    !(cached.isFile && item.size > 0 &&
                        cached.length() == item.size)
                }.map { it.size })
            var doneCount = 0
            for (item in order) {
                if (cancelled) break
                // Real filename in cache (extension intact for the
                // chooser and for folder-browsing apps); only path
                // separators are impossible in a name already.
                val dest = File(dir, item.name)
                try {
                    if (!(dest.isFile && item.size > 0 &&
                            dest.length() == item.size)) {
                        handler.post {
                            status.text = "Downloading ${item.name}" +
                                " (${doneCount + 1} of ${window.size})…"
                        }
                        val tmp = File(dir, item.name + ".part")
                        tmp.outputStream().use { out ->
                            VmFilesClient.downloadToStream(
                                this, item.path, out,
                                forceDrive = forceDrive,
                                onStatus = { lane ->
                                    handler.post {
                                        status.text = "Downloading " +
                                            "${item.name} ($lane)…"
                                    }
                                }) { got, all ->
                                if (all > 0) handler.post {
                                    val overall = (doneCount * 100 +
                                        (got * 100 / all).toInt()) /
                                        window.size
                                    progress.progress = overall
                                }
                            }
                        }
                        if (dest.exists()) dest.delete()
                        if (!tmp.renameTo(dest)) {
                            throw IllegalStateException(
                                "Could not save ${item.name}")
                        }
                    }
                    ready.add(item to dest)
                    if (item.path == tapped.path) tappedFile = dest
                } catch (e: Exception) {
                    if (item.path == tapped.path) {
                        error = e.message ?: "download failed"
                        break
                    }
                    // A neighbour failing must not block opening.
                }
                doneCount++
                handler.post {
                    progress.progress = doneCount * 100 / window.size
                }
            }
            handler.post {
                when {
                    cancelled -> finish()
                    error != null || tappedFile == null -> {
                        Toast.makeText(this,
                            error ?: "Download failed.",
                            Toast.LENGTH_LONG).show()
                        finish()
                    }
                    else -> openChooser(tapped, tappedFile!!, ready)
                }
            }
        }.start()
    }

    private fun openChooser(tapped: Item, file: File,
                            ready: List<Pair<Item, File>>) {
        val uri = VmFilesProvider.uriFor(this, file)
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, FilesUi.mimeFor(tapped.name))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            // Grant read on every cached neighbour too, so apps that
            // accept a URI list can Next through them.
            val clip = ClipData.newRawUri(tapped.name, uri)
            for ((item, neighbour) in ready) {
                if (neighbour != file) {
                    clip.addItem(ClipData.Item(
                        VmFilesProvider.uriFor(this@OpenWithActivity,
                            neighbour)))
                }
            }
            clipData = clip
        }
        try {
            startActivity(Intent.createChooser(
                view, "Open ${tapped.name} with"))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "No app found for this file type.",
                Toast.LENGTH_LONG).show()
        }
        finish()
    }
}
