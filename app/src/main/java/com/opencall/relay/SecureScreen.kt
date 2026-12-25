package com.opencall.relay

import android.view.Window
import android.view.WindowManager

/** Blocks screenshots, screen recording and the recents thumbnail on screens that show a key, a join code or recovery words. */
object SecureScreen {
    /** Release builds only, so debug builds can still be screenshotted while testing. */
    fun enabled(debugBuild: Boolean): Boolean = !debugBuild

    fun apply(window: Window?) {
        if (enabled(BuildConfig.DEBUG)) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
}
