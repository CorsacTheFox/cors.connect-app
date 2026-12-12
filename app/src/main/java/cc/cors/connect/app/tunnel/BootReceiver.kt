package cc.cors.connect.app.tunnel

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.util.Log
import androidx.core.content.ContextCompat
import cc.cors.connect.app.util.Prefs

/**
 * "Connect when the phone starts": brings the tunnel up after boot when the
 * user turned it on and the VPN consent was already given (the consent dialog
 * needs an activity, so without it nothing happens).
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!Prefs.connectOnBoot) return
        if (Prefs.activeXrayServer == null) return
        if (VpnService.prepare(context) != null) return
        if (TunnelServiceState.isAnyTunnelComponentRunning(context)) return
        try {
            ContextCompat.startForegroundService(context, Intent(context, XrayVpnService::class.java))
        } catch (e: Exception) {
            Log.w("BootReceiver", "Auto-connect after boot failed: ${e.message}")
        }
    }
}
