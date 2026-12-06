package cc.cors.connect.app.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Toast
import androidx.fragment.app.Fragment
import cc.cors.connect.app.R
import cc.cors.connect.app.tunnel.ConnectTarget
import cc.cors.connect.app.tunnel.ConnectionMode
import cc.cors.connect.app.tunnel.VpnStatus
import cc.cors.connect.app.util.Prefs
import cc.cors.connect.app.xray.XrayServer
import cc.cors.connect.app.xray.XraySubscriptionRefresher
import cc.cors.connect.app.xray.isSupportedXrayShareLink
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

class MainFragment : Fragment(R.layout.fragment_main_screen), XrayServersListener {

    private val scanQrLauncher = registerForActivityResult(ScanContract()) { result ->
        val scanned = result.contents?.trim().orEmpty()
        if (scanned.isEmpty()) return@registerForActivityResult
        when {
            // Xray share link -> the "add server" sheet as before.
            scanned.isSupportedXrayShareLink() ->
                AddXraySubscriptionSheet.show(parentFragmentManager, scanned)
            // Any other http(s) URL is a subscription link — `…/sub/<token>`
            // or a custom sub domain like `https://subs.example/<token>` (no
            // `/sub/` segment, which this used to require). The add sheet
            // imports the servers AND triggers the implicit Cors.Connect
            // sign-in with the same link.
            scanned.startsWith("http://", ignoreCase = true) ||
                scanned.startsWith("https://", ignoreCase = true) ->
                AddXraySubscriptionSheet.show(parentFragmentManager, scanned)
            else ->
                Toast.makeText(requireContext(), R.string.scan_qr_unsupported, Toast.LENGTH_SHORT).show()
        }
    }

    private var content: MainFragmentView? = null
    private var pendingStatus: VpnStatus? = null
    private var connectedSinceMs: Long = 0L
    private var lastRxBytes: Long = 0L
    private var lastTxBytes: Long = 0L
    private var lastSampleMs: Long = 0L
    private val tickHandler = Handler(Looper.getMainLooper())
    private val tickRunnable = object : Runnable {
        override fun run() {
            refreshStats()
            tickHandler.postDelayed(this, 1000L)
        }
    }

    /** One row of the "service availability" check: outcome + RTT when up. */
    data class ServiceStatus(val name: String, val ok: Boolean, val rttMs: Int)

    interface Host {
        fun onConnectPressed(target: ConnectTarget)
        fun onDisconnectPressed()
        fun onServiceCheckPressed(callback: (List<ServiceStatus>) -> Unit)
        fun isTunnelActive(): Boolean
        fun currentStatus(): VpnStatus?
        fun onConnectRetry()
    }

    companion object {
        /**
         * Popular services probed by the availability button, in display
         * order: display name → host used for the probe (HTTPS :443).
         */
        val SERVICE_TARGETS: List<Pair<String, String>> = listOf(
            "YouTube" to "www.youtube.com",
            "Telegram" to "web.telegram.org",
            "WhatsApp" to "web.whatsapp.com",
            "Discord" to "discord.com",
            "ChatGPT" to "chatgpt.com",
            "Claude" to "claude.ai",
            "Gemini" to "gemini.google.com",
            "X / Twitter" to "x.com",
            "Facebook" to "www.facebook.com",
            "TikTok" to "www.tiktok.com",
            "Spotify" to "open.spotify.com",
            "Netflix" to "www.netflix.com",
            "Twitch" to "www.twitch.tv",
            "LinkedIn" to "www.linkedin.com",
            "Signal" to "signal.org",
            "Instagram" to "www.instagram.com",
        )
    }

