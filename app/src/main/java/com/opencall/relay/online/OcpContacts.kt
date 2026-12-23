package com.opencall.relay.online

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * A2.6: OCP contacts — people you reach by @username or by their "ocp:<64hex>" address (typed, pasted or scanned from a
 * QR). Filled from the directory. Stored locally only; no phone number is involved anywhere.
 */
object OcpContacts {
    data class Contact(val ocp: String, val username: String?, val name: String) {
        val label: String get() = username?.let { "@$it" } ?: ocp.take(12) + "…"
    }

    /** What a user typed / scanned. */
    sealed class Target {
        data class Username(val username: String) : Target()
        data class Address(val ocp: String) : Target()
    }

    /** "@alice", "alice", "ocp:<64hex>" (also inside a link such as https://opencall.space/u?... or a QR payload). */
    fun parseTarget(raw: String): Target? {
        val s = raw.trim()
        Regex("ocp:([0-9a-fA-F]{64})").find(s)?.let { return Target.Address("ocp:" + it.groupValues[1].lowercase()) }
        val u = AccountCrypto.normalizeUsername(s)
        return if (AccountCrypto.isValidUsername(u)) Target.Username(u) else null
    }

    /** The text encoded in "my address" QR codes. */
    fun addressLink(ocp: String) = ocp

    private const val PREFS = "opencall"
    private const val KEY = "ocp_contacts_v1"

    fun all(context: Context): List<Contact> {
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: return emptyList()
        return try {
            val a = JSONArray(raw)
            (0 until a.length()).map { val o = a.getJSONObject(it); Contact(o.getString("ocp"), o.optString("username").ifEmpty { null }, o.optString("name")) }
        } catch (_: Exception) { emptyList() }
    }

    fun add(context: Context, c: Contact) {
        val list = all(context).filter { it.ocp != c.ocp } + c
        save(context, list)
    }

    fun remove(context: Context, ocp: String) = save(context, all(context).filter { it.ocp != ocp })

    private fun save(context: Context, list: List<Contact>) {
        val a = JSONArray(); list.forEach { a.put(JSONObject().put("ocp", it.ocp).put("username", it.username ?: "").put("name", it.name)) }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, a.toString()).apply()
    }

    /** Resolves a typed/scanned target through the directory (blocking — call off the main thread). */
    fun resolve(target: Target): DirectoryClient.Record? = (resolveLookup(target) as? DirectoryClient.Lookup.Found)?.record

    /** Like [resolve] but keeps "directory unreachable" apart from "no such person". An address the directory does not know
     *  still resolves (to a record WITHOUT a key), so it can be added as a contact. */
    fun resolveLookup(target: Target): DirectoryClient.Lookup = when (target) {
        is Target.Username -> DirectoryClient.userLookup(target.username)
        is Target.Address -> when (val l = DirectoryClient.keyLookup(target.ocp)) {
            DirectoryClient.Lookup.NotFound -> DirectoryClient.Lookup.Found(DirectoryClient.Record(null, target.ocp, null, null, false, emptyList()))
            else -> l
        }
    }
}
