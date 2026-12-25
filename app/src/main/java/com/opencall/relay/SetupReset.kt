package com.opencall.relay

/**
 * "Change account" restarts onboarding. MainActivity is exported, so in release the intent extra alone is not enough:
 * the request must also have been made inside this process.
 */
object SetupReset {
    @Volatile private var requested = false
    fun request() { requested = true }

    fun honour(extraSet: Boolean, debugBuild: Boolean): Boolean {
        val own = requested
        requested = false
        return extraSet && (debugBuild || own)
    }
}
