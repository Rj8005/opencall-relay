package com.opencall.relay.offline

/** When an incoming encrypted invite may be followed without asking. Pure; unit-tested. */
object InvitePolicy {
    fun replacesKey(current: MeshCrypto.GroupKeys?, groupId: String, key: ByteArray): Boolean =
        current != null && (current.groupId != groupId || !current.currentKey().contentEquals(key))

    /** Auto-accept only a QR-verified host, and never when a group key we already hold would be replaced. */
    fun needsConfirmation(hostVerifiedByQr: Boolean, replacesExistingKey: Boolean): Boolean =
        !hostVerifiedByQr || replacesExistingKey

    fun inviterLabel(advertisedName: String?, hostNodeId: Long): String {
        val id = "%016x".format(hostNodeId).takeLast(6)
        val name = advertisedName?.filterNot { it.isISOControl() }?.trim()?.take(32).orEmpty()
        return if (name.isEmpty()) "Phone $id" else "$name ($id)"
    }
}
