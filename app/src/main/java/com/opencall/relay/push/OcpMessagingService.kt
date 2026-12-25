package com.opencall.relay.push

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.opencall.relay.OpenCallApp
import com.opencall.relay.R
import com.opencall.relay.online.OnlineCallActivity
import com.opencall.relay.online.OnlineSession

/**
 * A2.4: FCM data messages. kind=call -> full-screen incoming-call notification (the call itself arrives over the
 * signal socket the moment we register); kind=msg -> open the session for a short while so the mailbox drains, then
 * notify. The push carries only {kind, id} — never content.
 */
class OcpMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        if (!com.opencall.relay.LaunchFlags.mayRegisterPush()) return
        Thread({ PushRegistration.register(applicationContext, token) }, "PushRegister").start()
    }

    override fun onMessageReceived(message: RemoteMessage) {
        if (!com.opencall.relay.LaunchFlags.mayHandlePush()) return
        val event = PushEvent.parse(message.data) ?: return
        val session = OnlineSession.get(applicationContext)
        session.start()
        when (event) {
            is PushEvent.Call -> {
                session.wakeFor(60_000L)
                notifyCall(applicationContext, event.id)
            }
            is PushEvent.Msg -> {
                session.wakeFor(30_000L)
                OnlineNotifications.messageArrived(applicationContext)
            }
        }
    }

    companion object {
        const val CALL_NOTIF_ID = 2002

        fun notifyCall(context: Context, callId: String) {
            val intent = Intent(context, OnlineCallActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(OnlineCallActivity.EXTRA_INCOMING, true)
                putExtra(OnlineCallActivity.EXTRA_PUSH_CALL_ID, callId)
            }
            val pi = PendingIntent.getActivity(context, 7, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val n = NotificationCompat.Builder(context, OpenCallApp.CHANNEL_CALL)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("Incoming call")
                .setContentText("OpenCall")
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setOngoing(true).setAutoCancel(true)
                .setFullScreenIntent(pi, true).setContentIntent(pi)
                .build()
            context.getSystemService(NotificationManager::class.java).notify(CALL_NOTIF_ID, n)
        }
    }
}
