package com.musebridge.muse_bridge

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** No-waste setup state (docs/NO-WASTE-FIX-PLAN.md).
 *
 *  One record per email: every resource ID is saved the moment it is
 *  created, with a step checklist, so a retry resumes instead of
 *  creating duplicates. Sign-out wipes credentials only; this map
 *  survives, so signing back in reuses the same Sheet/project.
 *  The legacy single-value Store keys mirror the current email's
 *  record so the rest of the app keeps working unchanged. */
object SetupState {

    const val STEP_EMAIL = "email"
    const val STEP_COPIED = "copied"
    const val STEP_SCRIPT_API = "script_api"
    const val STEP_SHEET = "sheet"
    const val STEP_SEEDED = "seeded"
    const val STEP_SCRIPT = "script"
    const val STEP_UPLOADED = "uploaded"
    const val STEP_DEPLOYED = "deployed"
    const val STEP_PING = "ping"
    // Firebase is taught one job per wizard step (6-11), never as
    // one crowded step. STEP_FIREBASE is the final tested state.
    const val STEP_FB_CONSOLE = "fb_console"
    const val STEP_FB_PROJECT = "fb_project_ready"
    const val STEP_FB_DATABASE = "fb_database"
    const val STEP_FB_URL = "fb_url_copied"
    const val STEP_FB_RULES = "fb_rules"
    const val STEP_FIREBASE = "firebase"

    /** Firebase is ready only after the 6.6 test passed and a
     *  database URL is saved. The pair is handed to Muse only
     *  then — before that it is incomplete and useless. */
    fun firebaseReady(ctx: Context): Boolean {
        val st = load(ctx)
        return st.done(STEP_FIREBASE) && st.fbUrl != null
    }

    data class State(
        var email: String = "",
        var sheetId: String? = null,
        var scriptId: String? = null,
        var scriptUrl: String? = null,
        var museToken: String? = null,
        var fbProject: String? = null,
        var fbUrl: String? = null,
        var scriptHash: String? = null,
        var createdAt: Long = 0L,
        var updatedAt: Long = 0L,
        val steps: MutableSet<String> = mutableSetOf()
    ) {
        fun done(step: String) = steps.contains(step)
        fun mark(step: String) { steps.add(step) }
        fun unmark(vararg s: String) { s.forEach { steps.remove(it) } }
    }

    private fun loadMap(ctx: Context): JSONObject {
        val raw = Store.get(ctx, Store.K_SETUP_STATE) ?: return JSONObject()
        return try { JSONObject(raw) } catch (e: Exception) { JSONObject() }
    }

    private fun fromJson(email: String, o: JSONObject): State {
        val steps = mutableSetOf<String>()
        val arr = o.optJSONArray("steps") ?: JSONArray()
        for (i in 0 until arr.length()) steps.add(arr.optString(i))
        fun s(k: String) = o.optString(k).ifEmpty { null }
        return State(email, s("sheetId"), s("scriptId"), s("scriptUrl"),
            s("museToken"), s("fbProject"), s("fbUrl"), s("scriptHash"),
            o.optLong("createdAt"), o.optLong("updatedAt"), steps)
    }

    private fun toJson(st: State): JSONObject = JSONObject()
        .put("sheetId", st.sheetId ?: "")
        .put("scriptId", st.scriptId ?: "")
        .put("scriptUrl", st.scriptUrl ?: "")
        .put("museToken", st.museToken ?: "")
        .put("fbProject", st.fbProject ?: "")
        .put("fbUrl", st.fbUrl ?: "")
        .put("scriptHash", st.scriptHash ?: "")
        .put("createdAt", st.createdAt)
        .put("updatedAt", st.updatedAt)
        .put("steps", JSONArray(st.steps.toList()))

    /** Current email's state. Migrates legacy single-value keys on
     *  first use so an existing bridge is adopted, never recreated. */
    fun load(ctx: Context): State {
        val email = Store.get(ctx, Store.K_EMAIL) ?: ""
        val map = loadMap(ctx)
        val saved = map.optJSONObject(email.lowercase())
        if (saved != null) {
            val st = fromJson(email, saved)
            // Record partly lost but legacy keys survived: adopt
            // them instead of forcing a fresh claim.
            if (st.museToken == null)
                st.museToken = Store.get(ctx, Store.K_MUSE_TOKEN)
            if (st.scriptUrl == null)
                st.scriptUrl = Store.get(ctx, Store.K_SCRIPT_URL)
            if (st.fbUrl == null)
                st.fbUrl = Store.get(ctx, Store.K_FB_URL)
            // A saved database URL alone never proves Firebase is
            // ready: rules may be unpublished and the test may not
            // have passed. Only the passing 6.6 test marks
            // STEP_FIREBASE — no false green, no early pair.
            return st
        }
        val st = State(
            email = email,
            sheetId = Store.get(ctx, Store.K_SHEET_ID),
            scriptId = Store.get(ctx, Store.K_SCRIPT_ID),
            scriptUrl = Store.get(ctx, Store.K_SCRIPT_URL),
            museToken = Store.get(ctx, Store.K_MUSE_TOKEN),
            fbProject = Store.get(ctx, Store.K_FB_PROJECT),
            fbUrl = Store.get(ctx, Store.K_FB_URL),
            scriptHash = Store.get(ctx, Store.K_SCRIPT_HASH)
        )
        if (st.sheetId != null) st.mark(STEP_SHEET)
        if (st.sheetId != null && st.museToken != null) st.mark(STEP_SEEDED)
        // A saved script ID / URL alone is NOT proof (fix
        // 2026-12-13): the ID may name a trashed copy and the
        // URL may be dead. Steps 3/4 re-tick only from screen
        // evidence or a live ping, never from legacy keys.
        if (email.isNotEmpty() && (st.sheetId != null || st.fbProject != null)) save(ctx, st)
        return st
    }

