package com.musebridge.muse_bridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** After a reboot, bring the bridge back if it was ON, and run
 *  the health check (plan step 2/4): if Autostart was taken
 *  away this receiver never fires, and HealthCheck suspects it
 *  on next app open from the missing boot return. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        Store.put(context, "boot_at",
            System.currentTimeMillis().toString())
        if (Store.get(context, Store.K_BRIDGE_ON) == "1" &&
            Store.isSetUp(context)) {
            BridgeService.start(context)
        }
        try { HealthCheck.checkTransitions(context) }
        catch (e: Exception) { }
    }
}
