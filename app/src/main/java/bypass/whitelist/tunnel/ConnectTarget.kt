package bypass.whitelist.tunnel

import bypass.whitelist.xray.XrayServer

/** What the Main screen's hero button is about to connect (or is connected) to. */
sealed class ConnectTarget {
    data class Xray(val server: XrayServer) : ConnectTarget()
}
