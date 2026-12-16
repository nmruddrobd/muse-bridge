package com.musebridge.muse_bridge

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** Combines app-saved caller keys (Store.K_CALLER_KEYS) and the live
 *  Termux ~/.ssh/authorized_keys inventory synced by Watcher v2 into
 *  one truthful view — surfacing duplicates, unknown keys, shared keys,
 *  and active-but-missing-in-Termux mismatches. */
object KeyInventory {

    private val KEY_TYPES = setOf(
        "ssh-ed25519",
        "ssh-rsa",
        "ssh-dss",
        "ecdsa-sha2-nistp256",
        "ecdsa-sha2-nistp384",
        "ecdsa-sha2-nistp521",
        "sk-ssh-ed25519@openssh.com",
        "sk-ecdsa-sha2-nistp256@openssh.com"
    )

    data class ParsedKey(
        val type: String,
        val blob: String,
        val comment: String,
        val fingerprint: String,
        val canonicalPubkey: String,
        val hasOptions: Boolean
    )

    data class TermuxEntry(
        val fingerprint: String,
        val type: String,
        val comment: String,
        val pubkey: String,
        val count: Int,
        val hasOptions: Boolean,
        val malformed: Boolean,
        val rawLine: String
    )

    enum class BadgeKind {
        ACTIVE,
        SAVED,
        IN_TERMUX,
        DUPLICATE,
        UNKNOWN,
        NOT_IN_TERMUX,
        SHARED,
        MALFORMED
    }

    data class Badge(val label: String, val kind: BadgeKind)

    data class InventoryItem(
        val id: String,
        val accountLabels: List<String>,
        val displayName: String,
        val fingerprint: String?,
        val shortFingerprint: String,
        val blob: String?,
        val comment: String,
        val pubkey: String?,
        val inApp: Boolean,
        val inTermuxCount: Int,
        val isActive: Boolean,
        val hasOptions: Boolean,
        val malformed: Boolean,
        val badges: List<Badge>
    )

    /** Parse one authorized_keys line (or pasted pubkey). Returns null
     *  for blank/comment lines or malformed entries. */
    fun parseLine(rawLine: String): ParsedKey? {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#")) return null
        val tokens = splitRespectingQuotes(trimmed)
        val typeIdx = tokens.indexOfFirst { it in KEY_TYPES }
        if (typeIdx < 0 || typeIdx + 1 >= tokens.size) return null
        val type = tokens[typeIdx]
        val blob = tokens[typeIdx + 1]
        val fp = fingerprintFromBlob(blob) ?: return null
        val comment = if (typeIdx + 2 < tokens.size)
            tokens.subList(typeIdx + 2, tokens.size).joinToString(" ")
        else ""
        val canonical = if (comment.isEmpty()) "$type $blob" else "$type $blob $comment"
        return ParsedKey(
            type = type,
            blob = blob,
            comment = comment,
            fingerprint = fp,
            canonicalPubkey = canonical,
            hasOptions = typeIdx > 0
        )
    }

    fun fingerprint(pubkey: String): String? = parseLine(pubkey)?.fingerprint

    private val SAFE_COMMENT = Regex("^[A-Za-z0-9 ._@+-]{0,64}$")

    /** Strict parser for caller keys pasted into the app: disallows
     *  authorized_keys options (e.g. command="...") and any shell
     *  metacharacters in the comment. */
    fun parseStrictCallerKey(rawLine: String): ParsedKey? {
        if (rawLine.contains('\n') || rawLine.contains('\r')) return null
        val parsed = parseLine(rawLine) ?: return null
        if (parsed.hasOptions) return null
        if (!SAFE_COMMENT.matches(parsed.comment)) return null
        return parsed
    }

