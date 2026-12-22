package com.musebridge.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * F-7: re-establish the bridge after a reboot.
 *
 * Android does NOT let an app re-enable its own accessibility service
 * programmatically, so there is no silent restart: on boot we bring the
 * settings screen forward so the user can confirm the service is still
 * on (and the battery exemption is set). The accessibility service itself
 * is re-bound by the system once it is enabled.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        BridgeLog.init(ctx)
        BridgeLog.d("bridge", "boot completed — prompting to re-check bridge status")
        try {
            val i = Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)
        } catch (e: Exception) {
            BridgeLog.d("bridge", "boot: could not open MainActivity: ${e.message}")
        }
    }
}
