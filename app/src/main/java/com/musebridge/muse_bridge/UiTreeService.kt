package com.musebridge.muse_bridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.security.MessageDigest

/** UI tree phone control (v0.8.0): compact snapshot of the current
 *  screen, tap/set-text/scroll by node index. Tree is never logged
 *  or stored; Bridge OFF disables it (kill switch). */
class UiTreeService : AccessibilityService() {

    companion object {
        @Volatile var instance: UiTreeService? = null
        @Volatile var lastSnapshotId: String = ""
        @Volatile var lastNodes: List<Node> = emptyList()
    }

    data class Node(
        val index: Int, val text: String, val cls: String,
        val cx: Int, val cy: Int, val flags: String,
        val info: AccessibilityNodeInfo
    )

    override fun onServiceConnected() { instance = this }
    override fun onDestroy() { if (instance == this) instance = null; super.onDestroy() }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    private fun bridgeOn(): Boolean =
        Store.get(this, Store.K_BRIDGE_ON) == "1"

    fun snapshot(): String {
        if (!bridgeOn()) return "ERROR bridge is OFF"
        val root = rootInActiveWindow ?: return "ERROR no active window"
        val pkg = root.packageName?.toString() ?: "?"
        val out = mutableListOf<Node>()
        val seen = mutableSetOf<String>()
        val rect = Rect()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null || out.size >= 240) return
            n.getBoundsInScreen(rect)
            val visible = n.isVisibleToUser && rect.width() > 0 && rect.height() > 0
            var text = (n.text?.toString() ?: n.contentDescription?.toString() ?: "")
                .replace("\n", " ").trim()
            if (n.isPassword && text.isNotEmpty()) text = "•••"
            if (text.length > 80) text = text.substring(0, 80)
            val clickable = n.isClickable || n.isLongClickable
            if (visible && (text.isNotEmpty() || clickable || n.isEditable || n.isScrollable)) {
                val key = "$text|${rect.left},${rect.top},${rect.right},${rect.bottom}"
                if (seen.add(key)) {
                    val flags = buildString {
                        if (clickable) append("tap ")
                        if (n.isEditable) append("edit ")
                        if (n.isScrollable) append("scroll ")
                        if (n.isCheckable) append(if (n.isChecked) "checked " else "check ")
                    }.trim()
                    out.add(Node(out.size, text,
                        (n.className?.toString() ?: "").substringAfterLast('.'),
                        rect.centerX(), rect.centerY(), flags, n))
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(root)
        // Cap 120, clickable first if over.
        val nodes = if (out.size > 120)
            (out.filter { it.flags.contains("tap") } + out.filter { !it.flags.contains("tap") })
                .take(120).mapIndexed { i, nd -> nd.copy(index = i) }
        else out
        val body = nodes.joinToString("\n") {
            "${it.index}|${it.text}|${it.cls}|${it.cx},${it.cy}|${it.flags}"
        }
        val id = MessageDigest.getInstance("SHA-256")
            .digest(body.toByteArray()).take(3)
            .joinToString("") { "%02x".format(it) }
        lastSnapshotId = id
        lastNodes = nodes
        return "snapshot: $id  app: $pkg  nodes: ${nodes.size}\n$body"
    }

    private fun node(index: Int, snapshotId: String): Node? {
        if (!bridgeOn()) return null
        if (snapshotId.isNotEmpty() && snapshotId != lastSnapshotId) return null
        return lastNodes.getOrNull(index)
    }

    fun tapNode(index: Int, snapshotId: String, longPress: Boolean): String {
        val nd = node(index, snapshotId) ?: return "ERROR stale snapshot or bad index"
        val action = if (longPress) AccessibilityNodeInfo.ACTION_LONG_CLICK
                     else AccessibilityNodeInfo.ACTION_CLICK
        if (nd.info.performAction(action)) return "OK ${if (longPress) "long" else "tap"} $index"
        return if (gesture(nd.cx, nd.cy, if (longPress) 600 else 60)) "OK gesture $index"
               else "ERROR tap failed"
    }

    fun setText(index: Int, snapshotId: String, text: String): String {
        val nd = node(index, snapshotId) ?: return "ERROR stale snapshot or bad index"
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return if (nd.info.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
            "OK set_text $index" else "ERROR set_text failed"
    }

    fun scrollNode(index: Int, snapshotId: String, forward: Boolean): String {
        val nd = node(index, snapshotId) ?: return "ERROR stale snapshot or bad index"
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                     else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        return if (nd.info.performAction(action)) "OK scroll $index"
               else "ERROR scroll failed"
    }

    fun global(name: String): String {
        if (!bridgeOn()) return "ERROR bridge is OFF"
        val action = when (name) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            else -> return "ERROR unknown global"
        }
        return if (performGlobalAction(action)) "OK $name" else "ERROR $name failed"
    }

    fun gesture(x: Int, y: Int, durationMs: Long): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String {
        if (!bridgeOn()) return "ERROR bridge is OFF"
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat())
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val ok = dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        return if (ok) "OK swipe" else "ERROR swipe failed"
    }
}
