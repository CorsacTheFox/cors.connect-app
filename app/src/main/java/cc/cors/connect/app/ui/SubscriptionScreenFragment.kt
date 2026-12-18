package cc.cors.connect.app.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import cc.cors.connect.app.R
import cc.cors.connect.app.cabinet.CabinetApi
import cc.cors.connect.app.cabinet.text
import cc.cors.connect.app.util.Prefs
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.FutureTask
import kotlin.concurrent.thread

/**
 * "Subscription" tab. Signed out: sign-in choices (bot deep link, email,
 * Google when the cabinet has it enabled) plus the plain
 * subscription-link management that works without any account. Signed in:
 * status, renewal / tariff purchase, balance top-up via the cabinet API.
 */
class SubscriptionScreenFragment : Fragment(R.layout.fragment_subscription_screen) {

    private val main = Handler(Looper.getMainLooper())

    /** Last loaded account snapshot; null while loading / signed out. */
    private var state: State? = null
    private var loading = false
    private var error: String? = null
    private var googleLogin = false
    private var reloadSeq = 0

    private var pollToken: String? = null
    private var pollDeadline = 0L

    /** A purchase or top-up request is on its way: ignore further taps. */
    private var paying = false
    private var paymentChecks = 0
    private val paymentCheck = Runnable { checkPayment() }

    /** [devices] is null when the list could not be loaded. */
    private class State(
        val me: JSONObject,
        val usedBytes: Long,
        val tariffs: List<JSONObject>,
        val history: List<JSONObject>,
        val devices: List<JSONObject>?,
    ) {
        val subscription: JSONObject? get() = me.optJSONObject("subscription")
        val active get() = subscription?.text("status") == "active"
        val balanceKopeks get() = me.optLong("balance_kopeks")
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        view.findViewById<androidx.swiperefreshlayout.widget.SwipeRefreshLayout>(R.id.subRefresh).apply {
            setColorSchemeColors(requireContext().getColor(R.color.accent_emerald))
            setProgressBackgroundColorSchemeColor(requireContext().getColor(R.color.panel_2))
            setOnRefreshListener { reload() }
        }
        view.findViewById<View>(R.id.subLoginTelegram).setOnClickListener { startTelegramLogin() }
        view.findViewById<View>(R.id.subOpenBot).setOnClickListener { openUrl(BOT_URL) }
        view.findViewById<View>(R.id.subOpenBotSignedIn).setOnClickListener { openUrl(BOT_URL) }
        view.findViewById<View>(R.id.subOpenCabinet).setOnClickListener { openUrl(CabinetApi.CABINET_URL) }
        view.findViewById<View>(R.id.subLinks).setOnClickListener {
            (activity as? MainActivityHost)?.pushSubPage(XraySubscriptionsScreenFragment())
        }
        view.findViewById<View>(R.id.subTopUp).setOnClickListener { askTopUp() }
        view.findViewById<View>(R.id.subLogout).setOnClickListener {
            ConfirmActionSheet.show(parentFragmentManager, getString(R.string.sub_logout_q), getString(R.string.sub_logout_sub),
                getString(R.string.sub_logout), getString(android.R.string.cancel), destructive = true) {
                thread(isDaemon = true) {
                    CabinetApi.signOut()
                    main.post { state = null; reload() }
                }
            }
        }
        render()
    }

    override fun onResume() {
        super.onResume()
        // Coming back from the bot / a payment page: re-read everything.
        reload()
        watchPayment()
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(paymentCheck)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        main.removeCallbacksAndMessages(null)
        paying = false
    }

    /** Called by MainActivity when Google's browser redirect lands back in the app. */
    fun completeGoogleLogin(code: String, oauthState: String) {
        runIo({ CabinetApi.googleCallback(code, oauthState) }) { reload() }
    }

    // ---- data ----------------------------------------------------------

