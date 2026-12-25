package com.opencall.relay.offline

/** Who may hand this phone a key for a group it is not already in. Pure; unit-tested. */
object GroupKeyIssuer {
    fun allowed(srcId: Long, ownerId: Long?, verified: Boolean): Boolean = verified || srcId == ownerId
}
