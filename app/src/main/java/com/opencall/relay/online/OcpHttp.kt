package com.opencall.relay.online

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * B2: the two HTTP APIs the account talks to.
 *  - ocp-node (https://node.opencall.space): directory + push + twin, Ed25519-authenticated per request.
 *  - the signal server's HTTP base (https://signal.opencall.space): the password vault (the /vault endpoints).
 * Every call degrades gracefully: the endpoint may not be deployed yet, so a failure is logged ONCE per path and
 * returned as an [Result] error — never thrown into the UI.
 */
object OcpHttp {
    const val NODE = "https://node.opencall.space"
    const val SIGNAL_HTTP = "https://signal.opencall.space"
    const val SIGNAL_WS = "wss://signal.opencall.space"
    private val JSON = "application/json".toMediaType()
    private val warned = ConcurrentHashMap.newKeySet<String>()

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).writeTimeout(10, TimeUnit.SECONDS).build()

    data class Result(val status: Int, val body: JSONObject?, val error: String? = null) {
        val ok: Boolean get() = status in 200..299
    }

    fun warnOnce(key: String, msg: String) { if (warned.add(key)) Log.w("OcpHttp", "$key unavailable: $msg") }

    /** Authenticated request to ocp-node (S10): Authorization: OCP-Sig ocp=<ocp>,ts=<ms>,sig=<base64> over
     *  "<METHOD>\n<path?query>\n<ts>\n<sha256hex(body)>". [path] includes the query string. */
    fun nodeAuthed(account: AccountCrypto.AccountKey, method: String, path: String, bodyJson: String?): Result {
        val body = bodyJson ?: ""
        val req = Request.Builder().url(NODE + path)
            .header("Authorization", AccountCrypto.authHeader(account, method, path, body))
            .method(method, if (method == "GET") null else body.toRequestBody(JSON)).build()
        return exec(req, "$method $path")
    }

    fun nodeGet(path: String): Result = exec(Request.Builder().url(NODE + path).get().build(), "GET $path")

    fun vaultPost(path: String, body: JSONObject): Result =
        exec(Request.Builder().url(SIGNAL_HTTP + path).post(body.toString().toRequestBody(JSON)).build(), "POST $path")

    private fun exec(req: Request, label: String): Result = if (!com.opencall.relay.LaunchFlags.mayUseDirectory()) Result(0, null, "disabled") else try {
        client.newCall(req).execute().use { r ->
            val text = r.body?.string().orEmpty()
            val json = try { if (text.isNotEmpty()) JSONObject(text) else null } catch (_: Exception) { null }
            Result(r.code, json, json?.optString("error")?.takeIf { it.isNotEmpty() })
        }
    } catch (e: Exception) {
        warnOnce(label, e.javaClass.simpleName)
        Result(0, null, "network")
    }
}
