package com.musebridge.muse_bridge

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Google API calls for setup and day-to-day reads, framework HTTP only.
 *  Every call runs with the owner's own OAuth token, so everything it
 *  creates lands in the owner's Google account. */
object GoogleApi {

    class ApiException(val code: Int, val body: String) :
        Exception("HTTP $code: ${body.take(300)}")

    fun request(method: String, url: String, access: String?, jsonBody: JSONObject?): JSONObject {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 15000
        conn.readTimeout = 30000
        if (access != null) conn.setRequestProperty("Authorization", "Bearer $access")
        if (jsonBody != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            conn.outputStream.use { it.write(jsonBody.toString().toByteArray(Charsets.UTF_8)) }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) throw ApiException(code, text)
        return if (text.isBlank()) JSONObject() else JSONObject(text)
    }

    fun getJson(url: String, access: String): JSONObject? =
        try { request("GET", url, access, null) } catch (e: Exception) { null }

    /* ---------------- tokens ---------------- */

    fun newToken(): String {
        val buf = ByteArray(32)
        SecureRandom().nextBytes(buf)
        return Base64.encodeToString(
            buf, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    fun nowIso(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date())
    }

    /* ---------------- setup steps ---------------- */

    /** Creates the "Muse Bridge" spreadsheet with its four tabs. */
    fun createSheet(access: String): String {
        val sheets = JSONArray()
        for (title in listOf("Info", "Tokens", "Requests", "Log")) {
            sheets.put(JSONObject().put("properties", JSONObject().put("title", title)))
        }
        val body = JSONObject()
            .put("properties", JSONObject().put("title", "Muse Bridge"))
            .put("sheets", sheets)
        val res = request(
            "POST", "https://sheets.googleapis.com/v4/spreadsheets", access, body)
        return res.getString("spreadsheetId")
    }

    /** Writes headers, Info rows, and the first ("Muse") token hash. */
    fun seedSheet(access: String, sheetId: String, museTokenHash: String) {
        val data = JSONArray()
        fun range(r: String, rows: List<List<String>>) {
            val values = JSONArray()
            for (row in rows) {
                val arr = JSONArray()
                for (cell in row) arr.put(cell)
                values.put(arr)
            }
            data.put(JSONObject().put("range", r).put("values", values))
        }
        range("Info!A1", listOf(
            listOf("Key", "Value"),
            listOf("version", Config.APP_VERSION),
            listOf("created_at", nowIso())
        ))
        range("Tokens!A1", listOf(
            listOf("Label", "TokenHash", "Created", "Revoked"),
            listOf("Muse", museTokenHash, nowIso(), "FALSE")
        ))
        range("Requests!A1", listOf(
            listOf("Id", "Time", "Label", "Action", "Status", "Payload", "Answer")))
        range("Log!A1", listOf(listOf("Time", "Label", "Action", "Result")))
        val body = JSONObject()
            .put("valueInputOption", "RAW")
            .put("data", data)
        request(
            "POST",
            "https://sheets.googleapis.com/v4/spreadsheets/$sheetId/values:batchUpdate",
            access, body
        )
    }

    /** Creates the container-bound Apps Script project. */
    fun createScriptProject(access: String, sheetId: String): String {
        val body = JSONObject()
            .put("title", "Muse Bridge")
            .put("parentId", sheetId)
        val res = request(
            "POST", "https://script.googleapis.com/v1/projects", access, body)
        return res.getString("scriptId")
    }

    fun uploadScript(access: String, scriptId: String) {
        val files = JSONArray()
            .put(JSONObject()
                .put("name", "Code")
                .put("type", "SERVER_JS")
                .put("source", ScriptSource.CODE_GS))
            .put(JSONObject()
                .put("name", "appsscript")
                .put("type", "JSON")
                .put("source", ScriptSource.MANIFEST_JSON))
        request(
            "PUT", "https://script.googleapis.com/v1/projects/$scriptId/content",
            access, JSONObject().put("files", files)
        )
    }

    /** Existing web-app deployment (deploymentId to URL), if any. */
    fun findWebAppDeployment(access: String, scriptId: String,
                             currentUrl: String? = null): Pair<String, String>? {
        val list = request(
            "GET", "https://script.googleapis.com/v1/projects/$scriptId/deployments",
            access, null)
        val deployments = list.optJSONArray("deployments") ?: JSONArray()
        var fallback: Pair<String, String>? = null
        for (i in 0 until deployments.length()) {
            val d = deployments.getJSONObject(i)
            val eps = d.optJSONArray("entryPoints") ?: continue
            for (j in 0 until eps.length()) {
                val webApp = eps.getJSONObject(j).optJSONObject("webApp") ?: continue
                val url = webApp.optString("url")
                if (url.isEmpty()) continue
                val found = d.getString("deploymentId") to url
                if (currentUrl == null || url == currentUrl) return found
                if (fallback == null) fallback = found
            }
        }
        return fallback
    }

    /** Deploy as a web app, reusing the live deployment when one
     *  already exists — a retry must never stack deployments. */
    fun deployScript(access: String, scriptId: String): String {
        findWebAppDeployment(access, scriptId)?.let { return it.second }
        val version = request(
            "POST", "https://script.googleapis.com/v1/projects/$scriptId/versions",
            access, JSONObject().put("description", "Muse Bridge ${Config.APP_VERSION}")
        )
        val versionNumber = version.getInt("versionNumber")
        val deployment = request(
            "POST", "https://script.googleapis.com/v1/projects/$scriptId/deployments",
            access,
            JSONObject()
                .put("versionNumber", versionNumber)
                .put("manifestFileName", "appsscript")
                .put("description", "Muse Bridge bridge endpoint")
        )
        val entryPoints = deployment.optJSONArray("entryPoints") ?: JSONArray()
        for (i in 0 until entryPoints.length()) {
            val ep = entryPoints.getJSONObject(i)
            val webApp = ep.optJSONObject("webApp")
            if (webApp != null && webApp.optString("url").isNotEmpty()) {
                return webApp.getString("url")
            }
        }
        throw IllegalStateException("Deployment returned no web app URL")
    }

    /** Hash of the bridge code this build would upload. */
    fun scriptSourceHash(): String =
        sha256Hex(ScriptSource.CODE_GS + "\n" + ScriptSource.MANIFEST_JSON)

    /** Uploads the newest bridge code and points the existing web-app
     *  deployment at it. URL/token stay the same. No-op (returns
     *  false) when the source hash is unchanged, so retries and
     *  repeat taps never stack versions. */
    fun updateBridgeScript(access: String, scriptId: String,
                           currentUrl: String?, knownHash: String?): Boolean {
        if (knownHash != null && knownHash == scriptSourceHash()) return false
        uploadScript(access, scriptId)
        val version = request(
            "POST", "https://script.googleapis.com/v1/projects/$scriptId/versions",
            access, JSONObject().put("description", "Muse Bridge ${Config.APP_VERSION}")
        )
        val versionNumber = version.getInt("versionNumber")
        val dep = findWebAppDeployment(access, scriptId, currentUrl)
            ?: throw IllegalStateException("No web-app deployment found to update")
        request(
            "PUT",
            "https://script.googleapis.com/v1/projects/$scriptId/deployments/${dep.first}",
            access,
            JSONObject().put("deploymentConfig", JSONObject()
                .put("versionNumber", versionNumber)
                .put("manifestFileName", "appsscript")
                .put("description", "Muse Bridge bridge endpoint")))
        return true
    }

    /** Calls the deployed bridge exactly like an external caller would. */
    fun bridgePing(scriptUrl: String, token: String): JSONObject {
        val body = JSONObject().put("token", token).put("action", "ping")
        return request("POST", scriptUrl, null, body)
    }

    /* ---------------- day-to-day reads/writes ---------------- */

    fun readRange(access: String, sheetId: String, range: String): List<List<String>> {
        val encoded = java.net.URLEncoder.encode(range, "UTF-8")
        val res = request(
            "GET",
            "https://sheets.googleapis.com/v4/spreadsheets/$sheetId/values/$encoded",
            access, null
        )
        val values = res.optJSONArray("values") ?: return emptyList()
        val out = mutableListOf<List<String>>()
        for (i in 0 until values.length()) {
            val row = values.getJSONArray(i)
            out.add((0 until row.length()).map { row.optString(it) })
        }
        return out
    }

    fun appendRow(access: String, sheetId: String, range: String, row: List<String>) {
        val arr = JSONArray()
        for (cell in row) arr.put(cell)
        val body = JSONObject().put("values", JSONArray().put(arr))
        val encoded = java.net.URLEncoder.encode(range, "UTF-8")
        request(
            "POST",
            "https://sheets.googleapis.com/v4/spreadsheets/$sheetId/values/$encoded:append" +
                "?valueInputOption=RAW&insertDataOption=INSERT_ROWS",
            access, body
        )
    }

    fun writeCell(access: String, sheetId: String, range: String, value: String) {
        val body = JSONObject()
            .put("range", range)
            .put("values", JSONArray().put(JSONArray().put(value)))
        val encoded = java.net.URLEncoder.encode(range, "UTF-8")
        request(
            "PUT",
            "https://sheets.googleapis.com/v4/spreadsheets/$sheetId/values/$encoded" +
                "?valueInputOption=RAW",
            access, body
        )
    }

    /** True if the setup sheet still exists in the owner's Drive. */
    fun sheetExists(access: String, sheetId: String): Boolean {
        return try {
            request(
                "GET",
                "https://www.googleapis.com/drive/v3/files/$sheetId?fields=id,trashed",
                access, null
            )
            true
        } catch (e: ApiException) {
            if (e.code == 404) false else throw e
        }
    }

    /* ---------------- search before create (no-waste) ---------------- */

    private fun driveSearch(access: String, query: String): JSONArray {
        val q = java.net.URLEncoder.encode(query, "UTF-8")
        val res = request(
            "GET",
            "https://www.googleapis.com/drive/v3/files?q=$q" +
                "&fields=files(id,name,modifiedTime)&orderBy=modifiedTime%20desc&pageSize=20",
            access, null)
        return res.optJSONArray("files") ?: JSONArray()
    }

    /** Existing "Muse Bridge" spreadsheet in this account, verified by
     *  our Info-tab marker. Null only when search finds nothing. */
    fun findBridgeSheet(access: String): String? {
        val files = driveSearch(access,
            "name = 'Muse Bridge' and mimeType = " +
                "'application/vnd.google-apps.spreadsheet' and trashed = false")
        for (i in 0 until files.length()) {
            val id = files.getJSONObject(i).optString("id")
            if (id.isEmpty()) continue
            val info = try { readRange(access, id, "Info!A1:B6") }
                       catch (e: Exception) { continue }
            val flat = info.flatten()
            if (flat.contains("version") || flat.contains("created_at")) return id
        }
        return null
    }

    /** Add any missing bridge tabs to an adopted sheet (repair). */
    fun ensureSheetTabs(access: String, sheetId: String) {
        val meta = request(
            "GET", "https://sheets.googleapis.com/v4/spreadsheets/$sheetId",
            access, null)
        val have = mutableSetOf<String>()
        val sheets = meta.optJSONArray("sheets") ?: JSONArray()
        for (i in 0 until sheets.length()) {
            have.add(sheets.getJSONObject(i)
                .optJSONObject("properties")?.optString("title") ?: "")
        }
        val missing = listOf("Info", "Tokens", "Requests", "Log")
            .filter { it !in have }
        if (missing.isEmpty()) return
        val reqs = JSONArray()
        for (title in missing) {
            reqs.put(JSONObject().put("addSheet", JSONObject()
                .put("properties", JSONObject().put("title", title))))
        }
        request(
            "POST",
            "https://sheets.googleapis.com/v4/spreadsheets/$sheetId:batchUpdate",
            access, JSONObject().put("requests", reqs))
    }

    /** Script project already bound to this sheet, if one exists. */
    fun findBoundScript(access: String, sheetId: String): String? {
        val files = driveSearch(access,
            "name = 'Muse Bridge' and mimeType = " +
                "'application/vnd.google-apps.script' and trashed = false")
        for (i in 0 until files.length()) {
            val id = files.getJSONObject(i).optString("id")
            if (id.isEmpty()) continue
            val proj = getJson(
                "https://script.googleapis.com/v1/projects/$id", access) ?: continue
            if (proj.optString("parentId") == sheetId) return id
        }
        return null
    }

    /** True if the script project still exists. */
    fun scriptExists(access: String, scriptId: String): Boolean =
        getJson("https://script.googleapis.com/v1/projects/$scriptId",
            access) != null

    /** Info-tab key/value: update the existing row, never append a
     *  duplicate on retry. */
    fun upsertInfoRow(access: String, sheetId: String, key: String, value: String) {
        val rows = readRange(access, sheetId, "Info!A:B")
        for ((idx, row) in rows.withIndex()) {
            if (row.firstOrNull() == key) {
                if (row.getOrNull(1) != value) writeCell(access, sheetId, "Info!B${idx + 1}", value)
                return
            }
        }
        appendRow(access, sheetId, "Info!A:B", listOf(key, value))
    }

    /** Move a Drive file to trash (user-confirmed cleanup of an
     *  incomplete setup; never called silently). */
    fun trashDriveFile(access: String, fileId: String) {
        request(
            "PATCH", "https://www.googleapis.com/drive/v3/files/$fileId",
            access, JSONObject().put("trashed", true))
    }
}
