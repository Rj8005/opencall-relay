package com.opencall.relay.online

import android.content.Context
import org.json.JSONObject

/**
 * A2.1: create / sign in. All blocking (600k-iteration PBKDF2 + HTTP) — call from a background thread.
 * Mirrors the PWA's ocp-account.js: vault create signs "vault-create:<username>:<ocp>" with the account key and
 * uploads the version-3 keystore blob sealed with the password-derived wrapKey.
 */
object AccountService {
    sealed class Outcome {
        data class Ok(val username: String?, val ocp: String, val directoryPublished: Boolean) : Outcome()
        data class Error(val code: String) : Outcome()
    }

    /** New account: random 12 words + @username + password. Returns the phrase to show the user ONCE. */
    fun create(context: Context, usernameRaw: String, password: String, words: List<String>): Pair<Outcome, String?> {
        val keys = AccountCrypto.deriveVaultKeys(usernameRaw, password)
        if (!AccountCrypto.isValidUsername(keys.username)) return Outcome.Error("invalid_username") to null
        if (password.length < 8) return Outcome.Error("weak_password") to null
        val phrase = Bip39.generateMnemonic(words)
        val acct = AccountCrypto.accountKeyFromMnemonic(phrase)
        val identity = AccountCrypto.identityJson(phrase, acct).toString()
        val body = JSONObject().put("username", keys.username).put("authKey", keys.authKeyHex)
            .put("blob", AccountCrypto.encryptKeystore(identity, keys.wrapKeyB64)).put("ocp", acct.ocp)
            .put("sig", acct.signB64("vault-create:${keys.username}:${acct.ocp}"))
        val r = OcpHttp.vaultPost("/vault/create", body)
        if (!r.ok) return Outcome.Error(r.error ?: if (r.status == 0) "network" else "http_${r.status}") to null
        return finish(context, phrase, keys.username) to phrase
    }

    /** Existing account on another device: username + password -> vault blob -> identity. */
    fun signInPassword(context: Context, usernameRaw: String, password: String): Outcome {
        val keys = AccountCrypto.deriveVaultKeys(usernameRaw, password)
        val r = OcpHttp.vaultPost("/vault/login", JSONObject().put("username", keys.username).put("authKey", keys.authKeyHex))
        if (!r.ok) return Outcome.Error(r.error ?: if (r.status == 0) "network" else "http_${r.status}")
        return try {
            val blob = r.body!!.getString("blob")
            val identity = JSONObject(AccountCrypto.decryptKeystore(blob, keys.wrapKeyB64))
            val phrase = identity.getString("mnemonic")
            val acct = AccountCrypto.accountKeyFromMnemonic(phrase)
            if (acct.ocp != identity.getString("ocp_address") || acct.ocp != r.body.optString("ocp", acct.ocp)) Outcome.Error("bad_blob")
            else finish(context, phrase, keys.username)
        } catch (_: Exception) { Outcome.Error("bad_blob") }
    }

    /** Restore from the 12 words alone (username recovered from the directory when published). */
    fun signInWords(context: Context, phraseRaw: String, words: List<String>): Outcome {
        val phrase = Bip39.normalize(phraseRaw)
        if (!Bip39.isValid(phrase, words)) return Outcome.Error("invalid_phrase")
        val acct = AccountCrypto.accountKeyFromMnemonic(phrase)
        val name = OcpHttp.nodeGet("/dir/k/" + acct.ocp).body?.optString("username")?.takeIf { AccountCrypto.isValidUsername(it) }
        return finish(context, phrase, name)
    }

    /** Stores the account, signs the device cert, publishes username claim + message key + cert (each best effort). */
    private fun finish(context: Context, phrase: String, username: String?): Outcome {
        OnlineAccount.save(context, phrase, username)
        val acct = OnlineAccount.get(context) ?: return Outcome.Error("store_failed")
        val published = publishDirectory(context, acct)
        return Outcome.Ok(acct.username, acct.ocp, published)
    }

    /** POST /dir/claim, /dir/msgkey, /dir/device. True only if everything attempted succeeded. */
    fun publishDirectory(context: Context, acct: OnlineAccount.Loaded): Boolean {
        var ok = true
        acct.username?.let { u ->
            val r = OcpHttp.nodeAuthed(acct.key, "POST", "/dir/claim", JsonOut.stringify(linkedMapOf("username" to u)))
            if (!r.ok && r.status != 409) ok = false
        }
        val issued = System.currentTimeMillis() / 1000
        val mk = acct.msgKey
        val keySig = acct.key.signB64(AccountCrypto.msgKeySigText(mk.publicHex, acct.ocp, issued))
        if (!OcpHttp.nodeAuthed(acct.key, "POST", "/dir/msgkey",
                JsonOut.stringify(linkedMapOf("x25519" to mk.publicHex, "issued" to issued, "keySig" to keySig))).ok) ok = false
        val cert = DeviceCert.issue(context, acct)
        if (!DeviceCert.publish(context, acct, cert)) ok = false
        return ok
    }
}
