package com.opencall.relay

/** Q5: what a release build may still write at warning/error level: no node ids, keys or free text. */
object LogSanitizer {
    private val HEX_ID = Regex("(?i)\\b[0-9a-f]{8,}\\b")
    private val QUOTED = Regex("\"[^\"]{1,200}\"")

    fun redact(msg: String): String = msg.replace(HEX_ID, "<id>").replace(QUOTED, "\"<text>\"").take(300)
}
