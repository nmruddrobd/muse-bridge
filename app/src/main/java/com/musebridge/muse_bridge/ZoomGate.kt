package com.musebridge.muse_bridge

/** Visibility-driven & max-bounded zoom-out state.
 *  Dialogs use max=3 when their target button is missing;
 *  the Apps Script editor uses max=6 and resets whenever
 *  both title and Deploy are visible again. */
class ZoomGate {
    var key: String? = null; private set
    var count = 0; private set
    fun needs(k: String): Boolean = needsMax(k, 3)
    fun needsMax(k: String, max: Int): Boolean {
        if (key != k) { key = k; count = 0 }
        return count < max
    }
    fun done(ok: Boolean) { count = if (ok) count + 1 else Int.MAX_VALUE / 2 }
    fun reset(k: String) { key = k; count = 0 }
}
