package com.opencall.relay.online

import org.json.JSONObject

/**
 * A2.6/A3.1: ocp-node directory reads (GET /dir/u/<username>, GET /dir/k/<ocp>) with the message-key signature
 * checked exactly like pwa/ocp-dir.js verifyMsgKeyRecord: the record's msgKeySig must verify against the account key
 * that is the ocp address itself over "ocp-msgkey-v1|<x25519Hex>|<ocp>|<issued>".
 */
object DirectoryClient {
    class Device(val meshPubHex: String, val issued: Long, val certSig: String)
    class Record(
        val username: String?, val ocp: String, val msgKeyHex: String?, val msgKeyIssued: Long?, val msgKeyVerified: Boolean,
        val devices: List<Device>
    )

    fun lookupUser(name: String): Record? =
        OcpHttp.nodeGet("/dir/u/" + java.net.URLEncoder.encode(AccountCrypto.normalizeUsername(name), "UTF-8")).takeIf { it.ok }?.body?.let(::parse)

    fun lookupKey(ocp: String): Record? =
        OcpHttp.nodeGet("/dir/k/" + java.net.URLEncoder.encode(ocp, "UTF-8")).takeIf { it.ok }?.body?.let(::parse)

    /** Parses a directory record and verifies its message key. Null if the record has no usable ocp address. */
    fun parse(j: JSONObject): Record? {
        val ocp = j.optString("ocp")
        if (!Regex("^ocp:[0-9a-f]{64}$").matches(ocp)) return null
        var x: String? = null
        var issued: Long? = null
        val mk = j.opt("msgKey")
        when (mk) {
            is String -> { x = mk; issued = j.optLong("msgKeyIssued", 0L).takeIf { it > 0 } }
            is JSONObject -> { x = mk.optString("x25519").takeIf { it.isNotEmpty() }; issued = mk.optLong("issued", 0L).takeIf { it > 0 } }
        }
        val verified = verifyMsgKey(ocp, x, issued, j.optString("msgKeySig"))
        val devices = ArrayList<Device>()
        j.optJSONArray("devices")?.let { arr ->
            for (i in 0 until arr.length()) {
                val d = arr.optJSONObject(i) ?: continue
                devices.add(Device(d.optString("meshPub"), d.optLong("issued"), d.optString("certSig")))
            }
        }
        return Record(j.optString("username").takeIf { it.isNotEmpty() }, ocp, x?.lowercase(), issued, verified, devices)
    }

    fun verifyMsgKey(ocp: String, x25519Hex: String?, issued: Long?, sigB64: String?): Boolean {
        if (x25519Hex == null || issued == null || sigB64.isNullOrEmpty()) return false
        if (!Regex("^[0-9a-fA-F]{64}$").matches(x25519Hex)) return false
        val pub = AccountCrypto.ocpToPub(ocp) ?: return false
        return try {
            AccountCrypto.verifyEd25519(pub, AccountCrypto.msgKeySigText(x25519Hex.lowercase(), ocp, issued), AccountCrypto.unb64(sigB64))
        } catch (_: Exception) { false }
    }
}
