package com.opencall.relay

import android.app.Activity
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Bundle
import com.opencall.relay.online.OnlineSession

class OpenCallApp : Application() {
    companion object {
        const val CHANNEL_RELAY  = "opencall_relay"
        const val CHANNEL_CALL   = "opencall_call"
        const val NOTIF_RELAY_ID = 1001
        const val NOTIF_CALL_ID  = 1002
    }
    override fun onCreate() {
        super.onCreate()
        // A1.5: delete any stored personal phone number left by an earlier build.
        com.opencall.relay.dialer.identity.DialerIdentity.wipeLegacyPersonalNumbers(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_RELAY, "Call Bridge", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        nm.createNotificationChannel(NotificationChannel(CHANNEL_CALL, "Incoming Calls", NotificationManager.IMPORTANCE_HIGH).apply { setShowBadge(true) })

        // A2.3: the online session lives while the app is in the foreground (or a call is active) and the network is
        // VALIDATED; count started activities to know "foreground".
        com.opencall.relay.push.OcpFirebase.init(this)
        if (com.opencall.relay.online.OnlineAccount.isSignedIn(this)) com.opencall.relay.push.OcpFirebase.registerToken(this)
        val session = OnlineSession.get(this)
        com.opencall.relay.online.OnlineMessaging.get(this)   // A3.1: starts listening for online messages
        session.start()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var started = 0
            override fun onActivityStarted(a: Activity) { if (started++ == 0) { session.setForeground(true); com.opencall.relay.online.OnlineSessionState.foreground = true } }
            override fun onActivityStopped(a: Activity) { if (--started <= 0) { started = 0; session.setForeground(false); com.opencall.relay.online.OnlineSessionState.foreground = false } }
            override fun onActivityCreated(a: Activity, s: Bundle?) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, s: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
    }
}
