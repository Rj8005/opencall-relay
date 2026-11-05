package com.opencall.relay.vectors

import java.io.File

/** Shared by the vector-generating tests: deterministic JSON text (insertion order, 2-space indent, LF) and the
 *  docs/vectors output folder. */
object VectorFiles {
    fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

    fun dir(): File {
        var d: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d != null) {
            if (File(d, "docs/ocp-wire-v3.md").exists() || File(d, "docs/ocp-ble-link-v1.md").exists()) {
                return File(d, "docs/vectors").also { it.mkdirs() }
            }
            d = d.parentFile
        }
        error("repo root (with docs/) not found from ${System.getProperty("user.dir")}")
    }

    fun write(name: String, root: Any?) {
        val sb = StringBuilder()
        render(sb, root, 0)
        sb.append('\n')
        File(dir(), name).writeBytes(sb.toString().toByteArray(Charsets.UTF_8))
    }

    private fun indent(sb: StringBuilder, n: Int) {
        repeat(n) { sb.append("  ") }
    }

    private fun render(sb: StringBuilder, v: Any?, level: Int) {
        when (v) {
            null -> sb.append("null")
            is Boolean, is Int, is Long -> sb.append(v.toString())
            is String -> quote(sb, v)
            is Map<*, *> -> {
                if (v.isEmpty()) { sb.append("{}"); return }
                sb.append("{\n")
                var first = true
                for ((k, value) in v) {
                    if (!first) sb.append(",\n")
                    first = false
                    indent(sb, level + 1)
                    quote(sb, k.toString())
                    sb.append(": ")
                    render(sb, value, level + 1)
                }
                sb.append('\n')
                indent(sb, level)
                sb.append('}')
            }
            is List<*> -> {
                if (v.isEmpty()) { sb.append("[]"); return }
                sb.append("[\n")
                v.forEachIndexed { i, value ->
                    if (i > 0) sb.append(",\n")
                    indent(sb, level + 1)
                    render(sb, value, level + 1)
                }
                sb.append('\n')
                indent(sb, level)
                sb.append(']')
            }
            else -> error("unsupported json value ${v.javaClass}")
        }
    }

    private fun quote(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\n' -> sb.append("\\n")
                c < ' ' || c.code > 0x7e -> sb.append("\\u%04x".format(c.code))
                else -> sb.append(c)
            }
        }
        sb.append('"')
    }
}
