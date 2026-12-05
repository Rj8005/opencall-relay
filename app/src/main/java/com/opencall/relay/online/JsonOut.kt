package com.opencall.relay.online

/**
 * B2: JSON serialization that matches JavaScript's `JSON.stringify` for the shapes the signal server signs over
 * (insertion-ordered objects, strings, numbers, booleans, null, arrays). The server verifies a message's `signature`
 * by re-stringifying the PARSED message without the signature field, so the sender must (a) keep key order and
 * (b) escape exactly like JS. org.json does neither.
 */
object JsonOut {
    fun stringify(v: Any?): String = StringBuilder().also { write(it, v) }.toString()

    private fun write(sb: StringBuilder, v: Any?) {
        when (v) {
            null -> sb.append("null")
            is String -> quote(sb, v)
            is Boolean -> sb.append(if (v) "true" else "false")
            is Int, is Long, is Short, is Byte -> sb.append(v.toString())
            is Double -> sb.append(if (v == Math.rint(v) && Math.abs(v) < 1e15) v.toLong().toString() else v.toString())
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, value) in v) {
                    if (value == Undefined) continue
                    if (!first) sb.append(',')
                    first = false
                    quote(sb, k.toString()); sb.append(':'); write(sb, value)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (e in v) { if (!first) sb.append(','); first = false; write(sb, e) }
                sb.append(']')
            }
            else -> quote(sb, v.toString())
        }
    }

    /** Skip a key entirely (JS drops `undefined` properties). */
    object Undefined

    private fun quote(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000c' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        sb.append('"')
    }

    /** Build a signed envelope: signs `stringify(fields)` (no signature key) and returns stringify(fields + signature). */
    fun signed(fields: LinkedHashMap<String, Any?>, sign: (String) -> String): String {
        val sig = sign(stringify(fields))
        return stringify(LinkedHashMap(fields).also { it["signature"] = sig })
    }
}
