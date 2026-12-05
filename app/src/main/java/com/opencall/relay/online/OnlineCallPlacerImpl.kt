package com.opencall.relay.online

import android.content.Context
import android.content.Intent
import com.opencall.relay.dialer.route.OnlineCallPlacer

/** A2.5: bridges [com.opencall.relay.dialer.route.OcpCallRoute] to the real stack — opens the in-call screen, which places the call. */
class OnlineCallPlacerImpl(private val context: Context) : OnlineCallPlacer {
    override fun isReady(): Boolean = OnlineAccount.isSignedIn(context)

    override fun place(to: String): String? {
        if (!isReady()) return "Sign in to an online account first"
        context.startActivity(
            Intent(context, OnlineCallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(OnlineCallActivity.EXTRA_PLACE_TO, to)
        )
        return null
    }
}
