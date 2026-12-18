package cc.cors.connect.app.util

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import cc.cors.connect.app.BuildConfig
import cc.cors.connect.app.tunnel.ConnectionMode
import cc.cors.connect.app.tunnel.SplitTunnelingMode
import cc.cors.connect.app.xray.XrayServer
import cc.cors.connect.app.xray.XraySubscription

object Prefs {

    private lateinit var prefs: SharedPreferences
    private var filesDir: java.io.File? = null

    fun init(context: Context) {
        prefs = context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
        filesDir = context.filesDir
        restoreSubscriptionsIfMissing()
        restoreSplitTunnelingIfMissing()
        applyDefaultSplitBypassOnce()
    }

    /**
     * Russian apps (banks, marketplaces, VK/Yandex, carriers, Gosuslugi) that
     * by default bypass the VPN, so they keep seeing the user's own Russian IP
     * instead of the foreign exit and don't flag/limit the account. Packages
     * that aren't installed are skipped by [cc.cors.connect.app.tunnel.VpnBuilder].
     */
    val DEFAULT_SPLIT_BYPASS: Set<String> = setOf(
        "ru.sberbankmobile",
        "ru.vtb24.mobilebanking.android",
        "com.idamob.tinkoff.android",
        "ru.tinkoff.investing",
        "ru.alfabank.mobile.android",
        "ru.raiffeisennews",
        "ru.nspk.mirpay",
        "ru.rostel",
        "ru.mts.mymts",
        "ru.beeline.services",
        "ru.megafon.mlk",
        "com.vkontakte.android",
        "com.vk.vkvideo",
        "ru.vk.store",
        "ru.mail.mailapp",
        "ru.ok.android",
        "ru.oneme.app",
        "ru.yandex.searchplugin",
        "com.yandex.browser",
        "ru.yandex.taxi",
        "ru.yandex.yandexmaps",
        "ru.yandex.music",
        "ru.kinopoisk",
        "ru.ozon.app.android",
        "com.wildberries.ru",
        "com.avito.android",
        "ru.rutube.app",
        "ru.dublgis.dgismobile",
    )

    /**
     * One-time (first run, or the first launch after upgrading to 0.9.0):
     * if the user never configured split tunneling, switch it to "bypass" with
     * [DEFAULT_SPLIT_BYPASS]. Any existing user choice (any mode stored, or
     * a package list) is left untouched.
     */
    private fun applyDefaultSplitBypassOnce() {
        if (prefs.getBoolean(SPLIT_DEFAULTS_APPLIED, false)) return
        val untouched = !prefs.contains(PrefsKeys.SPLIT_TUNNELING_MODE) &&
            (prefs.getStringSet(PrefsKeys.SPLIT_TUNNELING_PACKAGES, null)?.isEmpty() ?: true)
        prefs.edit(commit = true) { putBoolean(SPLIT_DEFAULTS_APPLIED, true) }
        if (!untouched) return
        splitTunnelingPackages = DEFAULT_SPLIT_BYPASS
        splitTunnelingMode = SplitTunnelingMode.BYPASS
    }

    private const val SPLIT_DEFAULTS_APPLIED = "split_ru_defaults_applied"

    /** Durable copy of the imported subscriptions, kept outside SharedPreferences. */
    private fun subscriptionMirrorFile(): java.io.File? =
        filesDir?.let { java.io.File(it, "xray_subscriptions.backup.json") }

    private fun writeSubscriptionMirror(json: String?) {
        val file = subscriptionMirrorFile() ?: return
        try {
            if (json.isNullOrBlank()) file.delete() else file.writeText(json)
        } catch (_: Exception) {
            // Best-effort — the mirror is a safety net, not the source of truth.
        }
    }

    /**
     * The imported subscriptions are mirrored to a file in `filesDir` on every
     * change (see the [xraySubscriptions] setter). If the SharedPreferences
     * copy is ever lost while the mirror survives — a botched update, storage
     * hiccup, an errant `clear()` — restore it here on startup so the user
     * doesn't have to paste their subscription link again. A refresh right
     * after (triggered from [cc.cors.connect.app.App]) re-expands the servers.
     */
    private fun restoreSubscriptionsIfMissing() {
        if (!prefs.getString(PrefsKeys.XRAY_SUBSCRIPTIONS, "").isNullOrBlank()) return
        val file = subscriptionMirrorFile() ?: return
        val json = try {
            if (file.exists()) file.readText() else return
        } catch (_: Exception) {
            return
        }
        if (XraySubscription.listFromJson(json).isEmpty()) return
        prefs.edit { putString(PrefsKeys.XRAY_SUBSCRIPTIONS, json) }
    }

