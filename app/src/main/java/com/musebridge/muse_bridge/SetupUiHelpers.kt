package com.musebridge.muse_bridge

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast

/** Shared UI helpers extracted from SetupActivity to keep file size bounded. */
object SetupUiHelpers {

    fun copy(ctx: Context, label: String, value: String) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(ctx, "Copied", Toast.LENGTH_SHORT).show()
    }

    fun guideImage(ctx: Context, card: LinearLayout, res: Int, caption: String) {
        val iv = ImageView(ctx).apply {
            setImageResource(res)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, Ui.dp(ctx, 8), 0, Ui.dp(ctx, 4))
            }
        }
        card.addView(iv)
        Ui.text(card, caption, 13.5f, Ui.palette(ctx).text)
    }

    fun stepHead(ctx: Context, card: LinearLayout, done: Boolean, title: String) {
        val p = Ui.palette(ctx)
        Ui.text(card, (if (done) "●  " else "○  ") + title, 17f,
            if (done) p.success else p.text, bold = true)
    }

    fun fmtDate(ms: Long): String =
        if (ms == 0L) "date not recorded (saved before dates were kept)"
        else java.text.SimpleDateFormat("dd MMM yyyy, h:mm a",
            java.util.Locale.US).format(java.util.Date(ms))
}
