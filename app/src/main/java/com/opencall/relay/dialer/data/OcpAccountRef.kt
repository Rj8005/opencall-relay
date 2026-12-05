package com.opencall.relay.dialer.data

/** Kept for the contacts screen's "has an OpenCall route" badge. A2.6: nothing populates it any more — phone numbers
 *  are never matched to OpenCall accounts. */
data class OcpAccountRef(val e164Number: String, val ocpNodeIdHex: String?)
