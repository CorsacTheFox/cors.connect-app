package cc.cors.connect.app.tunnel

import cc.cors.connect.app.xray.XrayServer

/** What the Main screen's hero button is about to connect (or is connected) to. */
sealed class ConnectTarget {
    data class Xray(val server: XrayServer) : ConnectTarget()
}
