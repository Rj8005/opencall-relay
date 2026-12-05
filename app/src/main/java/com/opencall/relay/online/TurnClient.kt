package com.opencall.relay.online

import okhttp3.Request
import org.json.JSONObject

/** A2.5: short-lived TURN credentials from ocp-node (GET /turn-cred, X-SIG = Ed25519("turn:<ocp>:<ts>")) — pwa/ocp-turn.js. */
object TurnClient {
    class Server(val urls: List<String>, val username: String, val credential: String)
    private var cache: Pair<Server, Long>? = null

    fun fetch(account: AccountCrypto.AccountKey): Server? {
        cache?.let { (s, exp) -> if (System.currentTimeMillis() < exp - 5 * 60_000L) return s }
        val ts = System.currentTimeMillis() / 1000
        val req = Request.Builder().url(OcpHttp.NODE + "/turn-cred")
            .header("X-OCP", account.ocp.removePrefix("ocp:")).header("X-TS", ts.toString())
            .header("X-SIG", account.signB64("turn:${account.ocp}:$ts")).get().build()
        return try {
            OcpHttp.client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) {
                    OcpHttp.warnOnce("GET /turn-cred", "HTTP ${r.code}")
                    return null
                }
                val j = JSONObject(r.body?.string().orEmpty())
                val s = parse(j) ?: return null
                val ttl = j.optLong("ttl", 0L)
                cache = s to System.currentTimeMillis() + (if (ttl > 0) ttl else 600L) * 1000
                s
            }
        } catch (e: Exception) {
            OcpHttp.warnOnce("GET /turn-cred", e.javaClass.simpleName)
            null
        }
    }

    /** Validates the response like the PWA: 1..6 turn:/turns: urls, string username + credential. */
    fun parse(j: JSONObject): Server? {
        val list = when (val u = j.opt("urls")) {
            is String -> listOf(u)
            is org.json.JSONArray -> (0 until u.length()).map { u.optString(it) }
            else -> return null
        }
        val re = Regex("^turns?:\\S+$", RegexOption.IGNORE_CASE)
        if (list.isEmpty() || list.size > 6 || !list.all { re.matches(it) }) return null
        val user = j.optString("username")
        val cred = j.optString("credential")
        if (user.isEmpty() || cred.isEmpty()) return null
        return Server(list, user, cred)
    }
}
