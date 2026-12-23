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
        val serverOcp = if (r.body!!.has("ocp")) r.body.optString("ocp") else null
        return when (val restored = restoreFromBackup(r.body.optString("blob"), keys.wrapKeyB64, serverOcp)) {
            is Restored.Ok -> finish(context, restored.phrase, keys.username)
            is Restored.Err -> Outcome.Error(restored.code)
        }
    }

    /** Restore from the 12 words alone (username recovered from the directory when published). */
    fun signInWords(context: Context, phraseRaw: String, words: List<String>): Outcome {
        val restored = restoreFromWords(phraseRaw, words)
        if (restored !is Restored.Ok) return Outcome.Error((restored as Restored.Err).code)
        val name = OcpHttp.nodeGet("/dir/k/" + restored.key.ocp).body?.optString("username")?.takeIf { AccountCrypto.isValidUsername(it) }
        return finish(context, restored.phrase, name)
    }

    /** A5: result of the PURE half of a restore. Only [Ok] may ever reach [finish] / [OnlineAccount.save]; an [Err]
     *  returns before anything is stored, so a failed restore can never overwrite an existing identity. */
    internal sealed class Restored {
        class Ok(val phrase: String, val key: AccountCrypto.AccountKey) : Restored()
        class Err(val code: String) : Restored()
    }

    internal fun restoreFromWords(phraseRaw: String, words: List<String>): Restored {
        val phrase = Bip39.normalize(phraseRaw)
        if (!Bip39.isValid(phrase, words)) return Restored.Err("invalid_phrase")
        return Restored.Ok(phrase, AccountCrypto.accountKeyFromMnemonic(phrase))
    }

    /** [serverOcp] is the ocp the vault server reported with the blob (null when it sent none). */
    internal fun restoreFromBackup(blob: String, wrapKeyB64: String, serverOcp: String?): Restored = try {
        val identity = JSONObject(AccountCrypto.decryptKeystore(blob, wrapKeyB64))
        val phrase = identity.getString("mnemonic")
        val acct = AccountCrypto.accountKeyFromMnemonic(phrase)
        if (acct.ocp != identity.getString("ocp_address") || (serverOcp != null && acct.ocp != serverOcp)) Restored.Err("bad_blob")
        else Restored.Ok(phrase, acct)
    } catch (_: Exception) { Restored.Err("bad_blob") }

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
        val mk = acct.msgKey
        val mkB64 = AccountCrypto.b64(mk.publicKey)
        // S9 / S3: POST /dir/msgkey {ocp, msgKey (base64), msgKeySig = sign("msgkey|<ocp>|<msgKey base64>"), updatedAt (ms)}
        val body = JsonOut.stringify(linkedMapOf("ocp" to acct.ocp, "msgKey" to mkB64,
            "msgKeySig" to acct.key.signB64(AccountCrypto.msgKeySigTextV2(acct.ocp, mkB64)), "updatedAt" to System.currentTimeMillis()))
        if (!OcpHttp.nodeAuthed(acct.key, "POST", "/dir/msgkey", body).ok) ok = false
        val cert = DeviceCert.issue(context, acct)
        if (!DeviceCert.publish(context, acct, cert)) ok = false
        return ok
    }
}
