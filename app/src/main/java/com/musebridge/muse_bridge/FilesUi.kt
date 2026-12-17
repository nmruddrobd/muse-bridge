package com.musebridge.muse_bridge

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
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

    fun iconFor(name: String, dir: Boolean, secret: Boolean): String {
        if (secret) return "🔒"
        if (dir) return "📁"
        return when (ext(name)) {
            "png", "jpg", "jpeg", "gif", "webp", "bmp", "svg" -> "🖼"
            "mp4", "mkv", "webm", "mov", "avi" -> "🎬"
            "mp3", "wav", "ogg", "m4a", "flac" -> "🎵"
            "pdf" -> "📕"
            "zip", "tar", "gz", "xz", "7z", "rar" -> "🗜"
            "apk" -> "📦"
            "kt", "java", "py", "js", "ts", "html", "css", "json", "sh",
            "c", "cpp", "h", "rs", "go", "xml", "gradle", "kts" -> "💻"
            "md", "txt", "log", "srt", "csv" -> "📄"
            "blend" -> "🧊"
            "glb", "gltf", "obj", "stl" -> "🧩"
            else -> "📄"
        }
    }

    fun fmtSize(size: Long): String = when {
        size < 1024 -> "$size B"
        size < 1024 * 1024 -> "%.1f KB".format(size / 1024.0)
        size < 1024L * 1024 * 1024 -> "%.1f MB".format(size / 1048576.0)
        else -> "%.2f GB".format(size / 1073741824.0)
    }

    fun fmtDate(mtime: Long): String =
        if (mtime <= 0) "" else SimpleDateFormat("d MMM yyyy, HH:mm", Locale.US)
            .format(Date(mtime * 1000))

    data class MenuItem(
        val icon: String, val label: String,
        val danger: Boolean = false, val action: () -> Unit
    )

    /** Bottom sheet in the app palette: header with type icon + name,
     *  icon rows, danger row in error colour. */
    fun bottomSheet(activity: Activity, title: String, subtitle: String?,
                    items: List<MenuItem>,
                    onDismiss: (() -> Unit)? = null) {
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
        card.addView(TextView(activity).apply {
            text = title
            textSize = Ui.sp(activity, 17f)
            setTextColor(p.text)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 2
        })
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
            row.addView(TextView(activity).apply {
                text = item.icon
                textSize = Ui.sp(activity, 18f)
                setPadding(0, 0, Ui.cdp(activity, 14), 0)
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
