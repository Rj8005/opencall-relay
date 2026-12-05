package com.opencall.relay.international

/**
 * A2.5: how the dialer asks the Tab-1 WebView to dial a PHONE NUMBER (the opencall.space page does it with JsSIP).
 * MainActivity installs [handler]; with none installed (activity gone) the request fails and the dialer says so.
 */
object PhoneDialRequests {
    @Volatile var handler: ((String) -> Boolean)? = null
    fun request(number: String): Boolean = handler?.invoke(number) ?: false
}
