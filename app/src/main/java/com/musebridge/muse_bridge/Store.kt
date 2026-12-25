package com.musebridge.muse_bridge

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** On-device storage for the bridge's secrets and state.
 *  Values are encrypted with an AES-GCM key that never leaves the
 *  Android KeyStore; only ciphertext sits in SharedPreferences. */
object Store {
    private const val PREFS = "muse_bridge"
    private const val KEY_ALIAS = "muse_bridge_key"

    // Keys
    const val K_EMAIL = "email"
    const val K_SHEET_ID = "sheet_id"
    const val K_SCRIPT_ID = "script_id"
    const val K_SCRIPT_URL = "script_url"
    const val K_MUSE_TOKEN = "muse_token"
    const val K_BRIDGE_ON = "bridge_on"
    const val K_FB_PROJECT = "fb_project"
    const val K_FB_URL = "fb_url"
    const val K_FB_ERROR = "fb_error" // last Firebase problem, shown on live map
    const val K_TOKEN_LAST_USED = "token_last_used"
    const val K_WIZARD_DONE = "wizard_done"
    const val K_AUTOSTART_SEEN = "autostart_seen"
    const val K_API_OFF = "api_off_seen" // Apps Script API seen OFF on its page
    const val K_API_SEEN_AT = "api_seen_at" // when the API page last showed On/Off
    const val K_API_AWAIT = "api_await_on" // wizard sent user to API page, awaiting On
    const val K_AUTOSTART_SEEN_AT = "autostart_seen_at"
    const val K_RECENTS_SEEN = "recents_seen"
    const val K_ADB_STATE = "adb_state"
    const val K_SETUP_STATE = "setup_state_v1" // per-email resource map (SetupState)
    const val K_SCRIPT_HASH = "script_hash"
    const val K_COPY_CHECK = "copy_list_check" // step 3: check file list before copying
    const val K_RECOVERY_SECRET = "recovery_secret"
    const val K_AUTO_ENABLED = "setup_auto_enabled"
    const val K_AUTO_WAS_COMPLETE = "setup_auto_was_complete"
    const val K_SETUP_ACTIVE_AT = "setup_active_at" // setup page last open; automation pill only while setup session live
    const val K_CALLER_KEY = "caller_public_key" // last caller key installed, for account change
    const val K_SELECTED_CALLER = "selected_caller" // account picked in Connect header dropdown
    const val K_CALLER_NAMES = "caller_names" // JSON label -> display name the owner saved
    const val K_CALLER_KEYS = "caller_keys" // JSON label -> public key, app keeps every account key
    const val K_WATCHER_SECRET = "watcher_secret" // local 127.0.0.1 auth for Termux watcher
    const val K_TERMUX_KEYS_JSON = "termux_keys_json" // last synced Termux authorized_keys inventory
    const val K_BULK_STATE = "bulk_transfer_state" // active/orphan Drive chunk IDs for resume/cleanup
    const val K_BETA_UPDATES = "beta_updates" // "1" = include prerelease builds
    const val K_DISMISSED_UPDATE = "dismissed_update_tag" // tag dismissed with checkbox
    const val K_UPDATE_LAST_CHECK = "update_last_check_at"
    const val K_UPDATE_NOTIFIED_TAG = "update_notified_tag"
    const val K_RECOVERY_SET = "recovery_hash_set_for" // script URL the recovery hash was registered with
    const val K_ADB_KEY = "adb_key_enc" // ADB private key, Store-encrypted
    const val K_ADB_CERT = "adb_cert_enc"
    const val K_VMFILES_KEYS = "vmfiles_keys" // JSON label -> VM files key
    const val K_PHONE_TREE_URI = "phone_tree_uri" // SAF tree the owner picked for Muse manager
    const val K_PHONE_TREE_DOC = "phone_tree_doc" // last phone folder (document id) in that tree
    const val K_SETUP_ZIP_SHA = "setup_zip_sha256" // "<versionCode>:<sha256>" of embedded setup zip
    const val K_SETUP_ZIP_CHECK_AT = "setup_zip_update_check_at" // last daily update_check signal (ms)
    const val K_SETUP_ZIP_ACK_AT = "setup_zip_ack_at" // last watcher toolsSha256 match seen (ms)
    const val K_SETUP_ZIP_ACK_SHA = "setup_zip_ack_sha" // toolsSha256 the watcher last acked
    const val K_TERMINAL_PKG = "terminal_pkg" // remembered terminal package (Termux, AntiGem, etc.)
    const val K_HELPER_PKG = "helper_pkg" // remembered power helper package (Shizuku, etc.)
    const val K_AUTO_WAKE = "auto_wake_companions" // "0" = off, default "1" = silent auto-wake ON
    const val K_QUIET_MODE = "headless_quiet_mode" // "1" (default after setup) = never hijack screen
    const val K_PAUSE_ON_TOUCH = "pause_when_user_active" // "1" = block automated UI taps while user touches screen

    // Speed (owner, 2026-12-13: settings tabs were slow):
    // every get() used to reload the KeyStore and decrypt
    // again, and one tab switch did that dozens of times
    // on the UI thread. Cache the key and decrypted values
    // in memory; put/remove keep the cache exact.
    @Volatile private var cachedKey: SecretKey? = null
    private val valueCache =
        java.util.concurrent.ConcurrentHashMap<String, String>()
    private val nullCache =
        java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun key(): SecretKey {
        cachedKey?.let { return it }
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let {
            cachedKey = it.secretKey; return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        val k = gen.generateKey(); cachedKey = k; return k
    }

    fun put(ctx: Context, name: String, value: String) {
        valueCache[name] = value; nullCache.remove(name)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val ct = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val packed = cipher.iv + ct
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(name, Base64.encodeToString(packed, Base64.NO_WRAP))
            .apply()
    }

    fun get(ctx: Context, name: String): String? {
        valueCache[name]?.let { return it }
        if (name in nullCache) return null
        val stored = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(name, null)
        if (stored == null) { nullCache.add(name); return null }
        val v = try {
            val packed = Base64.decode(stored, Base64.NO_WRAP)
            val iv = packed.copyOfRange(0, 12)
            val ct = packed.copyOfRange(12, packed.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
        if (v != null) valueCache[name] = v
        else nullCache.add(name)
        return v
    }

    fun remove(ctx: Context, name: String) {
        valueCache.remove(name); nullCache.add(name)
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(name).apply()
    }

    /** Identity only: an email was picked (no Google permission). */
    fun hasEmail(ctx: Context): Boolean = get(ctx, K_EMAIL) != null

    /** Bridge live = deployed script URL + token saved for this email. */
    fun isSetUp(ctx: Context): Boolean =
        get(ctx, K_SCRIPT_URL) != null && get(ctx, K_MUSE_TOKEN) != null

    /** Quiet / headless mode: once set up, default ON so Muse Bridge never
     *  pops to the foreground or hijacks the screen uninvited. */
    fun isQuietMode(ctx: Context): Boolean =
        get(ctx, K_QUIET_MODE)?.let { it != "0" } ?: isSetUp(ctx)

    /** Silent background companion wake (default ON). */
    fun isAutoWakeOn(ctx: Context): Boolean =
        get(ctx, K_AUTO_WAKE) != "0"
}
