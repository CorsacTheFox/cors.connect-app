package cc.cors.connect.app.ui

import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.HapticFeedbackConstants
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import cc.cors.connect.app.BuildConfig
import cc.cors.connect.app.R
import cc.cors.connect.app.tunnel.ConnectTarget
import cc.cors.connect.app.tunnel.ConnectionMode
import cc.cors.connect.app.tunnel.VpnStatus
import cc.cors.connect.app.util.Callback
import cc.cors.connect.app.util.ParamCallback
import cc.cors.connect.app.util.Prefs
import cc.cors.connect.app.xray.XrayEngine
import cc.cors.connect.app.xray.NodeLoadClient
import cc.cors.connect.app.xray.XrayServer
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import kotlin.concurrent.thread

class MainFragmentView(private val root: View) {

    enum class ConnectLogState { HIDDEN, RUNNING, FAILED, CONNECTED }

    companion object {
        private const val PING_TIMEOUT_MS = 2_000

        /** How often the visible pings are re-measured (connected view + list). */
        private const val PING_REFRESH_MS = 10_000L

        /** A failed probe keeps the last good ping if it is at most this old. */
        private const val PING_KEEP_GOOD_MS = 120_000L

        /** Remark marker of the subscription's CDN bypass servers ("🛡 При ограничениях (CDN)"). */
        private const val RESTRICTED_MARKER = "При ограничениях"

        const val CONNECT_LOG_MAX_LINES = 200

        /** Ping probe failed but the server is a CDN one / currently in use — shown as "—". */
        private const val PING_UNKNOWN = -2

    }

    private val headerSub: TextView = root.findViewById(R.id.headerSub)
    private val addButton: View = root.findViewById(R.id.headerAddButton)
    private val scanButton: View = root.findViewById(R.id.headerScanButton)
    private val refreshButton: View = root.findViewById(R.id.refreshSubsButton)
    private val refreshIcon: View = root.findViewById(R.id.refreshSubsIcon)
    private val pingCheckButton: View = root.findViewById(R.id.pingAllButton)
    private val pingCheckIcon: View = root.findViewById(R.id.pingAllIcon)
    private val connectBar: View = root.findViewById(R.id.connectBar)
    private val connectBarLabel: TextView = root.findViewById(R.id.connectBarLabel)
    private val connectBarIcon: ImageView = root.findViewById(R.id.connectBarIcon)
    private val routeStatusLine: TextView = root.findViewById(R.id.routeStatusLine)
    private val routeCity: TextView = root.findViewById(R.id.routeCity)
    private val routeExchangeRow: View = root.findViewById(R.id.routeExchangeRow)
    private val routeDeviceValue: TextView = root.findViewById(R.id.routeDeviceValue)
    private val routeExitValue: TextView = root.findViewById(R.id.routeExitValue)
    private val routeStatsRow: View = root.findViewById(R.id.routeStatsRow)
    private val routeUptime: TextView = root.findViewById(R.id.routeUptime)
    private val routeProto: TextView = root.findViewById(R.id.routeProto)
    private val routePing: TextView = root.findViewById(R.id.routePing)
    /** Node load per server address (see [refreshNodeLoad]) and the row views showing it. */
    private val nodeLoads = mutableMapOf<String, NodeLoadClient.NodeLoad>()
    private val nodeLoadRows = mutableMapOf<String, View>()
    private var nodeLoadInFlight = false
    private val routeLeft: TextView = root.findViewById(R.id.routeLeft)
    private val routeLeftCell: View = root.findViewById(R.id.routeLeftCell)
    private val routeRx: TextView = root.findViewById(R.id.routeRx)
    private val routeTx: TextView = root.findViewById(R.id.routeTx)
    private val routeUsed: TextView = root.findViewById(R.id.routeUsed)
    private val routeUsedCell: View = root.findViewById(R.id.routeUsedCell)
    private val routeSpark: SparklineView = root.findViewById(R.id.routeSpark)
    private val statusDetail: TextView = root.findViewById(R.id.statusDetail)
    private val authHint: TextView = root.findViewById(R.id.authHint)
    private val authHintBotLink: TextView = root.findViewById(R.id.authHintBotLink)
    private val callsList: LinearLayout = root.findViewById(R.id.callsList)
    private val connectedCard: View = root.findViewById(R.id.connectedCard)
    private val connectedServerSlot: android.widget.FrameLayout = root.findViewById(R.id.connectedServerSlot)
    private var showConnectedCard = false
    private val quickChipTunnel: View = root.findViewById(R.id.quickChipTunnel)
    private val quickChipSplit: View = root.findViewById(R.id.quickChipSplit)
    private val quickChipDns: View = root.findViewById(R.id.quickChipDns)
    private val quickChipBot: View = root.findViewById(R.id.quickChipBot)
    private val splitInfoRow: TextView = root.findViewById(R.id.splitInfoRow)
    private val emptyCta: View = root.findViewById(R.id.emptyCta)
    private val serverActionsRow: View = root.findViewById(R.id.serverActionsRow)
    private val pingRow: LinearLayout = root.findViewById(R.id.pingRow)
    private val pingButton: View = root.findViewById(R.id.pingButton)
    private val pingButtonLabel: TextView = root.findViewById(R.id.pingButtonLabel)
    private val pingButtonDot: View = root.findViewById(R.id.pingButtonDot)
    private val routeAllServers: View = root.findViewById(R.id.routeAllServers)
    private val routeSectionHeader: View = root.findViewById(R.id.routeSectionHeader)
    private val mainTop: View = root.findViewById(R.id.mainTop)
    private val mainListScroll: View = root.findViewById(R.id.mainListScroll)

    var onAddCallClicked: Callback? = null
    var onScanQrClicked: Callback? = null
    var onRefreshSubscriptionsClicked: Callback? = null
    var onPullToRefresh: Callback? = null
    var onPingCheckClicked: Callback? = null
    var onHeroPressed: Callback? = null
    var onServiceCheckPressed: Callback? = null
    var onEntrySelected: ParamCallback<ConnectTarget>? = null
    var onEntryLongPressed: ParamCallback<ConnectTarget>? = null
    var onQuickSplitClicked: Callback? = null
    var onQuickDnsClicked: Callback? = null
    var onQuickBotClicked: Callback? = null
    var onAuthHintBotClicked: Callback? = null
    var onAllServersClicked: Callback? = null
    var onAutoBestClicked: Callback? = null
    var onConnectRetryClicked: Callback? = null
    /** (title, body) — the host shows it in a bottom sheet. */
    var onHelpRequested: ((String, String) -> Unit)? = null

