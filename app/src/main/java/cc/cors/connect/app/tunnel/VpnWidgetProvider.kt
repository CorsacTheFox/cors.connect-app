package cc.cors.connect.app.tunnel

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.util.Log
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import cc.cors.connect.app.MainActivity
import cc.cors.connect.app.R
import cc.cors.connect.app.util.Prefs

/**
 * Home-screen widget: server name + state, one tap connects to the selected
 * server or disconnects (same logic as the quick-settings tile).
 */
class VpnWidgetProvider : AppWidgetProvider() {

    companion object {
        private const val ACTION_TOGGLE = "cc.cors.connect.app.WIDGET_TOGGLE"

        /** Re-renders every placed widget (called on tunnel state changes). */
        fun refresh(context: Context) {
            val manager = AppWidgetManager.getInstance(context) ?: return
            val ids = try {
                manager.getAppWidgetIds(ComponentName(context, VpnWidgetProvider::class.java))
            } catch (_: Exception) {
                return
            }
            if (ids.isNotEmpty()) render(context, manager, ids)
        }

        private fun render(context: Context, manager: AppWidgetManager, ids: IntArray) {
            val active = TunnelServiceState.isTunnelActive(context)
            val views = RemoteViews(context.packageName, R.layout.widget_vpn)
            views.setTextViewText(R.id.widgetName, Prefs.activeXrayServer?.remark ?: context.getString(R.string.app_name))
            views.setTextViewText(
                R.id.widgetStatus,
                context.getString(if (active) R.string.tile_active else R.string.tile_disconnected),
            )
            views.setInt(
                R.id.widgetPower, "setColorFilter",
                context.getColor(if (active) R.color.accent_emerald else R.color.ink_3),
            )
            val toggle = Intent(context, VpnWidgetProvider::class.java).setAction(ACTION_TOGGLE)
            val pi = PendingIntent.getBroadcast(
                context, 0, toggle, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            views.setOnClickPendingIntent(R.id.widgetRoot, pi)
            manager.updateAppWidget(ids, views)
        }
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        render(context, manager, ids)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action != ACTION_TOGGLE) return
        if (TunnelServiceState.isAnyTunnelComponentRunning(context)) {
            XrayVpnService.requestStop(context)
        } else if (Prefs.activeXrayServer != null && VpnService.prepare(context) == null) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, XrayVpnService::class.java))
            } catch (e: Exception) {
                Log.w("VpnWidget", "Start failed: ${e.message}")
                openApp(context)
            }
        } else {
            // No server or no VPN consent yet: only the app can sort that out.
            openApp(context)
        }
        refresh(context)
    }

    private fun openApp(context: Context) {
        context.startActivity(
            Intent(context, MainActivity::class.java)
                .setAction(MainActivity.ACTION_AUTO_START)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
    }
}
