package com.opencall.relay.online

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * B2 / A2.1: the ONLINE account on this device — the Ed25519 account key (from the 12 words), its username and its
 * message key. The PWA-format identity JSON (it contains the mnemonic) is stored AES-256-GCM wrapped by an
 * AndroidKeyStore key (non-exportable, no user-auth), exactly like [com.opencall.relay.offline.OfflineIdentity].
 * Separate from the mesh identity: the mesh key stays the device key; a device cert (A2.2) links the two.
 */
object OnlineAccount {
    private const val FILE = "online_account.dat"
    private const val PREFS = "opencall"
    private const val PREF_USERNAME = "online_username"
    private const val ALIAS = "opencall_online_account_wrap_key"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"

    class Loaded(val username: String?, val phrase: String, val key: AccountCrypto.AccountKey) {
        val ocp: String get() = key.ocp
        val msgKey: AccountCrypto.MsgKey by lazy { AccountCrypto.msgKeyFor(key) }
    }

    @Volatile private var cached: Loaded? = null

    fun isSignedIn(context: Context): Boolean = File(context.applicationContext.filesDir, FILE).exists()

    fun username(context: Context): String? =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_USERNAME, null)

    fun get(context: Context): Loaded? {
        cached?.let { return it }
        val ctx = context.applicationContext
        val f = File(ctx.filesDir, FILE)
        if (!f.exists()) return null
        return try {
            val json = JSONObject(f.readText())
            val key = wrapKey() ?: return null
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, Base64.decode(json.getString("iv"), Base64.NO_WRAP)))
            val identity = JSONObject(String(c.doFinal(Base64.decode(json.getString("data"), Base64.NO_WRAP)), Charsets.UTF_8))
            val phrase = identity.getString("mnemonic")
            val acct = AccountCrypto.accountKeyFromMnemonic(phrase)
            if (acct.ocp != identity.getString("ocp_address")) { Log.w("OnlineAccount", "stored identity mismatch"); return null }
            Loaded(username(ctx), phrase, acct).also { cached = it }
        } catch (e: Exception) {
            Log.w("OnlineAccount", "cannot load account: ${e.javaClass.simpleName}")
            null
        }
    }

    fun save(context: Context, phrase: String, username: String?) {
        val ctx = context.applicationContext
        val acct = AccountCrypto.accountKeyFromMnemonic(phrase)
        val identity = AccountCrypto.identityJson(phrase, acct).toString()
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, getOrCreateWrapKey())
        val out = JSONObject()
            .put("version", 1)
            .put("iv", Base64.encodeToString(c.iv, Base64.NO_WRAP))
            .put("data", Base64.encodeToString(c.doFinal(identity.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP))
        val target = File(ctx.filesDir, FILE)
        val tmp = File(ctx.filesDir, "$FILE.tmp")
        tmp.writeText(out.toString())
        if (!tmp.renameTo(target)) { target.delete(); tmp.renameTo(target) }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            if (username != null) putString(PREF_USERNAME, username) else remove(PREF_USERNAME)
        }.apply()
        cached = null
    }

    fun setUsername(context: Context, username: String) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(PREF_USERNAME, username).apply()
        cached = null
    }

    fun signOut(context: Context) {
        val ctx = context.applicationContext
        File(ctx.filesDir, FILE).delete()
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(PREF_USERNAME).apply()
        cached = null
    }

    private fun wrapKey(): SecretKey? {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return ks.getKey(ALIAS, null) as? SecretKey
    }

    private fun getOrCreateWrapKey(): SecretKey {
        wrapKey()?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build()
        )
        return gen.generateKey()
    }
}
