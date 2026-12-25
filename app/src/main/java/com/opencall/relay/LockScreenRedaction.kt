package com.opencall.relay

import android.app.Notification
import android.content.Context
import androidx.core.app.NotificationCompat

/** What a locked screen shows in place of a notification with a caller or message in it: no names, numbers or text. */
object LockScreenRedaction {
    const val CALL_TITLE = "Incoming call"
    const val CHAT_TITLE = "New message"
    const val INVITE_TITLE = "Connection invite"

    fun builder(context: Context, channelId: String, icon: Int, title: String): NotificationCompat.Builder =
        NotificationCompat.Builder(context, channelId).setSmallIcon(icon).setContentTitle(title).setContentText("Unlock to view")

    fun build(context: Context, channelId: String, icon: Int, title: String): Notification =
        builder(context, channelId, icon, title).build()
}
