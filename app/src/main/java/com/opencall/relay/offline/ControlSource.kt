package com.opencall.relay.offline

/** Who may send the frames that steer the group. A valid signature proves the sender, not their role. Pure; unit-tested. */
object ControlSource {
    enum class Kind {
        /** Roster, participants, speaker, camera-denied, tree assignment: only the group owner speaks these. */
        OWNER_ONLY,
        /** Camera state: a member's request to the owner, or the owner's announcement to members. */
        CAMERA,
        /** GO heartbeat: the owner's, or (on an owner) a rival owner who is in our roster. */
        HEARTBEAT
    }

    fun allowed(kind: Kind, srcId: Long, isGroupOwner: Boolean, ownerId: Long?, roster: Set<Long>): Boolean = when (kind) {
        Kind.OWNER_ONLY -> !isGroupOwner && srcId == ownerId
        Kind.CAMERA -> if (isGroupOwner) srcId in roster else srcId == ownerId
        Kind.HEARTBEAT -> if (isGroupOwner) srcId in roster else srcId == ownerId
    }

    /** A tree assignment may name only roster members (or the root) and dial addresses inside the group subnet. */
    fun assignmentValid(
        entries: List<Pair<Long, Long>>, known: Set<Long>, rootSentinel: Long, addressesInSubnet: Boolean
    ): Boolean = addressesInSubnet && entries.all { (node, parent) -> node in known && (parent in known || parent == rootSentinel) }
}
