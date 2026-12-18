package com.musebridge.muse_bridge

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.concurrent.thread

/** Home 3-step journey bar (Termux -> Bridge -> Muse) and 1-tap Test Connection. */
object HomeJourneyCard {

    data class Views(
        val root: LinearLayout,
        val card: LinearLayout,
        val steps: List<TextView>,
        val hint: TextView,
        val diagBtn: Button,
        val diagStatus: TextView
    )

    fun build(activity: Activity, root: LinearLayout, onRefreshed: () -> Unit): Views {
        val p = Ui.palette(activity)
        val card = Ui.card(root)
        Ui.label(card, "Setup journey")

        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, Ui.dp(activity, 4), 0, Ui.dp(activity, 8))
        }
        val labels = listOf("1 · Termux", "2 · Bridge", "3 · Muse")
        val targets = listOf(
            GuideActivity::class.java,
            SetupActivity::class.java,
            TokensActivity::class.java
        )
        val pills = labels.mapIndexed { idx, label ->
            TextView(activity).apply {
                text = label
                textSize = 12.5f
                gravity = Gravity.CENTER
                typeface = Typeface.DEFAULT_BOLD
                setPadding(Ui.dp(activity, 6), Ui.dp(activity, 9),
                    Ui.dp(activity, 6), Ui.dp(activity, 9))
                background = Ui.rounded(activity, p.surface, 14, p.surfaceStroke)
                setTextColor(p.textDim)
                setOnClickListener {
                    activity.startActivity(Intent(activity, targets[idx]))
                }
            }.also { tv ->
                row.addView(tv, LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) setMargins(Ui.dp(activity, 6), 0, 0, 0)
                })
            }
        }
        card.addView(row)

        val hint = Ui.text(card, "", 13.5f, p.textDim)
        val diagStatus = Ui.text(card, "", 13f, p.textDim).apply {
            visibility = android.view.View.GONE
            setPadding(0, Ui.dp(activity, 4), 0, Ui.dp(activity, 4))
        }
        lateinit var diagBtn: Button
        diagBtn = Ui.ghostButton(card, "Test Connection") {
            diagBtn.isEnabled = false
            diagStatus.visibility = android.view.View.VISIBLE
            diagStatus.setTextColor(p.accent)
            diagStatus.text = "◐ Testing Termux SSH, Apps Script, and Firebase…"
            runDiagnostic(activity) { summary, allOk ->
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    diagBtn.isEnabled = true
                    diagStatus.setTextColor(if (allOk) p.success else p.error)
                    diagStatus.text = summary
                    onRefreshed()
                }
            }
        }
        return Views(root, card, pills, hint, diagBtn, diagStatus)
    }

    fun refresh(
        activity: Activity,
        views: Views,
        sshAwake: Boolean?,
        callerAlive: Boolean?
    ) {
        val p = Ui.palette(activity)
        val bridgeDone = Store.isSetUp(activity) && SetupState.firebaseReady(activity)
        val termuxDone = sshAwake == true
        val hasKey = Store.get(activity, Store.K_CALLER_KEY) != null ||
            (Store.get(activity, Store.K_CALLER_KEYS)?.contains("ssh-") == true)
        val museDone = callerAlive == true && bridgeDone && hasKey
        val states = listOf(termuxDone, bridgeDone, museDone)
        val cur = states.indexOfFirst { !it }
        val names = listOf("Termux", "Bridge", "Muse")
        views.steps.forEachIndexed { i, tv ->
            tv.text = if (states[i]) "${i + 1} · ${names[i]} ✓" else "${i + 1} · ${names[i]}"
            val warnStep = (i == 0 && !termuxDone) || (i == 2 && bridgeDone && !hasKey)
            val bg = when {
                states[i] -> p.success
                warnStep -> 0xFFFBBF24.toInt()
                i == cur -> p.accent
                else -> p.surface
            }
            val fg = if (states[i] || warnStep || i == cur) p.onAccent else p.textDim
            val stroke = if (states[i] || warnStep || i == cur) null else p.surfaceStroke
            tv.background = Ui.rounded(activity, bg, 14, stroke)
            tv.setTextColor(fg)
        }
        views.hint.text = when {
            cur == 0 -> "⚠ Termux SSH asleep — tap 1 · Termux to wake it up."
            cur == 1 -> "Next: tap 2 · Bridge to finish Google + Firebase setup."
            cur == 2 && !hasKey -> "⚠ Muse SSH key missing — tap 3 · Muse to add key."
            cur == 2 -> "Next: tap 3 · Muse to hand Muse your pair + zip."
            else -> "All 3 steps ready ✓"
        }
        views.hint.setTextColor(when {
            cur < 0 -> p.success
            cur == 0 || (cur == 2 && !hasKey) -> 0xFFFBBF24.toInt()
            else -> p.textDim
        })
        val root = views.root
        val card = views.card
        val wantIndex = if (cur < 0) root.childCount - 1 else 0
        if (root.indexOfChild(card) != wantIndex) {
            root.removeView(card)
            root.addView(card, if (cur < 0) root.childCount else 0)
        }
    }

    private fun runDiagnostic(
        activity: Activity,
        done: (String, Boolean) -> Unit
    ) {
        thread {
            val sshOk = SshCheck.banner() != null
            HealthCheck.recordProbe(activity, HealthCheck.TERMUX, sshOk,
                if (sshOk) "sshd awake" else "sshd asleep")

            val url = Store.get(activity, Store.K_SCRIPT_URL)
            val tok = Store.get(activity, Store.K_MUSE_TOKEN)
            val scriptOk = if (url != null && tok != null) {
                try {
                    BridgeClient.checkBridge(url, tok).state == BridgeClient.PingState.LIVE
                } catch (_: Exception) { false }
            } else null

            val fb = Store.get(activity, Store.K_FB_URL)
            val fbOk = if (fb != null && tok != null) {
                try {
                    val space = BridgeClient.sha256Hex(tok)
                    val u = java.net.URL("$fb/s/$space/selftest.json?print=silent")
                    val c = u.openConnection() as java.net.HttpURLConnection
                    c.requestMethod = "PUT"; c.doOutput = true
                    c.connectTimeout = 8000; c.readTimeout = 8000
                    c.outputStream.use { it.write("\"ok\"".toByteArray()) }
                    val ok = c.responseCode in 200..299
                    if (ok) {
                        try {
                            val d = u.openConnection() as java.net.HttpURLConnection
                            d.requestMethod = "DELETE"; d.responseCode
                        } catch (_: Exception) { }
                    }
                    ok
                } catch (_: Exception) { false }
            } else null

            val hasKey = Store.get(activity, Store.K_CALLER_KEY) != null ||
                (Store.get(activity, Store.K_CALLER_KEYS)?.contains("ssh-") == true)
            val parts = listOf(
                (if (sshOk) "✓" else "✕") + " Termux SSH: " + (if (sshOk) "awake" else "asleep"),
                when (scriptOk) {
                    true -> "✓ Apps Script: live"
                    false -> "✕ Apps Script: unreachable"
                    null -> "○ Apps Script: not set up"
                },
                when (fbOk) {
                    true -> "✓ Firebase: ok"
                    false -> "✕ Firebase: failed"
                    null -> "○ Firebase: not set up"
                },
                (if (hasKey) "✓" else "✕") + " Muse SSH key: " +
                    (if (hasKey) "saved" else "missing — add in Connect Muse")
            )
            val allOk = sshOk && scriptOk == true && fbOk == true && hasKey
            done(parts.joinToString("\n"), allOk)
        }
    }
}
