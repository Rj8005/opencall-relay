package com.opencall.relay.offline

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Step 3 (diagnostic follow-up): on-disk body storage for the generic
 * metadata-first attachment protocol (TYPE_ATTACHMENT_META/REQUEST/DATA)
 * — filesDir/attachments/<msgId>/body, one file per attachment. Written
 * either when THIS device is the original sender (so it can answer a
 * future TYPE_ATTACHMENT_REQUEST even after a process restart — unlike
 * the old in-memory-only voiceNotesInternal list it replaces, which lost
 * everything on process death) or when a TYPE_ATTACHMENT_DATA response
 * arrives (the fetched copy, for a receiver who tapped Download).
 *
 * Process-wide singleton, same .get(context) DI pattern as MeshLedger/
 * MeshBarometer/MeshCarrier/IncidentLog.
 */
class AttachmentStore private constructor(context: Context) {

    companion object {
        private const val ATTACHMENTS_DIR_NAME = "attachments"

        @Volatile private var instance: AttachmentStore? = null

        fun get(context: Context): AttachmentStore =
            instance ?: synchronized(this) {
                instance ?: AttachmentStore(context.applicationContext).also { instance = it }
            }
    }

    private val appContext = context.applicationContext
    private val rootDir = File(appContext.filesDir, ATTACHMENTS_DIR_NAME).apply { mkdirs() }

    private fun bodyFile(msgId: String): File {
        val dir = File(rootDir, msgId).apply { mkdirs() }
        return File(dir, "body")
    }

    /** Atomic (temp file + fsync + rename, same pattern as MeshLedger/
     *  MeshCarrier) write of [bytes] for [msgId]. Never throws — a failed
     *  write is logged and reported false; the caller decides what that
     *  means for its own in-memory state, same "must not risk the caller"
     *  posture as every other best-effort disk write in this app. */
    fun write(msgId: String, bytes: ByteArray): Boolean {
        val target = bodyFile(msgId)
        val tmp = File(target.parentFile, "${target.name}.tmp")
        return try {
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                fos.fd.sync()
            }
            if (!tmp.renameTo(target)) throw IOException("atomic rename failed for $msgId")
            prune()
            true
        } catch (e: Exception) {
            Log.w("OFFTRACE", com.opencall.relay.LogSanitizer.redact("ATTACH: write failed msgId=$msgId: ${e.javaClass.simpleName}"))
            false
        }
    }

    /** Peers allowed to fetch a body this phone SENT, one hex id per line. Received bodies have none. */
    private fun recipientsFile(msgId: String) = File(File(rootDir, msgId), "recipients")

    @Synchronized fun recipients(msgId: String): Set<Long> = try {
        recipientsFile(msgId).takeIf { it.exists() }?.readLines()?.mapNotNull { GroupKeyVault.parseAdmin(it) }?.toSet() ?: emptySet()
    } catch (e: Exception) { emptySet() }

    @Synchronized fun setRecipients(msgId: String, ids: Set<Long>) {
        try {
            File(rootDir, msgId).mkdirs()
            recipientsFile(msgId).writeText(ids.joinToString("\n") { GroupKeyVault.groupIdFor(it) })
        } catch (e: Exception) { Log.w("OFFTRACE", "ATTACH: recipients write failed ${e.javaClass.simpleName}") }
    }

    /** Adds a later recipient, only for a message this phone sent. */
    @Synchronized fun addRecipient(msgId: String, id: Long) {
        if (recipientsFile(msgId).exists()) setRecipients(msgId, recipients(msgId) + id)
    }

    /** Applies [AttachmentPolicy.toDelete] to everything on disk. */
    @Synchronized fun prune(nowMs: Long = System.currentTimeMillis()) {
        val stored = rootDir.listFiles()?.filter { it.isDirectory }?.map { dir ->
            val body = File(dir, "body")
            AttachmentPolicy.Stored(dir.name, body.length(), if (body.exists()) body.lastModified() else dir.lastModified())
        } ?: return
        AttachmentPolicy.toDelete(stored, nowMs).forEach { delete(it) }
    }

    fun read(msgId: String): ByteArray? {
        val f = bodyFile(msgId)
        if (!f.exists()) return null
        return try {
            f.readBytes()
        } catch (e: Exception) {
            Log.w("OFFTRACE", com.opencall.relay.LogSanitizer.redact("ATTACH: read failed msgId=$msgId: ${e.javaClass.simpleName}"))
            null
        }
    }

    fun has(msgId: String): Boolean = bodyFile(msgId).exists()

    /** Step 4: the on-disk body File for [msgId], for handing to FileProvider
     *  — callers must check [has] first; this does not. */
    fun fileFor(msgId: String): File = bodyFile(msgId)

    /** Discards a stored body (sent or fetched) — not wired to anything
     *  yet (no retention/eviction policy exists for this store today); a
     *  deliberate hook for whoever adds one later, not dead code removed
     *  on sight, since on-disk attachment bodies accumulating forever is a
     *  real, foreseeable concern this app's other stores (MeshLedger's
     *  ring buffer, MeshCarrier's expiryMins) already take seriously. */
    fun delete(msgId: String) {
        File(rootDir, msgId).deleteRecursively()
    }
}
