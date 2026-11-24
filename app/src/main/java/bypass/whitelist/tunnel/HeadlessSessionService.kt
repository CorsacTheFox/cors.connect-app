package bypass.whitelist.tunnel

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.widget.Toast
import bypass.whitelist.MainActivity
import cc.cors.connect.api.CorsClient
import cc.cors.connect.cors.CorsInstanceController
import bypass.whitelist.R
import bypass.whitelist.ui.JoinFragmentHost
import bypass.whitelist.util.LogWriter
import bypass.whitelist.util.Prefs
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class HeadlessSessionService : Service() {

    private val logWriter by lazy { LogWriter(cacheDir) }
    private var controller: HeadlessJoinController? = null
    @Volatile private var sessionRunning: Boolean = false
    @Volatile private var stopInProgress: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                if (!hasLiveSessionInternal()) {
                    safeStopSelf()
                    return START_NOT_STICKY
                }
                stopSession(stopDependentServices = true)
                return START_NOT_STICKY
            }
            ACTION_DEPENDENT_STOPPED -> {
                if (!hasLiveSessionInternal()) {
                    safeStopSelf()
                    return START_NOT_STICKY
                }
                stopSession(stopDependentServices = false)
                return START_NOT_STICKY
            }
            ACTION_START_CORS -> {
                startForegroundNotification(getString(R.string.notification_session_connecting))
                startCorsSession()
                // A restarted service would have neither key nor instance.
                return START_NOT_STICKY
            }
            else -> {
                startForegroundNotification(getString(R.string.notification_session_connecting))
                startSession()
                return START_STICKY
            }
        }
    }



    // ---- whitelist session started from the quick-settings tile ----------

    private var cors: CorsInstanceController? = null
    private var qwdtt: QwdttController? = null

    private fun startCorsSession() {
        if (stopInProgress || sessionRunning) return
        sessionRunning = true
        logWriter.reset()
        cors = CorsInstanceController(applicationContext, CorsClient(), object : CorsInstanceController.Host {
            override fun onCorsStatus(text: String) = corsLog(text)
            override fun onCorsLog(line: String) = corsLog(line)
            override fun onCorsOutputReady(config: CallConfig) {
                if (!sessionRunning) return
                val link = QwdttLink.parse(config.url)
                // Other methods need the app's own screens.
                if (link == null) handOverToApp() else startQwdtt(link)
            }
            override fun onCorsNeedsTelegram() = Unit
            override fun onCorsClaimed(username: String) = Unit
            override fun onCorsFailed(message: String) {
                corsLog(message)
                stopSession(stopDependentServices = true)
            }
        }).also { it.start() }
        TunnelServiceState.requestTileRefresh(this)
    }

    private fun corsLog(text: String) {
        logWriter.append(text)
        TunnelServiceState.logCallback?.invoke(text)
    }

    private fun startQwdtt(link: QwdttLink) {
        val main = Handler(Looper.getMainLooper())
        qwdtt = QwdttController(
            applicationContext,
            link,
            onLog = { corsLog(it) },
            onStatus = { status ->
                main.post {
                    if (!sessionRunning) return@post
                    updateNotification(getString(status.labelRes))
                    TunnelVpnService.instance?.updateStatus(status)
                        ?: TunnelServiceState.vpnStatusCallback?.invoke(status)
                    if (status == VpnStatus.CALL_FAILED) stopSession(stopDependentServices = true)
                }
            },
            onCaptcha = { url -> if (url != null) main.post { if (sessionRunning) handOverToApp() } },
            onTunReady = {
                main.post {
                    if (!sessionRunning) return@post
                    if (VpnService.prepare(this) != null) {
                        handOverToApp()
                    } else {
                        startService(Intent(this, TunnelVpnService::class.java))
                    }
                }
            },
        ).also { it.start() }
    }

    /** Something needs the user: stop here and offer to continue in the app. */
    private fun handOverToApp() {
        val open = PendingIntent.getActivity(
            this, 5,
            Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_AUTO_START)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        getSystemService(NotificationManager::class.java).notify(
            HANDOVER_NOTIFICATION_ID,
            builder.setContentTitle(getString(R.string.app_name))
                .setContentText(getString(R.string.tile_continue_in_app))
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setContentIntent(open).setAutoCancel(true).build(),
        )
        showToast(R.string.tile_continue_in_app)
        stopSession(stopDependentServices = true)
    }

    private fun startSession() {
        if (stopInProgress || sessionRunning) return
        val config = Prefs.activeDestination
        if (config == null) {
            showToast(R.string.error_no_destination)
            safeStopSelf()
            return
        }

        val platform = config.platform

        // qWDTT needs a fresh key from the panel and maybe a captcha: app only.
        if (platform == CallPlatform.QWDTT || (platform == CallPlatform.VK && !Prefs.headless)) {
            showToast(R.string.tile_requires_headless_destination)
            safeStopSelf()
            return
        }

        val headlessMode =
            Prefs.headless ||
            platform == CallPlatform.WBSTREAM ||
            platform == CallPlatform.DION ||
            platform == CallPlatform.BITRIX ||
            platform == CallPlatform.BLINK ||
            platform == CallPlatform.TELEMOST
        if (!headlessMode) {
            showToast(R.string.tile_requires_headless_destination)
            safeStopSelf()
            return
        }

        logWriter.reset()
        logWriter.append("Loading: ${config.url.trim()}")
        controller?.close()
        sessionRunning = true
        controller = HeadlessJoinController(
            applicationInfo.nativeLibraryDir,
            filesDir,
            object : JoinFragmentHost {
                override fun appendLog(message: String) {
                    logWriter.append(message)
                    Log.d(TAG, message)
                    TunnelServiceState.logCallback?.invoke(message)
                }

                override fun onJoinStatus(status: VpnStatus) {
                    updateNotification(getString(status.labelRes))
                    TunnelServiceState.vpnStatusCallback?.invoke(status)
                    if (status == VpnStatus.CALL_FAILED) {
                        stopSession(stopDependentServices = true)
                    }
                }

                override fun onJoinStatusText(text: String) {
                    updateNotification(text)
                }

                override fun onLoginLink(link: String) {
                    logWriter.append(getString(R.string.tile_blink_login_required))
                    updateNotification(getString(R.string.tile_blink_login_required))
                    showToast(R.string.tile_blink_login_required)
                    stopSession(stopDependentServices = true)
                }

                override fun requestVpn() {
                    if (Prefs.proxyOnly) {
                        logWriter.append("Proxy only mode, skipping VPN")
                        startService(Intent(this@HeadlessSessionService, ProxyService::class.java))
                        updateNotification(getString(R.string.notification_proxy_title))
                        TunnelServiceState.vpnStatusCallback?.invoke(VpnStatus.TUNNEL_ACTIVE)
                        TunnelServiceState.requestTileRefresh(this@HeadlessSessionService)
                        return
                    }

                    if (TunnelServiceState.hasForeignVpn(this@HeadlessSessionService)) {
                        logWriter.append("Another VPN is active. Turn it off first.")
                        updateNotification(getString(R.string.vpn_foreign_active))
                        TunnelServiceState.vpnStatusCallback?.invoke(VpnStatus.VPN_CONFLICT)
                        showToast(R.string.vpn_foreign_active)
                        stopSession(stopDependentServices = true)
                        return
                    }

                    if (VpnService.prepare(this@HeadlessSessionService) != null) {
                        logWriter.append("VPN permission required")
                        updateNotification(getString(R.string.tile_vpn_permission_required))
                        showToast(R.string.tile_vpn_permission_required)
                        stopSession(stopDependentServices = true)
                        return
                    }

                    logWriter.append("VPN start requested")
                    startService(Intent(this@HeadlessSessionService, TunnelVpnService::class.java))
                    updateNotification(getString(R.string.vpn_starting))
                    TunnelServiceState.vpnStatusCallback?.invoke(VpnStatus.STARTING)
                    TunnelServiceState.requestTileRefresh(this@HeadlessSessionService)
                }

                override fun setJoinUiVisible(visible: Boolean) = Unit

                override fun onJoinCancel() {
                    stopSession(stopDependentServices = true)
                }
            },
            platform,
            config.url.trim(),
        )
        controller?.start()
        TunnelServiceState.requestTileRefresh(this)
    }

    private fun startForegroundNotification(text: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Headless Session",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            3,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = Intent(this, HeadlessSessionService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            4,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE,
        )
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        return builder
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOngoing(true)
            .setContentIntent(openPending)
            .addAction(Notification.Action.Builder(null, getString(R.string.notification_disconnect), stopPending).build())
            .build()
    }

    private fun stopSession(stopDependentServices: Boolean) {
        if (stopInProgress) return
        val activeController = controller
        if (activeController == null && !sessionRunning) {
            safeStopSelf()
            return
        }
        stopInProgress = true
        sessionRunning = false
        controller = null
        cors?.stop()
        cors = null
        val activeQwdtt = qwdtt
        qwdtt = null
        if (stopDependentServices) {
            TunnelVpnService.requestStop(this)
            ProxyService.requestStop(this)
        }
        thread(name = "headless-session-shutdown") {
            val closeDone = CountDownLatch(1)
            thread(name = "headless-controller-close") {
                try {
                    activeQwdtt?.stop()
                    activeController?.close()
                } finally {
                    closeDone.countDown()
                }
            }
            closeDone.await(2200, TimeUnit.MILLISECONDS)
            Handler(Looper.getMainLooper()).post {
                try {
                    TunnelServiceState.vpnStatusCallback?.invoke(VpnStatus.CALL_DISCONNECTED)
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                    TunnelServiceState.requestTileRefresh(this)
                    stopSelf()
                } catch (t: Throwable) {
                    stopInProgress = false
                    Log.e(TAG, "Crash during HeadlessSession stop: ${t.message}", t)
                    safeStopSelf()
                }
            }
        }
    }

    private fun hasLiveSessionInternal(): Boolean = sessionRunning || stopInProgress || controller != null

    private fun safeStopSelf() {
        sessionRunning = false
        stopInProgress = false
        controller = null
        runCatching {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        TunnelServiceState.requestTileRefresh(this)
        stopSelf()
    }

    private fun showToast(messageRes: Int) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(applicationContext, messageRes, Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        const val ACTION_STOP = "bypass.whitelist.STOP_HEADLESS_SESSION"
        const val ACTION_DEPENDENT_STOPPED = "bypass.whitelist.HEADLESS_DEPENDENT_STOPPED"

        private const val CHANNEL_ID = "headless_session_channel"
        const val ACTION_START_CORS = "bypass.whitelist.START_CORS_SESSION"
        private const val HANDOVER_NOTIFICATION_ID = 6
        private const val NOTIFICATION_ID = 3
        private const val TAG = "HeadlessSession"

        @Volatile
        var instance: HeadlessSessionService? = null

        fun hasLiveSession(): Boolean = instance?.hasLiveSessionInternal() == true

        fun requestStop(context: Context) {
            val intent = Intent(context, HeadlessSessionService::class.java)
            try {
                if (hasLiveSession()) {
                    context.startService(intent.apply { action = ACTION_STOP })
                } else {
                    context.stopService(intent)
                    TunnelServiceState.requestTileRefresh(context)
                }
            } catch (_: Exception) {
            }
        }

        fun requestDependentStop(context: Context) {
            val intent = Intent(context, HeadlessSessionService::class.java)
            try {
                if (hasLiveSession()) {
                    context.startService(intent.apply { action = ACTION_DEPENDENT_STOPPED })
                } else {
                    context.stopService(intent)
                    TunnelServiceState.requestTileRefresh(context)
                }
            } catch (_: Exception) {
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        instance = null
        cors?.stop()
        cors = null
        qwdtt?.let { q -> thread(name = "qwdtt-stop") { q.stop() } }
        qwdtt = null
        sessionRunning = false
        stopInProgress = false
        controller = null
        logWriter.close()
        TunnelServiceState.requestTileRefresh(this)
        super.onDestroy()
    }
}
