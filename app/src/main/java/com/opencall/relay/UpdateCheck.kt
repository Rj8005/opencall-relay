package com.opencall.relay

import org.json.JSONObject

/**
 * L3: "is a newer build published?" One HTTPS GET of [LegalLinks.VERSION_JSON], short timeouts, 4 KB cap, every failure silent.
 * Never downloads or installs anything: the banner only links to the download page.
 */
object UpdateCheck {
    data class Info(val versionCode: Int, val versionName: String?)

    /** Pure: null for anything that is not a JSON object with a positive integer versionCode. */
    fun parse(body: String?): Info? {
        if (body == null || body.length > 4096) return null
        return try {
            val j = JSONObject(body)
            val code = j.optInt("versionCode", -1)
            if (code <= 0) null else Info(code, j.optString("versionName").takeIf { it.length in 1..32 })
        } catch (_: Exception) { null }
    }

    fun isNewer(info: Info?, installedCode: Int) = info != null && info.versionCode > installedCode

    /** Blocking; call off the main thread. */
    fun fetch(url: String = LegalLinks.VERSION_JSON): Info? = try {
        val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 3_000; c.readTimeout = 3_000; c.instanceFollowRedirects = false
        c.requestMethod = "GET"
        if (c.responseCode != 200) null else c.inputStream.use { ins ->
            val buf = ByteArray(4097); var n = 0
            while (n < buf.size) { val r = ins.read(buf, n, buf.size - n); if (r < 0) break; n += r }
            parse(if (n > 4096) null else String(buf, 0, n, Charsets.UTF_8))
        }
    } catch (_: Exception) { null }
}
