package com.musebridge.muse_bridge

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom

/** Fast lane: the user's OWN Firebase project (in their Google
 *  account) with a Realtime Database. Sheet stays the identity/log
 *  home; session data travels through the user's Firebase.
 *
 *  No-waste (docs/NO-WASTE-FIX-PLAN.md): [ensureFastLane] is the only
 *  entry point. It reuses the saved project, else adopts an existing
 *  muse-bridge-* project in the account, and only creates on the very
 *  first run — saving the project ID immediately, before any later
 *  step can fail, so a retry resumes the same project. */
object FirebaseSetup {

    data class Result(val projectId: String, val databaseUrl: String,
                      val reused: Boolean)

    private fun call(
        access: String, method: String, url: String, body: JSONObject?
    ): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.setRequestProperty("Authorization", "Bearer $access")
        conn.setRequestProperty("Content-Type", "application/json")
        // No X-Goog-User-Project: the old quota project was deleted in
        // the 2026-12-12 account cleanup; calls bill to the target
        // project in the user's own account.
        conn.connectTimeout = 30000
        conn.readTimeout = 60000
        if (body != null) {
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
        }
        val code = conn.responseCode
        val text = try {
            (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText() ?: ""
        } catch (e: Exception) {
            ""
        }
        return code to text
    }

    private fun suffix(): String {
        val chars = "abcdefghijklmnopqrstuvwxyz0123456789"
        val rnd = SecureRandom()
        return (1..6).map { chars[rnd.nextInt(chars.length)] }.joinToString("")
    }

    /** Existing active muse-bridge-* project in this account, if any. */
    private fun findExistingProject(access: String): String? {
        val (code, text) = call(access, "GET",
            "https://cloudresourcemanager.googleapis.com/v1/projects", null)
        if (code !in 200..299) return null
        val projects = JSONObject(text).optJSONArray("projects") ?: return null
        for (i in 0 until projects.length()) {
            val p = projects.getJSONObject(i)
            val id = p.optString("projectId")
            if (id.startsWith("muse-bridge-") &&
                p.optString("name") == "Muse Bridge" &&
                p.optString("lifecycleState") == "ACTIVE") return id
        }
        return null
    }

    private fun projectActive(access: String, projectId: String): Boolean {
        val (code, text) = call(access, "GET",
            "https://cloudresourcemanager.googleapis.com/v1/projects/$projectId", null)
        return code in 200..299 && text.contains("\"ACTIVE\"")
    }