    /** Full reset of Steps 3-6 (and all mirrored legacy Store keys)
     *  when the user's Apps Script project no longer exists.
     *  Preserves STEP_EMAIL and STEP_SCRIPT_API. */
    fun resetFromScript(ctx: Context, st: State) {
        st.unmark(
            STEP_SCRIPT, STEP_UPLOADED, STEP_DEPLOYED, STEP_PING,
            STEP_SHEET, STEP_SEEDED,
            STEP_FB_URL, STEP_FB_RULES, STEP_FIREBASE
        )
        st.sheetId = null
        st.scriptId = null
        st.scriptUrl = null
        st.museToken = null
        st.scriptHash = null
        save(ctx, st)
    }

    /** Reset only Firebase (6.1-6.6) so the user can restart from 6.1
     *  without losing Steps 1-5. */
    fun resetFirebase(ctx: Context, st: State) {
        st.unmark(
            STEP_FB_CONSOLE, STEP_FB_PROJECT, STEP_FB_DATABASE,
            STEP_FB_URL, STEP_FB_RULES, STEP_FIREBASE
        )
        st.fbProject = null
        st.fbUrl = null
        save(ctx, st)
    }

    /** Persist [st] under its email and mirror it into the legacy keys. */
    fun save(ctx: Context, st: State) {
        val now = System.currentTimeMillis()
        if (st.createdAt == 0L) st.createdAt = now
        st.updatedAt = now
        if (st.email.isNotEmpty()) {
            val map = loadMap(ctx)
            map.put(st.email.lowercase(), toJson(st))
            Store.put(ctx, Store.K_SETUP_STATE, map.toString())
        }
        mirror(ctx, st)
    }

    private fun mirror(ctx: Context, st: State) {
        fun sync(key: String, value: String?) {
            if (value != null) Store.put(ctx, key, value) else Store.remove(ctx, key)
        }
        sync(Store.K_SHEET_ID, st.sheetId)
        sync(Store.K_SCRIPT_ID, st.scriptId)
        sync(Store.K_SCRIPT_URL, st.scriptUrl)
        sync(Store.K_MUSE_TOKEN, st.museToken)
        sync(Store.K_FB_PROJECT, st.fbProject)
        sync(Store.K_FB_URL, st.fbUrl)
        sync(Store.K_SCRIPT_HASH, st.scriptHash)
    }

    /** Sign-in: restore this email's resources (or clear another
     *  account's leftovers so they are never reused by mistake). */
    fun restoreForEmail(ctx: Context, email: String) {
        if (email.isEmpty()) return
        val saved = loadMap(ctx).optJSONObject(email.lowercase())
        if (saved != null) mirror(ctx, fromJson(email, saved))
        else if (Store.get(ctx, Store.K_EMAIL)?.lowercase() != email.lowercase()) {
            mirror(ctx, State(email))
        }
    }

    /** Sign-out: keep the resource map, drop only the live mirror. */
    fun captureAndClearMirror(ctx: Context) {
        val st = load(ctx)
        if (st.email.isNotEmpty() &&
            (st.sheetId != null || st.scriptId != null ||
                st.scriptUrl != null || st.museToken != null ||
                st.fbProject != null || st.fbUrl != null ||
                st.steps.isNotEmpty())) {
            val map = loadMap(ctx)
            map.put(st.email.lowercase(), toJson(st))
            Store.put(ctx, Store.K_SETUP_STATE, map.toString())
        }
        mirror(ctx, State(st.email))
    }

    /** User chose to delete an incomplete setup: forget its record. */
    fun forget(ctx: Context, email: String) {
        val map = loadMap(ctx)
        map.remove(email.lowercase())
        Store.put(ctx, Store.K_SETUP_STATE, map.toString())
        mirror(ctx, State(email))
    }
}
