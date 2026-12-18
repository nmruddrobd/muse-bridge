package com.musebridge.muse_bridge

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Shared Muse manager UI pieces: type icons, formatting, and the
 *  app-styled bottom-sheet menu (never the stock Android dialog look). */
object FilesUi {

    fun ext(name: String): String =
        name.lowercase().substringAfterLast('.', "")

    fun isImage(name: String): Boolean =
        ext(name) in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")

    fun isVideo(name: String): Boolean =
        ext(name) in setOf("mp4", "mkv", "webm", "mov", "avi", "3gp", "m4v")

    fun isAudio(name: String): Boolean =
        ext(name) in setOf("mp3", "wav", "ogg", "m4a", "flac", "aac", "opus")

    fun isText(name: String): Boolean = ext(name) in setOf(
        "md", "txt", "log", "srt", "csv", "json", "xml", "html", "css",
        "js", "ts", "kt", "kts", "java", "py", "sh", "c", "cpp", "h",
        "rs", "go", "gradle", "toml", "yaml", "yml", "ini", "properties")

    /** MIME type from extension, for the Open-with chooser. */
    fun mimeFor(name: String): String = when (ext(name)) {
        "png" -> "image/png"; "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"; "webp" -> "image/webp"
        "bmp" -> "image/bmp"; "svg" -> "image/svg+xml"
        "mp4", "m4v" -> "video/mp4"; "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"; "mov" -> "video/quicktime"
        "avi" -> "video/x-msvideo"; "3gp" -> "video/3gpp"
        "mp3" -> "audio/mpeg"; "wav" -> "audio/wav"
        "ogg", "opus" -> "audio/ogg"; "m4a" -> "audio/mp4"
        "flac" -> "audio/flac"; "aac" -> "audio/aac"
        "pdf" -> "application/pdf"
        "zip" -> "application/zip"
        "apk" -> "application/vnd.android.package-archive"
        "json" -> "application/json"
        "html" -> "text/html"; "css" -> "text/css"
        "csv" -> "text/csv"; "xml" -> "text/xml"
        else -> if (isText(name)) "text/plain"
            else "application/octet-stream"
    }

    /** Type icon as a vector drawable (no emoji anywhere in the
     *  Muse manager UI); tinted by the caller. Secret is shown as a
     *  separate lock badge so folder/file type stays visible. */
    fun iconFor(name: String, dir: Boolean, secret: Boolean): Int {
        if (dir) return R.drawable.ic_vm_folder
        return when (ext(name)) {
            "png", "jpg", "jpeg", "gif", "webp", "bmp", "svg" ->
                R.drawable.ic_vm_image
            "mp4", "mkv", "webm", "mov", "avi", "3gp", "m4v" ->
                R.drawable.ic_vm_video
            "mp3", "wav", "ogg", "m4a", "flac", "aac", "opus" ->
                R.drawable.ic_vm_audio
            "pdf" -> R.drawable.ic_vm_pdf
            "zip", "tar", "gz", "xz", "7z", "rar" ->
                R.drawable.ic_vm_archive
            "apk" -> R.drawable.ic_vm_package
            "kt", "java", "py", "js", "ts", "html", "css", "json", "sh",
            "c", "cpp", "h", "rs", "go", "xml", "gradle", "kts" ->
                R.drawable.ic_vm_code
            "blend", "glb", "gltf", "obj", "stl" -> R.drawable.ic_vm_cube
            "md", "txt", "log", "srt", "csv" -> R.drawable.ic_vm_text
            else -> R.drawable.ic_vm_file
        }
    }