    /** The one guarded entry point. Safe to call any number of times:
     *  finished work is reused, unfinished work resumes. */
    fun ensureFastLane(ctx: Context, access: String, tokenHash: String,
                       step: (String) -> Unit): Result {
        val st = SetupState.load(ctx)

        // Already finished? Reuse, create nothing.
        val savedUrl = st.fbUrl
        val savedProject = st.fbProject
        if (savedUrl != null && savedProject != null && st.done(SetupState.STEP_FAST_LANE)) {
            step("Fast lane already set up — reusing it")
            refreshRules(access, savedUrl, tokenHash)
            return Result(savedProject, savedUrl, reused = true)
        }

        // 1) Project: saved -> adopt existing -> create (first time only).
        var reused = true
        var projectId = savedProject
        if (projectId != null && !projectActive(access, projectId)) {
            BridgeLog.add(ctx, "Saved fast-lane project $projectId is gone; searching account")
            projectId = null
            st.fbProject = null; st.fbUrl = null
            st.unmark(SetupState.STEP_FAST_LANE)
            SetupState.save(ctx, st)
        }
        if (projectId == null) {
            step("Looking for your existing Muse Bridge project…")
            projectId = findExistingProject(access)
            if (projectId != null) {
                step("Found your project — reusing it")
            } else {
                reused = false
                step("Creating your cloud project…")
                projectId = "muse-bridge-" + suffix()
                val (c1, t1) = call(access, "POST",
                    "https://cloudresourcemanager.googleapis.com/v1/projects",
                    JSONObject().put("projectId", projectId).put("name", "Muse Bridge"))
                if (c1 !in 200..299) {
                    throw IllegalStateException("Project create failed ($c1): ${t1.take(300)}")
                }
            }
            // Record immediately: from here on, any failure resumes
            // this same project instead of creating another.
            st.fbProject = projectId
            SetupState.save(ctx, st)
        }
        var ready = projectActive(access, projectId)
        for (i in 1..20) {
            if (ready) break
            Thread.sleep(3000)
            ready = projectActive(access, projectId)
        }
        if (!ready) throw IllegalStateException(
            "Project $projectId did not become active in time. " +
                "It is saved — retry resumes this same project.")

        // 2) Firebase on the project (skip if already added).
        val (cf, _) = call(access, "GET",
            "https://firebase.googleapis.com/v1beta1/projects/$projectId", null)
        if (cf !in 200..299) {
            step("Adding Firebase…")
            call(access, "POST",
                "https://serviceusage.googleapis.com/v1/projects/$projectId/" +
                    "services/firebase.googleapis.com:enable", JSONObject())
            var c2 = 0; var t2 = ""
            for (attempt in 1..6) {
                val r = call(access, "POST",
                    "https://firebase.googleapis.com/v1beta1/projects/$projectId:addFirebase",
                    JSONObject())
                c2 = r.first; t2 = r.second
                if (c2 in 200..299) break
                // Already-added can answer 409 on a resumed run.
                if (c2 == 409) { c2 = 200; break }
                step("Adding Firebase… (retry $attempt)")
                Thread.sleep(15000)
            }
            if (c2 !in 200..299) throw IllegalStateException(
                "addFirebase failed ($c2): ${t2.take(300)} " +
                    "Project $projectId is saved — retry resumes it.")
            Thread.sleep(8000)
        } else step("Firebase already on the project — reusing it")

        // 3) Realtime Database API (enabling twice is harmless).
        step("Enabling Realtime Database…")
        val (c3, t3) = call(access, "POST",
            "https://serviceusage.googleapis.com/v1/projects/$projectId/" +
                "services/firebasedatabase.googleapis.com:enable", JSONObject())
        if (c3 !in 200..299) throw IllegalStateException(
            "API enable failed ($c3): ${t3.take(300)}")

        // 4) Database instance: reuse the default one if it exists.
        val dbId = "$projectId-default-rtdb"
        var databaseUrl: String? = st.fbUrl
        if (databaseUrl == null) {
            val (cl, tl) = call(access, "GET",
                "https://firebasedatabase.googleapis.com/v1beta/projects/" +
                    "$projectId/locations/us-central1/instances", null)
            if (cl in 200..299) {
                val instances = JSONObject(tl).optJSONArray("instances")
                if (instances != null) for (i in 0 until instances.length()) {
                    val inst = instances.getJSONObject(i)
                    if (inst.optString("name").endsWith("/$dbId")) {
                        databaseUrl = inst.optString("databaseUrl")
                            .ifEmpty { "https://$dbId.firebaseio.com" }
                        step("Database already exists — reusing it")
                    }
                }
            }
        }
        if (databaseUrl == null) {
            step("Creating your database…")
            Thread.sleep(5000)
            var cc4 = 0; var tt4 = ""
            for (attempt in 0..5) {
                val r = call(access, "POST",
                    "https://firebasedatabase.googleapis.com/v1beta/projects/$projectId/" +
                        "locations/us-central1/instances?databaseId=$dbId",
                    JSONObject()
                        .put("name", "projects/$projectId/locations/us-central1/instances/$dbId")
                        .put("type", "DEFAULT_DATABASE"))
                cc4 = r.first; tt4 = r.second
                if (cc4 in 200..299 || cc4 == 409) break
                step("Creating your database… (retry ${attempt + 1})")
                Thread.sleep(15000)
            }
            if (cc4 !in 200..299 && cc4 != 409) throw IllegalStateException(
                "Database create failed ($cc4): ${tt4.take(300)} " +
                    "Project $projectId is saved — retry resumes it.")
            databaseUrl = try {
                JSONObject(tt4).optString("databaseUrl")
                    .ifEmpty { "https://$dbId.firebaseio.com" }
            } catch (e: Exception) { "https://$dbId.firebaseio.com" }
        }
        val dbUrl = databaseUrl!!
        st.fbUrl = dbUrl
        SetupState.save(ctx, st)

        // 5) Rules (idempotent PUT).
        step("Locking the database rules…")
        val (c5, t5) = call(access, "PUT", "$dbUrl/.settings/rules.json",
            rulesJson(tokenHash))
        if (c5 !in 200..299) throw IllegalStateException(
            "Rules failed ($c5): ${t5.take(300)}")

        st.mark(SetupState.STEP_FAST_LANE)
        SetupState.save(ctx, st)

        // Record in the sheet (upsert — no duplicate rows on retry).
        try {
            val sheetId = st.sheetId
            if (sheetId != null) {
                GoogleApi.upsertInfoRow(access, sheetId, "fb_url", dbUrl)
                GoogleApi.upsertInfoRow(access, sheetId, "fb_project", projectId)
            }
        } catch (e: Exception) { /* sheet note is best-effort */ }

        step("Fast lane ready")
        return Result(projectId, dbUrl, reused)
    }

    private fun rulesJson(tokenHash: String): JSONObject = JSONObject().put(
        "rules", JSONObject()
            .put(".read", false)
            .put(".write", false)
            .put("s", JSONObject().put(tokenHash, JSONObject()
                .put(".read", true).put(".write", true)))
    )

    /** Re-apply rules for the current token (token changed after
     *  provisioning would otherwise 401 the fast lane). */
    fun refreshRules(access: String, databaseUrl: String, tokenHash: String) {
        call(access, "PUT", "$databaseUrl/.settings/rules.json", rulesJson(tokenHash))
    }

    /** Shut down a project the user chose to delete (incomplete setup
     *  cleanup). Only ever called from an explicit user tap. */
    fun deleteProject(access: String, projectId: String): Boolean {
        val (code, _) = call(access, "DELETE",
            "https://cloudresourcemanager.googleapis.com/v1/projects/$projectId", null)
        return code in 200..299
    }
}
