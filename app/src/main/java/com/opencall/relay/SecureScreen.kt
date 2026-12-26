package com.opencall.relay

import android.view.Window
import android.view.WindowManager

/** Blocks screenshots, screen recording and the recents thumbnail on screens that show a key, a join code or recovery words. */
object SecureScreen {
    /** Release builds only, so debug builds can still be screenshotted while testing. */
    fun enabled(debugBuild: Boolean): Boolean = !debugBuild

    fun apply(window: Window?) = set(window, true)

    /** For a window that shows a sensitive screen only some of the time, such as a tab. */
    fun set(window: Window?, sensitive: Boolean) {
        if (!enabled(BuildConfig.DEBUG)) return
        if (sensitive) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
}