    private val connectLogPanel: View = root.findViewById(R.id.connectLogPanel)
    private val connectLogToggle: TextView = root.findViewById(R.id.connectLogToggle)
    private val connectLogRetry: TextView = root.findViewById(R.id.connectLogRetry)
    private val connectLogScroll: android.widget.ScrollView = root.findViewById(R.id.connectLogScroll)
    private val connectLogText: TextView = root.findViewById(R.id.connectLogText)
    private var connectLogState = ConnectLogState.HIDDEN
    private var connectLogExpanded = true

    fun bindConnectLog(state: ConnectLogState, lines: Collection<String>, failure: String?) {
        val ctx = root.context
        connectLogState = state
        connectLogExpanded = state != ConnectLogState.CONNECTED
        connectLogPanel.visibility = if (state == ConnectLogState.HIDDEN) View.GONE else View.VISIBLE
        connectLogRetry.visibility = if (state == ConnectLogState.FAILED) View.VISIBLE else View.GONE
        if (state == ConnectLogState.FAILED && failure != null) {
            // statusDetail is hidden in the idle hero state — show the error here.
            statusDetail.text = failure
            statusDetail.visibility = View.VISIBLE
            statusDetail.setTextColor(ctx.getColor(R.color.error_red))
        } else {
            statusDetail.setTextColor(ctx.getColor(R.color.ink_3))
        }
        connectLogText.text = lines.joinToString("\n")
        applyConnectLogExpanded()
    }

