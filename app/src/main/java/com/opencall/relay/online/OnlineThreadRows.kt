package com.opencall.relay.online

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/** A3.1: the online threads shown in the Messages tab beside the mesh threads (plain rows; the thread opens its own screen). */
object OnlineThreadRows {
    fun titleFor(context: Context, peer: String): String =
        if (peer.startsWith("ptt:")) "Group PTT — missed turns" else
        OcpContacts.all(context).firstOrNull { it.ocp == peer }?.label ?: (peer.take(12) + "…")

    fun build(activity: Activity): List<View> {
        if (!com.opencall.relay.LaunchFlags.showOnlineMessageRows() || !OnlineAccount.isSignedIn(activity)) return emptyList()
        val d = activity.resources.displayMetrics.density
        fun row(title: String, sub: String, unread: Int, onClick: () -> Unit) = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding((16 * d).toInt(), (12 * d).toInt(), (16 * d).toInt(), (12 * d).toInt())
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(activity).apply { text = "🌐 $title"; textSize = 16f })
                addView(TextView(activity).apply { text = sub; textSize = 13f; maxLines = 1 })
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            if (unread > 0) addView(TextView(activity).apply { text = unread.toString(); textSize = 13f })
            setOnClickListener { onClick() }
        }
        val out = ArrayList<View>()
        OnlineMessageStore.get(activity).threads().forEach { t ->
            val last = t.last
            val sub = when (last.kind) { OnlineMsg.Kind.TEXT -> last.text ?: ""; OnlineMsg.Kind.VOICE -> "🎤 voice note"; else -> "" }
            out.add(row(titleFor(activity, t.peer), sub, t.unread) {
                activity.startActivity(Intent(activity, OnlineThreadActivity::class.java).putExtra(OnlineThreadActivity.EXTRA_PEER, t.peer))
            })
        }
        out.add(row("New online message", "Pick an OpenCall contact", 0) { activity.startActivity(Intent(activity, OcpContactsActivity::class.java)) })
        return out
    }
}