    override fun onViewCreated(rootView: View, savedInstanceState: Bundle?) {
        val container = MainFragmentView(rootView)
        content = container

        container.bindXrayServers(Prefs.xraySavedServers, Prefs.xrayActiveServerId)
        container.bindHero(connected = isHostConnected(), status = hostStatus())
        if (!isResumed) container.pauseAnimations()

        // The only thing to "add" is an Xray subscription/server.
        container.onAddCallClicked = { AddXraySubscriptionSheet.show(parentFragmentManager) }
        container.onRefreshSubscriptionsClicked = { refreshSubscriptions() }
        container.onPingCheckClicked = { content?.invalidatePings() }
        container.onPullToRefresh = {
            content?.invalidatePings()
            if (Prefs.xraySubscriptions.isEmpty()) content?.stopPullRefresh() else refreshSubscriptions()
        }
        container.onScanQrClicked = {
            scanQrLauncher.launch(
                ScanOptions()
                    .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    .setPrompt(getString(R.string.scan_qr_prompt))
                    .setBeepEnabled(false)
                    .setOrientationLocked(false)
                    .setCaptureActivity(QrCaptureActivity::class.java)
            )
        }
        container.onHeroPressed = {
            if (isHostConnected() || isHostConnecting()) {
                host()?.onDisconnectPressed()
            } else {
                Prefs.activeXrayServer?.let {
                    host()?.onConnectPressed(ConnectTarget.Xray(it))
                }
            }
        }
        container.onServiceCheckPressed = {
            container.showServicesRunning()
            ServiceCheckDialog.open(parentFragmentManager)
            host()?.onServiceCheckPressed { results ->
                // The check is sequential — every callback carries one more
                // row; only the final batch resets the button label.
                if (results.size >= SERVICE_TARGETS.size) {
                    container.showServicesResults(results)
                }
                ServiceCheckDialog.publish(results)
            }
        }
        // Quick-access chips: the settings a user tweaks often, right on the
        // main screen instead of buried in the settings tab.
        container.onQuickSplitClicked = {
            (activity as? MainActivityHost)?.pushSubPage(SplitTunnelingScreenFragment())
        }
        container.onQuickDnsClicked = { DnsActionSheet.show(parentFragmentManager) { } }
        // Subscription bot chip — opens @corsxray2bot in Telegram (or the
        // web profile as fallback) to check / buy a subscription.
        container.onQuickBotClicked = {
            if (!container.runSpeedTest()) {
                Toast.makeText(requireContext(), R.string.speed_test_xray_only, Toast.LENGTH_SHORT).show()
            }
        }
        // The "5-minute limit" warning links straight to the bot to get a subscription.
        container.onAuthHintBotClicked = {
            openSubscriptionBot()
        }
        container.onAllServersClicked = {
            (activity as? MainActivityHost)?.openServersTab()
        }
        container.onEntrySelected = { target ->
            val before = Prefs.xrayActiveServerId
            when (target) {
                is ConnectTarget.Xray -> {
                    Prefs.xrayAutoBest = false
                    Prefs.xrayActiveServerId = target.server.id
                    Prefs.connectionMode = ConnectionMode.XRAY
                }
            }
            container.refresh()
            reconnectIfSwitched(before)
        }
        container.onAutoBestClicked = {
            val before = Prefs.xrayActiveServerId
            Prefs.xrayAutoBest = true
            Prefs.connectionMode = ConnectionMode.XRAY
            container.applyAutoBest()
            container.refresh()
            reconnectIfSwitched(before)
        }
        container.onEntryLongPressed = { target ->
            when (target) {
                is ConnectTarget.Xray -> showServerRowMenu(target.server)
            }
        }

        updateSubscriptionStats()

        container.onConnectRetryClicked = { host()?.onConnectRetry() }
        container.onHelpRequested = { title, body ->
            ConfirmActionSheet.show(
                manager = parentFragmentManager,
                title = title,
                subtitle = body,
                confirmLabel = getString(R.string.help_ok),
                cancelLabel = getString(R.string.help_close),
                onConfirm = { },
            )
        }
        container.bindConnectLog(connectLogState, connectLogLines, connectLogFailure)

        pendingStatus?.let { container.bindStatus(it) }
        pendingStatus = null
    }

    override fun onResume() {
        super.onResume()
        content?.bindXrayServers(Prefs.xraySavedServers, Prefs.xrayActiveServerId)
        content?.bindHero(connected = isHostConnected(), status = hostStatus())
        updateSubscriptionStats()
        content?.resumeAnimations()
        // Auto-refresh the on-screen pings every 10s, both in the list and the
        // connected route view.
        content?.startPingUpdates()
        if (isHostConnected()) {
            tickHandler.removeCallbacks(tickRunnable)
            tickHandler.postDelayed(tickRunnable, 1000L)
        }
    }

