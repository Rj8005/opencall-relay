package com.opencall.relay.share

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/** Outcome of [ShareApkPreparer.prepareBlocking]. */
sealed class ShareApkResult {
    /** [file] is this app's own installed base APK, streamed in place — never copied for the hotspot path. */
    data class Ready(
        val file: File,
        val sizeBytes: Long,
        val sha256Hex: String,
        val versionName: String,
        val versionCode: Long
    ) : ShareApkResult()

    /** This install is split (splitSourceDirs non-empty): base.apk alone would not install elsewhere. */
    object Split : ShareApkResult()

    /** The APK file could not be read. */
    data class Failed(val reason: String) : ShareApkResult()
}

/**
 * Share OpenCall: locates this app's own APK and hashes it. Reads
 * applicationInfo.sourceDir/splitSourceDirs; the SHA-256 is computed off the
 * main thread and cached by path+size+lastModified so reopening the screen
 * doesn't re-hash ~50 MB.
 */
object ShareApkPreparer {

    private const val HASH_BUFFER_BYTES = 64 * 1024

    private data class CacheKey(val path: String, val size: Long, val modified: Long)
    private data class CacheEntry(val key: CacheKey, val result: ShareApkResult.Ready)

    @Volatile private var cached: CacheEntry? = null

    /** Blocking — call from a background thread only. */
    fun prepareBlocking(context: Context): ShareApkResult {
        val ctx = context.applicationContext
        val info = ctx.applicationInfo
        val splits = info.splitSourceDirs
        if (splits != null && splits.isNotEmpty()) {
            Log.d("OFFTRACE", "SHARE: apk split install splits=${splits.size} — cannot serve base.apk alone")
            return ShareApkResult.Split
        }
        val file = File(info.sourceDir)
        if (!file.isFile || !file.canRead()) {
            Log.w("OFFTRACE", "SHARE: apk unreadable path=${file.name}")
            return ShareApkResult.Failed("The app file couldn't be read.")
        }
        val key = CacheKey(file.absolutePath, file.length(), file.lastModified())
        cached?.let { if (it.key == key) return it.result }
        return try {
            val pkg = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            val hash = sha256Hex(file)
            val ready = ShareApkResult.Ready(
                file = file,
                sizeBytes = file.length(),
                sha256Hex = hash,
                versionName = pkg.versionName ?: "",
                versionCode = PackageInfoCompat.getLongVersionCode(pkg)
            )
            cached = CacheEntry(key, ready)
            Log.d("OFFTRACE", "SHARE: apk ready size=${ready.sizeBytes} sha256=${hash.take(12)} v=${ready.versionName}")
            ready
        } catch (e: PackageManager.NameNotFoundException) {
            Log.w("OFFTRACE", "SHARE: apk prepare failed ${e.javaClass.simpleName}")
            ShareApkResult.Failed("The app file couldn't be read.")
        } catch (e: Exception) {
            Log.w("OFFTRACE", "SHARE: apk prepare failed ${e.javaClass.simpleName}:${e.message}")
            ShareApkResult.Failed("The app file couldn't be read.")
        }
    }

    /** Hashes on a background thread; [onResult] runs on the main thread. */
    fun prepare(context: Context, onResult: (ShareApkResult) -> Unit) {
        val appContext = context.applicationContext
        val main = Handler(Looper.getMainLooper())
        Thread({
            val result = prepareBlocking(appContext)
            main.post { onResult(result) }
        }, "ShareApkPrepare").start()
    }

    private fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(HASH_BUFFER_BYTES)
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