    var connectOnStart: Boolean
        get() = prefs.getBoolean(PrefsKeys.CONNECT_ON_START, false)
        set(value) = prefs.edit { putBoolean(PrefsKeys.CONNECT_ON_START, value) }

    /** Bring the tunnel up after the phone boots (needs the VPN consent given once). */
    var connectOnBoot: Boolean
        get() = prefs.getBoolean("connect_on_boot", false)
        set(value) = prefs.edit { putBoolean("connect_on_boot", value) }

    /** Split the TLS ClientHello into small fragments (anti-DPI), TLS servers only. */
    var xrayFragment: Boolean
        get() = prefs.getBoolean("xray_fragment", false)
        set(value) = prefs.edit { putBoolean("xray_fragment", value) }

    /** After repeated failed reconnects, move on to the next server of the same kind. */
    var xrayFailover: Boolean
        get() = prefs.getBoolean("xray_failover", true)
        set(value) = prefs.edit { putBoolean("xray_failover", value) }

    var onboardingDone: Boolean
        get() = prefs.getBoolean(PrefsKeys.ONBOARDING_DONE, false)
        set(value) = prefs.edit { putBoolean(PrefsKeys.ONBOARDING_DONE, value) }

    var splitTunnelingMode: SplitTunnelingMode
        get() {
            val title = prefs.getString(PrefsKeys.SPLIT_TUNNELING_MODE, SplitTunnelingMode.NONE.name)!!
            return try {
                SplitTunnelingMode.valueOf(title)
            } catch (_: IllegalArgumentException) {
                SplitTunnelingMode.NONE
            }
        }
        set(value) {
            // commit = true: an APK update kills the process without flushing
            // pending async apply() writes, which dropped a just-changed split
            // routing mode back to OFF after an update. The file mirror is the
            // second safety net (see restoreSplitTunnelingIfMissing).
            prefs.edit(commit = true) { putString(PrefsKeys.SPLIT_TUNNELING_MODE, value.name) }
            writeSplitTunnelingMirror()
        }

    var splitTunnelingPackages: Set<String>
        get() = prefs.getStringSet(PrefsKeys.SPLIT_TUNNELING_PACKAGES, emptySet()) ?: emptySet()
        set(value) {
            // Store a defensive copy — putStringSet keeps a reference to the
            // passed instance, and callers hand in a set the apps adapter goes
            // on mutating. commit = true / mirror: see [splitTunnelingMode].
            prefs.edit(commit = true) { putStringSet(PrefsKeys.SPLIT_TUNNELING_PACKAGES, HashSet(value)) }
            writeSplitTunnelingMirror()
        }

    /** Durable copy of the split routing config, kept outside SharedPreferences. */
    private fun splitTunnelingMirrorFile(): java.io.File? =
        filesDir?.let { java.io.File(it, "split_tunneling.backup.json") }

    private fun writeSplitTunnelingMirror() {
        val file = splitTunnelingMirrorFile() ?: return
        try {
            val mode = prefs.getString(PrefsKeys.SPLIT_TUNNELING_MODE, SplitTunnelingMode.NONE.name)
            val pkgs = prefs.getStringSet(PrefsKeys.SPLIT_TUNNELING_PACKAGES, emptySet()) ?: emptySet()
            if (mode == SplitTunnelingMode.NONE.name && pkgs.isEmpty()) {
                file.delete()
                return
            }
            val json = org.json.JSONObject()
            json.put("mode", mode)
            json.put("packages", org.json.JSONArray(pkgs))
            file.writeText(json.toString())
        } catch (_: Exception) {
            // Best-effort — the mirror is a safety net, not the source of truth.
        }
    }

