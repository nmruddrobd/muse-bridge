package com.musebridge.muse_bridge

/** Zoom-out x3 state per page/popup. A new key (new page,
 *  or after signed-in OK which re-zooms) restarts the count;
 *  a refused pinch counts as done so automation never loops. */
class ZoomGate {
    var key: String? = null; private set
    var count = 0; private set
    fun needs(k: String): Boolean {
        if (key != k) { key = k; count = 0 }
        return count < 3
    }
    fun done(ok: Boolean) { count = if (ok) count + 1 else 3 }
    fun reset(k: String) { key = k; count = 0 }
}
