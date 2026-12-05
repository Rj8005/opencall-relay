package com.opencall.relay.offline

import android.content.Context
import com.opencall.relay.online.AccountCrypto
import com.opencall.relay.online.JsonOut
import com.opencall.relay.online.OcpHttp
import com.opencall.relay.online.OnlineAccount
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Base64

/**
 * A5.6: the admin-to-admin twin-group handshake (blocking calls — run off the main thread).
 *   A: createOffer()      -> token T1 (QR / link) carrying A's group id, mesh pubkey, group key
 *   B: acceptOffer(T1)    -> token T2 = B's group id/pubkey/key + B's signature over the link text
 *   A: completeWithAnswer(T2) -> A signs too, stores the link, POST /twin/link {both sigs}, TWIN_LINK + TWIN_ROSTER into A's mesh
 *   B: refresh()          -> GET /twin/links?group=<B>, verifies BOTH signatures, stores the link, announces it into B's mesh
 * Group keys travel only on those two in-person tokens, never through the server.
 */
class TwinGroups(private val context: Context) {
    private val app = context.applicationContext
    private val vault = GroupKeyVault.get(app)
    private val store = TwinStore.get(app)
    private val prefs = app.getSharedPreferences("opencall", Context.MODE_PRIVATE)

    private fun myNodeId() = WireSigning.deriveNodeId(OfflineIdentity.publicKeyBytes(app))
    private fun sign(b: ByteArray) = OfflineIdentity.sign(app, b)
    fun isAdmin(): Boolean = vault.current()?.adminNodeId == myNodeId()

    private fun myOffer(linkId: String, sig: ByteArray?): GatewayWire.Offer? {
        val k = vault.current()?.takeIf { it.adminNodeId == myNodeId() } ?: return null
        return GatewayWire.Offer(linkId, k.groupId, OfflineIdentity.publicKeyBytes(app), k.epoch, k.currentKey(), sig)
    }

    /** Step 1 (admin A). Null if this phone is not a group admin. */
    fun createOffer(): String? {
        val linkId = ByteArray(8).also { SecureRandom().nextBytes(it) }.let(AccountCrypto::hex)
        val offer = myOffer(linkId, null) ?: return null
        prefs.edit().putString(PENDING, linkId).apply()
        return GatewayWire.offerToken(offer)
    }

    /** Step 2 (admin B). Returns the answer token to hand back to A, or null. */
    fun acceptOffer(token: String): String? {
        val theirs = GatewayWire.parseOffer(token) ?: return null
        val mine = myOffer(theirs.linkId, null) ?: return null
        if (theirs.groupId == mine.groupId) return null
        val sig = GatewayWire.signLink(theirs.linkId, theirs.groupId, mine.groupId, ::sign)   // A = offerer, B = accepter
        store.put(TwinStore.Entry(theirs.linkId, mine.groupId, theirs.groupId, theirs.epoch, theirs.key, theirs.adminPub, false))
        return GatewayWire.offerToken(myOffer(theirs.linkId, sig)!!)
    }

    /** Step 3 (admin A): the answer arrives. Completes and publishes the link. */
    fun completeWithAnswer(token: String): Boolean {
        val b = GatewayWire.parseOffer(token) ?: return false
        val sigB = b.sig ?: return false
        if (prefs.getString(PENDING, null) != b.linkId) return false
        val mine = myOffer(b.linkId, null) ?: return false
        val sigA = GatewayWire.signLink(b.linkId, mine.groupId, b.groupId, ::sign)
        val link = GatewayWire.Link(b.linkId, mine.groupId, b.groupId, mine.adminPub, b.adminPub, sigA, sigB)
        if (!GatewayWire.verifyLink(link)) return false
        store.put(TwinStore.Entry(b.linkId, mine.groupId, b.groupId, b.epoch, b.key, b.adminPub, true))
        prefs.edit().remove(PENDING).apply()
        postLink(link)
        OfflineMediaTransport.announceTwinLinkActive(link, b.key, b.epoch)
        return true
    }

    /** Step 4 (admin B): fetch completed links for my group from the server and finish any I accepted. Returns how many were completed. */
    fun refresh(): Int {
        val mine = vault.current()?.groupId ?: return 0
        val acct = OnlineAccount.get(app) ?: return 0
        val r = OcpHttp.nodeAuthed(acct.key, "GET", "/twin/links?group=$mine", null)
        val arr = r.body?.optJSONArray("links") ?: return 0
        var done = 0
        for (i in 0 until arr.length()) {
            val l = parseLink(arr.optJSONObject(i) ?: continue) ?: continue
            val pending = store.get(l.linkId) ?: continue
            if (pending.complete || l.groupB != mine || !GatewayWire.verifyLink(l)) continue
            store.put(TwinStore.Entry(l.linkId, mine, l.groupA, pending.remoteEpoch, pending.remoteKey, pending.remoteAdminPub, true))
            OfflineMediaTransport.announceTwinLinkActive(l, pending.remoteKey, pending.remoteEpoch)
            done++
        }
        return done
    }

    private fun postLink(l: GatewayWire.Link) {
        val acct = OnlineAccount.get(app) ?: return
        val b64 = Base64.getEncoder()
        OcpHttp.nodeAuthed(acct.key, "POST", "/twin/link", JsonOut.stringify(linkedMapOf(
            "linkId" to l.linkId, "groupA" to l.groupA, "groupB" to l.groupB, "pubA" to b64.encodeToString(l.pubA), "pubB" to b64.encodeToString(l.pubB),
            "sigAdminA" to b64.encodeToString(l.sigA), "sigAdminB" to b64.encodeToString(l.sigB))))
    }

    private fun parseLink(o: JSONObject): GatewayWire.Link? = try {
        val d = Base64.getDecoder()
        GatewayWire.Link(o.getString("linkId"), o.getString("groupA"), o.getString("groupB"), d.decode(o.getString("pubA")), d.decode(o.getString("pubB")),
            d.decode(o.getString("sigAdminA")), d.decode(o.getString("sigAdminB")))
    } catch (_: Exception) { null }

    companion object { private const val PENDING = "twin_pending_link" }
}
