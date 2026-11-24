package bypass.whitelist.tunnel

import android.content.Context
import android.net.ConnectivityManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import bypass.whitelist.util.ParamCallback
import bypass.whitelist.util.maskUrl
import java.io.File
import java.net.Inet4Address
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Runs the qWDTT client (libqwdtt.so, GPL-3.0, separate process) in raw mode:
 * IP packets go phone -> VK TURN relay -> our server. Unlike the relay modes
 * there is no local SOCKS: the client itself reads and writes the TUN, which
 * [TunnelVpnService] creates from [tun] and hands over with [sendTun].
 */
class QwdttController(
    private val context: Context,
    private val link: QwdttLink,
    private val onLog: ParamCallback<String>,
    private val onStatus: ParamCallback<VpnStatus>,
    private val onCaptcha: ParamCallback<String?>,
    private val onTunReady: () -> Unit,
) {
    data class Tun(val address: String, val dns: List<String>, val mtu: Int)

    private val socketName = "cors_qwdtt_" + UUID.randomUUID()
    private val lock = Any()
    private var process: Process? = null
    @Volatile private var stopped = false
    private var ip = ""
    private var dns = emptyList<String>()
    @Volatile private var lastActive = -1
    private var idleSince = 0L

    @Volatile var tun: Tun? = null
        private set

    /** Streams are up, so traffic is really going through the tunnel. */
    val hasStreams: Boolean get() = tun != null && lastActive != 0

    fun start() {
        val bin = File(context.applicationInfo.nativeLibraryDir, "libqwdtt.so")
        if (!bin.exists()) {
            onLog.invoke("Tunnel: client binary not found")
            onStatus.invoke(VpnStatus.CALL_FAILED)
            return
        }
        active?.stop()
        active = this
        onStatus.invoke(VpnStatus.CONNECTING)
        thread(name = "qwdtt-client") { run(bin) }
    }

    private fun run(bin: File) {
        val args = mutableListOf(
            bin.absolutePath,
            "-peer", link.peer,
            "-vk", link.hashes.joinToString(","),
            "-password", link.password,
            "-device-id", deviceId(),
            "-n", link.workers.toString(),
            "-mode", "rawtun",
            "-tun-fd-sock", "@$socketName",
            "-listen", "127.0.0.1:0",
            "-turn-transport", "udp",
            "-captcha-mode", "auto",
        )
        networkDns().takeIf { it.isNotEmpty() }?.let {
            args += "-dns-fallback"
            args += it.joinToString(",")
        }
        val proc = try {
            synchronized(lock) {
                if (stopped) return
                ProcessBuilder(args).directory(context.filesDir).redirectErrorStream(true).start()
                    .also { process = it }
            }
        } catch (e: Exception) {
            onLog.invoke("Tunnel: start failed: ${e.message}")
            onStatus.invoke(VpnStatus.CALL_FAILED)
            return
        }
        try {
            proc.inputStream.bufferedReader().forEachLine { onLine(it) }
        } catch (e: Exception) {
            if (!stopped) Log.w(TAG, "reader: ${e.message}")
        }
        if (!stopped) {
            onLog.invoke("Tunnel: client exited")
            onStatus.invoke(VpnStatus.CALL_FAILED)
        }
    }

    private fun onLine(line: String) {
        if (stopped) return
        if (line.startsWith("CAPTCHA_SOLVE|")) {
            val parts = line.split('|', limit = 4)
            if (parts.size == 4) onCaptchaRequest(parts[1], parts[2])
            return
        }
        if (!line.contains("[ДЕБАГ]") && !line.contains("[STDIN]") && !line.contains("[СТАТИСТИКА]") &&
            !line.contains("[RAW-DIAG") && !line.contains("[ДИСП]")
        ) {
            onLog.invoke(maskUrl(line.replace(link.password, "***")))
        }
        FIELD.find(line)?.let { m ->
            val value = m.groupValues[2]
            when (m.groupValues[1]) {
                "IP" -> ip = value.substringBefore('/')
                "DNS" -> dns = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                "MTU" -> if (ip.isNotEmpty() && tun == null) {
                    tun = Tun(ip, dns, (value.toIntOrNull() ?: 1300).coerceIn(1280, 1500))
                    onCaptcha.invoke(null)
                    onTunReady()
                }
            }
        }
        ACTIVE.find(line)?.let { onActive(it.groupValues[1].toInt()) }
        if (line.contains("DENIED:") || DENIED.any { line.contains(it) }) {
            onLog.invoke("Tunnel: server refused the key")
            onStatus.invoke(VpnStatus.CALL_FAILED)
        }
    }

    /** Streams come and go with the network; only a long outage on a live network ends the session. */
    private fun onActive(count: Int) {
        if (tun == null) return
        val previous = lastActive
        lastActive = count
        if (count > 0) {
            idleSince = 0L
            if (previous == 0) onStatus.invoke(VpnStatus.TUNNEL_ACTIVE)
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (previous > 0) onStatus.invoke(VpnStatus.TUNNEL_LOST)
        if (idleSince == 0L || !hasNetwork()) {
            idleSince = now
        } else if (now - idleSince > OUTAGE_MS) {
            idleSince = now
            onLog.invoke("Tunnel: no streams for ${OUTAGE_MS / 1000} s, giving up")
            onStatus.invoke(VpnStatus.CALL_FAILED)
        }
    }

    /** The client tries its own solver first ("auto"); the user sees only the manual step. */
    private fun onCaptchaRequest(mode: String, url: String) {
        if (mode == "auto" || !isVkUrl(url)) {
            sendCaptcha("error:skipped")
            return
        }
        onStatus.invoke(VpnStatus.ACTION_REQUIRED_CAPTCHA)
        onCaptcha.invoke(url)
    }

    fun sendCaptcha(result: String) = send("CAPTCHA_RESULT|" + result.replace("\n", ""))

    private fun send(line: String) {
        val p = synchronized(lock) { process } ?: return
        thread(name = "qwdtt-stdin") {
            runCatching {
                p.outputStream.write((line + "\n").toByteArray())
                p.outputStream.flush()
            }
        }
    }

    /** Blocking. True once the client process holds the descriptor. */
    fun sendTun(fd: ParcelFileDescriptor): Boolean {
        repeat(40) {
            if (stopped) return false
            val socket = LocalSocket()
            try {
                socket.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
                socket.setFileDescriptorsForSend(arrayOf(fd.fileDescriptor))
                socket.outputStream.write(1)
                socket.outputStream.flush()
                return true
            } catch (e: Exception) {
                Log.d(TAG, "tun handover retry: ${e.message}")
            } finally {
                runCatching { socket.close() }
            }
            Thread.sleep(250)
        }
        return false
    }

    /** Blocking (up to ~2 s). The TUN stays up until the client process is gone. */
    fun stop() {
        stopped = true
        tun = null
        if (active === this) active = null
        val p = synchronized(lock) { val x = process; process = null; x } ?: return
        // SIGTERM lets the client tell the server it is leaving.
        p.destroy()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                if (!p.waitFor(1500, TimeUnit.MILLISECONDS)) {
                    p.destroyForcibly()
                    p.waitFor(500, TimeUnit.MILLISECONDS)
                }
            }
        } else {
            runCatching { p.waitFor() }
        }
    }

    private fun connectivity() = context.getSystemService(ConnectivityManager::class.java)

    private fun hasNetwork(): Boolean = runCatching {
        val cm = connectivity()
        @Suppress("DEPRECATION")
        cm.allNetworks.any { n ->
            cm.getNetworkCapabilities(n)?.let {
                !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } == true
        }
    }.getOrDefault(true)

    private fun networkDns(): List<String> = runCatching {
        val cm = connectivity()
        cm.getLinkProperties(cm.activeNetwork)?.dnsServers.orEmpty()
            .filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }
    }.getOrDefault(emptyList())

    private fun deviceId(): String {
        val f = File(context.filesDir, "qwdtt_device_id")
        val existing = runCatching { f.readText().trim() }.getOrNull()
        if (!existing.isNullOrEmpty()) return existing
        return UUID.randomUUID().toString().also { f.writeText(it) }
    }

    companion object {
        private const val TAG = "Qwdtt"
        private const val OUTAGE_MS = 120_000L
        private val FIELD = Regex("║\\s*(IP|DNS|MTU) = (\\S+)")
        private val ACTIVE = Regex("\\[СТАТИСТИКА] Активных: (\\d+)")
        private val DENIED = listOf("wrong_password", "device_mismatch", "DENIED")

        /** The running session, if any: [TunnelVpnService] takes its TUN parameters from here. */
        @Volatile var active: QwdttController? = null
            private set

        fun isVkUrl(url: String): Boolean {
            val uri = Uri.parse(url)
            val host = uri.host.orEmpty()
            return uri.scheme == "https" &&
                listOf("vk.com", "vk.ru").any { host == it || host.endsWith(".$it") }
        }
    }
}