    override fun onPause() {
        super.onPause()
        content?.pauseAnimations()
        content?.stopPingUpdates()
        tickHandler.removeCallbacks(tickRunnable)
    }

    override fun onDestroyView() {
        tickHandler.removeCallbacks(tickRunnable)
        content?.detach()
        content = null
        super.onDestroyView()
    }

    fun onStatusChanged(status: VpnStatus) {
        val container = content
        if (container != null) {
            container.bindStatus(status)
        } else {
            pendingStatus = status
        }
        if (isHostConnected()) refreshStats()
    }

    fun onStatusTextChanged(text: String) {
        content?.bindStatusText(text)
    }

    // ---- live connect log -------------------------------------------------
    // State lives here (not in the view) so it survives view re-creation.
    private val connectLogLines = ArrayDeque<String>()
    private var connectLogState = MainFragmentView.ConnectLogState.HIDDEN
    private var connectLogFailure: String? = null

    fun connectLogBegin() {
        connectLogLines.clear()
        connectLogFailure = null
        connectLogState = MainFragmentView.ConnectLogState.RUNNING
        content?.bindConnectLog(connectLogState, connectLogLines, null)
    }

    fun connectLogAppend(line: String) {
        if (connectLogState == MainFragmentView.ConnectLogState.HIDDEN) return
        line.lines().filter { it.isNotBlank() }.forEach {
            connectLogLines.addLast(it)
            while (connectLogLines.size > MainFragmentView.CONNECT_LOG_MAX_LINES) connectLogLines.removeFirst()
        }
        content?.appendConnectLog(connectLogLines)
    }

    fun connectLogFailed(message: String) {
        if (connectLogState == MainFragmentView.ConnectLogState.HIDDEN) connectLogLines.clear()
        connectLogFailure = message
        connectLogState = MainFragmentView.ConnectLogState.FAILED
        content?.bindConnectLog(connectLogState, connectLogLines, message)
    }

    fun connectLogConnected() {
        if (connectLogState == MainFragmentView.ConnectLogState.HIDDEN) return
        connectLogState = MainFragmentView.ConnectLogState.CONNECTED
        content?.bindConnectLog(connectLogState, connectLogLines, null)
    }

    fun connectLogHide() {
        connectLogState = MainFragmentView.ConnectLogState.HIDDEN
        connectLogFailure = null
        content?.bindConnectLog(connectLogState, connectLogLines, null)
    }

    fun onConnectedChanged(connected: Boolean) {
        if (connected) {
            if (connectedSinceMs == 0L) connectedSinceMs = System.currentTimeMillis()
        } else {
            connectedSinceMs = 0L
        }
        lastSampleMs = 0L
        if (!isResumed) return
        content?.bindHero(connected = connected, status = hostStatus())
        if (connected) {
            refreshStats()
            tickHandler.removeCallbacks(tickRunnable)
            tickHandler.postDelayed(tickRunnable, 1000L)
        } else {
            tickHandler.removeCallbacks(tickRunnable)
        }
    }

    override fun onXrayServersChanged() {
        content?.bindXrayServers(Prefs.xraySavedServers, Prefs.xrayActiveServerId)
        // A subscription import can complete the implicit Cors.Connect
        // sign-in — re-evaluate the "authorization required" hint.
        content?.updateAuthHint()
        // A refresh/import may have brought fresh quota numbers.
        content?.let { updateSubscriptionStats() }
    }

