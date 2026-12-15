package com.musebridge.muse_bridge

import android.content.Context
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * Controls setup automation ON/OFF state (owner 2026-12-14):
 * - Auto-OFF once steps 1–6.6 are all complete; locked OFF while complete.
 * - Auto-ON if any tick is removed/fails after completion.
 * - While any step in 1–6.6 is incomplete, user may toggle freely.
 */
object SetupAutoToggle {
    fun isAllComplete(ctx: Context): Boolean {
        val st = SetupState.load(ctx)
        val live = Store.isSetUp(ctx) && st.done(SetupState.STEP_PING)
        return st.done(SetupState.STEP_EMAIL) &&
            st.done(SetupState.STEP_SCRIPT_API) &&
            st.done(SetupState.STEP_SCRIPT) &&
            st.done(SetupState.STEP_DEPLOYED) &&
            live &&
            SetupState.firebaseReady(ctx)
    }

    private fun isFreshCopyCheck(ctx: Context): Boolean {
        val at = Store.get(ctx, Store.K_COPY_CHECK)?.toLongOrNull() ?: return false
        val fresh = System.currentTimeMillis() - at < 2 * 60_000L
        if (!fresh) Store.remove(ctx, Store.K_COPY_CHECK)
        return fresh
    }

    /** Sync transition rules and return whether automation may run now. */
    fun sync(ctx: Context): Boolean {
        if (isFreshCopyCheck(ctx)) {
            if (Store.get(ctx, Store.K_AUTO_ENABLED) != "1") {
                Store.put(ctx, Store.K_AUTO_ENABLED, "1")
            }
            return true
        }
        val complete = isAllComplete(ctx)
        val wasComplete = Store.get(ctx, Store.K_AUTO_WAS_COMPLETE) == "1"
        if (complete) {
            if (!wasComplete) Store.put(ctx, Store.K_AUTO_WAS_COMPLETE, "1")
            if (Store.get(ctx, Store.K_AUTO_ENABLED) != "0") {
                Store.put(ctx, Store.K_AUTO_ENABLED, "0")
            }
            return false
        }
        if (wasComplete) {
            Store.put(ctx, Store.K_AUTO_WAS_COMPLETE, "0")
            Store.put(ctx, Store.K_AUTO_ENABLED, "1")
            return true
        }
        return (Store.get(ctx, Store.K_AUTO_ENABLED) ?: "1") != "0"
    }

    fun setManual(ctx: Context, on: Boolean): Boolean {
        if (!on) Store.remove(ctx, Store.K_COPY_CHECK)
        if (isAllComplete(ctx)) {
            Store.put(ctx, Store.K_AUTO_ENABLED, "0")
            return false
        }
        Store.put(ctx, Store.K_AUTO_ENABLED, if (on) "1" else "0")
        return on
    }

    /** Builds the compact header toggle switch (top-right of Setup). */
    fun buildHeaderControl(
        ctx: Context,
        container: LinearLayout
    ): () -> Unit {
        val p = Ui.palette(ctx)
        var updating = false
        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Ui.dp(ctx, 10), Ui.dp(ctx, 4),
                Ui.dp(ctx, 4), Ui.dp(ctx, 4))
            background = Ui.rounded(ctx, p.surface, 18, p.surfaceStroke)
        }
        val label = TextView(ctx).apply {
            text = "Auto"
            textSize = 12f
            setTextColor(p.textDim)
            setPadding(0, 0, Ui.dp(ctx, 4), 0)
        }
        val sw = Switch(ctx).apply {
            scaleX = 0.85f
            scaleY = 0.85f
        }
        wrap.addView(label)
        wrap.addView(sw)
        container.addView(wrap)

        fun refresh() {
            val complete = isAllComplete(ctx)
            val enabled = sync(ctx)
            updating = true
            sw.isChecked = enabled
            sw.isEnabled = !complete
            wrap.alpha = if (complete) 0.45f else 1f
            label.text = if (complete) "Auto off" else if (enabled) "Auto on" else "Auto off"
            label.setTextColor(if (enabled) p.accent else p.textDim)
            updating = false
        }

        sw.setOnCheckedChangeListener { _, checked ->
            if (updating) return@setOnCheckedChangeListener
            val allowed = setManual(ctx, checked)
            if (!allowed && checked) {
                Toast.makeText(
                    ctx,
                    "All steps (1–6.6) are done — automation is locked off.",
                    Toast.LENGTH_SHORT
                ).show()
            } else if (!allowed) {
                UiTreeService.instance?.let { AutoOverlay.setRunning(it, false) }
            }
            refresh()
        }
        wrap.setOnClickListener {
            if (isAllComplete(ctx)) {
                Toast.makeText(
                    ctx,
                    "All steps (1–6.6) are done — automation turns back on if a tick is removed.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        refresh()
        return ::refresh
    }
}
