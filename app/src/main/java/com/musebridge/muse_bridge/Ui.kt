package com.musebridge.muse_bridge

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Muse Bridge design system — framework only, no AndroidX, no libraries.
 *
 *  The app owns its colours in both themes (the theme XML also sets
 *  forceDarkAllowed=false) so MIUI/system force-dark can never again
 *  paint dark text on a dark background. Palette comes from the icon:
 *  deep slate-teal, bright teal accent, soft mint text.
 */
object Ui {

    class Palette(
        val bgTop: Int, val bgBottom: Int,
        val surface: Int, val surfaceStroke: Int,
        val text: Int, val textDim: Int,
        val accent: Int, val accentDeep: Int, val onAccent: Int,
        val success: Int, val error: Int
    )

    fun palette(ctx: Context): Palette {
        val night = (ctx.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        return if (night) Palette(
            bgTop = Color.rgb(7, 39, 46), bgBottom = Color.rgb(3, 17, 22),
            surface = Color.rgb(13, 45, 53), surfaceStroke = Color.rgb(31, 74, 82),
            text = Color.rgb(234, 251, 246), textDim = Color.rgb(156, 196, 188),
            accent = Color.rgb(45, 212, 191), accentDeep = Color.rgb(11, 85, 99),
            onAccent = Color.rgb(3, 33, 28),
            success = Color.rgb(74, 222, 128), error = Color.rgb(248, 113, 113)
        ) else Palette(
            bgTop = Color.rgb(224, 250, 242), bgBottom = Color.rgb(247, 254, 252),
            surface = Color.rgb(255, 255, 255), surfaceStroke = Color.rgb(203, 231, 222),
            text = Color.rgb(9, 34, 31), textDim = Color.rgb(74, 105, 99),
            accent = Color.rgb(13, 148, 136), accentDeep = Color.rgb(11, 85, 99),
            onAccent = Color.rgb(255, 255, 255),
            success = Color.rgb(21, 128, 61), error = Color.rgb(185, 28, 28)
        )
    }

    fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()

    /** Gentle compact scale for phones narrower than 410dp (clamped at 0.86x).
     *  Leaves 410dp+ phones (e.g. 446dp) at exact 1.0x, while making small
     *  320–380dp phones look proportional instead of oversized. */
    fun compactScale(ctx: Context): Float {
        val dm = ctx.resources.displayMetrics
        val widthDp = dm.widthPixels / dm.density
        return (widthDp / 410f).coerceIn(0.86f, 1.0f)
    }

    fun sp(ctx: Context, size: Float): Float =
        (size * compactScale(ctx)).coerceAtLeast(10.5f)

    fun cdp(ctx: Context, v: Int): Int = dp(ctx, (v * compactScale(ctx) + 0.5f).toInt())

    fun isNarrow(ctx: Context): Boolean {
        val dm = ctx.resources.displayMetrics
        return dm.widthPixels / dm.density < 360f
    }

    fun drawerWidthPx(ctx: Context): Int {
        val dm = ctx.resources.displayMetrics
        return minOf(dp(ctx, 300), (dm.widthPixels * 0.84f).toInt())
    }

    fun rounded(ctx: Context, fill: Int, radiusDp: Int, stroke: Int? = null) =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fill)
            cornerRadius = dp(ctx, radiusDp).toFloat()
            if (stroke != null) setStroke(dp(ctx, 1), stroke)
        }

    /** Fixed header (never scrolls, never slides under the status bar)
     *  + a scrollable content column below it. Returns the column.
     *  The strip under the clock stays empty on purpose (owner's rule):
     *  the header begins below the status bar, with its height added. */
    fun screen(activity: Activity, eyebrow: String, title: String,
               headerRight: ((LinearLayout) -> Unit)? = null,
               drawer: ((LinearLayout, androidx.drawerlayout.widget.DrawerLayout) -> Unit)? = null,
               onBack: (() -> Unit)? = null): LinearLayout {
        val p = palette(activity)
        activity.window.statusBarColor = p.bgTop
        activity.window.navigationBarColor = p.bgBottom
        val statusH = activity.resources.getIdentifier("status_bar_height", "dimen", "android")
            .let { if (it > 0) activity.resources.getDimensionPixelSize(it) else 0 }

        val page = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(p.bgTop, p.bgBottom)
            )
        }

        // — Sticky header —
        val narrow = isNarrow(activity)
        val hPad = dp(activity, if (narrow) 16 else 20)
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setBackgroundColor(p.bgTop)
            elevation = dp(activity, 6).toFloat()
            setPadding(hPad, statusH + dp(activity, 12),
                hPad, dp(activity, 12))
        }
        val headerText = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        header.addView(headerText)
        headerText.addView(TextView(activity).apply {
            text = eyebrow.uppercase()
            textSize = sp(activity, 12f)
            letterSpacing = 0.22f
            setTextColor(p.accent)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        headerText.addView(TextView(activity).apply {
            text = title
            textSize = sp(activity, 27f)
            setTextColor(p.text)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setPadding(0, dp(activity, 3), 0, 0)
        })
        if (headerRight != null) {
            val slot = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            headerRight(slot)
            header.addView(slot)
        }
        page.addView(header)

        // — Scrolling content —
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                dp(activity, if (narrow) 14 else 20),
                dp(activity, 18),
                dp(activity, if (narrow) 14 else 20),
                dp(activity, 28)
            )
        }
        val scroll = ScrollView(activity).apply {
            isFillViewport = true
            addView(root)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        page.addView(scroll)
        if (drawer != null) {
            val drawerLayout = androidx.drawerlayout.widget.DrawerLayout(activity)
            drawerLayout.addView(page, androidx.drawerlayout.widget.DrawerLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT))
            val sidePad = dp(activity, if (narrow) 18 else 24)
            val side = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(sidePad, statusH + dp(activity, 20),
                    sidePad, dp(activity, 20))
            }
            drawer(side, drawerLayout)
            val sideScroll = ScrollView(activity).apply {
                isFillViewport = true
                setBackgroundColor(p.surface)
                addView(side)
            }
            val sideParams = androidx.drawerlayout.widget.DrawerLayout.LayoutParams(
                drawerWidthPx(activity), LinearLayout.LayoutParams.MATCH_PARENT)
            sideParams.gravity = android.view.Gravity.START
            drawerLayout.addView(sideScroll, sideParams)
            // hamburger at header left
            val burger = TextView(activity).apply {
                text = "☰"
                textSize = 26f
                setTextColor(p.accent)
                setPadding(0, 0, dp(activity, 16), 0)
                setOnClickListener {
                    drawerLayout.openDrawer(android.view.Gravity.START)
                }
            }
            header.addView(burger, 0)
            activity.setContentView(drawerLayout)
        } else {
            if (!activity.isTaskRoot) {
                val back = TextView(activity).apply {
                    text = "←"
                    textSize = 24f
                    contentDescription = "Back"
                    setTextColor(p.accent)
                    setPadding(0, 0, dp(activity, 16), 0)
                    setOnClickListener { if (onBack != null) onBack() else activity.finish() }
                }
                header.addView(back, 0)
            }
            activity.setContentView(page)
        }
        return root
    }

    /** App-styled dialog: rounded card, palette colours, pill buttons. */
    fun dialog(
        ctx: android.content.Context, title: String, message: String,
        positive: String, onPositive: (() -> Unit)?,
        negative: String? = null, onNegative: (() -> Unit)? = null,
        input: android.widget.EditText? = null,
        neutral: String? = null, onNeutral: (() -> Unit)? = null
    ) {
        val p = palette(ctx)
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(ctx, p.surface, 22, p.surfaceStroke)
            setPadding(dp(ctx, 22), dp(ctx, 20), dp(ctx, 22), dp(ctx, 14))
        }
        text(card, title, 19f, p.text, bold = true)
        text(card, message, 14.5f)
        if (input != null) {
            input.setTextColor(p.text)
            input.setHintTextColor(p.textDim)
            card.addView(input)
        }
        val scrollCard = ScrollView(ctx).apply {
            isFillViewport = true
            addView(card)
        }
        val dlg = android.app.AlertDialog.Builder(ctx)
            .setView(scrollCard).create()
        dlg.window?.setBackgroundDrawable(
            android.graphics.drawable.ColorDrawable(
                android.graphics.Color.TRANSPARENT))
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        if (neutral != null) {
            val b = android.widget.Button(ctx).apply {
                text = neutral; isAllCaps = false
                textSize = sp(ctx, 13.5f)
                setTextColor(p.accent)
                background = rounded(ctx, android.graphics.Color.TRANSPARENT, 12, p.accent)
                minHeight = dp(ctx, 44)
                minimumHeight = dp(ctx, 44)
                setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { setMargins(0, dp(ctx, 8), 0, dp(ctx, 4)) }
                setOnClickListener { dlg.dismiss(); onNeutral?.invoke() }
            }
            row.addView(b)
        }
        // Weighted spacer pins neutral left, negative/positive right.
        row.addView(android.view.View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        if (negative != null) {
            val b = android.widget.Button(ctx).apply {
                text = negative; isAllCaps = false
                setTextColor(p.textDim)
                background = rounded(ctx, android.graphics.Color.TRANSPARENT, 12, p.textDim)
                setOnClickListener { dlg.dismiss(); onNegative?.invoke() }
            }
            row.addView(b)
        }
        val ok = android.widget.Button(ctx).apply {
            text = positive; isAllCaps = false
            typeface = android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.BOLD)
            setTextColor(p.onAccent)
            background = rounded(ctx, p.accent, 12, p.accent)
            minHeight = dp(ctx, 44)
            minimumHeight = dp(ctx, 44)
            setPadding(dp(ctx, 14), dp(ctx, 4), dp(ctx, 14), dp(ctx, 4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(dp(ctx, 10), dp(ctx, 8), 0, dp(ctx, 4)) }
            setOnClickListener { dlg.dismiss(); onPositive?.invoke() }
        }
        row.addView(ok)
        card.addView(row)
        dlg.show()
    }

    fun animateIn(root: ViewGroup) {
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            child.alpha = 0f
            child.translationY = 26f
            child.animate().alpha(1f).translationY(0f)
                .setStartDelay(55L * i).setDuration(380).start()
        }
    }

    fun card(parent: LinearLayout, marginBottom: Int = 14): LinearLayout {
        val p = palette(parent.context)
        val c = LinearLayout(parent.context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(parent.context, p.surface, 18, p.surfaceStroke)
            setPadding(cdp(parent.context, 18), cdp(parent.context, 16),
                cdp(parent.context, 18), cdp(parent.context, 16))
            elevation = dp(parent.context, 5).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, cdp(parent.context, marginBottom)) }
        }
        parent.addView(c)
        return c
    }

    fun label(parent: LinearLayout, value: String): TextView {
        val p = palette(parent.context)
        val tv = TextView(parent.context).apply {
            text = value.uppercase()
            textSize = sp(parent.context, 12.5f)
            letterSpacing = 0.14f
            setTextColor(p.accent)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(0, 0, 0, cdp(parent.context, 6))
        }
        parent.addView(tv)
        return tv
    }

    fun text(parent: LinearLayout, value: String, size: Float = 15f,
             color: Int? = null, bold: Boolean = false): TextView {
        val p = palette(parent.context)
        val tv = TextView(parent.context).apply {
            text = value
            textSize = sp(parent.context, size)
            setTextColor(color ?: p.textDim)
            if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setLineSpacing(0f, 1.35f)
            setPadding(0, dp(parent.context, 2), 0, dp(parent.context, 2))
        }
        parent.addView(tv)
        return tv
    }

    fun primaryButton(parent: LinearLayout, labelText: String, onClick: () -> Unit): Button {
        val ctx = parent.context
        val p = palette(ctx)
        val bg = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(p.accentDeep, p.accent)
        ).apply { cornerRadius = dp(ctx, 14).toFloat() }
        val b = Button(ctx).apply {
            text = labelText
            textSize = sp(ctx, 15f)
            isAllCaps = false
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(p.onAccent)
            background = bg
            elevation = dp(ctx, 4).toFloat()
            minHeight = cdp(ctx, 52)
            minimumHeight = cdp(ctx, 52)
            setPadding(cdp(ctx, 14), dp(ctx, 4), cdp(ctx, 14), dp(ctx, 4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(ctx, 6), 0, dp(ctx, 8)) }
            setOnClickListener { onClick() }
        }
        parent.addView(b)
        return b
    }

    fun ghostButton(parent: LinearLayout, labelText: String, onClick: () -> Unit): Button {
        val ctx = parent.context
        val p = palette(ctx)
        val b = Button(ctx).apply {
            text = labelText
            textSize = sp(ctx, 14f)
            isAllCaps = false
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(p.accent)
            background = rounded(ctx, Color.TRANSPARENT, 14, p.accent)
            minHeight = cdp(ctx, 46)
            minimumHeight = cdp(ctx, 46)
            setPadding(cdp(ctx, 12), dp(ctx, 4), cdp(ctx, 12), dp(ctx, 4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(ctx, 6), 0, dp(ctx, 6)) }
            setOnClickListener { onClick() }
        }
        parent.addView(b)
        return b
    }

    /** Completed style, same everywhere (owner's design): a
     *  finished thing looks finished — success colour, dimmed,
     *  disabled, not tappable. */
    fun doneStyle(b: Button) {
        val p = palette(b.context)
        b.isEnabled = false
        b.alpha = 0.75f
        b.setTextColor(p.success)
        b.background = rounded(b.context, p.surface, 14, p.success)
        b.elevation = 0f
    }

    /** Navigation row: gradient monogram tile + title/subtitle + chevron. */
    fun navRow(parent: LinearLayout, mono: String, title: String, subtitle: String,
               onClick: () -> Unit) {
        val ctx = parent.context
        val p = palette(ctx)
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(ctx, p.surface, 18, p.surfaceStroke)
            setPadding(dp(ctx, 14), dp(ctx, 13), dp(ctx, 14), dp(ctx, 13))
            elevation = dp(ctx, 4).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(ctx, 12)) }
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        row.addView(TextView(ctx).apply {
            text = mono
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(p.onAccent)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR, intArrayOf(p.accentDeep, p.accent)
            ).apply { cornerRadius = dp(ctx, 12).toFloat() }
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 44), dp(ctx, 44))
        })
        val texts = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 13), 0, dp(ctx, 6), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(ctx).apply {
            text = title
            textSize = 16f
            setTextColor(p.text)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        texts.addView(TextView(ctx).apply {
            text = subtitle
            textSize = 13f
            setTextColor(p.textDim)
        })
        row.addView(texts)
        row.addView(TextView(ctx).apply {
            text = "›"
            textSize = 26f
            setTextColor(p.accent)
        })
        parent.addView(row)
    }

    /** Small outlined pill chip, e.g. a live status word. */
    fun chip(parent: LinearLayout, value: String, color: Int): TextView {
        val ctx = parent.context
        val tv = TextView(ctx).apply {
            text = value
            textSize = 12.5f
            setTextColor(color)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = rounded(ctx, Color.TRANSPARENT, 20, color)
            setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(ctx, 6), 0, dp(ctx, 4)) }
        }
        parent.addView(tv)
        return tv
    }
}
