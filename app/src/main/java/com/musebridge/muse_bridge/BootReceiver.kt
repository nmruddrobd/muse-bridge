package com.musebridge.muse_bridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** After a reboot or an app update, bring the bridge back if
 *  it was ON, and run the health check (plan step 2/4): if
 *  Autostart was taken away this receiver never fires, and
 *  HealthCheck suspects it on next app open from the missing
 *  boot return. An update kills the service process; without
 *  MY_PACKAGE_REPLACED the bridge stayed down until the user
 *  opened the app by hand. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        Store.put(context, "boot_at",
            System.currentTimeMillis().toString())
        if (Store.get(context, Store.K_BRIDGE_ON) == "1" &&
            Store.isSetUp(context)) {
            try {
                BridgeService.start(context)
                Store.put(context, "update_restart", "ok")
            } catch (e: Exception) {
                // Foreground-service start can be refused from
                // the background; record it truthfully instead
                // of pretending the bridge is back.
                Store.put(context, "update_restart",
                    "refused: ${e.message?.take(60)}")
                BridgeLog.add(context,
                    "Bridge restart after update refused: " +
                        "${e.message?.take(60)}")
            }
        }
        try { HealthCheck.checkTransitions(context) }
        catch (e: Exception) { }
    }
}
