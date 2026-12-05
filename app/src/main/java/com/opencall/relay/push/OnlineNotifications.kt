package com.opencall.relay.push

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.opencall.relay.R

/** A2.4/A3.2: notifications for online messages. The text never includes message content. */
object OnlineNotifications {
    const val CHANNEL_MSG = "opencall_online_messages"
    private const val MSG_ID = 2003

    fun messageArrived(context: Context, count: Int = 0) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_MSG, "Messages", NotificationManager.IMPORTANCE_DEFAULT))
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        val pi = launch?.let { PendingIntent.getActivity(context, 8, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE) }
        val n = NotificationCompat.Builder(context, CHANNEL_MSG)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("New message")
            .setContentText(if (count > 1) "$count new messages" else "Open OpenCall to read it")
            .setAutoCancel(true).setContentIntent(pi).build()
        nm.notify(MSG_ID, n)
    }
}
