package com.musebridge.muse_bridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** After a reboot, bring the bridge back if it was ON. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED &&
            Store.get(context, Store.K_BRIDGE_ON) == "1" &&
            Store.isSetUp(context)) {
            BridgeService.start(context)
        }
    }
}
