package cc.cors.connect.app.ui

import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import androidx.fragment.app.Fragment
import cc.cors.connect.app.R
import cc.cors.connect.app.util.Prefs

/**
 * "Advanced" sub-page: technical settings a regular user rarely touches —
 * Xray subscriptions, behavior toggles and the danger zone. Reached from the root settings page.
 */
class AdvancedSettingsScreenFragment : Fragment(R.layout.fragment_advanced_settings) {

    private lateinit var ui: SettingsUi

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        ui = SettingsUi(this)
        view.findViewById<ImageButton>(R.id.backButton).setOnClickListener {
            (activity as? MainActivityHost)?.popSubPage()
        }
        val root = view.findViewById<LinearLayout>(R.id.settingsContent)
        root.removeAllViews()
        root.addView(buildXraySection())
        root.addView(buildBehaviorSection())
        root.addView(buildDangerSection())
    }

    override fun onResume() {
        super.onResume()
        rebuild()
    }

    private fun host(): SettingsScreenFragment.Host? = activity as? SettingsScreenFragment.Host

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

    private fun rebuild() {
        if (!isAdded) return
        val rootView = view ?: return
        onViewCreated(rootView, null)
    }
}
