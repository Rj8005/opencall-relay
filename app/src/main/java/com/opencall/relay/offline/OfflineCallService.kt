package com.opencall.relay.offline

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.Manifest
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * FIX 3: exists purely to anchor process priority for the duration of an offline
 * Wi-Fi-Direct group session. Camera/mic/codec/sockets stay owned exactly where they
 * already are (OfflineMediaTransport/OfflineCallActivity) — this service
 * doesn't touch any of them. Without it, the whole session lived inside the
 * Activity's process lifetime, which OEM battery managers (vivo Funtouch, Moto, etc.)
 * can and do kill the moment it's backgrounded, with no crash ever logged. Mirrors the
 * pattern already used by RelayForegroundService elsewhere in this app.
 *
 * IDLE-SESSION FIX: this used to only guard CPU wakefulness (PARTIAL_WAKE_LOCK), which
 * does nothing for the WiFi radio itself — on screen-off, WiFi power-save can still
 * suspend the WiFi Direct group's link even with the CPU awake, which is what killed
 * an idle-on-roster (not-in-a-call) session. Now also holds a WifiLock
 * (FULL_LOW_LATENCY / FULL_HIGH_PERF) for the same lifetime as the wake lock. The wake
 * lock itself is also no longer time-bounded — a 30-minute timed acquire was a latent
 * bug: it silently expired mid-session for any idle period longer than that, with
 * nothing re-acquiring it.
 */
class OfflineCallService : Service() {

