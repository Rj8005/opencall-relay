package com.opencall.relay.share

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

/**
 * Share OpenCall: the system share-sheet fallback. A Ready install gets its
 * APK copied to cacheDir/share/ and attached via [ShareFileProvider]; a split
 * install (or an unreadable file) gets a text-only message instead, since
 * base.apk alone would not install on another phone.
 */
object ShareEntry {

    private const val SHARE_DIR = "share"
    private const val APK_MIME = "application/vnd.android.package-archive"
    private const val COPY_BUFFER_BYTES = 64 * 1024

    /** Flip to true once OpenCall has a live Play listing; until then the text-only fallback links nowhere. */
    private const val PLAY_LISTING_LIVE = false

    fun shareViaSheet(context: Context) {
        val appContext = context.applicationContext
        val main = Handler(Looper.getMainLooper())
        Toast.makeText(context, "Preparing the app file…", Toast.LENGTH_SHORT).show()
        Thread({
            val intent: Intent? = when (val result = ShareApkPreparer.prepareBlocking(appContext)) {
                is ShareApkResult.Ready -> try {
                    buildApkIntent(appContext, result)
                } catch (e: Exception) {
                    Log.w("OFFTRACE", "SHARE: sheet copy failed ${e.javaClass.simpleName}:${e.message}")
                    null
                }
                ShareApkResult.Split -> {
                    Log.d("OFFTRACE", "SHARE: sheet text-only reason=split_install")
                    buildTextIntent(appContext, "OpenCall can't send its file from this install.")
                }
                is ShareApkResult.Failed -> {
                    Log.d("OFFTRACE", "SHARE: sheet text-only reason=apk_unreadable")
                    buildTextIntent(appContext, "OpenCall couldn't read its own file.")
                }
            }
            main.post {
                if (intent == null) {
                    Toast.makeText(context, "Couldn't prepare the app file", Toast.LENGTH_LONG).show()
                    return@post
                }
                val chooser = Intent.createChooser(intent, "Share OpenCall")
                if (context !is android.app.Activity) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    context.startActivity(chooser)
                    Log.d("OFFTRACE", "SHARE: sheet launched")
                } catch (e: Exception) {
                    Log.w("OFFTRACE", "SHARE: sheet launch failed ${e.javaClass.simpleName}:${e.message}")
                    Toast.makeText(context, "No app available to share with", Toast.LENGTH_LONG).show()
                }
            }
        }, "ShareSheetPrepare").start()
    }

    private fun buildApkIntent(context: Context, ready: ShareApkResult.Ready): Intent {
        val dir = File(context.cacheDir, SHARE_DIR).apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val target = File(dir, "OpenCall-${ready.versionName}.apk")
        ready.file.inputStream().use { input ->
            target.outputStream().use { output ->
                val buf = ByteArray(COPY_BUFFER_BYTES)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    output.write(buf, 0, n)
                }
            }
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.share", target)
        Log.d("OFFTRACE", "SHARE: sheet copy ready size=${target.length()} name=${target.name}")
        return Intent(Intent.ACTION_SEND).apply {
            type = APK_MIME
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "OpenCall ${ready.versionName}")
            putExtra(Intent.EXTRA_TEXT, "OpenCall ${ready.versionName}")
            clipData = ClipData.newRawUri("OpenCall", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun buildTextIntent(context: Context, lead: String): Intent =
        Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(
                Intent.EXTRA_TEXT,
                if (PLAY_LISTING_LIVE) {
                    "$lead Install OpenCall from Google Play instead: " +
                        "https://play.google.com/store/apps/details?id=${context.packageName}"
                } else {
                    "$lead OpenCall is not on Google Play yet — ask the sender to share the installer in person."
                }
            )
        }
}