    /** Tinted vector icon view. */
    fun iconView(activity: Activity, iconRes: Int, sizeDp: Int = 22,
                 color: Int? = null): ImageView {
        val p = Ui.palette(activity)
        return ImageView(activity).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(color ?: p.accent)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            layoutParams = LinearLayout.LayoutParams(
                Ui.cdp(activity, sizeDp), Ui.cdp(activity, sizeDp))
        }
    }

    fun fmtSize(size: Long): String = when {
        size < 1024 -> "$size B"
        size < 1024 * 1024 -> "%.1f KB".format(size / 1024.0)
        size < 1024L * 1024 * 1024 -> "%.1f MB".format(size / 1048576.0)
        size < 1024L * 1024 * 1024 * 1024 ->
            "%.1f GB".format(size / 1073741824.0)
        else -> "%.2f TB".format(size / 1099511627776.0)
    }

    /** VM storage from watcher list/delta results:
     *  storage:{total,used,free} in bytes (any field may be absent). */
    data class StorageInfo(val total: Long, val used: Long, val free: Long)

    fun parseStorage(result: JSONObject?): StorageInfo? {
        val o = result?.optJSONObject("storage") ?: return null
        val total = o.optLong("total", -1)
        var used = o.optLong("used", -1)
        var free = o.optLong("free", -1)
        if (used < 0 && total >= 0 && free >= 0) used = total - free
        if (free < 0 && total >= 0 && used >= 0) free = total - used
        if (total < 0 && used < 0 && free < 0) return null
        return StorageInfo(total, used, free)
    }

    /** Compact top-bar size text, e.g. "12.4G free" — short enough
     *  that count + storage always fit beside the icon buttons. */
    fun fmtStorage(info: StorageInfo?): String? {
        fun short(v: Long) = fmtSize(v).replace(" GB", "G")
            .replace(" MB", "M").replace(" TB", "T").replace(" KB", "K")
        return when {
            info == null -> null
            info.free >= 0 -> "${short(info.free)} free"
            info.used >= 0 && info.total > 0 ->
                "${short(info.used)}/${short(info.total)}"
            info.total >= 0 -> short(info.total)
            else -> null
        }
    }

    /** Per-folder scroll memory (absolute first-visible + top offset),
     *  so Back/breadcrumb returns to the exact row, not the top. */
    class ScrollMemory {
        private val map = mutableMapOf<String, Pair<Int, Int>>()
        fun save(key: String, first: Int, top: Int) { map[key] = first to top }
        fun get(key: String): Pair<Int, Int>? = map[key]
    }

    /** Soft rounded icon button for the compact action row. */
    fun iconButton(activity: Activity, iconRes: Int, description: String,
                   onClick: () -> Unit): ImageView {
        val p = Ui.palette(activity)
        return ImageView(activity).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(p.accent)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(Ui.cdp(activity, 7), Ui.cdp(activity, 7),
                Ui.cdp(activity, 7), Ui.cdp(activity, 7))
            contentDescription = description
            background = Ui.rounded(activity, p.surface, 12, p.surfaceStroke)
            layoutParams = LinearLayout.LayoutParams(
                Ui.cdp(activity, 36), Ui.cdp(activity, 36)).apply {
                setMargins(Ui.cdp(activity, 2), Ui.cdp(activity, 3),
                    Ui.cdp(activity, 2), Ui.cdp(activity, 3))
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            setOnLongClickListener {
                Toast.makeText(activity, contentDescription,
                    Toast.LENGTH_SHORT).show()
                true
            }
        }
    }

    /** Subtle pill container (status dot + account, current crumb). */
    fun pill(activity: Activity, fill: Int? = null): LinearLayout {
        val p = Ui.palette(activity)
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = Ui.rounded(activity, fill ?: p.surface, 999,
                p.surfaceStroke)
            setPadding(Ui.cdp(activity, 9), Ui.cdp(activity, 3),
                Ui.cdp(activity, 10), Ui.cdp(activity, 3))
        }
    }

    /** One top-bar action; icon/label are providers so stateful
     *  actions (hide toggle, sort mode) always show current values,
     *  in the row and in the overflow menu alike. Lower priority
     *  number = kept in the row longer on narrow screens. */
    data class BarAction(
        val icon: () -> Int, val label: () -> String,
        val priority: Int,
        val visible: () -> Boolean = { true },
        val action: () -> Unit
    )

    /** Responsive icon action row: as many buttons as fit stay in
     *  one line (highest priority first), the rest move behind a
     *  right-side chevron arrow that opens them vertically as an
     *  app-styled bottom sheet (icon + label rows). Trailing views
     *  (loading spinner + size text) are always visible on the
     *  right. Recomputed in onMeasure, so rotation/resize and
     *  size-text changes re-fit automatically. */
    class OverflowBar(
        private val activity: Activity,
        private val actions: List<BarAction>,
        private val trailing: List<View>
    ) : LinearLayout(activity) {

        private val buttons = actions.map { a ->
            iconButton(activity, a.icon(), a.label(), a.action)
        }
        private val overflowButton =
            iconButton(activity, R.drawable.ic_vm_chevron_right,
                "More actions") { showOverflow() }
        private var overflowed: List<BarAction> = emptyList()

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Ui.cdp(activity, 10), 0, Ui.cdp(activity, 10), 0)
            buttons.forEach { addView(it) }
            overflowButton.visibility = GONE
            addView(overflowButton)
            addView(View(activity).apply {
                layoutParams = LayoutParams(0, 1, 1f)
            })
            trailing.forEach { addView(it) }
        }

        /** Refresh stateful icon/labels in place (hide toggle, sort). */
        fun refreshLabels() {
            actions.forEachIndexed { i, a ->
                buttons[i].setImageResource(a.icon())
                buttons[i].contentDescription = a.label()
            }
            requestLayout()
        }

        private fun showOverflow() {
            if (overflowed.isEmpty()) return
            bottomSheet(activity, "More actions", null,
                overflowed.map { a ->
                    MenuItem(a.icon(), a.label(), action = a.action)
                })
        }

        override fun onMeasure(widthSpec: Int, heightSpec: Int) {
            val available = MeasureSpec.getSize(widthSpec)
            if (available > 0) fit(available)
            super.onMeasure(widthSpec, heightSpec)
        }

        private fun outerWidth(view: View): Int {
            val lp = view.layoutParams as? MarginLayoutParams
            return view.measuredWidth + (lp?.leftMargin ?: 0) +
                (lp?.rightMargin ?: 0)
        }

        private fun fit(available: Int) {
            // Reserve the trailing spinner + size first: always visible.
            // Clear any earlier narrow-screen cap before measuring, so
            // rotating back to a wider screen restores the full text.
            (trailing.lastOrNull() as? TextView)?.let {
                if (it.maxWidth != Int.MAX_VALUE) it.maxWidth = Int.MAX_VALUE
            }
            var trailingWidth = 0
            for (view in trailing) {
                view.measure(
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                trailingWidth += outerWidth(view)
            }
            // On very narrow screens cap the size text (it ellipsizes)
            // so at least the arrow and top-priority icons still fit.
            val trailingCap = available * 75 / 100
            if (trailingWidth > trailingCap) {
                val last = trailing.lastOrNull() as? TextView
                if (last != null) {
                    val others = trailingWidth - outerWidth(last)
                    val maxW = (trailingCap - others).coerceAtLeast(0)
                    if (last.maxWidth != maxW) last.maxWidth = maxW
                    trailingWidth = trailingCap
                }
            }
            val slot = Ui.cdp(activity, 40)  // 36dp button + margins
            val inner = available - paddingLeft - paddingRight -
                trailingWidth
            val maxButtons = (inner / slot).coerceAtLeast(0)
            val visibleIdx = actions.indices.filter { actions[it].visible() }
            val kept: Set<Int> = if (maxButtons >= visibleIdx.size) {
                visibleIdx.toSet()
            } else {
                // One slot goes to the chevron arrow itself.
                val keepCount = (maxButtons - 1).coerceAtLeast(0)
                visibleIdx
                    .sortedBy { actions[it].priority }
                    .take(keepCount).toSet()
            }
            overflowed = visibleIdx.filter { it !in kept }
                .map { actions[it] }
            buttons.forEachIndexed { i, button ->
                val want = if (i in kept) VISIBLE else GONE
                if (button.visibility != want) button.visibility = want
            }
            val arrowWant = if (overflowed.isEmpty()) GONE else VISIBLE
            if (overflowButton.visibility != arrowWant) {
                overflowButton.visibility = arrowWant
            }
        }
    }

    fun fmtDate(mtime: Long): String =
        if (mtime <= 0) "" else SimpleDateFormat("d MMM yyyy, HH:mm", Locale.US)
            .format(Date(mtime * 1000))

    data class MenuItem(
        val icon: Int, val label: String,
        val danger: Boolean = false, val action: () -> Unit
    )

    /** Bottom sheet in the app palette: header with type icon + name,
     *  icon rows, danger row in error colour. */
    fun bottomSheet(activity: Activity, title: String, subtitle: String?,
                    items: List<MenuItem>,
                    onDismiss: (() -> Unit)? = null,
                    headerIcon: Int? = null) {
        val p = Ui.palette(activity)
        val dlg = Dialog(activity)
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(activity, p.surface, 24, p.surfaceStroke)
            setPadding(Ui.cdp(activity, 20), Ui.cdp(activity, 16),
                Ui.cdp(activity, 20), Ui.cdp(activity, 18))
        }
        card.addView(View(activity).apply {
            background = Ui.rounded(activity, p.surfaceStroke, 3)
            layoutParams = LinearLayout.LayoutParams(
                Ui.cdp(activity, 44), Ui.cdp(activity, 4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, 0, 0, Ui.cdp(activity, 14))
            }
        })
        val titleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (headerIcon != null) {
            titleRow.addView(iconView(activity, headerIcon, 24).apply {
                layoutParams = LinearLayout.LayoutParams(
                    Ui.cdp(activity, 24), Ui.cdp(activity, 24)).apply {
                    setMargins(0, 0, Ui.cdp(activity, 10), 0)
                }
            })
        }
        titleRow.addView(TextView(activity).apply {
            text = title
            textSize = Ui.sp(activity, 17f)
            setTextColor(p.text)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 2
        })
        card.addView(titleRow)
        if (!subtitle.isNullOrBlank()) {
            card.addView(TextView(activity).apply {
                text = subtitle
                textSize = Ui.sp(activity, 13f)
                setTextColor(p.textDim)
                setPadding(0, Ui.dp(activity, 3), 0, Ui.dp(activity, 6))
            })
        }
        val scroll = ScrollView(activity)
        val rows = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(rows)
        for (item in items) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(Ui.cdp(activity, 6), Ui.cdp(activity, 12),
                    Ui.cdp(activity, 6), Ui.cdp(activity, 12))
                isClickable = true
                setOnClickListener {
                    // Action first: onDismiss must not race a chosen item.
                    item.action()
                    dlg.dismiss()
                }
            }
            row.addView(iconView(activity, item.icon, 22,
                if (item.danger) p.error else p.accent).apply {
                layoutParams = LinearLayout.LayoutParams(
                    Ui.cdp(activity, 22), Ui.cdp(activity, 22)).apply {
                    setMargins(0, 0, Ui.cdp(activity, 14), 0)
                }
            })
            row.addView(TextView(activity).apply {
                text = item.label
                textSize = Ui.sp(activity, 15.5f)
                setTextColor(if (item.danger) p.error else p.text)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            })
            rows.addView(row)
        }
        card.addView(scroll)
        dlg.setContentView(card)
        dlg.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT)
            attributes = attributes.apply {
                horizontalMargin = 0f
                verticalMargin = 0f
            }
        }
        if (onDismiss != null) dlg.setOnDismissListener { onDismiss() }
        dlg.show()
    }

    /** App-styled dialog with arbitrary content (image viewer, progress). */
    fun contentDialog(activity: Activity, title: String, content: View,
                      positive: String = "OK",
                      onPositive: (() -> Unit)? = null,
                      negative: String? = null,
                      onNegative: (() -> Unit)? = null,
                      cancelable: Boolean = true): Dialog {
        val p = Ui.palette(activity)
        val dlg = Dialog(activity)
        dlg.setCancelable(cancelable)
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(activity, p.surface, 22, p.surfaceStroke)
            setPadding(Ui.cdp(activity, 20), Ui.cdp(activity, 18),
                Ui.cdp(activity, 20), Ui.cdp(activity, 14))
        }
        card.addView(TextView(activity).apply {
            text = title
            textSize = Ui.sp(activity, 17f)
            setTextColor(p.text)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(0, 0, 0, Ui.dp(activity, 10))
            maxLines = 2
        })
        card.addView(content)
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, Ui.dp(activity, 12), 0, 0)
        }
        if (negative != null) {
            row.addView(android.widget.Button(activity).apply {
                text = negative; isAllCaps = false
                textSize = Ui.sp(activity, 14f)
                setTextColor(p.textDim)
                background = Ui.rounded(activity, Color.TRANSPARENT, 12, p.textDim)
                minHeight = Ui.cdp(activity, 44)
                minimumHeight = Ui.cdp(activity, 44)
                setOnClickListener { dlg.dismiss(); onNegative?.invoke() }
            })
        }
        row.addView(android.widget.Button(activity).apply {
            text = positive; isAllCaps = false
            textSize = Ui.sp(activity, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(p.onAccent)
            background = Ui.rounded(activity, p.accent, 12, p.accent)
            minHeight = Ui.cdp(activity, 44)
            minimumHeight = Ui.cdp(activity, 44)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(Ui.dp(activity, 10), 0, 0, 0) }
            setOnClickListener { dlg.dismiss(); onPositive?.invoke() }
        })
        card.addView(row)
        val scroll = ScrollView(activity).apply { addView(card) }
        dlg.setContentView(scroll)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.show()
        return dlg
    }
}
