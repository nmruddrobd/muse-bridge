package com.musebridge.muse_bridge

import android.app.Activity
import android.graphics.Color
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Tiny programmatic-UI helpers — no AndroidX, no layout XML,
 *  so the APK carries nothing it does not use. */
object Ui {
    val TEAL = Color.rgb(14, 149, 148)
    val DARK = Color.rgb(32, 33, 36)
    val GREY = Color.rgb(95, 99, 104)

    fun screen(activity: Activity, title: String): LinearLayout {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 56, 48, 48)
        }
        val header = TextView(activity).apply {
            text = title
            textSize = 26f
            setTextColor(DARK)
            gravity = Gravity.START
            setPadding(0, 0, 0, 32)
        }
        root.addView(header)
        val scroll = ScrollView(activity).apply { addView(root) }
        activity.setContentView(scroll)
        return root
    }

    fun text(parent: LinearLayout, value: String, size: Float = 16f, color: Int = GREY): TextView {
        val tv = TextView(parent.context).apply {
            text = value
            textSize = size
            setTextColor(color)
            setPadding(0, 8, 0, 8)
        }
        parent.addView(tv)
        return tv
    }

    fun button(parent: LinearLayout, label: String, onClick: () -> Unit): Button {
        val b = Button(parent.context).apply {
            text = label
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 12, 0, 12) }
        }
        parent.addView(b)
        return b
    }
}
