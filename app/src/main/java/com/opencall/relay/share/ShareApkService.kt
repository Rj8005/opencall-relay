package com.opencall.relay.share

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.opencall.relay.offline.OfflineCallService
import com.opencall.relay.offline.SosBeaconMode

/**
 * Share OpenCall: foreground service that owns the hotspot and the HTTP
 * server. State is published through [ShareSession]; closing the UI does not
 * stop it — the notification's Stop action, an idle/hard-cap timeout, or the
 * system turning the hotspot off does.
 *
 * Pre-flight refusals (each reported as a [ShareState.Error] with a reason):
 * API below 30, the mesh service running, an SOS active on this device, a
 * split install, or an unreadable APK.
 */
class ShareApkService : Service() {

    companion object {
        const val ACTION_START = "com.opencall.relay.share.START"
        const val ACTION_STOP = "com.opencall.relay.share.STOP"
        private const val CHANNEL_ID = "share_apk_channel"
        private const val NOTIF_ID = 2101
        private const val IDLE_TIMEOUT_MS = 10 * 60_000L
        private const val HARD_CAP_MS = 30 * 60_000L
        private const val WATCHDOG_INTERVAL_MS = 15_000L
        private const val NOTIF_MIN_INTERVAL_MS = 1_000L
        private const val ACTIVITY_CLASS = "com.opencall.relay.share.ShareActivity"

        @Volatile var isRunning = false
            private set

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context, Intent(context, ShareApkService::class.java).setAction(ACTION_START)
            )
        }

        fun stop(context: Context) {
            try {
                context.startService(Intent(context, ShareApkService::class.java).setAction(ACTION_STOP))
            } catch (e: Exception) {
                Log.w("OFFTRACE", "SHARE: stop request failed ${e.javaClass.simpleName}")
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var hotspot: ShareHotspotController? = null
    private var server: ApkHttpServer? = null
    private var apk: ShareApkResult.Ready? = null
    @Volatile private var ready: ShareState.Ready? = null
    private var watchdog: Runnable? = null
    private var begun = false
    private var stopping = false
    private var startedAtMs = 0L
    private var readyAtMs = 0L
    private var postedNotificationText = ""
    private var pendingNotificationText: String? = null
    private var lastNotificationAtMs = 0L

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Log.d("OFFTRACE", "SHARE: stop requested")
            stopSharing("Stopped.")
            return START_NOT_STICKY
        }
        if (!enterForeground("Getting ready…")) {
            fail("Android wouldn't let sharing start in the background. Open Share the app and try again.")
            return START_NOT_STICKY
        }
        if (!begun) {
            begun = true
            beginSharing()
        }
        return START_NOT_STICKY
    }

    private fun enterForeground(text: String): Boolean {
        return try {
            val n = buildNotification(text)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIF_ID, n)
            }
            true
        } catch (e: Exception) {
            Log.w("OFFTRACE", "SHARE: startForeground failed ${e.javaClass.simpleName}:${e.message}")
            false
        }
    }

    // ── flow ────────────────────────────────────────────────────────────────

    private fun beginSharing() {
        startedAtMs = SystemClock.elapsedRealtime()
        val refusal = preflightRefusal()
        if (refusal != null) {
            Log.d("OFFTRACE", "SHARE: refused reason=$refusal")
            fail(refusal)
            return
        }
        ShareSession.set(ShareState.Preparing)
        Thread({
            val result = ShareApkPreparer.prepareBlocking(applicationContext)
            main.post { onPrepared(result) }
        }, "ShareApkPrepare").start()
    }

    private fun preflightRefusal(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return "Sharing over Wi-Fi needs Android 11 or newer."
        }
        if (isMeshServiceRunning()) {
            return "End your mesh session before sharing the app."
        }
        if (SosBeaconMode.get(applicationContext).active) {
            return "An SOS is active on this phone. Clear it before sharing the app."
        }
        return null
    }

    /** OfflineCallService.activeInstance is private; getRunningServices still reports this app's own services. */
    @Suppress("DEPRECATION")
    private fun isMeshServiceRunning(): Boolean {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        return try {
            val name = OfflineCallService::class.java.name
            am.getRunningServices(Int.MAX_VALUE).any { it.service.className == name }
        } catch (e: Exception) {
            Log.w("OFFTRACE", "SHARE: running-services check failed ${e.javaClass.simpleName}")
            false
        }
    }

    private fun onPrepared(result: ShareApkResult) {
        if (stopping) return
        when (result) {
            is ShareApkResult.Ready -> {
                apk = result
                ShareSession.set(ShareState.StartingHotspot)
                val controller = ShareHotspotController(this, hotspotCallbacks)
                hotspot = controller
                controller.start()
            }
            ShareApkResult.Split ->
                fail("This install of OpenCall comes in several parts, so it can't be sent directly. Use \"Send another way\".")
            is ShareApkResult.Failed -> fail(result.reason)
        }
    }

    private val hotspotCallbacks = object : ShareHotspotController.Callbacks {
        override fun onHotspotReady(info: HotspotInfo) {
            if (stopping) return
            val file = apk ?: return
            val srv = ApkHttpServer(info.address, file) { clients, completed -> onClients(clients, completed) }
            try {
                srv.start()
            } catch (e: Exception) {
                Log.w("OFFTRACE", "SHARE: server start failed ${e.javaClass.simpleName}:${e.message}")
                fail("Couldn't start the sharing server.")
                return
            }
            server = srv
            val url = "http://${info.address.hostAddress}:${srv.port}/"
            val r = ShareState.Ready(
                ssid = info.ssid,
                passphrase = info.passphrase,
                securityType = info.securityType,
                url = url,
                sha256 = file.sha256Hex,
                versionName = file.versionName,
                sizeBytes = file.sizeBytes
            )
            ready = r
            readyAtMs = SystemClock.elapsedRealtime()
            acquireWakeLock()
            ShareSession.set(r)
            postNotification(readyNotificationText(0))
            startWatchdog()
            Log.d("OFFTRACE", "SHARE: ready port=${srv.port} sha=${file.sha256Hex.take(12)}")
        }

        override fun onHotspotFailed(reason: String) {
            fail(reason)
        }

        override fun onHotspotStopped() {
            stopSharing("The Wi-Fi hotspot was turned off.")
        }
    }

    /** Called from the HTTP worker threads. */
    private fun onClients(clients: List<ClientProgress>, completed: Int) {
        val r = ready ?: return
        if (stopping) return
        ShareSession.set(if (clients.isEmpty()) r else ShareState.Active(r, clients, completed))
        main.post { requestNotificationText(readyNotificationText(completed)) }
    }

    private fun readyNotificationText(completed: Int): String =
        if (completed <= 0) "Hotspot is on. Tap to show the codes."
        else "Sent to $completed ${if (completed == 1) "phone" else "phones"}. Tap to show the codes."

    /** Main thread. Notification text changes are posted at most once per [NOTIF_MIN_INTERVAL_MS]; a change
     *  inside the window is held and posted when the window ends, so the last text always lands. */
    private fun requestNotificationText(text: String) {
        if (stopping) return
        if (text == postedNotificationText) {
            pendingNotificationText = null
            main.removeCallbacks(notificationRunnable)
            return
        }
        val wait = NOTIF_MIN_INTERVAL_MS - (SystemClock.elapsedRealtime() - lastNotificationAtMs)
        if (wait <= 0L) {
            postNotification(text)
        } else {
            pendingNotificationText = text
            main.removeCallbacks(notificationRunnable)
            main.postDelayed(notificationRunnable, wait)
        }
    }

    private val notificationRunnable = Runnable {
        val text = pendingNotificationText
        pendingNotificationText = null
        if (text != null) postNotification(text)
    }

    private fun postNotification(text: String) {
        if (stopping) return
        postedNotificationText = text
        lastNotificationAtMs = SystemClock.elapsedRealtime()
        updateNotification(text)
    }

    // ── timers ──────────────────────────────────────────────────────────────

    private fun startWatchdog() {
        val r = object : Runnable {
            override fun run() {
                if (stopping) return
                val now = SystemClock.elapsedRealtime()
                if (now - startedAtMs >= HARD_CAP_MS) {
                    stopSharing("Stopped after 30 minutes.")
                    return
                }
                val srv = server
                val lastActive = maxOf(readyAtMs, srv?.lastActivityAtMs ?: readyAtMs)
                if ((srv?.activeDownloads ?: 0) == 0 && now - lastActive >= IDLE_TIMEOUT_MS) {
                    stopSharing("Stopped: no one connected for 10 minutes.")
                    return
                }
                main.postDelayed(this, WATCHDOG_INTERVAL_MS)
            }
        }
        watchdog = r
        main.postDelayed(r, WATCHDOG_INTERVAL_MS)
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        // Timed as a safety net only (hard cap + 1 min); teardown() releases it explicitly.
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OpenCall:Share")
            .apply { acquire(HARD_CAP_MS + 60_000L) }
        Log.d("OFFTRACE", "SHARE: wake lock acquired")
    }

    // ── teardown ────────────────────────────────────────────────────────────

    private fun teardown() {
        main.removeCallbacks(notificationRunnable)
        pendingNotificationText = null
        watchdog?.let { main.removeCallbacks(it) }
        watchdog = null
        try { server?.stop() } catch (_: Exception) {}
        server = null
        try { hotspot?.stop() } catch (_: Exception) {}
        hotspot = null
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
        ready = null
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun stopSharing(reason: String) {
        if (stopping) return
        stopping = true
        Log.d("OFFTRACE", "SHARE: stopping reason=$reason")
        teardown()
        ShareSession.set(ShareState.Stopped(reason))
        stopSelf()
    }

    private fun fail(reason: String) {
        if (stopping) return
        stopping = true
        Log.d("OFFTRACE", "SHARE: failed reason=$reason")
        teardown()
        ShareSession.set(ShareState.Error(reason))
        stopSelf()
    }

    override fun onDestroy() {
        if (!stopping) {
            stopping = true
            teardown()
            if (!ShareSession.state.isTerminal) ShareSession.set(ShareState.Stopped("Sharing ended."))
        }
        isRunning = false
        Log.d("OFFTRACE", "SHARE: service destroyed")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ── notification ────────────────────────────────────────────────────────

    private fun createNotificationChannel() {
        val channel = NotificationChannel(CHANNEL_ID, "Share OpenCall", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Shown while OpenCall is being shared over a Wi-Fi hotspot"
            setShowBadge(false)
            setSound(null, null)
        }
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent().setClassName(packageName, ACTIVITY_CLASS),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ShareApkService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Sharing OpenCall")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .build()
    }

    private fun updateNotification(text: String) {
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_ID, buildNotification(text))
    }
}
