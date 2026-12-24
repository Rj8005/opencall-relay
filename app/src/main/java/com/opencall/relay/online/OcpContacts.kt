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

    /** S12 parse result: at least one of [ocp] / [username] is set. */
    data class Parsed(val ocp: String?, val username: String?)

    private val OCP_RE = Regex("^ocp:[0-9a-f]{64}$", RegexOption.IGNORE_CASE)
    private val NAME_RE = Regex("^[a-z0-9_]{3,20}$")

    /** S12 writer: "ocp://contact?o=<ocp>&u=<username>" — no keys (the reader resolves them through the directory). `u` is left out
     *  when there is no valid username. Same bytes as pwa/ocp-route.js contactLink (the ocp is percent-encoded, so "ocp%3A…"). */
    fun contactLink(ocp: String, username: String?): String? {
        if (!OCP_RE.matches(ocp)) return null
        val u = username?.trim()?.trimStart('@')?.lowercase()
        return "ocp://contact?o=" + java.net.URLEncoder.encode(ocp.lowercase(), "UTF-8") +
            (if (u != null && NAME_RE.matches(u)) "&u=" + java.net.URLEncoder.encode(u, "UTF-8") else "")
    }

    /** Same rules as pwa/ocp-route.js parseContact: S12, plus the older formats https://<host>/?add=<@name|ocp>,
     *  https://<host>/u/<name>, a bare "ocp:<64 hex>", "@name" or "name". Null when nothing usable. */
    /** Q3: a contact link / QR / typed address is never longer than this; anything bigger is rejected unread. */
    const val MAX_LINK_CHARS = 512

    fun parseContact(raw: String): Parsed? {
        if (raw.length > MAX_LINK_CHARS * 4) return null
        var s = raw.trim()
        if (s.length > MAX_LINK_CHARS) return null
        if (s.regionMatches(0, "ocp://contact?", 0, 14, ignoreCase = true)) {
            val q = queryMap(s.substring(14))
            val o = (q["o"] ?: "").trim().lowercase()
            val u = (q["u"] ?: "").trimStart('@').trim().lowercase()
            val ocp = o.takeIf { OCP_RE.matches(it) }
            val name = u.takeIf { NAME_RE.matches(it) }
            return if (ocp != null || name != null) Parsed(ocp, name) else null
        }
        if (s.startsWith("http://", true) || s.startsWith("https://", true)) {
            s = try {
                val uri = java.net.URI(s)
                val add = queryMap(uri.rawQuery ?: "")["add"]
                val p = Regex("^/u/([a-z0-9_]{3,20})/?$", RegexOption.IGNORE_CASE).find(uri.path ?: "")
                add ?: p?.groupValues?.get(1) ?: ""
            } catch (_: Exception) { return null }
        }
        s = s.trim()
        if (OCP_RE.matches(s)) return Parsed(s.lowercase(), null)
        val name = s.trimStart('@').lowercase()
        return if (NAME_RE.matches(name)) Parsed(null, name) else null
    }

    private fun queryMap(q: String): Map<String, String> = q.split('&').filter { it.contains('=') }.mapNotNull {
        val i = it.indexOf('=')
        try { java.net.URLDecoder.decode(it.substring(0, i), "UTF-8") to java.net.URLDecoder.decode(it.substring(i + 1), "UTF-8") }
        catch (_: IllegalArgumentException) { null }               // Q3: a malformed %-escape drops that pair, never crashes the scan
    }.toMap()

    /** "@alice", "alice", "ocp:<64hex>", an S12 link, or any older link/QR format (an "ocp:<64hex>" inside other text still counts). */
    fun parseTarget(raw: String): Target? {
        if (raw.length > MAX_LINK_CHARS * 4) return null
        val s = raw.trim()
        if (s.length > MAX_LINK_CHARS) return null
        parseContact(s)?.let { p -> p.ocp?.let { return Target.Address(it) }; p.username?.let { return Target.Username(it) } }
        Regex("ocp:([0-9a-fA-F]{64})").find(s)?.let { return Target.Address("ocp:" + it.groupValues[1].lowercase()) }
        val u = AccountCrypto.normalizeUsername(s)
        return if (AccountCrypto.isValidUsername(u)) Target.Username(u) else null
    }

    /** The text encoded in "my address" QR codes: the S12 link. */
    fun addressLink(ocp: String, username: String? = null): String = contactLink(ocp, username) ?: ocp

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
