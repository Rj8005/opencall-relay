package com.opencall.relay.push

/**
 * A2.4: FCM data messages are `{kind:"call"|"msg", id}` — never content. Pure parse so it is unit-testable; anything
 * else (unknown kind, missing/odd id) is ignored.
 */
sealed class PushEvent {
    abstract val id: String
    data class Call(override val id: String) : PushEvent()
    data class Msg(override val id: String) : PushEvent()

    companion object {
        private val ID_RE = Regex("^[A-Za-z0-9_:.-]{1,80}$")
        fun parse(data: Map<String, String>): PushEvent? {
            val id = data["id"] ?: return null
            if (!ID_RE.matches(id)) return null
            return when (data["kind"]) {
                "call" -> Call(id)
                "msg" -> Msg(id)
                else -> null
            }
        }
    }
}
