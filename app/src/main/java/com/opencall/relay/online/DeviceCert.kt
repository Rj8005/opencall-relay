package com.opencall.relay.online

import android.content.Context
import com.opencall.relay.offline.HelloCert
import com.opencall.relay.offline.OfflineIdentity
import org.json.JSONObject

/**
 * A2.2: issues/stores this device's cert (account key signs the mesh key) and publishes it to the directory.
 * The stored cert is what HELLO carries. Re-issued whenever the account or the mesh key changes.
 */
object DeviceCert {
    private const val PREFS = "opencall"
    private const val KEY = "device_cert_v1"

    fun current(context: Context): HelloCert.Cert? {
        val ctx = context.applicationContext
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: return null
        return try {
            val j = JSONObject(raw)
            val meshPub = OfflineIdentity.publicKeyBytes(ctx)
            // stale if it was issued for a different mesh key (identity reset)
            if (j.getString("meshPub") != AccountCrypto.hex(meshPub)) return null
            HelloCert.Cert(AccountCrypto.unhex(j.getString("accountPub")), j.getLong("issued"),
                AccountCrypto.unb64(j.getString("sig")), j.optString("username", ""))
        } catch (_: Exception) { null }
    }

    /** Signs + stores a fresh cert for [acct] (no network). */
    fun issue(context: Context, acct: OnlineAccount.Loaded): HelloCert.Cert {
        val ctx = context.applicationContext
        val meshPub = OfflineIdentity.publicKeyBytes(ctx)
        val issued = System.currentTimeMillis() / 1000
        val sig = acct.key.sign(AccountCrypto.deviceCertText(AccountCrypto.hex(meshPub), acct.ocp, issued))
        val cert = HelloCert.Cert(acct.key.publicKey, issued, sig, acct.username ?: "")
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, JSONObject()
            .put("meshPub", AccountCrypto.hex(meshPub)).put("accountPub", AccountCrypto.hex(acct.key.publicKey))
            .put("issued", issued).put("sig", AccountCrypto.b64(sig)).put("username", acct.username ?: "").toString()).apply()
        return cert
    }

    /** POST /dir/device {meshPub, issued, certSig}. Best effort; returns whether the directory accepted it. */
    fun publish(context: Context, acct: OnlineAccount.Loaded, cert: HelloCert.Cert): Boolean {
        val meshPubHex = AccountCrypto.hex(OfflineIdentity.publicKeyBytes(context.applicationContext))
        val body = JsonOut.stringify(linkedMapOf("meshPub" to meshPubHex, "issued" to cert.issued, "certSig" to AccountCrypto.b64(cert.sig)))
        return OcpHttp.nodeAuthed(acct.key, "POST", "/dir/device", body).ok
    }

    fun clear(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY).apply()
    }
}
