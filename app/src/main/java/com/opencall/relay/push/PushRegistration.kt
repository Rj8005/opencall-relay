package com.opencall.relay.push

import android.content.Context
import com.opencall.relay.online.JsonOut
import com.opencall.relay.online.OcpHttp
import com.opencall.relay.online.OnlineAccount

/** A2.4: POST /push/register {token, platform:"android"} (ocp-node, account-key authenticated). */
object PushRegistration {
    private const val PREFS = "opencall"
    private const val PREF_LAST = "push_last_registered_token"

    fun register(context: Context, token: String): Boolean {
        val acct = OnlineAccount.get(context) ?: return false
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val marker = acct.ocp.takeLast(12) + ":" + token.hashCode()
        if (prefs.getString(PREF_LAST, null) == marker) return true
        val r = OcpHttp.nodeAuthed(acct.key, "POST", "/push/register", JsonOut.stringify(linkedMapOf("token" to token, "platform" to "android")))
        if (r.ok) prefs.edit().putString(PREF_LAST, marker).apply()
        return r.ok
    }
}
