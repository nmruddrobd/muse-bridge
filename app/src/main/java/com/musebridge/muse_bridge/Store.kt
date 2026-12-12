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
    const val K_REFRESH = "refresh_token"
    const val K_ACCESS = "access_token"
    const val K_ACCESS_EXP = "access_exp"
    const val K_EMAIL = "email"
    const val K_SHEET_ID = "sheet_id"
    const val K_SCRIPT_ID = "script_id"
    const val K_SCRIPT_URL = "script_url"
    const val K_MUSE_TOKEN = "muse_token"
    const val K_PKCE_VERIFIER = "pkce_verifier"
    const val K_OAUTH_STATE = "oauth_state"
    const val K_AUTH_ERROR = "auth_error"
    const val K_BRIDGE_ON = "bridge_on"
    const val K_FB_PROJECT = "fb_project"
    const val K_FB_URL = "fb_url"
    const val K_WIZARD_DONE = "wizard_done"
    const val K_AUTOSTART_SEEN = "autostart_seen"
    const val K_RECENTS_SEEN = "recents_seen"
    const val K_ADB_STATE = "adb_state"
    const val K_SETUP_STATE = "setup_state_v1" // per-email resource map (SetupState)
    const val K_SCRIPT_HASH = "script_hash"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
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
        return gen.generateKey()
    }

    fun put(ctx: Context, name: String, value: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val ct = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val packed = cipher.iv + ct
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(name, Base64.encodeToString(packed, Base64.NO_WRAP))
            .apply()
    }

    fun get(ctx: Context, name: String): String? {
        val stored = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(name, null) ?: return null
        return try {
            val packed = Base64.decode(stored, Base64.NO_WRAP)
            val iv = packed.copyOfRange(0, 12)
            val ct = packed.copyOfRange(12, packed.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    fun remove(ctx: Context, name: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(name).apply()
    }

    fun isSignedIn(ctx: Context): Boolean =
        get(ctx, K_REFRESH) != null || get(ctx, K_ACCESS) != null
    fun isSetUp(ctx: Context): Boolean =
        get(ctx, K_SHEET_ID) != null && get(ctx, K_SCRIPT_URL) != null
}
