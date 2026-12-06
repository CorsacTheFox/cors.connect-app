package cc.cors.connect.app.tunnel

/**
 * Type of the selected connection entry in the Main screen list. Only
 * standard Xray connections remain (the call-based "Whitelist Bypass" flow
 * was removed in 0.9.0; the CDN bypass is now a regular subscription server).
 */
enum class ConnectionMode(val label: String) {
    XRAY("Xray"),
}
