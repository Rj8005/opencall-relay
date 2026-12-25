package com.opencall.relay.offline

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * A4.1/A4.3: the mesh group's key on this device. groupId = the ADMIN's nodeId in hex (16 chars) — so a GROUP_KEY
 * frame is only believable when its verified sender IS that admin. The admin (the phone that created the group)
 * creates epoch 1 with 32 SecureRandom bytes, hands it to joiners (host QR / encrypted invite / GROUP_KEY frame) and
 * issues epoch+1 whenever a member leaves. Persisted AES-GCM-wrapped by an AndroidKeyStore key.
 */
class GroupKeyVault private constructor(context: Context) {
    private val ctx = context.applicationContext
    private val file = File(ctx.filesDir, "mesh_group_key.dat")
    @Volatile private var keys: MeshCrypto.GroupKeys? = null
    @Volatile private var switchWindowUntilMs = 0L

    init { keys = load() }

    fun current(): MeshCrypto.GroupKeys? = keys
    fun isAdmin(localNodeId: Long): Boolean = keys?.adminNodeId == localNodeId
    fun hasKey(): Boolean = keys != null

    /** New group: this phone is the admin. */
    @Synchronized fun createGroup(adminNodeId: Long, random: SecureRandom = SecureRandom()): MeshCrypto.GroupKeys {
        val k = MeshCrypto.GroupKeys(groupIdFor(adminNodeId), adminNodeId, 1, ByteArray(32).also { random.nextBytes(it) })
        keys = k; save(); return k
    }

    /** Join with a key delivered out-of-band (host QR, encrypted invite). Replaces any previous group. */
    @Synchronized fun join(groupId: String, epoch: Int, key: ByteArray): Boolean {
        val admin = parseAdmin(groupId) ?: return false
        if (key.size != 32) return false
        keys = MeshCrypto.GroupKeys(groupId, admin, epoch, key); save(); return true
    }

    /** The user is joining a group right now: a GROUP_KEY for a DIFFERENT group is acceptable for [ms]. */
    fun openSwitchWindow(ms: Long = 120_000L) { switchWindowUntilMs = System.currentTimeMillis() + ms }

    /** GROUP_KEY frame from [srcId] (signature already verified by the transport). True if it was installed. */
    @Synchronized fun onGroupKeyFrame(
        srcId: Long, m: MeshCrypto.GroupKeyMsg, mayIssueNewGroup: Boolean, nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (m.groupId != groupIdFor(srcId)) return false                    // only the admin may issue its group's key
        val cur = keys
        val ok = when {
            cur == null && mayIssueNewGroup -> { keys = MeshCrypto.GroupKeys(m.groupId, srcId, m.epoch, m.key); true }
            cur == null -> false
            cur.groupId == m.groupId -> cur.rotate(m.epoch, m.key, nowMs)
            nowMs < switchWindowUntilMs && mayIssueNewGroup -> { keys = MeshCrypto.GroupKeys(m.groupId, srcId, m.epoch, m.key); true }
            else -> false
        }
        if (ok) save()
        return ok
    }

    /** Admin only: epoch+1 with a fresh random key. */
    @Synchronized fun rekey(random: SecureRandom = SecureRandom(), nowMs: Long = System.currentTimeMillis()): MeshCrypto.GroupKeyMsg? {
        val k = keys ?: return null
        val next = ByteArray(32).also { random.nextBytes(it) }
        k.rotate(k.epoch + 1, next, nowMs)
        save()
        return MeshCrypto.GroupKeyMsg(k.groupId, k.epoch, next)
    }

    @Synchronized fun leave() { keys = null; file.delete() }

    // ── persistence ──────────────────────────────────────────────────────────
    private fun save() {
        val k = keys ?: return
        try {
            val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, wrapKey(create = true)!!)
            val prev = org.json.JSONArray()
            k.retiredSnapshot(System.currentTimeMillis()).forEach {
                prev.put(JSONObject().put("ep", it.epoch).put("k", Base64.encodeToString(it.key, Base64.NO_WRAP)).put("until", it.untilMs))
            }
            val plain = JSONObject().put("gid", k.groupId).put("ep", k.epoch).put("k", Base64.encodeToString(k.currentKey(), Base64.NO_WRAP))
                .put("prev", prev).toString()
            val out = JSONObject().put("iv", Base64.encodeToString(c.iv, Base64.NO_WRAP))
                .put("d", Base64.encodeToString(c.doFinal(plain.toByteArray()), Base64.NO_WRAP))
            file.writeText(out.toString())
        } catch (e: Exception) { Log.w("GroupKeyVault", "save failed: ${e.javaClass.simpleName}") }
    }

    private fun load(): MeshCrypto.GroupKeys? {
        if (!file.exists()) return null
        return try {
            val j = JSONObject(file.readText())
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, wrapKey(create = false) ?: return null, GCMParameterSpec(128, Base64.decode(j.getString("iv"), Base64.NO_WRAP)))
            val p = JSONObject(String(c.doFinal(Base64.decode(j.getString("d"), Base64.NO_WRAP))))
            val gid = p.getString("gid")
            MeshCrypto.GroupKeys(gid, parseAdmin(gid) ?: return null, p.getInt("ep"), Base64.decode(p.getString("k"), Base64.NO_WRAP)).also { g ->
                // A7: retired epochs survive an app restart for the rest of their 10-minute window (old files have no "prev")
                val arr = p.optJSONArray("prev")
                if (arr != null) g.restoreRetired((0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    MeshCrypto.GroupKeys.Retired(o.getInt("ep"), Base64.decode(o.getString("k"), Base64.NO_WRAP), o.getLong("until"))
                }, System.currentTimeMillis())
            }
        } catch (e: Exception) { Log.w("GroupKeyVault", "load failed: ${e.javaClass.simpleName}"); null }
    }

    private fun wrapKey(create: Boolean): SecretKey? {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        if (!create) return null
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
        return g.generateKey()
    }

    companion object {
        private const val ALIAS = "opencall_mesh_group_wrap_key"
        @Volatile private var instance: GroupKeyVault? = null
        fun get(context: Context): GroupKeyVault =
            instance ?: synchronized(this) { instance ?: GroupKeyVault(context.applicationContext).also { instance = it } }

        fun groupIdFor(adminNodeId: Long): String = "%016x".format(adminNodeId)
        fun parseAdmin(groupId: String): Long? =
            if (Regex("^[0-9a-f]{16}$").matches(groupId)) java.math.BigInteger(groupId, 16).toLong() else null
    }
}