    fun fingerprintFromBlob(blob: String): String? {
        if (blob.length < 16) return null
        return try {
            val decoded = Base64.decode(blob, Base64.DEFAULT)
            if (decoded.isEmpty()) return null
            val digest = MessageDigest.getInstance("SHA-256").digest(decoded)
            "SHA256:" + Base64.encodeToString(
                digest, Base64.NO_PADDING or Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }

    fun shortFingerprint(fp: String?): String {
        if (fp.isNullOrEmpty()) return "—"
        if (fp.length <= 22) return fp
        return fp.take(15) + "…" + fp.takeLast(6)
    }

    fun parseTermuxJson(json: String?): List<TermuxEntry> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            val root = JSONObject(json)
            val arr = root.optJSONArray("keys") ?: JSONArray()
            val byFp = LinkedHashMap<String, TermuxEntry>()
            val malformedList = mutableListOf<TermuxEntry>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val malformed = o.optBoolean("malformed", false)
                val raw = o.optString("raw", "")
                if (malformed) {
                    malformedList.add(
                        TermuxEntry(
                            fingerprint = "",
                            type = "",
                            comment = o.optString("comment", ""),
                            pubkey = "",
                            count = 1,
                            hasOptions = o.optBoolean("options", false),
                            malformed = true,
                            rawLine = raw
                        )
                    )
                    continue
                }
                val pubkey = o.optString("pubkey", raw).trim()
                val parsed = parseLine(pubkey)
                val fp = parsed?.fingerprint ?: o.optString("fp", "")
                if (fp.isEmpty()) {
                    malformedList.add(
                        TermuxEntry(
                            fingerprint = "",
                            type = "",
                            comment = "",
                            pubkey = pubkey,
                            count = 1,
                            hasOptions = o.optBoolean("options", false),
                            malformed = true,
                            rawLine = raw
                        )
                    )
                    continue
                }
                val existing = byFp[fp]
                if (existing == null) {
                    byFp[fp] = TermuxEntry(
                        fingerprint = fp,
                        type = parsed?.type ?: o.optString("type", ""),
                        comment = parsed?.comment ?: o.optString("comment", ""),
                        pubkey = parsed?.canonicalPubkey ?: pubkey,
                        count = 1,
                        hasOptions = parsed?.hasOptions ?: o.optBoolean("options", false),
                        malformed = false,
                        rawLine = raw
                    )
                } else {
                    byFp[fp] = existing.copy(
                        count = existing.count + 1,
                        hasOptions = existing.hasOptions ||
                            (parsed?.hasOptions ?: o.optBoolean("options", false))
                    )
                }
            }
            byFp.values.toList() + malformedList
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun merge(
        savedKeysByLabel: Map<String, String>,
        activeKey: String?,
        activeLabel: String?,
        displayNames: Map<String, String>,
        termuxKeys: List<TermuxEntry>,
        termuxSynced: Boolean
    ): List<InventoryItem> {
        val activeFp = activeKey?.let { fingerprint(it) }
        val savedByFp = LinkedHashMap<String, MutableList<Pair<String, String>>>()
        val unparseableSaved = mutableListOf<Pair<String, String>>()

        for ((label, key) in savedKeysByLabel) {
            val fp = fingerprint(key)
            if (fp == null) {
                unparseableSaved.add(label to key)
            } else {
                savedByFp.getOrPut(fp) { mutableListOf() }.add(label to key)
            }
        }

        val termuxByFp = termuxKeys.filter { !it.malformed && it.fingerprint.isNotEmpty() }
            .associateBy { it.fingerprint }
        val allFps = LinkedHashSet<String>().apply {
            addAll(savedByFp.keys)
            addAll(termuxByFp.keys)
        }

        val items = mutableListOf<InventoryItem>()
        for (fp in allFps) {
            val savedEntries = savedByFp[fp].orEmpty()
            val termux = termuxByFp[fp]
            val labels = savedEntries.map { it.first }
            val inApp = labels.isNotEmpty()
            val inTermuxCount = termux?.count ?: 0
            val pubkey = savedEntries.firstOrNull()?.second ?: termux?.pubkey
            val parsed = pubkey?.let { parseLine(it) }
            val comment = termux?.comment?.ifEmpty { parsed?.comment ?: "" }
                ?: parsed?.comment ?: ""
            val isActive = (activeFp != null && activeFp == fp) ||
                (activeLabel != null && activeLabel in labels)
            val name = when {
                labels.isNotEmpty() -> labels.joinToString(", ") {
                    displayNames[it]?.ifEmpty { it } ?: it
                }
                else -> "Unknown key"
            }

            val badges = buildList {
                if (isActive) add(Badge("ACTIVE", BadgeKind.ACTIVE))
                if (inApp) add(Badge("SAVED", BadgeKind.SAVED))
                if (labels.size > 1) add(Badge("SHARED ×${labels.size}", BadgeKind.SHARED))
                if (inTermuxCount > 0) {
                    add(Badge("IN TERMUX", BadgeKind.IN_TERMUX))
                    if (inTermuxCount > 1) {
                        add(Badge("DUPLICATE ×$inTermuxCount", BadgeKind.DUPLICATE))
                    }
                } else if (termuxSynced && inApp) {
                    add(Badge("NOT IN TERMUX", BadgeKind.NOT_IN_TERMUX))
                }
                if (!inApp && inTermuxCount > 0) {
                    add(Badge("UNKNOWN", BadgeKind.UNKNOWN))
                }
            }

            items.add(
                InventoryItem(
                    id = fp,
                    accountLabels = labels,
                    displayName = name,
                    fingerprint = fp,
                    shortFingerprint = shortFingerprint(fp),
                    blob = parsed?.blob,
                    comment = comment,
                    pubkey = pubkey,
                    inApp = inApp,
                    inTermuxCount = inTermuxCount,
                    isActive = isActive,
                    hasOptions = termux?.hasOptions ?: false,
                    malformed = false,
                    badges = badges
                )
            )
        }

        // Malformed lines observed in Termux authorized_keys
        termuxKeys.filter { it.malformed }.forEachIndexed { idx, entry ->
            items.add(
                InventoryItem(
                    id = "malformed-$idx",
                    accountLabels = emptyList(),
                    displayName = "Malformed line in Termux",
                    fingerprint = null,
                    shortFingerprint = entry.rawLine.take(28)
                        .let { if (entry.rawLine.length > 28) "$it…" else it },
                    blob = null,
                    comment = "Left untouched by watcher",
                    pubkey = null,
                    inApp = false,
                    inTermuxCount = 1,
                    isActive = false,
                    hasOptions = entry.hasOptions,
                    malformed = true,
                    badges = listOf(Badge("MALFORMED", BadgeKind.MALFORMED))
                )
            )
        }

        // Unparseable saved keys in Store (if any)
        unparseableSaved.forEachIndexed { idx, (label, key) ->
            val name = displayNames[label]?.ifEmpty { label } ?: label
            items.add(
                InventoryItem(
                    id = "bad-saved-$idx-$label",
                    accountLabels = listOf(label),
                    displayName = name,
                    fingerprint = null,
                    shortFingerprint = "Invalid saved key",
                    blob = null,
                    comment = key.take(24),
                    pubkey = key,
                    inApp = true,
                    inTermuxCount = 0,
                    isActive = label == activeLabel,
                    hasOptions = false,
                    malformed = true,
                    badges = listOf(
                        Badge("SAVED", BadgeKind.SAVED),
                        Badge("MALFORMED", BadgeKind.MALFORMED)
                    )
                )
            )
        }

        return items.sortedWith(
            compareByDescending<InventoryItem> { it.isActive }
                .thenByDescending { it.inTermuxCount > 1 }
                .thenByDescending { !it.inApp && !it.malformed }
                .thenByDescending { it.inApp && it.inTermuxCount == 0 && termuxSynced }
                .thenBy { it.displayName.lowercase() }
        )
    }

    private fun splitRespectingQuotes(line: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var inQuotes = false
        var escaped = false
        for (ch in line) {
            when {
                escaped -> { cur.append(ch); escaped = false }
                ch == '\\' && inQuotes -> { cur.append(ch); escaped = true }
                ch == '"' -> { inQuotes = !inQuotes; cur.append(ch) }
                ch.isWhitespace() && !inQuotes -> {
                    if (cur.isNotEmpty()) { out.add(cur.toString()); cur.setLength(0) }
                }
                else -> cur.append(ch)
            }
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        return out
    }
}