    fun reload() {
        if (!isAdded) return
        val seq = ++reloadSeq
        if (!CabinetApi.signedIn) {
            state = null
            loading = false
            if (!googleLogin) {
                thread(isDaemon = true) {
                    val enabled = runCatching { CabinetApi.googleEnabled() }.getOrDefault(false)
                    main.post { googleLogin = enabled; render() }
                }
            }
            view?.findViewById<androidx.swiperefreshlayout.widget.SwipeRefreshLayout>(R.id.subRefresh)?.isRefreshing = false
            render()
            return
        }
        loading = true
        error = null
        render()
        thread(isDaemon = true) {
            val result = runCatching {
                val me = CabinetApi.me()
                val sub = me.optJSONObject("subscription")
                val overview = if (sub != null) async { CabinetApi.overview() } else null
                val devices = if (sub != null) async { CabinetApi.devices().objects() } else null
                val tariffs = async { CabinetApi.tariffs().objects() }
                val history = async { CabinetApi.transactions().objects() }
                State(
                    me = me,
                    usedBytes = overview?.get()?.optJSONObject("traffic")?.optLong("used_bytes") ?: sub?.optLong("traffic_used_bytes") ?: 0L,
                    tariffs = tariffs.get().orEmpty(),
                    history = history.get().orEmpty(),
                    devices = devices?.get(),
                )
            }
            main.post {
                if (seq != reloadSeq || !isAdded) return@post
                loading = false
                view?.findViewById<androidx.swiperefreshlayout.widget.SwipeRefreshLayout>(R.id.subRefresh)?.isRefreshing = false
                result.onSuccess { state = it }
                result.onFailure {
                    if (!CabinetApi.signedIn) state = null
                    val text = getString(CabinetApi.errorText(it))
                    error = text
                    // The status line shows the error only while there is nothing else to show.
                    if (state != null || !CabinetApi.signedIn) toast(text)
                }
                render()
            }
            result.getOrNull()?.subscription?.text("subscription_url")
                ?.takeIf { it.isNotBlank() }?.let { autoImport(it) }
        }
    }

    /** Runs [work] on its own thread; get() gives null when it failed. */
    private fun <T> async(work: () -> T): FutureTask<T?> =
        FutureTask { runCatching(work).getOrNull() }.also { thread(isDaemon = true) { it.run() } }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

    // ---- UI ------------------------------------------------------------

    private fun render() {
        val v = view ?: return
        val signedIn = CabinetApi.signedIn
        val s = state
        v.findViewById<View>(R.id.subSignedOut).visibility = if (signedIn) View.GONE else View.VISIBLE
        v.findViewById<View>(R.id.subSignedIn).visibility = if (signedIn && s != null) View.VISIBLE else View.GONE
        v.findViewById<View>(R.id.subAccountRow).visibility = if (signedIn) View.VISIBLE else View.GONE
        v.findViewById<TextView>(R.id.subLinksCount).text = Prefs.xraySubscriptions.size.toString()
        renderPayment(v)

        val header = v.findViewById<TextView>(R.id.subHeader)
        val statusLine = v.findViewById<TextView>(R.id.subStatusLine)
        val title = v.findViewById<TextView>(R.id.subTitle)
        val detail = v.findViewById<TextView>(R.id.subDetail)
        detail.visibility = View.GONE
        statusLine.setTextColor(requireContext().getColor(R.color.accent_emerald))

        if (!signedIn) {
            header.text = getString(R.string.nav_servers)
            statusLine.text = getString(R.string.sub_signed_out_status)
            title.text = getString(R.string.sub_signed_out_title)
            detail.text = getString(R.string.sub_signed_out_detail)
            detail.visibility = View.VISIBLE
            v.findViewById<TextView>(R.id.subLoginTelegramLabel).text =
                getString(if (pollToken != null) R.string.sub_login_waiting else R.string.sub_login_telegram)
            renderOtherLogins(v.findViewById(R.id.subLoginOther))
            return
        }
        if (s == null) {
            header.text = ""
            statusLine.text = if (loading) getString(R.string.sub_loading) else (error ?: getString(R.string.sub_error_generic))
            title.text = if (loading) "…" else getString(R.string.sub_retry)
            return
        }
        header.text = s.me.text("username").let { if (it.isNotBlank()) "@$it" else "" }
            .ifBlank { s.me.text("email") }.ifBlank { s.me.text("first_name") }
        renderStatus(v, s)
        renderBuy(v, s)
        renderHistory(v.findViewById(R.id.subHistory), s.history)
        val hasDevices = s.subscription != null
        v.findViewById<View>(R.id.subDevicesLabel).visibility = if (hasDevices) View.VISIBLE else View.GONE
        v.findViewById<LinearLayout>(R.id.subDevicesList).apply {
            visibility = if (hasDevices) View.VISIBLE else View.GONE
            renderDevices(this, s.devices)
        }
    }