    companion object {
        private const val TAG = "OfflineCallService"
        private const val CHANNEL_ID = "offline_call_channel"
        private const val NOTIF_ID = 2001
        // BUG (MAKE THE INVITE ACTUALLY TRANSMIT) FIX PART 2.1/2.3: a
        // SEPARATE, HIGH-importance channel from the ongoing-call one above
        // (IMPORTANCE_LOW, silent, ongoing) — an incoming invite needs to
        // actually alert (heads-up + sound), and isn't ongoing.
        private const val INVITE_CHANNEL_ID = "incoming_invite_channel"
        private const val INVITE_NOTIF_ID = 2002
        // A15: Android 15 time-limits dataSync foreground services; onTimeout
        // posts this notification, whose tap re-enters the Activity with
        // EXTRA_RESUME_SERVICE so the (now foreground) app restarts the service.
        private const val TIMEOUT_CHANNEL_ID = "offline_call_timeout_channel"
        private const val TIMEOUT_NOTIF_ID = 2003
        const val EXTRA_RESUME_SERVICE = "resume_offline_service"
        private const val CHAT_CHANNEL_ID = "mesh_chat_channel"
        private const val CHAT_NOTIF_ID = 2004
        const val ACTION_START = "com.opencall.relay.offline.START"
        const val ACTION_STOP = "com.opencall.relay.offline.STOP"

        // PHASE 6 TRACK B: same "process-wide instance pointer" pattern
        // OfflineMediaTransport already uses (see its activeInstance/
        // stopOrphanedInstance) — SosBeaconMode needs to duty-cycle THIS
        // service's own WifiLock (a second, independent lock would do nothing,
        // since this service's lock alone already keeps the radio out of
        // power-save regardless of what anything else holds).
        @Volatile private var activeInstance: OfflineCallService? = null

        /** No-op if the service isn't running (session already ended). */
        fun releaseWifiLockForBeacon() = activeInstance?.releaseWifiLock()

        /** No-op if the service isn't running. */
        fun reacquireWifiLockForBeacon() = activeInstance?.acquireWifiLock()

        /** BUG (MAKE THE INVITE ACTUALLY TRANSMIT) FIX PART 2.1/2.3: posted
         *  unconditionally — a plain NotificationManager.notify() call needs
         *  no running Service and works whether or not this device's own
         *  foreground service happens to be up yet, which is exactly why
         *  item 2.3 asks to confirm the service IS running for the
         *  invite-listening window: this notification alone gets the alert
         *  onto the screen even backgrounded, but only the foreground
         *  service (started from Activity.startDiscovery, not just after a
         *  group forms — see OfflineCallActivity's own doc on why that
         *  changed) keeps the PROCESS itself alive long enough to still be
         *  listening for WIFI_P2P_PEERS_CHANGED_ACTION when the invite
         *  actually arrives. Tapping the notification opens the app, where
         *  the existing Accept/Decline dialog (same pattern as A5's
         *  incoming-roster-invite dialog) takes over. */
        fun notifyIncomingInvite(context: Context, fromName: String, fromMac: String) {
            val appContext = context.applicationContext
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    INVITE_CHANNEL_ID,
                    "Incoming invites",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply { description = "Someone nearby wants to connect over Wi-Fi Direct" }
                (appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                    .createNotificationChannel(channel)
            }
            val openPending = PendingIntent.getActivity(
                appContext, 0, Intent(appContext, OfflineCallActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(appContext, INVITE_CHANNEL_ID)
                .setContentTitle("$fromName wants to connect")
                .setContentText("Tap to accept or decline")
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(com.opencall.relay.LockScreenRedaction.build(appContext, INVITE_CHANNEL_ID, android.R.drawable.ic_menu_call, com.opencall.relay.LockScreenRedaction.INVITE_TITLE))
                .setSmallIcon(android.R.drawable.ic_menu_call)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setAutoCancel(true)
                .setContentIntent(openPending)
                .build()
            androidx.core.app.NotificationManagerCompat.from(appContext).notify(INVITE_NOTIF_ID, notification)
            Log.d("OFFTRACE", "P2P: incoming invite from=$fromMac name=$fromName")
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    /** A20/A28: the service (not the chat panel) owns notification of incoming mesh chat: one notification per thread (updated in
     *  place, so a burst is ONE with a count), grouped under a summary, cleared when the thread is read. Screen state is irrelevant. */
    private val alertedThreads = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
    private val chatListener: (MeshChatRepository.Event) -> Unit = { ev ->
        try {
            val repo = MeshChatRepository.get(this)
            when (ev) {
                is MeshChatRepository.Event.Incoming -> {
                    val plan = ChatNotifyRules.onIncoming(repo, MeshChatRepository.openThread, ev.record, alertedThreads)
                    Log.d(TAG, "CHAT: ui panel=${if (plan.panelOpen) "open" else "closed"} unread=${plan.unread} notified=${plan.post != null}")
                    android.util.Log.d("OFFTRACE", "CHAT: ui panel=${if (plan.panelOpen) "open" else "closed"} unread=${plan.unread} notified=${plan.post != null}")
                    plan.post?.let { postChatNotification(it, plan.summaryCount) }
                }
                is MeshChatRepository.Event.ThreadRead -> {
                    val plan = ChatNotifyRules.onThreadRead(repo, ev.thread)
                    alertedThreads.remove(ev.thread)
                    val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                    plan.cancelIds.forEach { nm.cancel(it) }
                }
                else -> Unit
            }
        } catch (t: Throwable) { Log.w(TAG, "chat notification failed", t) }
    }

    private fun postChatNotification(p: ChatNotifyRules.Post, total: Int) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(NotificationChannel(CHAT_CHANNEL_ID, "Mesh chat", NotificationManager.IMPORTANCE_HIGH))
        }
        val open = PendingIntent.getActivity(
            this, p.id, Intent(this, OfflineCallActivity::class.java).putExtra(OfflineCallActivity.EXTRA_OPEN_CHAT_THREAD, p.thread)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val style = NotificationCompat.InboxStyle().also { st -> p.lines.forEach { st.addLine(it) }; st.setSummaryText("${p.count} unread") }
        val alerted = !p.alert
        alertedThreads.add(p.thread)
        val notif = NotificationCompat.Builder(this, CHAT_CHANNEL_ID)
            .setContentTitle(p.title)
            .setContentText(if (p.count > 1) "${p.count} new messages" else p.lines.lastOrNull() ?: "")
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setStyle(style).setNumber(p.count)
            .setGroup(ChatNotifyRules.GROUP_KEY).setAutoCancel(true)
            .setOnlyAlertOnce(alerted)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(com.opencall.relay.LockScreenRedaction.build(this, CHAT_CHANNEL_ID, android.R.drawable.ic_dialog_email, com.opencall.relay.LockScreenRedaction.CHAT_TITLE))
            .setContentIntent(open).build()
        nm.notify(p.id, notif)
        nm.notify(ChatNotifyRules.SUMMARY_ID, NotificationCompat.Builder(this, CHAT_CHANNEL_ID)
            .setContentTitle("Mesh chat").setContentText("$total unread")
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(com.opencall.relay.LockScreenRedaction.build(this, CHAT_CHANNEL_ID, android.R.drawable.ic_dialog_email, com.opencall.relay.LockScreenRedaction.CHAT_TITLE))
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setGroup(ChatNotifyRules.GROUP_KEY).setGroupSummary(true).setAutoCancel(true)
            .setContentIntent(open).build())
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        createNotificationChannel()
        MeshChatRepository.get(this).addListener(chatListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                releaseWakeLock()
                releaseWifiLock()
                stopForeground(true)
                stopSelf()
            }
            else -> {
                enterForeground()
                acquireWakeLock()
                acquireWifiLock()
            }
        }
        return START_NOT_STICKY
    }

    /**
     * The three-argument startForeground form (API 29+) names the foreground service types this
     * start claims. The two-argument form claims EVERY type declared in the manifest, which on
     * targetSdk 34+ requires the matching runtime permission for each one (camera, microphone,
     * location) even when the session never uses it. CONNECTED_DEVICE and DATA_SYNC are always
     * claimed; the rest only while their permission is currently granted. ACTION_START is
     * re-delivered on every startOfflineCallService() call, so a permission granted mid-session is
     * picked up by the next start (startForeground may be called again to change the types).
     */
    private fun enterForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val types = foregroundServiceTypes()
            Log.d("OFFTRACE", "FGS: startForeground types=0x${Integer.toHexString(types)}")
            startForeground(NOTIF_ID, notification, types)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun foregroundServiceTypes(): Int {
        fun granted(permission: String) =
            ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        if (granted(Manifest.permission.CAMERA)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (granted(Manifest.permission.RECORD_AUDIO)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (granted(Manifest.permission.ACCESS_FINE_LOCATION) || granted(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        }
        return types
    }

    /** FIX 2: untimed — released explicitly in the stop path (ACTION_STOP) and in
     *  onDestroy as a safety net, never by its own timeout. A timed acquire here was a
     *  latent bug: it silently expired mid-session (30 min) with nothing re-acquiring
     *  it, long before any explicit stop. */
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OpenCall:OfflineCall")
            .apply { acquire() }
        Log.d(TAG, "wake lock acquired")
    }

    private fun releaseWakeLock() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
    }

    /** FIX 1 (primary cause): PARTIAL_WAKE_LOCK alone does nothing for the WiFi radio —
     *  on screen-off, WiFi power-save can still suspend a WiFi Direct group's link
     *  (worse for the GO, serving multiple STAs) even with the CPU held awake. Held for
     *  the same lifetime as the wake lock (whole group session, not just an active
     *  call — see class doc). FULL_LOW_LATENCY (API 29+) keeps the radio in active
     *  mode with the lowest latency; FULL_HIGH_PERF is the pre-Q equivalent. */
    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val (mode, modeLabel) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY to "FULL_LOW_LATENCY"
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF to "FULL_HIGH_PERF"
        }
        wifiLock = wifiManager.createWifiLock(mode, "OpenCall:Mesh").apply { acquire() }
        Log.d("OFFTRACE", "LOCK: wifi lock acquired mode=$modeLabel")
    }

    private fun releaseWifiLock() {
        try {
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
                Log.d("OFFTRACE", "LOCK: wifi lock released")
            }
        } catch (_: Exception) {}
        wifiLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Offline Call",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Offline Wi-Fi Direct call status"
                setShowBadge(false)
                setSound(null, null)
            }
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openPending = PendingIntent.getActivity(
            this, 0, Intent(this, OfflineCallActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Offline call in progress")
            .setContentText("Wi-Fi Direct call active")
            .setSmallIcon(android.R.drawable.ic_menu_call)
            .setOngoing(true)
            .setContentIntent(openPending)
            .build()
    }

    /** A15: Android 15 (API 35) calls this when the dataSync FGS time budget is
     *  used up; the service must stop within seconds or the system throws
     *  RemoteServiceException. Never throws; each step is isolated. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "foreground service timeout (type=$fgsType) — stopping")
        try { releaseWakeLock() } catch (_: Throwable) {}
        try { releaseWifiLock() } catch (_: Throwable) {}
        try { postResumeNotification() } catch (t: Throwable) { Log.w(TAG, "resume notification failed", t) }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
            else @Suppress("DEPRECATION") stopForeground(true)
        } catch (_: Throwable) {}
        try { stopSelf() } catch (_: Throwable) {}
    }

    private fun postResumeNotification() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(TIMEOUT_CHANNEL_ID, "Offline mesh paused", NotificationManager.IMPORTANCE_HIGH)
                    .apply { description = "Shown when Android pauses the offline mesh background service" }
            )
        }
        val open = PendingIntent.getActivity(
            this, 1,
            Intent(this, OfflineCallActivity::class.java)
                .putExtra(EXTRA_RESUME_SERVICE, true)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        nm.notify(
            TIMEOUT_NOTIF_ID,
            NotificationCompat.Builder(this, TIMEOUT_CHANNEL_ID)
                .setContentTitle("Offline mesh paused")
                .setContentText("Android stopped the background service. Tap to resume.")
                .setSmallIcon(android.R.drawable.ic_menu_call)
                .setAutoCancel(true)
                .setContentIntent(open)
                .build()
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        MeshChatRepository.get(this).removeListener(chatListener)
        if (activeInstance === this) activeInstance = null
        releaseWakeLock()
        releaseWifiLock()
        Log.d(TAG, "service destroyed")
    }
}
