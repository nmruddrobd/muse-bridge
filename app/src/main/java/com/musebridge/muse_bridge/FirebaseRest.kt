package com.musebridge.muse_bridge

/** Firebase Realtime Database REST helpers.
 *
 *  Owner rule (2026-12-18, 500 KB Drive rule): every Firebase
 *  PUT/PATCH/DELETE carries ?print=silent so RTDB does not echo
 *  the written value back in the response — the echo counted as
 *  download quota and roughly doubled the cost of every write.
 *  Reads (GET/SSE) are unchanged. */
object FirebaseRest {

    fun silentUrl(method: String, url: String): String {
        val m = method.uppercase()
        if (m != "PUT" && m != "PATCH" && m != "DELETE") return url
        if (!url.contains(".json")) return url
        if (url.contains("print=silent")) return url
        return url + (if (url.contains('?')) "&" else "?") +
            "print=silent"
    }
}