    private fun renderDevices(box: LinearLayout, devices: List<JSONObject>?) {
        box.removeAllViews()
        val ctx = requireContext()
        if (devices.isNullOrEmpty()) {
            box.addView(TextView(ctx).apply {
                text = getString(if (devices == null) R.string.sub_devices_error else R.string.sub_devices_empty)
                setTextColor(ctx.getColor(R.color.ink_3))
                textSize = 12f
                setPadding(0, dp(10), 0, dp(10))
            })
            return
        }
        devices.forEachIndexed { i, d ->
            val hwid = d.text("hwid")
            val name = d.text("model").ifBlank { d.text("platform") }.ifBlank { hwid.take(8) }
            val isThis = hwid == Prefs.deviceHwid
            if (i > 0) box.addView(View(ctx).apply { setBackgroundColor(ctx.getColor(R.color.hair)) }, LinearLayout.LayoutParams(-1, 1))
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, dp(9), 0, dp(9))
                isClickable = true
                setOnClickListener { askUnlink(hwid, name) }
            }
            val left = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            left.addView(TextView(ctx).apply {
                text = name
                setTextColor(ctx.getColor(R.color.ink))
                textSize = 12.5f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            left.addView(TextView(ctx).apply {
                text = listOf("${d.text("platform")} ${d.text("os")}".trim(), d.text("app"), formatTime(d.text("last_seen"))).filter { it.isNotBlank() }.joinToString(" · ")
                typeface = Fonts.mono(context)
                setTextColor(ctx.getColor(R.color.ink_3))
                textSize = 10f
            })
            row.addView(left, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(TextView(ctx).apply {
                text = if (isThis) getString(R.string.sub_device_this) else "⋯"
                typeface = Fonts.mono(context)
                setTextColor(ctx.getColor(if (isThis) R.color.accent_emerald else R.color.ink_3))
                textSize = if (isThis) 10f else 14f
                setPadding(dp(8), 0, 0, 0)
            })
            box.addView(row)
        }
    }

    private fun askUnlink(hwid: String, name: String) {
        ConfirmActionSheet.show(parentFragmentManager, getString(R.string.sub_device_delete_q, name),
            getString(R.string.sub_device_delete_sub), getString(R.string.sub_device_delete),
            getString(android.R.string.cancel), destructive = true) {
            runIo({ CabinetApi.deleteDevice(hwid) }) { toast(getString(R.string.sub_done)); reload() }
        }
    }

    private fun renderOtherLogins(box: LinearLayout) {
        box.removeAllViews()
        val items = listOfNotNull(getString(R.string.sub_login_email_short) to { showEmailLogin() },
            if (googleLogin) "Google" to { startGoogleLogin() } else null)
        items.forEachIndexed { i, (label, action) ->
            box.addView(chip(label, i < items.lastIndex) { action() })
        }
    }

    private fun renderStatus(v: View, s: State) {
        val statusLine = v.findViewById<TextView>(R.id.subStatusLine)
        val title = v.findViewById<TextView>(R.id.subTitle)
        val sub = s.subscription
        if (sub == null) {
            statusLine.text = getString(R.string.sub_none)
            statusLine.setTextColor(requireContext().getColor(R.color.ink_3))
            title.text = getString(R.string.sub_choose_tariff)
            v.findViewById<TextView>(R.id.subTraffic).text = "—"
            v.findViewById<TextView>(R.id.subDevices).text = "—"
        } else {
            val end = parseTime(sub.text("end_date"))
            val endText = end?.let { SimpleDateFormat("dd.MM.yyyy", Locale.getDefault()).format(it) } ?: "—"
            val kind = when {
                s.active && sub.optBoolean("is_trial") -> getString(R.string.sub_status_trial)
                s.active -> getString(R.string.sub_status_active)
                else -> getString(R.string.sub_status_expired)
            }
            statusLine.text = "$kind · ${getString(R.string.sub_until, endText)}"
            if (!s.active) statusLine.setTextColor(requireContext().getColor(R.color.error_red))
            val days = (((end?.time ?: 0L) - System.currentTimeMillis()) / 86_400_000L).toInt()
            title.text = when {
                !s.active -> getString(R.string.sub_renew_title)
                days < 1 -> getString(R.string.sub_less_than_day)
                else -> resources.getQuantityString(R.plurals.sub_days_left, days, days)
            }
            val limit = sub.optInt("traffic_limit_gb")
            val used = s.usedBytes / 1_073_741_824.0
            v.findViewById<TextView>(R.id.subTraffic).text =
                if (limit > 0) String.format(Locale.getDefault(), "%.1f/%d GB", used, limit)
                else String.format(Locale.getDefault(), "%.1f GB", used)
            v.findViewById<android.widget.ProgressBar>(R.id.subTrafficBar).apply {
                visibility = if (limit > 0) View.VISIBLE else View.GONE
                if (limit > 0) progress = (used / limit * 100).toInt().coerceAtMost(100)
            }
            val deviceLimit = sub.optInt("device_limit")
            v.findViewById<TextView>(R.id.subDevices).text =
                if (s.devices != null) "${s.devices.size}/$deviceLimit" else deviceLimit.toString()
        }
        v.findViewById<TextView>(R.id.subBalance).text = rub(s.balanceKopeks)
    }

    private class Offer(val title: String, val price: String, val oldPrice: String?, val badge: String?, val onClick: () -> Unit)

    private fun renderBuy(v: View, s: State) {
        val label = v.findViewById<TextView>(R.id.subBuyLabel)
        val grid = v.findViewById<LinearLayout>(R.id.subBuyGrid)
        grid.removeAllViews()
        val currentId = s.subscription?.takeUnless { it.optBoolean("is_trial") || it.isNull("tariff_id") }?.optInt("tariff_id")
        val tariffs = s.tariffs.filter { (it.optJSONArray("periods")?.length() ?: 0) > 0 }
            .sortedByDescending { it.getInt("id") == currentId } // stable: the current tariff first, then the server's order
        val renewable = currentId != null && tariffs.firstOrNull()?.getInt("id") == currentId
        label.setText(if (renewable) R.string.sub_section_renew else R.string.sub_section_buy)
        if (tariffs.isEmpty()) {
            grid.addView(chip(getString(R.string.sub_buy_in_bot), false) { openUrl(BOT_URL) })
            return
        }
        tariffs.forEach { t ->
            if (tariffs.size > 1) grid.addView(TextView(requireContext()).apply {
                text = t.text("name")
                setTextColor(requireContext().getColor(R.color.ink_2))
                textSize = 12.5f
                setPadding(0, dp(2), 0, dp(6))
            })
            val offers = t.getJSONArray("periods").objects().map { offer(t, it, t.getInt("id") == currentId, s) }
            offers.chunked(2).forEach { pair ->
                val row = LinearLayout(requireContext()).apply { orientation = LinearLayout.HORIZONTAL }
                pair.forEachIndexed { i, o -> row.addView(offerCard(o, gapEnd = i == 0)) }
                if (pair.size == 1) row.addView(View(requireContext()), LinearLayout.LayoutParams(0, 0, 1f).apply { marginStart = dp(4) })
                grid.addView(row)
            }
        }
    }

    private fun offer(tariff: JSONObject, period: JSONObject, renewal: Boolean, s: State): Offer {
        val days = period.getInt("days")
        val price = period.getLong("price_kopeks")
        val discount = period.optInt("discount_percent")
        val question = if (renewal) getString(R.string.sub_confirm_renew, periodLabel(days), rub(price))
        else getString(R.string.sub_confirm_buy, tariff.text("name"), periodLabel(days), rub(price))
        return Offer(
            periodLabel(days), rub(price),
            if (discount > 0) rub(period.optLong("full_price_kopeks")) else null,
            if (discount > 0) "−$discount%" else null,
        ) { confirmBuy(question, tariff.getInt("id"), days, price, s) }
    }

    private fun offerCard(o: Offer, gapEnd: Boolean): View {
        val ctx = requireContext()
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_stats_card_soft)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isClickable = true
            isFocusable = true
            foreground = ctx.getDrawable(android.R.drawable.list_selector_background)?.also { it.alpha = 0 }
            setOnClickListener { o.onClick() }
        }
        card.addView(TextView(ctx).apply {
            text = o.title
            setTextColor(ctx.getColor(R.color.ink))
            textSize = 13.5f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        val priceRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
        priceRow.addView(TextView(ctx).apply {
            text = o.price
            typeface = Fonts.mono(context)
            setTextColor(ctx.getColor(R.color.accent_emerald))
            textSize = 15f
        })
        if (o.oldPrice != null) priceRow.addView(TextView(ctx).apply {
            text = o.oldPrice
            typeface = Fonts.mono(context)
            setTextColor(ctx.getColor(R.color.ink_3))
            textSize = 11f
            paintFlags = paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
            setPadding(dp(8), 0, 0, 0)
        })
        if (o.badge != null) priceRow.addView(TextView(ctx).apply {
            text = o.badge
            typeface = Fonts.mono(context)
            setTextColor(ctx.getColor(R.color.ok_green))
            textSize = 10f
            setPadding(dp(8), 0, 0, 0)
        })
        card.addView(priceRow, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(4) })
        return card.apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                bottomMargin = dp(8)
                if (gapEnd) marginEnd = dp(4) else marginStart = dp(4)
            }
        }
    }

    private fun renderHistory(box: LinearLayout, items: List<JSONObject>) {
        box.removeAllViews()
        val ctx = requireContext()
        if (items.isEmpty()) {
            box.addView(TextView(ctx).apply {
                text = getString(R.string.sub_history_empty)
                setTextColor(ctx.getColor(R.color.ink_3))
                textSize = 12f
                setPadding(0, dp(10), 0, dp(10))
            })
            return
        }
        items.forEachIndexed { i, t ->
            if (i > 0) box.addView(View(ctx).apply { setBackgroundColor(ctx.getColor(R.color.hair)) }, LinearLayout.LayoutParams(-1, 1))
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, dp(9), 0, dp(9))
            }
            val left = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            left.addView(TextView(ctx).apply {
                text = getString(operationName(t.text("type")))
                setTextColor(ctx.getColor(R.color.ink))
                textSize = 12.5f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            left.addView(TextView(ctx).apply {
                text = listOf(formatTime(t.text("created_at")), t.text("description")).filter { it.isNotBlank() }.joinToString(" · ")
                typeface = Fonts.mono(context)
                setTextColor(ctx.getColor(R.color.ink_3))
                textSize = 10f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            row.addView(left, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(TextView(ctx).apply {
                val amount = t.optLong("amount_kopeks")
                text = (if (amount > 0) "+" else "") + rub(amount)
                typeface = Fonts.mono(context)
                setTextColor(ctx.getColor(if (amount > 0) R.color.ok_green else R.color.ink_2))
                textSize = 13f
                setPadding(dp(8), 0, 0, 0)
            })
            box.addView(row)
        }
    }

    private fun operationName(type: String): Int = when (type) {
        "deposit" -> R.string.sub_op_deposit
        "subscription_payment" -> R.string.sub_op_subscription
        "referral_reward" -> R.string.sub_op_referral
        "gift_payment" -> R.string.sub_op_gift
        "withdrawal" -> R.string.sub_op_withdrawal
        else -> R.string.sub_op_other
    }

    /** Card above the account: a payment was opened in the browser and is not confirmed yet. */
    private fun renderPayment(v: View) {
        val payment = if (CabinetApi.signedIn) CabinetApi.pendingPayment else null
        v.findViewById<View>(R.id.subPayment).visibility = if (payment == null) View.GONE else View.VISIBLE
        if (payment == null) return
        v.findViewById<TextView>(R.id.subPaymentText)
            .setText(if (paymentChecks < PAYMENT_QUICK_CHECKS) R.string.sub_pay_wait else R.string.sub_pay_wait_long)
        v.findViewById<LinearLayout>(R.id.subPaymentActions).apply {
            removeAllViews()
            addView(chip(getString(R.string.sub_pay_open_again), true) { openUrl(payment.url) })
            addView(chip(getString(R.string.sub_pay_hide), false) { CabinetApi.pendingPayment = null; render() })
        }
    }

    private fun chip(label: String, gapEnd: Boolean, onClick: () -> Unit): TextView =
        TextView(requireContext(), null, 0, R.style.QuickChip).apply {
            text = label
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setBackgroundResource(R.drawable.bg_quick_chip)
            gravity = android.view.Gravity.CENTER
            setTextColor(requireContext().getColor(R.color.ink_2))
            textSize = 12f
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f).apply { if (gapEnd) marginEnd = dp(8) }
        }

    private fun askTopUp() {
        InputActionSheet.show(parentFragmentManager, getString(R.string.sub_topup), null,
            getString(R.string.sub_topup_amount), "300", getString(R.string.sub_continue)) { value ->
            val rubles = value.trim().replace(',', '.').toDoubleOrNull()
            if (rubles == null || rubles < 1 || rubles * 100 > CabinetApi.MAX_TOPUP_KOPEKS) toast(getString(R.string.sub_topup_min))
            else withTerms { pay { CabinetApi.topUp(Math.round(rubles * 100)) } }
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /**
     * Signed in through the cabinet but no Xray subscription in the app yet:
     * import the account's subscription link automatically (servers + the
     * silent Cors.Connect sign-in the link doubles as). Blocking — called
     * from the reload worker thread.
     */
    private fun autoImport(url: String) {
        if (Prefs.xraySubscriptions.isNotEmpty()) return
        val sub = cc.cors.connect.app.xray.XraySubscription.newWith(
            name = cc.cors.connect.app.xray.XraySubscription.suggestNameFor(url),
            url = url,
        )
        val result = runCatching { cc.cors.connect.app.xray.XraySubscriptionManager.fetchWithUserInfo(url, sub.id) }.getOrNull()
        if (result == null || result.servers.isEmpty()) return
        val act = activity ?: return
        act.runOnUiThread {
            if (Prefs.xraySubscriptions.isNotEmpty()) return@runOnUiThread
            Prefs.addOrUpdateXraySubscription(
                sub.copy(
                    lastUpdatedMs = System.currentTimeMillis(),
                    lastServerCount = result.servers.size,
                    usedBytes = result.userInfo?.usedBytes ?: 0L,
                    totalBytes = result.userInfo?.totalBytes ?: 0L,
                    expireAtSec = result.userInfo?.expireAtSec ?: 0L,
                ),
            )
            Prefs.replaceSubscriptionServers(sub.id, result.servers)
            (act as? XrayServersListener)?.onXrayServersChanged()
            android.widget.Toast.makeText(
                act,
                act.resources.getQuantityString(R.plurals.xray_toast_subscription_imported, result.servers.size, result.servers.size),
                android.widget.Toast.LENGTH_SHORT,
            ).show()
            if (isAdded) view?.findViewById<TextView>(R.id.subLinksCount)?.text = Prefs.xraySubscriptions.size.toString()
        }
        if (Prefs.corsSessionToken.isBlank()) {
            val username = cc.cors.connect.cors.LinkAuth.trySignIn(url)
            if (username != null) act.runOnUiThread {
                (act as? cc.cors.connect.cors.LinkAuth.Listener)?.onCorsSignedIn(username)
            }
        }
    }

    // ---- flows ---------------------------------------------------------

    private fun startTelegramLogin() {
        if (pollToken != null) return
        runIo({ CabinetApi.requestDeepLink() }) { link ->
            pollToken = link.token
            pollDeadline = System.currentTimeMillis() + link.expiresInSec * 1000L
            render()
            if (!openUrl(link.telegramUrl, silent = true)) openUrl(link.url)
            schedulePoll()
        }
    }

    private fun schedulePoll() {
        main.postDelayed({
            val token = pollToken ?: return@postDelayed
            if (System.currentTimeMillis() > pollDeadline) {
                pollToken = null; render(); return@postDelayed
            }
            thread(isDaemon = true) {
                val r = runCatching { CabinetApi.pollDeepLink(token) }
                main.post {
                    if (!isAdded || pollToken != token) return@post
                    when (r.getOrNull()) {
                        CabinetApi.PollState.DONE -> { pollToken = null; reload() }
                        CabinetApi.PollState.EXPIRED -> { pollToken = null; render() }
                        else -> schedulePoll()
                    }
                }
            }
        }, 2_000)
    }

    private fun showEmailLogin() {
        val ctx = requireContext()
        val pad = (16 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad / 2, pad, 0) }
        val email = EditText(ctx).apply {
            hint = getString(R.string.sub_email_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        }
        val pass = EditText(ctx).apply {
            hint = getString(R.string.sub_password_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        box.addView(email); box.addView(pass)
        val forgot = TextView(ctx).apply {
            text = getString(R.string.sub_email_register_forgot)
            setTextColor(ctx.getColor(R.color.accent_emerald))
            setPadding(0, pad / 2, 0, 0)
            setOnClickListener { openUrl(CabinetApi.CABINET_URL) }
        }
        box.addView(forgot)
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.sub_login_email)
            .setView(box)
            .setPositiveButton(R.string.sub_login_button) { _, _ ->
                val e = email.text.toString().trim()
                val p = pass.text.toString()
                if (e.isNotEmpty() && p.isNotEmpty()) runIo({ CabinetApi.loginEmail(e, p) }) { reload() }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun startGoogleLogin() {
        runIo({ CabinetApi.googleUrl() }) { url ->
            Prefs.cabinetOAuthProvider = "google"
            openUrl(url)
        }
    }

    private fun confirmBuy(question: String, tariffId: Int, days: Int, priceKopeks: Long, s: State) {
        val due = CabinetApi.amountDue(priceKopeks, s.balanceKopeks)
        val sub = s.subscription
        // The server adds days only to the same tariff; any other one starts from today.
        val switching = s.active && sub != null && (sub.isNull("tariff_id") || sub.optInt("tariff_id") != tariffId)
        val notes = listOfNotNull(
            if (switching) getString(R.string.sub_confirm_switch) else null,
            if (due > 0) getString(R.string.sub_confirm_short, rub(due)) else getString(R.string.sub_confirm_from_balance),
        )
        ConfirmActionSheet.show(parentFragmentManager, question, notes.joinToString("\n\n"), getString(R.string.sub_pay), getString(android.R.string.cancel)) {
            withTerms { pay { CabinetApi.buy(tariffId, days) } }
        }
    }

    /** Runs [then] right away if the terms are accepted, otherwise asks first. */
    private fun withTerms(then: () -> Unit) {
        if (state?.me?.optBoolean("terms_accepted") == true) then() else askTerms(then)
    }

    private fun askTerms(then: () -> Unit) {
        val ctx = requireContext()
        val links = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(4), dp(24), 0) }
        listOf(R.string.sub_terms_doc to "/terms", R.string.sub_privacy_doc to "/privacy").forEach { (label, path) ->
            links.addView(TextView(ctx).apply {
                setText(label)
                setTextColor(ctx.getColor(R.color.accent_emerald))
                textSize = 14f
                setPadding(0, dp(10), 0, dp(10))
                setOnClickListener { openUrl(CabinetApi.CABINET_URL + path) }
            })
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.sub_terms_title)
            .setMessage(R.string.sub_terms_text)
            .setView(links)
            .setPositiveButton(R.string.sub_terms_accept) { _, _ ->
                runIo({ CabinetApi.acceptTerms() }) {
                    state?.me?.put("terms_accepted", true)
                    then()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** [request] gives null when the balance was enough, otherwise a payment to finish in the browser. */
    private fun pay(request: () -> CabinetApi.Payment?) {
        if (paying) return
        paying = true
        thread(isDaemon = true) {
            // Remembered before touching the UI: the screen may be gone by now, the payment is not.
            val r = runCatching { request()?.also { CabinetApi.pendingPayment = it } }
            main.post {
                paying = false
                if (!isAdded) return@post
                r.onSuccess { payment ->
                    if (payment == null) {
                        toast(getString(R.string.sub_bought))
                        reload()
                    } else {
                        paymentChecks = 0
                        render()
                        openUrl(payment.url)
                        watchPayment()
                    }
                }
                r.onFailure { e ->
                    val api = e as? CabinetApi.ApiException
                    when {
                        api?.detail == CabinetApi.TERMS_NOT_ACCEPTED -> askTerms { pay(request) }
                        // The answer was lost, not necessarily the purchase.
                        api?.code == 0 -> { toast(getString(R.string.sub_err_pay_unknown)); reload() }
                        else -> { toast(getString(CabinetApi.errorText(e))); reload() }
                    }
                }
            }
        }
    }

    private fun watchPayment() {
        main.removeCallbacks(paymentCheck)
        if (isResumed && CabinetApi.signedIn && CabinetApi.pendingPayment != null) main.post(paymentCheck)
    }

    /** Asks the server about the open payment every few seconds while the screen is visible. */
    private fun checkPayment() {
        val payment = CabinetApi.pendingPayment ?: return
        thread(isDaemon = true) {
            val r = runCatching { CabinetApi.paymentState(payment.id) }
            main.post {
                if (!isAdded || CabinetApi.pendingPayment != payment) return@post
                when {
                    r.getOrNull() == CabinetApi.PaymentState.PAID -> {
                        CabinetApi.pendingPayment = null
                        toast(getString(R.string.sub_pay_done))
                        reload()
                        // The purchase itself runs right after the money is credited.
                        main.postDelayed({ reload() }, 5_000)
                    }
                    r.getOrNull() == CabinetApi.PaymentState.FAILED -> {
                        CabinetApi.pendingPayment = null
                        toast(getString(R.string.sub_pay_failed))
                        render()
                    }
                    // Not this account's payment.
                    (r.exceptionOrNull() as? CabinetApi.ApiException)?.code == 404 -> { CabinetApi.pendingPayment = null; render() }
                    else -> {
                        paymentChecks++
                        view?.let { renderPayment(it) }
                        main.removeCallbacks(paymentCheck)
                        if (isResumed) main.postDelayed(paymentCheck, if (paymentChecks < PAYMENT_QUICK_CHECKS) 3_000 else 10_000)
                    }
                }
            }
        }
    }

    // ---- helpers -------------------------------------------------------

    private fun <T> runIo(work: () -> T, done: (T) -> Unit) {
        thread(isDaemon = true) {
            val r = runCatching(work)
            main.post {
                if (!isAdded) return@post
                r.onSuccess(done)
                r.onFailure { toast(getString(CabinetApi.errorText(it))) }
            }
        }
    }

    private fun openUrl(url: String, silent: Boolean = false): Boolean = try {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: ActivityNotFoundException) {
        if (!silent) toast(getString(R.string.sub_error_generic))
        false
    }

    private fun toast(text: String) = Toast.makeText(requireContext(), text, Toast.LENGTH_LONG).show()

    /** Server times are UTC ISO 8601. */
    private fun parseTime(iso: String): Date? = runCatching {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(iso.take(19))
    }.getOrNull()

    private fun formatTime(iso: String): String =
        parseTime(iso)?.let { SimpleDateFormat("dd.MM.yy HH:mm", Locale.getDefault()).format(it) }.orEmpty()

    private fun rub(kopeks: Long): String =
        if (kopeks % 100 == 0L) "${kopeks / 100} ₽" else String.format(Locale.US, "%.2f ₽", kopeks / 100.0)

    private fun periodLabel(days: Int): String = when {
        days % 365 == 0 -> resources.getQuantityString(R.plurals.sub_years, days / 365, days / 365)
        days % 30 == 0 -> resources.getQuantityString(R.plurals.sub_months, days / 30, days / 30)
        else -> resources.getQuantityString(R.plurals.sub_days_plural, days, days)
    }

    private companion object {
        const val BOT_URL = "https://t.me/corsxray2bot"
        const val PAYMENT_QUICK_CHECKS = 20
    }
}