    /**
     * Restores the split routing mode + package set from the file mirror when
     * SharedPreferences lost it (a botched APK update dropping an unflushed
     * write is the reported cause — the mode came back as OFF). Mirrors the
     * approach used for Xray subscriptions.
     */
    private fun restoreSplitTunnelingIfMissing() {
        if (prefs.contains(PrefsKeys.SPLIT_TUNNELING_MODE)) return
        val file = splitTunnelingMirrorFile() ?: return
        val json = try {
            if (file.exists()) org.json.JSONObject(file.readText()) else return
        } catch (_: Exception) {
            return
        }
        val mode = json.optString("mode", SplitTunnelingMode.NONE.name)
        val pkgs = json.optJSONArray("packages")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }.toHashSet()
        } ?: hashSetOf()
        prefs.edit(commit = true) {
            putString(PrefsKeys.SPLIT_TUNNELING_MODE, mode)
            putStringSet(PrefsKeys.SPLIT_TUNNELING_PACKAGES, pkgs)
        }
    }

    var dnsMode: DnsMode
        get() {
            val name = prefs.getString(PrefsKeys.DNS_MODE, DnsMode.CUSTOM.name)!!
            return try {
                DnsMode.valueOf(name)
            } catch (_: IllegalArgumentException) {
                DnsMode.CUSTOM
            }
        }
        set(value) = prefs.edit { putString(PrefsKeys.DNS_MODE, value.name) }

    var dnsPrimary: String
        get() = prefs.getString(PrefsKeys.DNS_PRIMARY, Vpn.DNS_PRIMARY)!!
        set(value) = prefs.edit { putString(PrefsKeys.DNS_PRIMARY, value) }

    var dnsSecondary: String
        get() = prefs.getString(PrefsKeys.DNS_SECONDARY, Vpn.DNS_SECONDARY)!!
        set(value) = prefs.edit { putString(PrefsKeys.DNS_SECONDARY, value) }

    var debug: Boolean
        get() = prefs.getBoolean(PrefsKeys.DEBUG, false)
        set(value) = prefs.edit { putBoolean(PrefsKeys.DEBUG, value) }

    // ---- Standard Xray connections ---------------------------------------

    /**
     * Type of whichever connection is currently selected as "active" in the
     * Main screen list. Only [ConnectionMode.XRAY] remains; a stale stored
     * value from the removed call-based modes falls back to it.
     */
    var connectionMode: ConnectionMode
        get() {
            val name = prefs.getString(PrefsKeys.CONNECTION_MODE, ConnectionMode.XRAY.name)!!
            return try {
                ConnectionMode.valueOf(name)
            } catch (_: IllegalArgumentException) {
                ConnectionMode.XRAY
            }
        }
        set(value) = prefs.edit { putString(PrefsKeys.CONNECTION_MODE, value.name) }

    var xraySavedServers: List<XrayServer>
        get() = XrayServer.listFromJson(prefs.getString(PrefsKeys.XRAY_SAVED_SERVERS, "") ?: "")
        set(value) = prefs.edit { putString(PrefsKeys.XRAY_SAVED_SERVERS, XrayServer.listToJson(value)) }

    var xrayActiveServerId: String
        get() = prefs.getString(PrefsKeys.XRAY_ACTIVE_SERVER_ID, "") ?: ""
        set(value) = prefs.edit { putString(PrefsKeys.XRAY_ACTIVE_SERVER_ID, value) }

    var xraySubscriptions: List<XraySubscription>
        get() = XraySubscription.listFromJson(prefs.getString(PrefsKeys.XRAY_SUBSCRIPTIONS, "") ?: "")
        set(value) {
            val json = XraySubscription.listToJson(value)
            prefs.edit { putString(PrefsKeys.XRAY_SUBSCRIPTIONS, json) }
            writeSubscriptionMirror(if (value.isEmpty()) null else json)
        }

    /**
     * Loopback SOCKS5 port of the running Xray core: random per process and
     * password-protected (see [Ports.loopbackSocks] / [SocksAuth]).
     */
    val xraySocksPort: Long
        get() = Ports.loopbackSocks

    /** "Route table (auto)": apply the subscription's Happ-style routing profile (Xray mode only). */
    var xrayRoutingAuto: Boolean
        get() = prefs.getBoolean(PrefsKeys.XRAY_ROUTING_AUTO, false)
        set(value) = prefs.edit { putBoolean(PrefsKeys.XRAY_ROUTING_AUTO, value) }

    /** Decoded JSON of the last `routing` header a subscription sent (see [cc.cors.connect.app.xray.XrayRouting]). */
    var xrayRoutingProfile: String
        get() = prefs.getString(PrefsKeys.XRAY_ROUTING_PROFILE, "") ?: ""
        set(value) = prefs.edit { putString(PrefsKeys.XRAY_ROUTING_PROFILE, value) }

    var xrayGeoUpdatedMs: Long
        get() = prefs.getLong(PrefsKeys.XRAY_GEO_UPDATED_MS, 0L)
        set(value) = prefs.edit { putLong(PrefsKeys.XRAY_GEO_UPDATED_MS, value) }

    /** `geoipUrl|geositeUrl` the files in filesDir/xray were downloaded from. */
    var xrayGeoSource: String
        get() = prefs.getString(PrefsKeys.XRAY_GEO_SOURCE, "") ?: ""
        set(value) = prefs.edit { putString(PrefsKeys.XRAY_GEO_SOURCE, value) }

    // Split tunneling: see [splitTunnelingMode]/[splitTunnelingPackages] above.

    val activeXrayServer: XrayServer?
        get() {
            val id = xrayActiveServerId
            if (id.isEmpty()) return null
            return xraySavedServers.firstOrNull { it.id == id }
        }

    /** Adds (or replaces, by id) a manually-added server and makes it the active connection. */
    fun addXrayServer(server: XrayServer) {
        val list = xraySavedServers.toMutableList()
        list.removeAll { it.id == server.id }
        list.add(0, server)
        xraySavedServers = list
        xrayActiveServerId = server.id
        connectionMode = ConnectionMode.XRAY
    }

    /**
     * Merges servers expanded from a subscription refresh: replaces every
     * previously-saved server tagged with [subscriptionId], keeping manually
     * added servers and other subscriptions untouched. The active selection
     * is only reassigned when the previously active server belonged to this
     * subscription and disappeared from the new set — adding a subscription
     * must never steal the selection from the user's current connection.
     */
    fun replaceSubscriptionServers(subscriptionId: String, servers: List<XrayServer>) {
        val keepActive = xrayActiveServerId
        val activeBelongedToThisSub =
            keepActive.isNotEmpty() &&
                xraySavedServers.any { it.id == keepActive && it.subscriptionId == subscriptionId }
        val list = xraySavedServers.filter { it.subscriptionId != subscriptionId }.toMutableList()
        list.addAll(servers)
        xraySavedServers = list
        if (activeBelongedToThisSub && list.none { it.id == keepActive }) {
            xrayActiveServerId = list.firstOrNull()?.id ?: ""
        }
    }

    fun removeXrayServer(id: String) {
        val list = xraySavedServers.filter { it.id != id }
        xraySavedServers = list
        if (xrayActiveServerId == id) {
            xrayActiveServerId = list.firstOrNull()?.id ?: ""
        }
    }

    fun renameXrayServer(id: String, newName: String) {
        xraySavedServers = xraySavedServers.map { if (it.id == id) it.copy(remark = newName) else it }
    }

    fun addOrUpdateXraySubscription(subscription: XraySubscription) {
        val list = xraySubscriptions.toMutableList()
        val index = list.indexOfFirst { it.id == subscription.id }
        if (index != -1) list[index] = subscription else list.add(0, subscription)
        xraySubscriptions = list
    }

    /** Removes a subscription and every server it expanded to. */
    fun removeXraySubscription(id: String) {
        xraySubscriptions = xraySubscriptions.filter { it.id != id }
        val remainingServers = xraySavedServers.filter { it.subscriptionId != id }
        val removedActive = xraySavedServers.any { it.id == xrayActiveServerId && it.subscriptionId == id }
        xraySavedServers = remainingServers
        if (removedActive) {
            xrayActiveServerId = remainingServers.firstOrNull()?.id ?: ""
        }
    }

    // ---- Cors.Connect service state -------------------------------------

    /**
     * Base URL of the Cors.Connect instance API. Overridable at runtime from
     * Settings; falls back to the build-time default (`CORS_BASE_URL`). Note the
     * Telegram App Link callback host is *not* derived from this — it is fixed
     * by the manifest intent-filter (see [cc.cors.connect.cors.TelegramAuth]).
     */
    var corsBaseUrl: String
        get() = prefs.getString(PrefsKeys.CORS_BASE_URL, BuildConfig.CORS_BASE_URL)
            ?.takeIf { it.isNotBlank() } ?: BuildConfig.CORS_BASE_URL
        set(value) = prefs.edit { putString(PrefsKeys.CORS_BASE_URL, value.trim().trimEnd('/')) }

    /** Telegram WebApp initData for the claim/login flow (replay window ~24h). */
    var corsTgInitData: String
        get() = prefs.getString(PrefsKeys.CORS_TG_INIT_DATA, "") ?: ""
        set(value) = prefs.edit { putString(PrefsKeys.CORS_TG_INIT_DATA, value) }

    /** Active temp-instance id (before/after claim), 0 if none. */
    var corsInstanceId: Int
        get() = prefs.getInt(PrefsKeys.CORS_INSTANCE_ID, 0)
        set(value) = prefs.edit { putInt(PrefsKeys.CORS_INSTANCE_ID, value) }

    /** One-time claim token returned when the temp instance is created. */
    var corsClaimToken: String
        get() = prefs.getString(PrefsKeys.CORS_CLAIM_TOKEN, "") ?: ""
        set(value) = prefs.edit { putString(PrefsKeys.CORS_CLAIM_TOKEN, value) }

    /** Bearer session token returned by claim/login (persisted across sessions). */
    var corsSessionToken: String
        get() = prefs.getString(PrefsKeys.CORS_SESSION_TOKEN, "") ?: ""
        set(value) = prefs.edit { putString(PrefsKeys.CORS_SESSION_TOKEN, value) }

    /**
     * The Remnawave subscription link used for sign-in (link-auth). Stored so
     * the session can be silently re-established after the session token
     * expires, without asking the user to paste the link again.
     */
    /** Last speed test per Xray server id, Mbit/s (-1 = failed). */
    var xraySpeeds: Map<String, Double>
        get() = try {
            val o = org.json.JSONObject(prefs.getString("xray_speeds", "{}") ?: "{}")
            o.keys().asSequence().associateWith { o.getDouble(it) }
        } catch (_: Exception) { emptyMap() }
        set(value) = prefs.edit { putString("xray_speeds", org.json.JSONObject(value as Map<*, *>).toString()) }

    /** Main list "auto (best server)" toggle: active server follows the best ping. */
    var xrayAutoBest: Boolean
        get() = prefs.getBoolean("xray_auto_best", false)
        set(value) = prefs.edit { putBoolean("xray_auto_best", value) }

    var corsSubscriptionLink: String
        get() = prefs.getString(PrefsKeys.CORS_SUBSCRIPTION_LINK, "") ?: ""
        set(value) = prefs.edit { putString(PrefsKeys.CORS_SUBSCRIPTION_LINK, value.trim()) }

    /** Telegram username resolved by the server during claim/login. */
    var corsUsername: String
        get() = prefs.getString(PrefsKeys.CORS_USERNAME, "") ?: ""
        set(value) = prefs.edit { putString(PrefsKeys.CORS_USERNAME, value) }

    val corsSignedIn: Boolean get() = corsUsername.isNotEmpty()

    /** Bot web-cabinet JWTs (see [cc.cors.connect.app.cabinet.CabinetApi]). */
    val cabinetAccessToken: String get() = prefs.getString(PrefsKeys.CABINET_ACCESS_TOKEN, "") ?: ""
    val cabinetRefreshToken: String get() = prefs.getString(PrefsKeys.CABINET_REFRESH_TOKEN, "") ?: ""

    /** Written synchronously: the previous refresh token is already void, losing the new one signs the user out. */
    fun saveCabinetTokens(access: String, refresh: String) = prefs.edit(commit = true) {
        putString(PrefsKeys.CABINET_ACCESS_TOKEN, access)
        putString(PrefsKeys.CABINET_REFRESH_TOKEN, refresh)
    }

    /** Unfinished cabinet payment as JSON (see [cc.cors.connect.app.cabinet.CabinetApi.pendingPayment]). */
    var cabinetPayment: String
        get() = prefs.getString(PrefsKeys.CABINET_PAYMENT, "") ?: ""
        set(value) = prefs.edit { putString(PrefsKeys.CABINET_PAYMENT, value) }

    /** Newest app-notify feed item already shown (see [cc.cors.connect.app.notify.PushFeed]). */
    var pushLastId: Int
        get() = prefs.getInt(PrefsKeys.PUSH_LAST_ID, 0)
        set(value) = prefs.edit { putInt(PrefsKeys.PUSH_LAST_ID, value) }

    /** Provider ("google") whose browser sign-in is in flight; empty means the callback is not ours. */
    var cabinetOAuthProvider: String
        get() = prefs.getString(PrefsKeys.CABINET_OAUTH_PROVIDER, "") ?: ""
        set(value) = prefs.edit { putString(PrefsKeys.CABINET_OAUTH_PROVIDER, value) }

    /**
     * Stable per-install device identifier sent as the `x-hwid` header on
     * subscription requests. Remnawave (and other panels) only record a device
     * in hwid-inspector / per-device stats when this header is present, so it
     * must stay constant for the life of the install. Generated lazily on first
     * read and persisted; cleared only on full app data wipe.
     */
    val deviceHwid: String
        get() {
            prefs.getString(PrefsKeys.DEVICE_HWID, null)?.let { return it }
            val generated = java.util.UUID.randomUUID().toString()
            prefs.edit { putString(PrefsKeys.DEVICE_HWID, generated) }
            return generated
        }

    /** Id of the Xray server of the last started connection (quick-settings tile reconnects to it). */
    var xrayLastConnectedId: String
        get() = prefs.getString("xray_last_connected_id", "") ?: ""
        set(value) = prefs.edit { putString("xray_last_connected_id", value) }

    var themeMode: ThemeMode
        get() {
            val name = prefs.getString(PrefsKeys.THEME_MODE, ThemeMode.SYSTEM.name) ?: ThemeMode.SYSTEM.name
            return try { ThemeMode.valueOf(name) } catch (_: IllegalArgumentException) { ThemeMode.SYSTEM }
        }
        set(value) = prefs.edit { putString(PrefsKeys.THEME_MODE, value.name) }

    /** Epoch ms of the last automatic update check (0 = never). */
    var lastUpdateCheck: Long
        get() = prefs.getLong(PrefsKeys.LAST_UPDATE_CHECK, 0L)
        set(value) = prefs.edit { putLong(PrefsKeys.LAST_UPDATE_CHECK, value) }

    /** Whether the battery-optimization reminder was already shown once. */
    var batteryReminderShown: Boolean
        get() = prefs.getBoolean(PrefsKeys.BATTERY_REMINDER_SHOWN, false)
        set(value) = prefs.edit { putBoolean(PrefsKeys.BATTERY_REMINDER_SHOWN, value) }

    fun resetAllSettings() {
        val keepXrayServers = prefs.getString(PrefsKeys.XRAY_SAVED_SERVERS, null)
        val keepXrayActiveId = prefs.getString(PrefsKeys.XRAY_ACTIVE_SERVER_ID, null)
        val keepXraySubscriptions = prefs.getString(PrefsKeys.XRAY_SUBSCRIPTIONS, null)
        prefs.edit {
            clear()
            if (keepXrayServers != null) putString(PrefsKeys.XRAY_SAVED_SERVERS, keepXrayServers)
            if (keepXrayActiveId != null) putString(PrefsKeys.XRAY_ACTIVE_SERVER_ID, keepXrayActiveId)
            if (keepXraySubscriptions != null) putString(PrefsKeys.XRAY_SUBSCRIPTIONS, keepXraySubscriptions)
        }
        // The mirror would otherwise resurrect the split config on next launch.
        writeSplitTunnelingMirror()
    }

    /** Clears every imported Xray server and subscription (keeps other settings). */
    fun forgetAllXrayServers() {
        xraySavedServers = emptyList()
        xraySubscriptions = emptyList()
        xrayActiveServerId = ""
    }

    /** Clears the stored Cors.Connect instance + session (keeps Telegram initData). */
    fun forgetCorsInstance() {
        prefs.edit {
            remove(PrefsKeys.CORS_INSTANCE_ID)
            remove(PrefsKeys.CORS_CLAIM_TOKEN)
            remove(PrefsKeys.CORS_SESSION_TOKEN)
            remove(PrefsKeys.CORS_USERNAME)
        }
    }

    /** Full sign-out: clears session, username, subscription link and initData. */
    fun corsSignOut() {
        prefs.edit {
            remove(PrefsKeys.CORS_SESSION_TOKEN)
            remove(PrefsKeys.CORS_USERNAME)
            remove(PrefsKeys.CORS_SUBSCRIPTION_LINK)
            remove(PrefsKeys.CORS_TG_INIT_DATA)
            remove(PrefsKeys.CORS_INSTANCE_ID)
            remove(PrefsKeys.CORS_CLAIM_TOKEN)
        }
    }
}