    /**
     * Manual subscription refresh from the header button: re-fetches every
     * subscription and swaps the server list without touching the running
     * tunnel (see [XraySubscriptionRefresher]). Toasts the outcome and
     * re-renders the main list with the fresh servers.
     */
    private fun refreshSubscriptions() {
        val view = content ?: return
        if (Prefs.xraySubscriptions.isEmpty()) {
            Toast.makeText(requireContext(), R.string.xray_refresh_none, Toast.LENGTH_SHORT).show()
            view.stopPullRefresh()
            return
        }
        view.showSubscriptionsRefreshing()
        XraySubscriptionRefresher.refreshAll { result ->
            if (!isAdded) return@refreshAll
            view.stopSubscriptionsRefreshing()
            view.stopPullRefresh()
            view.bindXrayServers(Prefs.xraySavedServers, Prefs.xrayActiveServerId)
            // The refresh may have brought fresh quota numbers (traffic/expiry).
            updateSubscriptionStats()
            val res = when {
                result.okSubscriptions == 0 -> getString(R.string.xray_refresh_failed)
                else -> getString(
                    R.string.xray_refresh_done,
                    result.okSubscriptions,
                    result.totalSubscriptions,
                    result.totalServers,
                )
            }
            Toast.makeText(requireContext(), res, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showServerRowMenu(server: XrayServer) {
        MenuActionSheet.show(
            manager = parentFragmentManager,
            title = server.remark,
            subtitle = server.summary,
            items = listOf(
                MenuActionSheet.MenuItem("active", getString(R.string.xray_server_menu_set_active), R.drawable.ic_check),
                MenuActionSheet.MenuItem("rename", getString(R.string.xray_server_menu_rename), R.drawable.ic_action_pencil),
                MenuActionSheet.MenuItem("delete", getString(R.string.xray_server_menu_delete), R.drawable.ic_setting_trash, danger = true),
            ),
        ) { item ->
            when (item.id) {
                "active" -> {
                    Prefs.xrayActiveServerId = server.id
                    onXrayServersChanged()
                }
                "rename" -> promptRenameServer(server)
                "delete" -> confirmDeleteServer(server)
            }
        }
    }

    private fun promptRenameServer(server: XrayServer) {
        InputActionSheet.show(
            manager = parentFragmentManager,
            title = getString(R.string.xray_server_rename_title),
            fieldLabel = getString(R.string.sheet_field_name),
            initialValue = server.remark,
        ) { newName ->
            if (newName != server.remark) {
                Prefs.renameXrayServer(server.id, newName)
                onXrayServersChanged()
            }
        }
    }

    private fun confirmDeleteServer(server: XrayServer) {
        ConfirmActionSheet.show(
            manager = parentFragmentManager,
            title = getString(R.string.xray_server_delete_title),
            subtitle = getString(R.string.xray_server_delete_confirm, server.remark),
            confirmLabel = getString(R.string.confirm_delete),
            cancelLabel = getString(R.string.sheet_cancel),
            destructive = true,
        ) {
            Prefs.removeXrayServer(server.id)
            onXrayServersChanged()
        }
    }

    private fun refreshStats() {
        val view = content ?: return
        val uptimeMs = if (connectedSinceMs > 0L) System.currentTimeMillis() - connectedSinceMs else 0L
        val modeLabel = getString(R.string.stat_mode_xray)
        view.setStats(uptimeText = formatUptime(uptimeMs), mode = modeLabel)
        sampleThroughput(view)
    }

    /**
     * Device-wide RX/TX byte deltas since the last tick. While the tunnel is
     * up virtually all of it is tunnel traffic, so it's a fair real-time
     * read-out for the speed cells and the sparkline.
     */
    private fun sampleThroughput(view: MainFragmentView) {
        val rx = android.net.TrafficStats.getTotalRxBytes()
        val tx = android.net.TrafficStats.getTotalTxBytes()
        val now = System.currentTimeMillis()
        val invalid = rx == android.net.TrafficStats.UNSUPPORTED.toLong() ||
            tx == android.net.TrafficStats.UNSUPPORTED.toLong()
        if (!invalid && lastSampleMs > 0L && now > lastSampleMs) {
            val secs = (now - lastSampleMs) / 1000.0
            val rxRate = ((rx - lastRxBytes).coerceAtLeast(0) / secs).toLong()
            val txRate = ((tx - lastTxBytes).coerceAtLeast(0) / secs).toLong()
            view.setThroughput(rxRate, txRate)
        }
        lastRxBytes = rx
        lastTxBytes = tx
        lastSampleMs = now
    }

    private fun formatUptime(ms: Long): String {
        if (ms <= 0L) return "00:00:00"
        val totalSeconds = ms / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds / 60L) % 60L
        val seconds = totalSeconds % 60L
        return "%02d:%02d:%02d".format(hours, minutes, seconds)
    }

    /** Telegram bot for checking / buying a subscription: @corsxray2bot. */
    private fun openSubscriptionBot() {
        val ctx = context ?: return
        // tg:// first (opens the app directly), web profile as fallback.
        val tgUri = android.net.Uri.parse("tg://resolve?domain=corsxray2bot")
        val webUri = android.net.Uri.parse("https://t.me/corsxray2bot")
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, tgUri)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            ctx.startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            try {
                ctx.startActivity(
                    android.content.Intent(android.content.Intent.ACTION_VIEW, webUri)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: android.content.ActivityNotFoundException) {
            }
        }
    }

    /**
     * Fills the subscription quota card: traffic used (of total, or "used X"
     * for unlimited) and whole days left before the earliest expiry. Values
     * come from the `subscription-userinfo` header the panel sends with the
     * feed, captured by each subscription refresh. Aggregated across all
     * subscriptions; the card hides while nothing has reported anything.
     */
    private fun updateSubscriptionStats() {
        val view = content ?: return
        val subs = Prefs.xraySubscriptions
        val usedTotal = subs.sumOf { it.usedBytes }
        val quotaTotal = subs.sumOf { it.totalBytes }
        val expires = subs.map { it.expireAtSec }.filter { it > 0L }
        val earliestExpire = expires.minOrNull()

        val trafficText = when {
            usedTotal <= 0L && quotaTotal <= 0L -> null
            quotaTotal > 0L -> getString(
                R.string.stat_traffic_of,
                formatBytesCompact(usedTotal, quotaTotal),
                formatBytes(quotaTotal),
            )
            else -> getString(R.string.stat_traffic_unlimited, formatBytes(usedTotal))
        }
        val daysText = when {
            earliestExpire == null -> if (trafficText == null) null else getString(R.string.stat_no_expiry)
            else -> {
                val daysLeft = ((earliestExpire * 1000L - System.currentTimeMillis()) / 86_400_000L).toInt()
                if (daysLeft < 0) getString(R.string.stat_expired) else daysLeft.toString()
            }
        }
        val trafficFraction = if (quotaTotal > 0L) (usedTotal.toFloat() / quotaTotal) else null
        view.bindSubscriptionStats(trafficText, daysText, trafficFraction)
    }

    /**
     * Formats [bytes] but drops the unit suffix when it matches the unit that
     * [reference] would render in, so a "used / total" pair reads as
     * "10 / 100 GB" instead of "10.0 GB / 100.0 GB".
     */
    private fun formatBytesCompact(bytes: Long, reference: Long): String {
        val full = formatBytes(bytes)
        val unit = formatBytes(reference).substringAfterLast(' ', "")
        return if (unit.isNotEmpty() && full.endsWith(" $unit")) full.removeSuffix(" $unit") else full
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes < 0) return "?"
        var value = bytes.toDouble()
        var unit = 0
        val units = listOf("B", "KB", "MB", "GB", "TB")
        while (value >= 1024.0 && unit < units.size - 1) {
            value /= 1024.0
            unit++
        }
        return if (unit == 0) "${bytes.toInt()} ${units[unit]}" else String.format("%.1f %s", value, units[unit])
    }

    /** Picking another server while connected switches the tunnel to it. */
    private fun reconnectIfSwitched(previousId: String) {
        if (!isHostConnected() && !isHostConnecting()) return
        val server = Prefs.activeXrayServer ?: return
        if (server.id == previousId) return
        host()?.onConnectPressed(ConnectTarget.Xray(server))
    }

        private fun host(): Host? = activity as? Host

    private fun isHostConnected(): Boolean = host()?.isTunnelActive() ?: false

    private fun isHostConnecting(): Boolean = when (hostStatus()) {
        VpnStatus.STOPPING,
        VpnStatus.CONNECTING,
        VpnStatus.STARTING,
        VpnStatus.CALL_CONNECTED,
        VpnStatus.DATACHANNEL_OPEN -> true
        else -> false
    }

    private fun hostStatus(): VpnStatus? = host()?.currentStatus()
}
