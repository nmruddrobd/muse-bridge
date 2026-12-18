package com.musebridge.muse_bridge

import android.content.Context
import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Security
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.TimeUnit

/** The app's own ADB client: pairs with this phone's adbd over
 *  wireless debugging (SPAKE2+TLS via libadb-android, Apache-2.0
 *  option), no Shizuku app or PC needed. Key stays app-private. */
class AdbClient private constructor(ctx: Context) : AbsAdbConnectionManager() {

    private val appCtx = ctx.applicationContext
    private val dir = File(ctx.filesDir, "adb").apply { mkdirs() }
    private val keyFile = File(dir, "adb_key")
    private val certFile = File(dir, "adb_cert")
    private val privKey: PrivateKey
    private val cert: Certificate

    init {
        Security.removeProvider("BC")
        Security.addProvider(BouncyCastleProvider())
        setApi(Build.VERSION.SDK_INT)
        setTimeout(15, TimeUnit.SECONDS)
        // Key + cert live encrypted in Store (Android KeyStore).
        // Older builds kept plaintext files: migrate once, then
        // remove the plaintext copies.
        var keyB64 = Store.get(appCtx, Store.K_ADB_KEY)
        var certB64 = Store.get(appCtx, Store.K_ADB_CERT)
        if (keyB64 == null && keyFile.exists() && certFile.exists()) {
            keyB64 = android.util.Base64.encodeToString(
                keyFile.readBytes(), android.util.Base64.NO_WRAP)
            certB64 = android.util.Base64.encodeToString(
                certFile.readBytes(), android.util.Base64.NO_WRAP)
            Store.put(appCtx, Store.K_ADB_KEY, keyB64)
            Store.put(appCtx, Store.K_ADB_CERT, certB64)
            keyFile.delete(); certFile.delete()
        }
        if (keyB64 == null || certB64 == null) {
            val (k, c) = generate()
            keyB64 = k; certB64 = c
        }
        privKey = KeyFactory.getInstance("RSA").generatePrivate(
            PKCS8EncodedKeySpec(android.util.Base64.decode(
                keyB64!!, android.util.Base64.NO_WRAP)))
        cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(java.io.ByteArrayInputStream(
                android.util.Base64.decode(
                    certB64!!, android.util.Base64.NO_WRAP)))
    }

    private fun generate(): Pair<String, String> {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
            .generateKeyPair()
        val name = X500Name("CN=Muse Bridge")
        val now = System.currentTimeMillis()
        val builder = JcaX509v3CertificateBuilder(
            name, BigInteger.valueOf(now), Date(now - 86400000),
            Date(now + 10L * 365 * 86400000), name, pair.public)
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(pair.private)
        val certificate = JcaX509CertificateConverter()
            .getCertificate(builder.build(signer))
        val k = android.util.Base64.encodeToString(
            pair.private.encoded, android.util.Base64.NO_WRAP)
        val c = android.util.Base64.encodeToString(
            certificate.encoded, android.util.Base64.NO_WRAP)
        Store.put(appCtx, Store.K_ADB_KEY, k)
        Store.put(appCtx, Store.K_ADB_CERT, c)
        return k to c
    }

    override fun getPrivateKey(): PrivateKey = privKey
    override fun getCertificate(): Certificate = cert
    override fun getDeviceName(): String = "Muse Bridge"

    companion object {
        @Volatile private var instance: AdbClient? = null
        fun get(ctx: Context): AdbClient = instance ?: synchronized(this) {
            instance ?: AdbClient(ctx.applicationContext).also { instance = it }
        }

        fun pair(ctx: Context, port: Int, code: String): String = try {
            val ok = get(ctx).pair("127.0.0.1", port, code)
            if (ok) Store.put(ctx, Store.K_ADB_STATE, "paired")
            BridgeLog.add(ctx, "ADB pair ${if (ok) "ok" else "failed"}")
            if (ok) "OK paired" else "ERROR pairing failed"
        } catch (e: Exception) { "ERROR ${e.message}" }

        fun connect(ctx: Context, port: Int): String = try {
            val ok = get(ctx).connect("127.0.0.1", port)
            Store.put(ctx, Store.K_ADB_STATE,
                if (ok) "connected" else "paired")
            if (ok) "OK connected" else "ERROR connect failed"
        } catch (e: Exception) {
            Store.put(ctx, Store.K_ADB_STATE, "paired")
            "ERROR ${e.message}"
        }

        /** Shell output cap (500 KB Drive rule): shell output is
         *  an unbounded stream, so at most 256 KB is ever read
         *  back; anything larger belongs in a file moved via the
         *  Drive bulk lane. The marker says so plainly. */
        const val SHELL_OUTPUT_CAP = 256 * 1024
        const val SHELL_TRUNCATED_MARKER =
            "\n[truncated: shell output exceeded 256 KB — " +
            "write large output to a file and move it via the " +
            "Drive bulk lane]"

        /** Read at most [cap] bytes; second value = was truncated. */
        fun readCapped(input: java.io.InputStream,
                       cap: Int = SHELL_OUTPUT_CAP): Pair<String, Boolean> {
            val buf = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(16384)
            var truncated = false
            while (true) {
                val want = minOf(chunk.size, cap + 1 - buf.size())
                if (want <= 0) { truncated = true; break }
                val n = input.read(chunk, 0, want)
                if (n < 0) break
                if (buf.size() + n > cap) {
                    buf.write(chunk, 0, cap - buf.size())
                    truncated = true
                    break
                }
                buf.write(chunk, 0, n)
            }
            return String(buf.toByteArray(), Charsets.UTF_8) to truncated
        }

        fun cappedText(raw: String, truncated: Boolean): String {
            val text = raw.trim()
            return when {
                truncated -> text + SHELL_TRUNCATED_MARKER
                text.isEmpty() -> "OK"
                else -> text
            }
        }

        fun shell(ctx: Context, command: String): String = try {
            val stream = get(ctx).openStream("shell:$command")
            val (out, truncated) = readCapped(stream.openInputStream())
            stream.close()
            Store.put(ctx, Store.K_ADB_STATE, "connected")
            BridgeLog.add(ctx, "ADB shell (command not logged)")
            cappedText(out, truncated)
        } catch (e: Exception) {
            // A failed shell proves the stored "connected" was
            // stale — downgrade so no surface stays false-green.
            if (Store.get(ctx, Store.K_ADB_STATE) == "connected")
                Store.put(ctx, Store.K_ADB_STATE, "paired")
            "ERROR ${e.message}"
        }

    /** Live probe for the Test button: real shell round-trip. */
    fun test(ctx: Context): String {
        val out = shell(ctx, "echo muse-bridge-adb-ok")
        return if (out.contains("muse-bridge-adb-ok"))
            "ADB: connected — shell answered ✓"
        else "ADB: not connected — shell did not answer. " +
            "Pair/connect again above."
    }
    }
}
