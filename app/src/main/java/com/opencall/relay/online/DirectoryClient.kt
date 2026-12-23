package com.opencall.relay.online

import org.json.JSONObject

/**
 * A2.6/A3.1: ocp-node directory reads (GET /dir/u/<username>, GET /dir/k/<ocp>) with the message-key signature
 * checked like pwa/ocp-dir.js verifyMsgKeyRecord: S9 records (accountPub + base64 msgKey) verify over
 * "msgkey|<ocp>|<msgKey base64>" after checking ocp derives from accountPub; older records still verify against the key in the
 * ocp address over "ocp-msgkey-v1|<x25519Hex>|<ocp>|<issued>".
 */
object DirectoryClient {
    class Device(val meshPubHex: String, val issued: Long, val certSig: String)
    class Record(
        val username: String?, val ocp: String, val msgKeyHex: String?, val msgKeyIssued: Long?, val msgKeyVerified: Boolean,
        val devices: List<Device>
    )

    /** A directory read has THREE outcomes; "unreachable" must never be mistaken for "no such person". */
    sealed class Lookup {
        class Found(val record: Record) : Lookup()
        object NotFound : Lookup()
        object Unreachable : Lookup()
    }

    /** Pure: maps an HTTP status + parsed record onto a [Lookup]. 0 (network failure) and 5xx are unreachable; 404 is not found. */
    fun classify(status: Int, record: Record?): Lookup = when {
        status in 200..299 -> if (record != null) Lookup.Found(record) else Lookup.NotFound
        status == 404 || status == 400 -> Lookup.NotFound
        else -> Lookup.Unreachable
    }

    fun userLookup(name: String): Lookup =
        OcpHttp.nodeGet("/dir/u/" + java.net.URLEncoder.encode(AccountCrypto.normalizeUsername(name), "UTF-8")).let { classify(it.status, it.body?.let(::parse)) }

    fun keyLookup(ocp: String): Lookup =
        OcpHttp.nodeGet("/dir/k/" + java.net.URLEncoder.encode(ocp, "UTF-8")).let { classify(it.status, it.body?.let(::parse)) }

    fun lookupUser(name: String): Record? = (userLookup(name) as? Lookup.Found)?.record

    fun lookupKey(ocp: String): Record? = (keyLookup(ocp) as? Lookup.Found)?.record

    /** Parses a directory record and verifies its message key. Null if the record has no usable ocp address. */
    fun parse(j: JSONObject): Record? {
        val ocp = j.optString("ocp")
        if (!Regex("^ocp:[0-9a-f]{64}$").matches(ocp)) return null
        var x: String? = null
        var issued: Long? = null
        val mk = j.opt("msgKey")
        val s9 = parseS9(j, ocp)
        if (s9 != null) return Record(j.optString("username").takeIf { it.isNotEmpty() }, ocp, s9.first, s9.second, s9.third, parseDevices(j))
        when (mk) {
            is String -> { x = mk; issued = j.optLong("msgKeyIssued", 0L).takeIf { it > 0 } }
            is JSONObject -> { x = mk.optString("x25519").takeIf { it.isNotEmpty() }; issued = mk.optLong("issued", 0L).takeIf { it > 0 } }
        }
        val verified = verifyMsgKey(ocp, x, issued, j.optString("msgKeySig"))
        val devices = parseDevices(j)
        return Record(j.optString("username").takeIf { it.isNotEmpty() }, ocp, x?.lowercase(), issued, verified, devices)
    }

    private fun parseDevices(j: JSONObject): List<Device> {
        val devices = ArrayList<Device>()
        j.optJSONArray("devices")?.let { arr ->
            for (i in 0 until arr.length()) {
                val d = arr.optJSONObject(i) ?: continue
                devices.add(Device(d.optString("meshPub"), d.optLong("issued"), d.optString("certSig")))
            }
        }
        return devices
    }

    /** S9 record {ocp, username, accountPub (base64 Ed25519 32B), msgKey (base64 X25519 32B), msgKeySig, updatedAt (ms)}.
     *  Returns (msgKey hex, updatedAt, verified) or null when the record is not in S9 form (no accountPub / msgKey string).
     *  Verified = ocp derives from accountPub AND msgKeySig verifies with accountPub over "msgkey|<ocp>|<msgKey base64>". */
    private fun parseS9(j: JSONObject, ocp: String): Triple<String?, Long?, Boolean>? {
        val accB64 = j.optString("accountPub")
        val mk = j.opt("msgKey") as? String
        if (accB64.isEmpty() || mk == null) return null
        return try {
            val acc = AccountCrypto.unb64(accB64)
            val raw = AccountCrypto.unb64(mk)
            val updated = j.optLong("updatedAt", 0L).takeIf { it > 0 }
            val ok = acc.size == 32 && raw.size == 32 && "ocp:" + AccountCrypto.hex(acc) == ocp &&
                AccountCrypto.verifyEd25519(acc, AccountCrypto.msgKeySigTextV2(ocp, AccountCrypto.b64(raw)), AccountCrypto.unb64(j.optString("msgKeySig")))
            Triple(if (raw.size == 32) AccountCrypto.hex(raw) else null, updated, ok)
        } catch (_: Exception) { Triple(null, null, false) }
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
