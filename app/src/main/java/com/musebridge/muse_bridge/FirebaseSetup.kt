package com.musebridge.muse_bridge

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom

/** Fast lane setup: creates the user's OWN Firebase project (in their
 *  Google account) with a Realtime Database, fully automated after
 *  sign-in. Sheet stays the identity/log home; session data will
 *  travel through the user's Firebase at realtime speed. */
object FirebaseSetup {

    data class Result(val projectId: String, val databaseUrl: String)

    private fun call(
        access: String, method: String, url: String, body: JSONObject?
    ): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.setRequestProperty("Authorization", "Bearer $access")
        conn.setRequestProperty("Content-Type", "application/json")
        // Quota/billing project for API calls = the OAuth client project.
        conn.setRequestProperty("X-Goog-User-Project", "muse-bridge-517310")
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

    /** Runs the whole provisioning. [step] reports progress for the UI. */
    fun provision(access: String, tokenHash: String, step: (String) -> Unit): Result {
        // 1) Google Cloud project in the user's account.
        step("Creating your cloud project…")
        val projectId = "muse-bridge-" + suffix()
        val (c1, t1) = call(
            access, "POST",
            "https://cloudresourcemanager.googleapis.com/v1/projects",
            JSONObject().put("projectId", projectId).put("name", "Muse Bridge")
        )
        if (c1 !in 200..299) {
            throw IllegalStateException("Project create failed ($c1): ${t1.take(300)}")
        }
        // Project creation is async; wait until it exists.
        var ready = false
        for (i in 1..20) {
            Thread.sleep(3000)
            val (cg, tg) = call(
                access, "GET",
                "https://cloudresourcemanager.googleapis.com/v1/projects/$projectId",
                null
            )
            if (cg in 200..299 && tg.contains("\"ACTIVE\"")) { ready = true; break }
        }
        if (!ready) throw IllegalStateException("Project did not become active in time.")

        // 2) Enable Firebase API inside the new project, then add
        //    Firebase. IAM can take a minute to propagate on a fresh
        //    project, so retry instead of failing on the first 403.
        step("Adding Firebase…")
        call(access, "POST",
            "https://serviceusage.googleapis.com/v1/projects/$projectId/" +
                "services/firebase.googleapis.com:enable", JSONObject())
        var c2 = 0
        var t2 = ""
        for (attempt in 1..6) {
            val r = call(
                access, "POST",
                "https://firebase.googleapis.com/v1beta1/projects/$projectId:addFirebase",
                JSONObject()
            )
            c2 = r.first; t2 = r.second
            if (c2 in 200..299) break
            step("Adding Firebase… (retry $attempt)")
            Thread.sleep(15000)
        }
        if (c2 !in 200..299) {
            throw IllegalStateException("addFirebase failed ($c2): ${t2.take(300)}")
        }
        Thread.sleep(8000)

        // 3) Enable the Realtime Database API.
        step("Enabling Realtime Database…")
        val (c3, t3) = call(
            access, "POST",
            "https://serviceusage.googleapis.com/v1/projects/$projectId/" +
                "services/firebasedatabase.googleapis.com:enable",
            JSONObject()
        )
        if (c3 !in 200..299) {
            throw IllegalStateException("API enable failed ($c3): ${t3.take(300)}")
        }
        Thread.sleep(5000)

        // 4) Create the database instance.
        step("Creating your database…")
        val dbId = "$projectId-default-rtdb"
        val (c4, t4) = call(
            access, "POST",
            "https://firebasedatabase.googleapis.com/v1beta/projects/$projectId/" +
                "locations/us-central1/instances?databaseId=$dbId",
            JSONObject().put("name", "projects/$projectId/locations/us-central1/instances/$dbId")
                .put("type", "DEFAULT_DATABASE")
        )
        var cc4 = c4
        var tt4 = t4
        var attempt4 = 0
        while (cc4 !in 200..299 && attempt4 < 5) {
            attempt4++
            step("Creating your database… (retry $attempt4)")
            Thread.sleep(15000)
            val r = call(
                access, "POST",
                "https://firebasedatabase.googleapis.com/v1beta/projects/$projectId/" +
                    "locations/us-central1/instances?databaseId=$dbId",
                JSONObject().put("name",
                    "projects/$projectId/locations/us-central1/instances/$dbId")
                    .put("type", "DEFAULT_DATABASE")
            )
            cc4 = r.first; tt4 = r.second
        }
        if (cc4 !in 200..299) {
            throw IllegalStateException("Database create failed ($cc4): ${tt4.take(300)}")
        }
        val databaseUrl = JSONObject(tt4).optString("databaseUrl")
            .ifEmpty { "https://$dbId.firebaseio.com" }

        // 5) Rules: locked by default; the bridge token hash check will
        //    gate session nodes. For now deny all unauthenticated access
        //    except token-labelled session paths are added by the app.
        step("Locking the database rules…")
        val rules = JSONObject().put(
            "rules", JSONObject()
                .put(".read", false)
                .put(".write", false)
                .put("s", JSONObject().put(tokenHash, JSONObject()
                    .put(".read", true).put(".write", true)))
        )
        val (c5, t5) = call(
            access, "PUT", "$databaseUrl/.settings/rules.json", rules
        )
        if (c5 !in 200..299) {
            throw IllegalStateException("Rules failed ($c5): ${t5.take(300)}")
        }
        step("Fast lane ready")
        return Result(projectId, databaseUrl)
    }

    /** Re-apply rules for the current token (token changed after
     *  provisioning would otherwise 401 the fast lane). */
    fun refreshRules(access: String, databaseUrl: String, tokenHash: String) {
        val rules = JSONObject().put(
            "rules", JSONObject()
                .put(".read", false)
                .put(".write", false)
                .put("s", JSONObject().put(tokenHash, JSONObject()
                    .put(".read", true).put(".write", true)))
        )
        call(access, "PUT", "$databaseUrl/.settings/rules.json", rules)
    }
}
