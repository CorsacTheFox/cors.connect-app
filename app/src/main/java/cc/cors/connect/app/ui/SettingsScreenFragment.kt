package cc.cors.connect.app.ui

import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.fragment.app.Fragment
import cc.cors.connect.app.BuildConfig
import cc.cors.connect.app.R
import cc.cors.connect.app.tunnel.SplitTunnelingMode
import cc.cors.connect.app.util.AppUpdater
import cc.cors.connect.app.util.BatteryOptimizer
import cc.cors.connect.app.util.Prefs

/**
 * The one settings page: connection, appearance, app housekeeping, Xray
 * servers, behavior toggles and the danger zone.
 */
class SettingsScreenFragment : Fragment(R.layout.fragment_settings_screen) {

    interface Host {
        fun onForgetAllXrayServers()
        fun onResetAllSettings()
    }

    private lateinit var ui: SettingsUi

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        ui = SettingsUi(this)
        val root = view.findViewById<LinearLayout>(R.id.settingsContent)
        root.removeAllViews()
        root.addView(buildConnectionSection())
        root.addView(buildAppearanceSection())
        root.addView(buildAppSection())
        root.addView(buildXraySection())
        root.addView(buildBehaviorSection())
        root.addView(buildDangerSection())
    }

    override fun onResume() {
        super.onResume()
        rebuild()
    }

    fun refresh() {
        rebuild()
    }

    private fun host(): Host? = activity as? Host

    private fun buildConnectionSection(): View {
        val section = ui.newSection(R.string.settings_section_connection)
        val card = ui.sectionCard(section)

        val splitSummary = if (Prefs.splitTunnelingMode == SplitTunnelingMode.NONE) {
            getString(Prefs.splitTunnelingMode.labelRes)
        } else {
            resources.getQuantityString(R.plurals.split_tunneling_summary_count, Prefs.splitTunnelingPackages.size, getString(Prefs.splitTunnelingMode.labelRes), Prefs.splitTunnelingPackages.size)
        }
        ui.addRow(card, R.drawable.ic_setting_split, getString(R.string.settings_row_split), splitSummary, null) {
            (activity as? MainActivityHost)?.pushSubPage(SplitTunnelingScreenFragment())
        }

        ui.addRow(card, R.drawable.ic_setting_dns, getString(R.string.settings_row_dns), getString(Prefs.dnsMode.labelRes), null) {
            DnsActionSheet.show(parentFragmentManager) { rebuild() }
        }

        // Kill switch = Android's own "Always-on VPN" + "Block connections
        // without VPN"; an app can't flip those itself, so explain and open them.
        ui.addRow(card, R.drawable.ic_setting_tunnel, getString(R.string.settings_row_killswitch), getString(R.string.settings_row_killswitch_sub), null) {
            ConfirmActionSheet.show(
                manager = parentFragmentManager,
                title = getString(R.string.settings_row_killswitch),
                subtitle = getString(R.string.killswitch_explain),
                confirmLabel = getString(R.string.killswitch_open),
                cancelLabel = getString(R.string.sheet_cancel),
            ) {
                try {
                    startActivity(android.content.Intent(android.provider.Settings.ACTION_VPN_SETTINGS))
                } catch (_: Exception) {
                    startActivity(android.content.Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS))
                }
            }
        }

        val trafficSub = getString(
            R.string.settings_row_traffic_sub,
            cc.cors.connect.app.util.TrafficCounter.format(cc.cors.connect.app.util.TrafficCounter.today()),
            cc.cors.connect.app.util.TrafficCounter.format(cc.cors.connect.app.util.TrafficCounter.thisMonth()),
        )
        ui.addRow(card, R.drawable.ic_setting_update, getString(R.string.settings_row_traffic), trafficSub, null) { rebuild() }

        return section
    }

    private fun buildAppearanceSection(): View {
        val section = ui.newSection(R.string.settings_section_appearance)
        val card = ui.sectionCard(section)
        // Theme picker removed: the app is dark-only now.
        ui.addRow(card, R.drawable.ic_setting_language, getString(R.string.settings_row_language), getString(R.string.settings_row_language_sub), currentLanguageLabel()) {
            ChoiceActionSheet.show(
                manager = parentFragmentManager,
                title = getString(R.string.settings_row_language),
                subtitle = getString(R.string.settings_row_language_sub),
                options = listOf(
                    ChoiceActionSheet.Option(LANG_SYSTEM, getString(R.string.language_system)),
                    ChoiceActionSheet.Option(LANG_EN, getString(R.string.language_english)),
                    ChoiceActionSheet.Option(LANG_RU, getString(R.string.language_russian)),
                ),
                selectedId = currentLanguageId(),
            ) { picked ->
                applyLanguage(picked.id)
            }
        }
        return section
    }

    /** App housekeeping: version/updates and the battery-optimization exemption. */
    private fun buildAppSection(): View {
        val section = ui.newSection(R.string.settings_section_app)
        val card = ui.sectionCard(section)

        ui.addRow(card, R.drawable.ic_setting_update, getString(R.string.settings_row_update), getString(R.string.settings_row_update_sub, BuildConfig.VERSION_NAME), null) {
            UpdateActionSheet.show(parentFragmentManager)
        }

        ui.addRow(card, R.drawable.ic_setting_debug, getString(R.string.diag_title), getString(R.string.diag_row_sub), null) {
            (activity as? MainActivityHost)?.pushSubPage(DiagnosticsFragment())
        }

        val batterySub = if (BatteryOptimizer.isIgnored(requireContext())) {
            getString(R.string.settings_row_battery_ok)
        } else {
            getString(R.string.settings_row_battery_sub)
        }
        ui.addRow(card, R.drawable.ic_setting_battery, getString(R.string.settings_row_battery), batterySub, null) {
            BatteryOptimizer.requestIgnore(requireContext())
        }

        return section
    }

    private fun buildXraySection(): View {
        val section = ui.newSection(R.string.settings_section_xray)
        val card = ui.sectionCard(section)

        val subscriptionCount = Prefs.xraySubscriptions.size
        val serverCount = Prefs.xraySavedServers.size
        val serversSub = resources.getQuantityString(R.plurals.settings_row_xray_servers_sub, serverCount, serverCount, subscriptionCount)
        ui.addRow(card, R.drawable.ic_setting_tunnel, getString(R.string.settings_row_xray_servers), serversSub, null) {
            (activity as? MainActivityHost)?.pushSubPage(XraySubscriptionsScreenFragment())
        }
        return section
    }

    private fun buildBehaviorSection(): View {
        val section = ui.newSection(R.string.settings_section_behavior)
        val card = ui.sectionCard(section)

        ui.addSwitchRow(card, R.drawable.ic_setting_reconnect, getString(R.string.settings_row_reconnect), getString(R.string.settings_row_reconnect_sub), Prefs.connectOnStart) { checked ->
            Prefs.connectOnStart = checked
        }
        ui.addSwitchRow(card, R.drawable.ic_setting_reconnect, getString(R.string.settings_row_boot), getString(R.string.settings_row_boot_sub), Prefs.connectOnBoot) { checked ->
            Prefs.connectOnBoot = checked
        }
        ui.addSwitchRow(card, R.drawable.ic_setting_tunnel, getString(R.string.settings_row_failover), getString(R.string.settings_row_failover_sub), Prefs.xrayFailover) { checked ->
            Prefs.xrayFailover = checked
        }
        ui.addSwitchRow(card, R.drawable.ic_setting_split, getString(R.string.settings_row_fragment), getString(R.string.settings_row_fragment_sub), Prefs.xrayFragment) { checked ->
            Prefs.xrayFragment = checked
        }
        ui.addSwitchRow(card, R.drawable.ic_setting_debug, getString(R.string.settings_row_debug), getString(R.string.settings_row_debug_sub), Prefs.debug) { checked ->
            Prefs.debug = checked
        }
        return section
    }

    private fun buildDangerSection(): View {
        val section = ui.newSection(R.string.settings_section_danger)
        val card = ui.sectionCard(section)
        ui.addRow(card, R.drawable.ic_setting_reset, getString(R.string.settings_reset_all), getString(R.string.settings_reset_all_sub), null, danger = true) {
            ConfirmActionSheet.show(
                manager = parentFragmentManager,
                title = getString(R.string.settings_reset_all),
                subtitle = getString(R.string.settings_reset_all_sub),
                confirmLabel = getString(R.string.confirm_reset),
                cancelLabel = getString(R.string.sheet_cancel),
                destructive = true,
            ) { host()?.onResetAllSettings() }
        }
        ui.addRow(card, R.drawable.ic_setting_trash, getString(R.string.settings_forget_all_xray_servers), getString(R.string.settings_forget_all_xray_servers_sub), null, danger = true) {
            ConfirmActionSheet.show(
                manager = parentFragmentManager,
                title = getString(R.string.settings_forget_all_xray_servers),
                subtitle = getString(R.string.settings_forget_all_xray_servers_sub),
                confirmLabel = getString(R.string.confirm_forget),
                cancelLabel = getString(R.string.sheet_cancel),
                destructive = true,
            ) { host()?.onForgetAllXrayServers() }
        }
        return section
    }

    private fun currentLanguageId(): String {
        val locales = AppCompatDelegate.getApplicationLocales()
        if (locales.isEmpty) return LANG_SYSTEM
        return when (locales[0]?.language) {
            "ru" -> LANG_RU
            "en" -> LANG_EN
            else -> LANG_SYSTEM
        }
    }

    private fun currentLanguageLabel(): String = getString(
        when (currentLanguageId()) {
            LANG_RU -> R.string.language_russian
            LANG_EN -> R.string.language_english
            else -> R.string.language_system
        }
    )

    /** Applies the per-app locale; "system" clears the override so the app follows the OS language. */
    private fun applyLanguage(id: String) {
        val locales = when (id) {
            LANG_RU -> LocaleListCompat.forLanguageTags("ru")
            LANG_EN -> LocaleListCompat.forLanguageTags("en")
            else -> LocaleListCompat.getEmptyLocaleList()
        }
        AppCompatDelegate.setApplicationLocales(locales)
    }

    private fun rebuild() {
        if (!isAdded) return
        val rootView = view ?: return
        onViewCreated(rootView, null)
    }

    private companion object {
        const val LANG_SYSTEM = "system"
        const val LANG_EN = "en"
        const val LANG_RU = "ru"
    }
}
