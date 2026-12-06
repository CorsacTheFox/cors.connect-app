package cc.cors.connect.app.debug

import cc.cors.connect.app.MainActivity
import cc.cors.connect.app.tunnel.VpnStatus

/** Release build: no diagnostic server (the real one lives in src/debug). */
@Suppress("UNUSED_PARAMETER")
object DebugControlServer {
    const val PORT = 0
    const val EXTRA_CMD = "debug_cmd"
    @Volatile var captchaUrl: String? = null
    @Volatile var lastError: String? = null
    @Volatile var serviceStatus: VpnStatus? = null
    fun attach(a: MainActivity) {}
    fun detach(a: MainActivity) {}
    fun log(line: String) {}
    fun start() {}
}
