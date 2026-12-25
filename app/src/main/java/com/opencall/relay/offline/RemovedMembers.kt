package com.opencall.relay.offline

import android.content.Context
import java.io.File

/**
 * Node ids removed from this phone's group. A removed id is never sent the group key again and its link is closed at
 * HELLO. Persisted as one 16-digit hex id per line. Note: nothing in the app removes a member yet, so [add] has no
 * production caller and a plain disconnect never adds to this list.
 */
class RemovedMembers(private val file: File) {
    private val ids: MutableSet<Long> = load()

    @Synchronized fun contains(nodeId: Long): Boolean = nodeId in ids
    @Synchronized fun add(nodeId: Long) { if (ids.add(nodeId)) save() }
    @Synchronized fun remove(nodeId: Long) { if (ids.remove(nodeId)) save() }

    private fun load(): MutableSet<Long> = try {
        if (!file.exists()) mutableSetOf() else file.readLines()
            .mapNotNull { GroupKeyVault.parseAdmin(it.trim()) }.toMutableSet()
    } catch (e: Exception) { mutableSetOf() }

    private fun save() {
        try { file.writeText(ids.joinToString("\n") { GroupKeyVault.groupIdFor(it) }) } catch (e: Exception) { /* kept in memory */ }
    }

    companion object {
        @Volatile private var instance: RemovedMembers? = null
        fun get(context: Context): RemovedMembers = instance ?: synchronized(this) {
            instance ?: RemovedMembers(File(context.applicationContext.filesDir, "mesh_removed_members.txt")).also { instance = it }
        }

        /** Only the group's admin enforces its own list. */
        fun refuses(isAdmin: Boolean, removed: Boolean): Boolean = isAdmin && removed

        fun mayReceiveKey(isAdmin: Boolean, peerId: Long, localId: Long, removed: Boolean): Boolean =
            isAdmin && peerId != localId && !removed
    }
}