    fun appendConnectLog(lines: Collection<String>) {
        if (connectLogState == ConnectLogState.HIDDEN) return
        connectLogText.text = lines.joinToString("\n")
        if (connectLogExpanded) connectLogScroll.post { connectLogScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun applyConnectLogExpanded() {
        val ctx = root.context
        connectLogScroll.visibility = if (connectLogExpanded) View.VISIBLE else View.GONE
        connectLogToggle.text = ctx.getString(R.string.connect_log_title) + if (connectLogExpanded) "  ▾" else "  ▸"
        if (connectLogExpanded) connectLogScroll.post { connectLogScroll.fullScroll(View.FOCUS_DOWN) }
    }

    /** "Unavailable" section (servers whose ping timed out) — collapsed by default. */
    private var unavailableExpanded = false

    /** Speed results (Mbit/s, -1 = failed), persisted in [Prefs.xraySpeeds]. */
    private val speedCache = java.util.concurrent.ConcurrentHashMap<String, Double>(Prefs.xraySpeeds)
    private val speedInFlight = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private var heroConnected = false

    private var collapsedToActive: Boolean = false
    private var currentServers: List<XrayServer> = emptyList()
    private var activeServerId: String = ""

    /** TCP ping cache: server id → RTT ms (-1 = timeout), see [bindPing]. */
    private val pingCache = mutableMapOf<String, Int>()
    private val pingInFlight = mutableSetOf<String>()
    /** Last successful ping per key (RTT ms, epoch ms) and consecutive failures — see [measurePingAsync]. */
    private val lastGoodPing = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Long>>()
    private val pingFailStreak = java.util.concurrent.ConcurrentHashMap<String, Int>()
    /** Real-delay probes each spin up a throwaway core — cap the parallelism. */
    private val pingExecutor = java.util.concurrent.Executors.newFixedThreadPool(12)
    /** Last row [TextView] and host:port bound per ping key — drives [refreshVisiblePings]. */
    private val pingViews = mutableMapOf<String, TextView>()
    private val pingTargets = mutableMapOf<String, Pair<String, Int>>()
    /** Ping keys that are Xray servers: measured as real delay through the server, not tcping. */
    private val pingServers = mutableMapOf<String, XrayServer>()
    private var pingCheckSpinning: Boolean = false
    private val mainHandler = Handler(Looper.getMainLooper())

    init {
        emptyCta.clipToOutline = true
        pingButton.clipToOutline = true
        addButton.setOnClickListener { onAddCallClicked?.invoke() }
        scanButton.setOnClickListener { onScanQrClicked?.invoke() }
        refreshButton.setOnClickListener { onRefreshSubscriptionsClicked?.invoke() }
        (mainListScroll as androidx.swiperefreshlayout.widget.SwipeRefreshLayout).apply {
            setColorSchemeColors(root.context.getColor(R.color.accent_emerald))
            setProgressBackgroundColorSchemeColor(root.context.getColor(R.color.panel_2))
            setOnRefreshListener { onPullToRefresh?.invoke() }
        }
        pingCheckButton.setOnClickListener { onPingCheckClicked?.invoke() }
        emptyCta.setOnClickListener { onAddCallClicked?.invoke() }
        connectBar.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            onHeroPressed?.invoke()
        }
        pingButton.setOnClickListener { onServiceCheckPressed?.invoke() }
        // The tunnel-mode chip belonged to the removed call-based methods.
        quickChipTunnel.visibility = View.GONE
        quickChipSplit.setOnClickListener { onQuickSplitClicked?.invoke() }
        quickChipSplit.visibility = View.GONE
        splitInfoRow.setOnClickListener { onQuickSplitClicked?.invoke() }
        updateSplitInfo()
        quickChipDns.setOnClickListener { onQuickDnsClicked?.invoke() }
        quickChipBot.setOnClickListener { onQuickBotClicked?.invoke() }
        authHintBotLink.setOnClickListener { onAuthHintBotClicked?.invoke() }
        routeAllServers.setOnClickListener { onAllServersClicked?.invoke() }
        connectLogRetry.setOnClickListener { onConnectRetryClicked?.invoke() }
        connectLogToggle.setOnClickListener {
            connectLogExpanded = !connectLogExpanded
            applyConnectLogExpanded()
        }
    }

    /**
     * Re-renders the list's active/selected styling. Re-reads the servers and
     * the active server id from [Prefs] first: selection state changes outside
     * this view (a row tap writes Prefs directly), so the cached fields can be
     * stale — rendering with them made tapping an Xray row look like it did
     * nothing while the Whitelist Bypass row (checked against Prefs live in
     * [isActiveEntry]) re-styled correctly.
     */
    fun refresh() {
        currentServers = Prefs.xraySavedServers
        activeServerId = Prefs.xrayActiveServerId
        renderList()
        updateHeaderSub()
        // Keep the headline above the connect button on the just-picked target
        // (it used to stay stuck on the last connected server's name).
        applyRouteTarget()
    }

    fun bindXrayServers(servers: List<XrayServer>, activeId: String) {
        currentServers = servers
        activeServerId = activeId
        // Drop cache entries for servers that no longer exist.
        val liveIds = servers.map { it.id }.toSet()
        pingCache.keys.retainAll(liveIds)
        lastGoodPing.keys.retainAll(liveIds)
        pingFailStreak.keys.retainAll(liveIds)
        pingViews.keys.retainAll(liveIds)
        pingTargets.keys.retainAll(liveIds)
        pingServers.keys.retainAll(liveIds)
        speedCache.keys.retainAll(liveIds)
        renderList()
        updateHeaderSub()
        updateSplitInfo()
    }

    /**
     * Split-tunneling summary right above the connect button: mode, number of
     * selected apps and whether the subscription's route table is applied.
     * Tapping it opens the split-tunneling screen.
     */
    fun updateSplitInfo() {
        val ctx = root.context
        val mode = Prefs.splitTunnelingMode
        val modeText = if (mode == cc.cors.connect.app.tunnel.SplitTunnelingMode.NONE) {
            ctx.getString(mode.labelRes)
        } else {
            val n = Prefs.splitTunnelingPackages.size
            ctx.resources.getQuantityString(R.plurals.split_tunneling_summary_count, n, ctx.getString(mode.labelRes), n)
        }
        val routes = ctx.getString(if (Prefs.xrayRoutingAuto) R.string.main_split_routes_auto else R.string.main_split_routes_off)
        splitInfoRow.text = ctx.getString(R.string.main_split_info, modeText, routes)
    }

    fun bindHero(connected: Boolean, status: VpnStatus?) {
        val context = root.context
        val accent = context.getColor(R.color.accent_emerald)
        animateConnectBar(connected)
        val connecting = status == VpnStatus.CONNECTING || status == VpnStatus.STARTING ||
            status == VpnStatus.STOPPING || status == VpnStatus.CALL_CONNECTED ||
            status == VpnStatus.DATACHANNEL_OPEN
        // The traffic graph is gone: the list always takes the spare height.
        setTopFills(false)
        heroConnected = connected
        if (connected) {
            connectBarLabel.text = context.getString(R.string.hero_disconnect)
            routeStatusLine.text = context.getString(R.string.route_status_connected, routeUptime.text.ifBlank { "00:00:00" })
            routeStatusLine.setShadowLayer(0f, 0f, 0f, 0)
            applyRouteTarget()
            headerSub.text = context.getString(R.string.main_sub_live)
            routeExchangeRow.visibility = View.VISIBLE
            routeStatsRow.visibility = View.VISIBLE
            routeSpark.visibility = View.VISIBLE
            routeCity.visibility = View.GONE
            refreshRoutePing()
            statusDetail.visibility = View.GONE
            // The connected card shows the server — no duplicate list row.
            routeSectionHeader.visibility = View.GONE
            showConnectedCard = true
            connectedCard.visibility = View.VISIBLE
            // Connected: only the service-availability check stays; the
            // ping-all / refresh-subscription pair is hidden.
            serverActionsRow.visibility = View.GONE
            pingRow.visibility = View.VISIBLE
            updateAuthHint()
            // Connected: the full list stays below the card, so another
            // server can be picked (tap = reconnect to it).
            collapsedToActive = false
            renderList()
        } else if (connecting) {
            showConnectedCard = false
            connectedCard.visibility = View.GONE
            connectBarLabel.text = context.getString(R.string.hero_cancel)
            routeStatusLine.text = context.getString(
                if (status == VpnStatus.STOPPING) R.string.status_headline_disconnected
                else R.string.status_headline_connecting
            )
            routeStatusLine.setShadowLayer(0f, 0f, 0f, 0)
            applyRouteTarget()
            routeExchangeRow.visibility = View.GONE
            routeStatsRow.visibility = View.GONE
            routeSpark.visibility = View.GONE
            routeSpark.reset()
            routeCity.visibility = View.VISIBLE
            statusDetail.visibility = View.VISIBLE
            routeSectionHeader.visibility = View.VISIBLE
            serverActionsRow.visibility = View.GONE
            pingRow.visibility = View.GONE
            authHint.visibility = View.GONE
            authHintBotLink.visibility = View.GONE
            collapsedToActive = true
            renderList()
        } else {
            showConnectedCard = false
            connectedCard.visibility = View.GONE
            connectBarLabel.text = context.getString(R.string.hero_connect)
            routeStatusLine.text = context.getString(R.string.status_headline_disconnected)
            routeStatusLine.setShadowLayer(0f, 0f, 0f, 0)
            applyRouteTarget()
            routeExchangeRow.visibility = View.GONE
            routeStatsRow.visibility = View.GONE
            routeSpark.visibility = View.GONE
            routeSpark.reset()
            routeCity.visibility = View.VISIBLE
            // Ping / refresh take the place of the "pick a connection" hint
            // and the section header.
            statusDetail.text = disconnectedDetailText()
            statusDetail.visibility = View.GONE
            routeSectionHeader.visibility = View.GONE
            serverActionsRow.visibility = View.VISIBLE
            pingRow.visibility = View.GONE
            authHint.visibility = View.GONE
            authHintBotLink.visibility = View.GONE
            collapsedToActive = false
            renderList()
            updateHeaderSub()
            resetPingState()
        }
    }

    /** City headline + exit endpoint from the currently selected connect target. */
    private fun applyRouteTarget() {
        val context = root.context
        val server = Prefs.activeXrayServer
        if (server != null) {
            routeCity.text = styledName(server.remark)
            // IDN hosts come as punycode (media.xn--…) — show them readable.
            routeExitValue.text = runCatching { java.net.IDN.toUnicode(server.address) }.getOrDefault(server.address)
            routeProto.text = listOf(server.protocol.name, server.network.name, server.security.name)
                .filter { it != "NONE" }.joinToString(" · ")
        } else {
            routeProto.text = ""
            routeCity.text = context.getString(R.string.status_headline_disconnected)
            routeExitValue.text = "—"
        }
        routeDeviceValue.text = deviceNetworkLabel()
    }

    /** "City · CODE" with the part after the last " · " dimmed (prototype 1b). */
    private fun styledName(remark: String): CharSequence {
        val idx = remark.lastIndexOf(" · ")
        if (idx < 0) return remark
        val span = android.text.SpannableString(remark)
        span.setSpan(
            android.text.style.ForegroundColorSpan(root.context.getColor(R.color.ink_3)),
            idx, remark.length, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        return span
    }

    private fun deviceNetworkLabel(): String = try {
        val cm = root.context.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
            as android.net.ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        when {
            caps == null -> "—"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "LTE"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "—"
        }
    } catch (_: Exception) {
        "—"
    }

    private fun activePingText(): String {
        val key = Prefs.xrayActiveServerId
        val rtt = pingCache[key] ?: return root.context.getString(R.string.ping_measuring)
        return if (rtt >= 0) root.context.getString(R.string.ping_ms, rtt)
        else if (rtt == PING_UNKNOWN) "—"
        else root.context.getString(R.string.ping_timeout)
    }

    private fun disconnectedDetailText(): String = root.context.getString(R.string.status_detail_pick_call)

    fun bindStatus(status: VpnStatus) {
        val labelRes = status.labelRes
        statusDetail.text = if (status == VpnStatus.PORT_BUSY) {
            root.context.getString(labelRes, Prefs.xraySocksPort)
        } else {
            root.context.getString(labelRes)
        }
    }

    fun bindStatusText(text: String) {
        statusDetail.text = text
    }

    /**
     * The amber "authorization required" line belonged to the removed
     * anonymous whitelist instances (5-minute cap); Xray servers have no such
     * limit, so it stays hidden.
     */
    fun updateAuthHint() {
        authHint.visibility = View.GONE
        authHintBotLink.visibility = View.GONE
    }

    fun setStats(uptimeText: String, mode: String) {
        routeUptime.text = uptimeText
        refreshRoutePing()
        routeStatusLine.text = root.context.getString(R.string.route_status_connected, uptimeText)
    }

    /** Live RX/TX byte rate — feeds the two speed cells and the sparkline. */
    fun setThroughput(rxBytesPerSec: Long, txBytesPerSec: Long) {
        routeRx.text = formatSpeed(rxBytesPerSec)
        routeTx.text = formatSpeed(txBytesPerSec)
        routeSpark.push(rxBytesPerSec, txBytesPerSec)
    }

    private fun formatSpeed(bytesPerSec: Long): String {
        val bits = bytesPerSec * 8.0
        return when {
            bits >= 1_000_000 -> String.format("%.1f Mbps", bits / 1_000_000)
            bits >= 1_000 -> String.format("%.0f Kbps", bits / 1_000)
            else -> "0 Kbps"
        }
    }

    /**
     * Subscription quota, shown in the compact metric grid above the connect
     * button. Null arguments (no subscription / no `subscription-userinfo`
     * header yet) hide the affected cell.
     */
    fun bindSubscriptionStats(trafficText: String?, daysLeftText: String?, trafficFraction: Float? = null) {
        routeUsedCell.visibility = if (trafficText != null) View.VISIBLE else View.GONE
        routeLeftCell.visibility = if (daysLeftText != null) View.VISIBLE else View.GONE
        trafficText?.let { routeUsed.text = it }
        daysLeftText?.let { routeLeft.text = it }
    }

    /** The check now runs inside the centered [ServiceCheckDialog]. */
    fun showServicesRunning() {
        pingButtonLabel.text = root.context.getString(R.string.services_running)
        pingButtonDot.setBackgroundResource(R.drawable.bg_status_dot_idle)
    }

    /**
     * Spins the refresh icon while a subscription refresh is running. Only the
     * inner [refreshIcon] rotates — animating the button itself used to spin
     * its rounded-rect background too.
     */
    fun showSubscriptionsRefreshing() {
        subscriptionsRefreshing = true
        refreshIcon.animate().rotationBy(360f).setDuration(800).withEndAction {
            // Keep spinning until stopSubscriptionsRefreshing() flips the flag.
            if (subscriptionsRefreshing) showSubscriptionsRefreshing()
        }.start()
    }

    fun stopSubscriptionsRefreshing() {
        subscriptionsRefreshing = false
    }

    private var subscriptionsRefreshing = false

    fun showServicesResults(results: List<MainFragment.ServiceStatus>) {
        pingButtonLabel.text = root.context.getString(R.string.services_run)
        // Left dot goes green once at least one service came back reachable
        // through the tunnel, amber if the check ran but nothing answered.
        val anyOk = results.any { it.ok }
        pingButtonDot.setBackgroundResource(
            if (anyOk) R.drawable.bg_status_dot_ok else R.drawable.bg_status_dot_warn,
        )
    }

    fun pauseAnimations() {
        pingButton.clearAnimation()
    }

    fun resumeAnimations() {
    }

    fun detach() {
        pingButton.clearAnimation()
        pingCheckSpinning = false
        stopPingUpdates()
    }

    /**
     * Server list: subscription servers whose remark contains
     * [RESTRICTED_MARKER] (the CDN bypass, "🛡 При ограничениях (CDN)") are
     * listed in their own section at the bottom, below the regular section
     * with the "auto (best)" row (auto never picks them, see [bestServer]). Speed-test results never mark a server unavailable; the whitelist (CDN) bypass
     * servers skip the speed test entirely. Servers whose ping failed go
     * to the collapsed "Unavailable" section.
     */
    private fun renderList() {
        callsList.removeAllViews()
        nodeLoadRows.clear()
        connectedServerSlot.removeAllViews()
        val activeId = Prefs.xrayActiveServerId
        val (available, unavailable) = currentServers.partition {
            pingCache[it.id] != -1
        }
        if (unavailable.any { it.id == activeId }) unavailableExpanded = true
        val (restricted, regular) = available.partition { isRestrictedBypass(it) }
        val entries: List<ConnectTarget> = (regular + restricted).map { ConnectTarget.Xray(it) }
        val visibleEntries = if (collapsedToActive) {
            (entries + unavailable.map { ConnectTarget.Xray(it) }).filter { isActiveEntry(it) }
        } else {
            entries
        }
        val autoBefore = visibleEntries.indexOfFirst { it is ConnectTarget.Xray && !isRestrictedBypass(it.server) }
        emptyCta.visibility = View.GONE
        callsList.visibility = View.VISIBLE
        val inflater = LayoutInflater.from(root.context)
        callsList.visibility = View.VISIBLE
        val sectioned = !collapsedToActive
        val restrictedBefore = visibleEntries.indexOfFirst { it is ConnectTarget.Xray && isRestrictedBypass(it.server) }
        visibleEntries.forEachIndexed { index, target ->
            val inCard = showConnectedCard && target is ConnectTarget.Xray &&
                target.server.id == Prefs.xrayActiveServerId
            if (sectioned && index == autoBefore) {
                callsList.addView(buildSectionHeader(R.string.section_regular, first = index == 0) { showRegularHelp() })
                callsList.addView(buildAutoBestRow(inflater))
            }
            if (sectioned && index == restrictedBefore) {
                callsList.addView(buildSectionHeader(R.string.section_whitelists, first = index == 0) { showWhitelistHelp() })
            }
            val row = inflater.inflate(R.layout.item_call_row, if (inCard) connectedServerSlot else callsList, false)
            row.clipToOutline = true
            when (target) {
                is ConnectTarget.Xray -> bindServerRow(row, target.server, isActive = isActiveEntry(target))
            }
            row.setOnClickListener { onEntrySelected?.invoke(target) }
            row.setOnLongClickListener {
                onEntryLongPressed?.invoke(target)
                true
            }
            if (inCard) {
                // Header of the connected card: no own frame, flush with the card.
                row.background = null
                row.setPadding(0, row.paddingTop, 0, row.paddingBottom)
                (row.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin = 0
                connectedServerSlot.addView(row)
                return@forEachIndexed
            }
            callsList.addView(row)
        }
        if (showConnectedCard && connectedServerSlot.childCount == 0) {
            // The connected server is in the "unavailable" group (its last
            // ping failed) — still show it in the card.
            currentServers.firstOrNull { it.id == Prefs.xrayActiveServerId }?.let { server ->
                val row = inflater.inflate(R.layout.item_call_row, connectedServerSlot, false)
                row.clipToOutline = true
                bindServerRow(row, server, isActive = true)
                row.background = null
                row.setPadding(0, row.paddingTop, 0, row.paddingBottom)
                connectedServerSlot.addView(row)
            }
        }
        if (!collapsedToActive) {
            if (autoBefore < 0 && unavailable.isNotEmpty()) {
                callsList.addView(buildSectionHeader(R.string.section_regular, first = visibleEntries.isEmpty()) { showRegularHelp() })
                callsList.addView(buildAutoBestRow(inflater))
            }
            if (unavailable.isNotEmpty()) {
                callsList.addView(buildUnavailableDivider(unavailable.size))
                if (unavailableExpanded) unavailable.forEach { server ->
                    val target = ConnectTarget.Xray(server)
                    val row = inflater.inflate(R.layout.item_call_row, callsList, false)
                    row.clipToOutline = true
                    bindServerRow(row, server, isActive = isActiveEntry(target))
                    row.alpha = 0.55f
                    row.setOnClickListener { onEntrySelected?.invoke(target) }
                    row.setOnLongClickListener { onEntryLongPressed?.invoke(target); true }
                    callsList.addView(row)
                }
            }
        }
        if ((mainListScroll.layoutParams as LinearLayout.LayoutParams).weight == 0f) mainListScroll.post { fitListToContent() }
    }

    /** The subscription's CDN bypass server ("🛡 При ограничениях (CDN)"). */
    private fun isRestrictedBypass(server: XrayServer): Boolean =
        server.remark.contains(RESTRICTED_MARKER, ignoreCase = true)

    /** Only one entry can be "active" (the hero button's connect target) at a time. */
    private fun isActiveEntry(target: ConnectTarget): Boolean = when (target) {
        is ConnectTarget.Xray -> !Prefs.xrayAutoBest && target.server.id == Prefs.xrayActiveServerId
    }

    /** Lowest measured real delay among the regular (non-CDN) servers, or null if none answered yet. */
    private fun bestServer(): XrayServer? = currentServers
        .filter { (pingCache[it.id] ?: -1) >= 0 && !isRestrictedBypass(it) }
        .minByOrNull { pingCache[it.id]!! }

    /**
     * "Speed test" chip: measures only the server we are connected to (or the
     * selected one when idle) — a real-delay probe to that server, then one
     * short capped download through it (see [XrayEngine.measureServerSpeed],
     * ≤1 MB). Other servers' results are left untouched, so a test costs a
     * single small download instead of one per server.
     */
    fun runSpeedTest(): Boolean {
        val servers = currentServers.filter { it.id !in speedInFlight }
        if (servers.isEmpty()) return currentServers.isNotEmpty()
        val assets = root.context.filesDir.resolve("xray")
        // Connected server first, so its result shows up right away.
        val ordered = servers.sortedByDescending { it.id == Prefs.xrayActiveServerId }
        ordered.forEach { if (!isRestrictedBypass(it)) speedInFlight.add(it.id); speedCache.remove(it.id) }
        renderList()
        // Delay probes run in parallel; downloads are serialized inside
        // measureServerSpeed (one slot), each capped at 1 MB / 3 s.
        for (server in ordered) {
            val key = server.id
            pingExecutor.execute {
                val rtt = XrayEngine.measureServerDelay(server, assets)
                pingCache[key] = rtt ?: -1
                mainHandler.post { renderList(); refreshRoutePing() }
                val mbps = if (rtt != null && !isRestrictedBypass(server)) XrayEngine.measureServerSpeed(server, assets) else null
                if (isRestrictedBypass(server)) speedCache.remove(key) else speedCache[key] = mbps ?: -1.0
                speedInFlight.remove(key)
                Prefs.xraySpeeds = HashMap(speedCache)
                mainHandler.post {
                    applyAutoBest()
                    renderList()
                    applyRouteTarget()
                    refreshRoutePing()
                }
            }
        }
        return true
    }

    /**
     * With auto-select on, points [Prefs.xrayActiveServerId] at the best
     * server. Never swaps while connected (that would silently drop the
     * session); the next connect picks up the then-best server.
     */
    fun applyAutoBest(): Boolean {
        if (!Prefs.xrayAutoBest || heroConnected) return false
        val best = bestServer() ?: return false
        if (best.id == Prefs.xrayActiveServerId) return false
        Prefs.xrayActiveServerId = best.id
        activeServerId = best.id
        return true
    }

    private fun buildAutoBestRow(inflater: LayoutInflater): View {
        val row = inflater.inflate(R.layout.item_call_row, callsList, false)
        row.clipToOutline = true
        val ctx = row.context
        val nameView = row.findViewById<TextView>(R.id.rowName)
        val linkView = row.findViewById<TextView>(R.id.rowLink)
        val protocolView = row.findViewById<TextView>(R.id.rowProtocol)
        val statusDot = row.findViewById<View>(R.id.rowStatusDot)
        row.findViewById<TextView>(R.id.rowFlag).apply { text = "⚡"; visibility = View.VISIBLE }
        nameView.text = ctx.getString(R.string.auto_best_title)
        val best = if (Prefs.xrayAutoBest) currentServers.firstOrNull { it.id == Prefs.xrayActiveServerId } else bestServer()
        protocolView.text = best?.let { splitLeadingFlag(it.remark).second } ?: ctx.getString(R.string.auto_best_searching)
        linkView.visibility = View.GONE
        val pingView = row.findViewById<TextView>(R.id.rowPing)
        val rtt = best?.let { pingCache[it.id] }
        if (rtt != null) { pingView.visibility = View.VISIBLE; applyPingText(pingView, rtt) } else pingView.visibility = View.GONE
        val active = Prefs.connectionMode == ConnectionMode.XRAY && Prefs.xrayAutoBest
        applyRowActiveState(row, nameView, linkView, protocolView, statusDot, active, ctx)
        row.setOnClickListener { onAutoBestClicked?.invoke() }
        return row
    }

    /** Section title ("Белые списки" / "Обычные подключения") with a "?" help button. */
    private fun buildSectionHeader(titleRes: Int, first: Boolean, onHelp: () -> Unit): View {
        val ctx = root.context
        val d = ctx.resources.displayMetrics.density
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding((4 * d).toInt(), ((if (first) 2 else 14) * d).toInt(), 0, (6 * d).toInt())
            addView(TextView(ctx).apply {
                text = ctx.getString(titleRes)
                setTextColor(ctx.getColor(R.color.ink_3))
                textSize = 10f
                letterSpacing = 0.1f
                isAllCaps = true
                typeface = androidx.core.content.res.ResourcesCompat.getFont(ctx, R.font.jetbrains_mono)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(TextView(ctx).apply {
                text = "?"
                gravity = android.view.Gravity.CENTER
                setTextColor(ctx.getColor(R.color.ink_3))
                textSize = 11f
                setBackgroundResource(R.drawable.bg_destination_card)
                contentDescription = ctx.getString(R.string.section_help)
                setOnClickListener { onHelp() }
            }, LinearLayout.LayoutParams((22 * d).toInt(), (22 * d).toInt()).apply { marginEnd = (4 * d).toInt() })
        }
    }

    private fun showWhitelistHelp() {
        val ctx = root.context
        onHelpRequested?.invoke(ctx.getString(R.string.section_whitelists), ctx.getString(R.string.help_whitelists_intro))
    }

    private fun showRegularHelp() {
        val ctx = root.context
        onHelpRequested?.invoke(ctx.getString(R.string.section_regular), ctx.getString(R.string.help_regular))
    }

    private fun buildUnavailableDivider(count: Int): View {
        val ctx = root.context
        val d = ctx.resources.displayMetrics.density
        return TextView(ctx).apply {
            text = ctx.getString(R.string.unavailable_servers, count) + if (unavailableExpanded) "  ▾" else "  ▸"
            setTextColor(ctx.getColor(R.color.ink_3))
            textSize = 13f
            setPadding((8 * d).toInt(), (14 * d).toInt(), (8 * d).toInt(), (10 * d).toInt())
            setOnClickListener {
                unavailableExpanded = !unavailableExpanded
                renderList()
            }
        }
    }

    private fun bindServerRow(row: View, server: XrayServer, isActive: Boolean) {
        val context = row.context
        val nameView = row.findViewById<TextView>(R.id.rowName)
        val linkView = row.findViewById<TextView>(R.id.rowLink)
        val protocolView = row.findViewById<TextView>(R.id.rowProtocol)
        val statusDot = row.findViewById<View>(R.id.rowStatusDot)

        val (flag, name) = splitLeadingFlag(server.remark)
        nameView.text = name
        row.findViewById<TextView>(R.id.rowFlag).apply {
            text = flag
            visibility = if (flag.isEmpty()) View.GONE else View.VISIBLE
        }
        // Connection details line: protocol · transport · security (no
        // address — see the row layout), e.g. "VLESS · WS · TLS". Default
        // transport (TCP) and no-security rows collapse to just the protocol.
        val details = buildList {
            if (server.protocol == cc.cors.connect.app.xray.XrayProtocol.HYSTERIA2) {
                add("HY2")
                return@buildList
            }
            add(server.protocol.wireValue.uppercase())
            if (server.network != cc.cors.connect.app.xray.XrayNetwork.TCP) add(server.network.wireValue.uppercase())
            if (server.security != cc.cors.connect.app.xray.XraySecurity.NONE) add(server.security.wireValue.uppercase())
        }
        val speed = speedCache[server.id]
        protocolView.text = (details + listOfNotNull(when {
            server.id in speedInFlight -> context.getString(R.string.speed_testing)
            speed == null -> null
            speed < 0 -> context.getString(R.string.speed_failed)
            else -> context.getString(R.string.speed_mbps, speed)
        })).joinToString(" · ")
        linkView.visibility = View.GONE

        // The ip:port line is gone; every server row shows a live TCP ping on
        // the right side instead (see [measurePing] and the header ping
        // button, which re-measures all rows on demand).
        val pingView = row.findViewById<TextView>(R.id.rowPing)
        pingView.visibility = View.VISIBLE
        pingServers[server.id] = server
        bindPing(pingView, server.id, server.address, server.port)
        nodeLoadRows[server.id] = row
        bindRowLoad(row, nodeLoads[nodeLoadKey(server)])

        applyRowActiveState(row, nameView, linkView, protocolView, statusDot, isActive, context)
    }

    /**
     * Splits a leading country-flag emoji (a pair of regional indicator
     * symbols, e.g. "🇫🇮 Finland") off [remark] so the row can show it as a
     * large icon. Returns ("", remark) when there's no flag.
     */
    private fun splitLeadingFlag(remark: String): Pair<String, String> {
        val text = remark.trimStart()
        fun isRegional(i: Int) = i < text.length && text.codePointAt(i) in 0x1F1E6..0x1F1FF
        if (!isRegional(0) || !isRegional(2)) return "" to remark
        val rest = text.substring(4).trim()
        return text.substring(0, 4) to rest.ifEmpty { remark }
    }

    /**
     * Fills [linkView] with the server's ping, measuring it on a background
     * thread if there's no fresh cached value. Rows are re-inflated on every
     * [renderList] (selection change, connect/disconnect…), so results are
     * cached per server id to avoid re-probing on each render; the text is
     * only updated if the row is still attached to the window.
     */
    private fun bindPing(linkView: TextView, key: String, host: String, port: Int) {
        pingViews[key] = linkView
        pingTargets[key] = host to port
        val cached = pingCache[key]
        if (cached != null) {
            applyPingText(linkView, cached)
            return
        }
        linkView.text = root.context.getString(R.string.ping_measuring)
        colorPing(linkView, null)
        measurePingAsync(key, host, port, linkView)
    }

    /**
     * Measures [host]:[port] off the main thread, caches the RTT under [key]
     * (-1 = timeout) and, back on the main thread, updates [linkView] (if still
     * on screen) plus the connected-route ping read-out. De-duplicated per
     * [key] via [pingInFlight].
     */
    private fun measurePingAsync(key: String, host: String, port: Int, linkView: TextView?) {
        if (!pingInFlight.add(key)) return
        updatePingCheckSpin()
        pingExecutor.execute {
            val server = pingServers[key]
            val rtt = if (server != null) {
                // Fast pre-filter: a dead TCP port can't complete a handshake,
                // so skip the (slow) throwaway core. UDP protocols (Hysteria2)
                // can't be tcpinged — go straight to the real handshake.
                val tcp = if (server.protocol == cc.cors.connect.app.xray.XrayProtocol.HYSTERIA2) null
                    else measurePing(host, port)
                val tcpDead = server.protocol != cc.cors.connect.app.xray.XrayProtocol.HYSTERIA2 && tcp == null
                if (tcpDead) null
                else XrayEngine.measureServerDelay(server, root.context.filesDir.resolve("xray"))
                    // CDN (whitelist) servers: on some devices/carriers the
                    // throwaway-core probe through Yandex CDN fails while real
                    // connections work fine. If the CDN edge answers on TCP,
                    // show that RTT instead of a false "timeout"; same for the
                    // server we're connected through right now.
                    ?: tcp?.takeIf { isRestrictedBypass(server) || (heroConnected && key == Prefs.xrayActiveServerId) }
            } else measurePing(host, port)
            val prev = pingCache[key]
            // One failed probe doesn't demote a server that answered recently:
            // keep its last good value until two failures in a row (CDN
            // servers drop single probes now and then).
            val now = System.currentTimeMillis()
            val shown: Int = if (rtt != null) {
                pingFailStreak.remove(key)
                lastGoodPing[key] = rtt to now
                rtt
            } else {
                val fails = (pingFailStreak[key] ?: 0) + 1
                pingFailStreak[key] = fails
                val good = lastGoodPing[key]
                if (fails < 2 && good != null && now - good.second <= PING_KEEP_GOOD_MS) good.first
                // CDN (whitelist) servers and the server we're connected through:
                // the probe fails on some devices while the connection works —
                // show "—" (unknown, -2) instead of a false timeout, and keep
                // them out of the "Unavailable" group.
                else if ((server ?: currentServers.firstOrNull { it.id == key })?.let { isRestrictedBypass(it) } == true ||
                    (heroConnected && key == Prefs.xrayActiveServerId)) PING_UNKNOWN
                else -1
            }
            pingCache[key] = shown
            mainHandler.post {
                pingInFlight.remove(key)
                if (key in pingServers) {
                    val flipped = (prev == -1) != (shown == -1)
                    val switched = applyAutoBest()
                    if (flipped || switched || Prefs.xrayAutoBest) {
                        renderList()
                        if (switched) applyRouteTarget()
                        refreshRoutePing()
                        return@post
                    }
                }
                updatePingCheckSpin()
                // The list re-inflates often (refresh, selection, …): write to
                // the row currently bound to this key, not the one we started with.
                val view = pingViews[key] ?: linkView
                if (view != null && view.isAttachedToWindow && view.visibility == View.VISIBLE) {
                    applyPingText(view, shown)
                }
                refreshRoutePing()
            }
        }
    }

    private fun applyPingText(view: TextView, rtt: Int) {
        view.text = if (rtt >= 0) root.context.getString(R.string.ping_ms, rtt)
                    else if (rtt == PING_UNKNOWN) "—"
                    else root.context.getString(R.string.ping_timeout)
        colorPing(view, rtt)
    }

    /** Keeps the connected-view route ping cell in sync with [pingCache]. */
    private fun refreshRoutePing() {
        routePing.text = activePingText()
        val rtt = pingCache[Prefs.xrayActiveServerId]
        routePing.setTextColor(root.context.getColor(when {
            rtt == null || rtt == PING_UNKNOWN -> R.color.ink_3
            rtt < 0 -> R.color.error_red
            rtt < 150 -> R.color.ok_green
            rtt < 400 -> R.color.warn_amber
            else -> R.color.error_red
        }))
    }

    /**
     * Re-measures the ping of every listed server — the header ping button's
     * action. Rows re-show "Ping…" while probing (see [bindPing]).
     */
    fun invalidatePings() {
        pingCache.clear()
        renderList()
        refreshRoutePing()
    }

    private val pingRefreshRunnable = object : Runnable {
        override fun run() {
            refreshVisiblePings()
            refreshNodeLoad()
            mainHandler.postDelayed(this, PING_REFRESH_MS)
        }
    }

    /**
     * Starts the periodic ([PING_REFRESH_MS]) re-measurement of whatever pings
     * are on screen — the collapsed connected route and every visible list row.
     * Called from the fragment's onResume; paired with [stopPingUpdates].
     */
    fun startPingUpdates() {
        mainHandler.removeCallbacks(pingRefreshRunnable)
        mainHandler.postDelayed(pingRefreshRunnable, PING_REFRESH_MS)
        refreshNodeLoad()
    }

    fun stopPingUpdates() {
        mainHandler.removeCallbacks(pingRefreshRunnable)
    }

    private fun refreshVisiblePings() {
        // Re-probe each on-screen row in place (no re-inflate → no flicker):
        // the old RTT stays visible until the new measurement lands.
        var any = false
        for ((key, view) in pingViews) {
            if (!view.isAttachedToWindow || view.visibility != View.VISIBLE) continue
            val (host, port) = pingTargets[key] ?: continue
            // Real-delay probes start a throwaway core each; on the timer only
            // the selected server is re-measured (the header button does all).
            if (key in pingServers && key != Prefs.xrayActiveServerId && !Prefs.xrayAutoBest) continue
            any = true
            measurePingAsync(key, host, port, view)
        }
        if (!any) refreshRoutePing()
    }

    /** Spins the header ping icon while any server ping is being measured. */
    private fun updatePingCheckSpin() {
        val busy = pingInFlight.isNotEmpty()
        if (busy && !pingCheckSpinning) {
            pingCheckSpinning = true
            spinPingCheckIcon()
        } else if (!busy) {
            pingCheckSpinning = false
        }
    }

    private fun spinPingCheckIcon() {
        if (!pingCheckSpinning) return
        pingCheckIcon.animate().rotationBy(360f).setDuration(700).withEndAction {
            if (pingCheckSpinning) spinPingCheckIcon()
        }.start()
    }

    /**
     * Prototype 1a: good pings read in accent, everything else muted. Server
     * rows show real delay (a full HTTP round trip through the proxy), which
     * runs several times a plain tcping, hence the higher bar.
     */
    private fun colorPing(view: TextView, rttMs: Int?) {
        val good = if (pingViews.entries.any { it.value === view && it.key in pingServers }) 0..399 else 0..59
        val color = if (rttMs != null && rttMs in good) R.color.accent_emerald else R.color.ink_3
        view.setTextColor(root.context.getColor(color))
    }

    /** Plain TCP connect RTT — the classic "tcping" proxy latency estimate. */
    private fun measurePing(host: String, port: Int): Int? = try {
        val started = System.nanoTime()
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), PING_TIMEOUT_MS)
        }
        ((System.nanoTime() - started) / 1_000_000).toInt()
    } catch (e: IOException) {
        null
    }

    private fun applyRowActiveState(
        row: View,
        nameView: TextView,
        linkView: TextView,
        protocolView: TextView,
        statusDot: View,
        isActive: Boolean,
        context: android.content.Context,
    ) {
        if (isActive) {
            row.setBackgroundResource(R.drawable.bg_destination_card_active)
            statusDot.setBackgroundResource(R.drawable.bg_status_dot_active)
        } else {
            row.setBackgroundResource(R.drawable.bg_destination_card)
            // Unselected rows sit at 40% so the active one stands out.
            row.background?.mutate()?.alpha = 102
            statusDot.setBackgroundResource(R.drawable.bg_status_dot_idle)
            nameView.setTextColor(context.getColor(R.color.ink))
            linkView.setTextColor(context.getColor(R.color.ink_3))
        }
        protocolView.setTextColor(context.getColor(R.color.ink_3))
    }

    private fun updateHeaderSub() {
        if (collapsedToActive) return
        headerSub.text = root.context.getString(R.string.main_pull_hint)
    }

    private fun resetPingState() {
        pingButton.clearAnimation()
        pingButtonLabel.text = root.context.getString(R.string.services_run)
        pingButtonDot.setBackgroundResource(R.drawable.bg_status_dot_idle)
    }

    /** Fetches node load for every listed Xray server and updates their rows in place. */
    private fun refreshNodeLoad() {
        if (nodeLoadInFlight) return
        val hosts = currentServers.map { nodeLoadKey(it) }
        if (hosts.isEmpty()) return
        nodeLoadInFlight = true
        thread(isDaemon = true) {
            val loads = NodeLoadClient.fetchAll(hosts)
            mainHandler.post {
                nodeLoadInFlight = false
                nodeLoads.clear()
                nodeLoads.putAll(loads)
                for (server in currentServers) {
                    nodeLoadRows[server.id]?.let { bindRowLoad(it, nodeLoads[nodeLoadKey(server)]) }
                }
            }
        }
    }

    /** host:port — the port tells relay-forwarded servers on a shared host apart. */
    private fun nodeLoadKey(server: XrayServer) = "${server.address}:${server.port}"

    private fun bindRowLoad(row: View, load: NodeLoadClient.NodeLoad?) {
        val loadRow = row.findViewById<View>(R.id.rowLoadRow)
        val bar = row.findViewById<android.widget.ProgressBar>(R.id.rowLoadBar)
        if (load == null) {
            loadRow.visibility = View.GONE
            return
        }
        val color = row.context.getColor(
            when {
                load.load >= 85 -> R.color.error_red
                load.load >= 60 -> R.color.warn_amber
                else -> R.color.ok_green
            }
        )
        bar.progress = load.load
        bar.progressTintList = android.content.res.ColorStateList.valueOf(color)
        row.findViewById<TextView>(R.id.rowLoadPercent).apply {
            text = "${load.load}%"
            setTextColor(color)
        }
        loadRow.visibility = View.VISIBLE
    }

    /**
     * The top block never scrolls. Connected: it takes the spare height (the
     * traffic graph stretches) and the one-row list wraps. Otherwise the
     * list takes the rest of the screen and scrolls on its own.
     */
    private fun setTopFills(topFills: Boolean) {
        fun View.weigh(fill: Boolean) {
            val lp = layoutParams as LinearLayout.LayoutParams
            lp.height = if (fill) 0 else LinearLayout.LayoutParams.WRAP_CONTENT
            lp.weight = if (fill) 1f else 0f
            layoutParams = lp
        }
        mainTop.weigh(topFills)
        mainListScroll.weigh(!topFills)
        // SwipeRefreshLayout can't wrap_content (it measures to the parent),
        // so when the top fills, size the list wrapper to its content height.
        if (topFills) mainListScroll.post { fitListToContent() }
    }

    private fun fitListToContent() {
        val lp = mainListScroll.layoutParams as LinearLayout.LayoutParams
        if (lp.weight != 0f) return
        val content = (root.findViewById<android.view.ViewGroup>(R.id.mainListScrollInner)).getChildAt(0) ?: return
        val w = mainListScroll.width.takeIf { it > 0 } ?: root.width
        content.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        if (lp.height != content.measuredHeight) {
            lp.height = content.measuredHeight
            mainListScroll.layoutParams = lp
        }
    }

    /**
     * Connect button skin: settings-card grey (panel_bg) while idle /
     * connecting, cross-fading to solid green (dark label) once connected.
     */
    private val connectBarBg = android.graphics.drawable.GradientDrawable().apply {
        cornerRadius = 8 * root.resources.displayMetrics.density
    }
    private var connectBarGreen: Boolean? = null
    private var connectBarAnim: android.animation.ValueAnimator? = null

    private fun animateConnectBar(green: Boolean) {
        if (connectBarGreen == green) return
        val ctx = root.context
        // Idle: same surface as the settings cards.
        val idleFill = ctx.getColor(R.color.panel_bg)
        val idleStroke = ctx.getColor(R.color.hair_ink)
        val idleInk = ctx.getColor(R.color.accent_emerald)
        val onFill = ctx.getColor(R.color.accent_emerald)
        val onInk = ctx.getColor(R.color.on_accent)
        val from = if (green) 0f else 1f
        val to = if (green) 1f else 0f
        val first = connectBarGreen == null
        connectBarGreen = green
        if (first) connectBar.background = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(ctx.getColor(R.color.accent_glow)), connectBarBg, null,
        )
        val eval = android.animation.ArgbEvaluator()
        fun apply(t: Float) {
            connectBarBg.setColor(eval.evaluate(t, idleFill, onFill) as Int)
            connectBarBg.setStroke((1 * ctx.resources.displayMetrics.density).toInt(), eval.evaluate(t, idleStroke, onFill) as Int)
            val ink = eval.evaluate(t, idleInk, onInk) as Int
            connectBarLabel.setTextColor(ink)
            connectBarIcon.setColorFilter(ink)
        }
        connectBarAnim?.cancel()
        if (first) { apply(to); return }
        connectBarAnim = android.animation.ValueAnimator.ofFloat(from, to).apply {
            duration = 450
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { apply(it.animatedValue as Float) }
            start()
        }
    }

    /** Stops the pull-to-refresh spinner (see [onPullToRefresh]). */
    fun stopPullRefresh() {
        (mainListScroll as androidx.swiperefreshlayout.widget.SwipeRefreshLayout).isRefreshing = false
    }
}
