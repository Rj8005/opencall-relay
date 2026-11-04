package com.opencall.relay.share

import android.os.SystemClock
import android.util.Log
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Share OpenCall: a hand-rolled HTTP/1.1 server that serves exactly one file —
 * this app's own APK — plus a landing page and its hash. Bound to the hotspot
 * address only (never a wildcard), ephemeral port. GET and HEAD, exact-match
 * routes, single Range requests, Connection: close. No directory access and
 * no path parameters: any other target is a 404.
 *
 * [onClients] runs on worker threads, at most every [PROGRESS_NOTIFY_MS]
 * except for start/finish of a download, with a snapshot of every receiver
 * seen so far and the number of distinct receivers that completed the file.
 */
class ApkHttpServer(
    private val bindAddress: InetAddress,
    private val apk: ShareApkResult.Ready,
    private val onClients: (List<ClientProgress>, Int) -> Unit
) {

    companion object {
        private const val MAX_REQUEST_LINE_BYTES = 4 * 1024
        private const val MAX_HEADER_BYTES = 8 * 1024
        private const val READ_TIMEOUT_MS = 15_000
        private const val BUFFER_BYTES = 64 * 1024
        /** Concurrent APK downloads served at once; further requests get the 503 page. */
        private const val MAX_CONCURRENT_DOWNLOADS = 8
        private const val MAX_CONNECTIONS = 16
        private const val PROGRESS_NOTIFY_MS = 250L
        private const val LOG_INTERVAL_MS = 1_000L
        private const val STALL_TIMEOUT_MS = 20_000L
        private const val WATCHDOG_TICK_S = 5L
        private const val APK_MIME = "application/vnd.android.package-archive"
    }

    private class HttpError(val status: Int, val reason: String) : Exception(reason)

    /** One in-flight APK download, watched by the stall watchdog. */
    private class DownloadTrack(val socket: Socket, val ip: String, val total: Long) {
        @Volatile var lastProgressMs: Long = SystemClock.elapsedRealtime()
        @Volatile var sent: Long = 0L
    }

    private sealed class RangeResult {
        object Ignore : RangeResult()
        object Unsatisfiable : RangeResult()
        data class Satisfiable(val start: Long, val end: Long) : RangeResult()
    }

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    @Volatile private var running = false

    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "ShareHttp").apply { isDaemon = true }
    }
    private val openSockets: MutableSet<Socket> = Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())
    private val openConnections = AtomicInteger(0)
    private val downloadsInFlight = AtomicInteger(0)
    private val downloads = ConcurrentHashMap<Socket, DownloadTrack>()
    private val completedClients: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private var watchdog: ScheduledExecutorService? = null
    private val clients = ConcurrentHashMap<String, ClientProgress>()
    private val lastLogAtMs = ConcurrentHashMap<String, Long>()
    private var lastNotifyAtMs = 0L

    /** elapsedRealtime of the most recent request or streamed chunk. */
    @Volatile var lastActivityAtMs: Long = SystemClock.elapsedRealtime()
        private set

    val activeDownloads: Int get() = downloadsInFlight.get()

    /** Path of the APK route, e.g. /OpenCall-3.0.apk — safe characters only. */
    val apkPath: String = "/OpenCall-" + apk.versionName.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".apk"

    val port: Int get() = serverSocket?.localPort ?: -1

    /** Binds and starts accepting. Throws IOException if the bind fails. */
    fun start() {
        require(!bindAddress.isAnyLocalAddress) { "refusing to bind a wildcard address" }
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(bindAddress, 0), 16)
        serverSocket = ss
        running = true
        lastActivityAtMs = SystemClock.elapsedRealtime()
        Log.d("OFFTRACE", "SHARE: http listening port=${ss.localPort}")
        watchdog = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "ShareHttpWatchdog").apply { isDaemon = true }
        }.also { w ->
            w.scheduleWithFixedDelay({ checkStalls() }, WATCHDOG_TICK_S, WATCHDOG_TICK_S, TimeUnit.SECONDS)
        }
        acceptThread = Thread({
            while (running) {
                val s = try { ss.accept() } catch (e: IOException) { break }
                accepted(s)
            }
        }, "ShareHttpAccept").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        watchdog?.shutdownNow()
        watchdog = null
        downloads.clear()
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        openSockets.toList().forEach { try { it.close() } catch (_: Exception) {} }
        openSockets.clear()
        executor.shutdownNow()
        Log.d("OFFTRACE", "SHARE: http stopped")
    }

    private fun accepted(s: Socket) {
        if (openConnections.incrementAndGet() > MAX_CONNECTIONS) {
            openConnections.decrementAndGet()
            try { s.close() } catch (_: Exception) {}
            return
        }
        openSockets.add(s)
        try {
            executor.execute {
                try {
                    serve(s)
                } catch (e: Exception) {
                    Log.d("OFFTRACE", "SHARE: http connection ended ${e.javaClass.simpleName}")
                } finally {
                    openSockets.remove(s)
                    openConnections.decrementAndGet()
                    try { s.close() } catch (_: Exception) {}
                }
            }
        } catch (e: RejectedExecutionException) {
            openSockets.remove(s)
            openConnections.decrementAndGet()
            try { s.close() } catch (_: Exception) {}
        }
    }

    // ── request handling ────────────────────────────────────────────────────

    private fun serve(s: Socket) {
        s.soTimeout = READ_TIMEOUT_MS
        s.keepAlive = true
        val ip = s.inetAddress?.hostAddress ?: "unknown"
        lastActivityAtMs = SystemClock.elapsedRealtime()
        val input = BufferedInputStream(s.getInputStream(), 4096)
        val out = s.getOutputStream()
        try {
            val requestLine = readLine(input, MAX_REQUEST_LINE_BYTES, 414, "URI Too Long") ?: return
            var headerBytes = 0
            var rangeHeader: String? = null
            while (true) {
                val line = readLine(input, MAX_HEADER_BYTES, 431, "Request Header Fields Too Large") ?: break
                if (line.isEmpty()) break
                headerBytes += line.length + 2
                if (headerBytes > MAX_HEADER_BYTES) throw HttpError(431, "Request Header Fields Too Large")
                val colon = line.indexOf(':')
                if (colon > 0 && line.substring(0, colon).trim().equals("range", ignoreCase = true)) {
                    rangeHeader = line.substring(colon + 1).trim()
                }
            }
            val parts = requestLine.split(" ")
            if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) throw HttpError(400, "Bad Request")
            val method = parts[0]
            val target = parts[1]
            if (method != "GET" && method != "HEAD") {
                respondText(out, 405, "Method Not Allowed", "Only GET and HEAD are supported.", false, listOf("Allow: GET, HEAD"))
                logRequest(method, target, ip, 405)
                return
            }
            val headOnly = method == "HEAD"
            when (target) {
                "/" -> {
                    // A receiver that has only opened the page still counts as connected.
                    updateClient(ip, force = true) { it }
                    respond(out, 200, "OK", "text/html; charset=utf-8", landingPage(), headOnly, emptyList())
                    logRequest(method, target, ip, 200)
                }
                "/sha256" -> {
                    respondText(out, 200, "OK", apk.sha256Hex + "\n", headOnly, emptyList())
                    logRequest(method, target, ip, 200)
                }
                apkPath -> serveApk(s, out, ip, headOnly, rangeHeader, method, target)
                else -> {
                    respondText(out, 404, "Not Found", "Not found.", headOnly, emptyList())
                    logRequest(method, target.take(40), ip, 404)
                }
            }
        } catch (e: HttpError) {
            try {
                respondText(out, e.status, e.reason, e.reason, false, emptyList())
            } catch (_: Exception) {}
            Log.d("OFFTRACE", "SHARE: http error status=${e.status} from=$ip")
        }
    }

    /** Reads one CRLF/LF-terminated line; null at EOF before any byte. Over [max] bytes -> [HttpError]. */
    private fun readLine(input: InputStream, max: Int, errStatus: Int, errReason: String): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.setLength(sb.length - 1)
                return sb.toString()
            }
            sb.append(b.toChar())
            if (sb.length > max) throw HttpError(errStatus, errReason)
        }
    }

    private fun parseRange(header: String, size: Long): RangeResult {
        val h = header.trim()
        if (!h.regionMatches(0, "bytes=", 0, 6, ignoreCase = true)) return RangeResult.Ignore
        val spec = h.substring(6).trim()
        if (spec.contains(',')) return RangeResult.Ignore // multi-range: serve the whole file instead
        val dash = spec.indexOf('-')
        if (dash < 0) return RangeResult.Ignore
        val a = spec.substring(0, dash).trim()
        val b = spec.substring(dash + 1).trim()
        if (a.isEmpty()) {
            val n = b.toLongOrNull() ?: return RangeResult.Ignore
            if (n <= 0L) return RangeResult.Unsatisfiable
            val start = maxOf(0L, size - n)
            return RangeResult.Satisfiable(start, size - 1)
        }
        val start = a.toLongOrNull() ?: return RangeResult.Ignore
        if (start < 0L) return RangeResult.Ignore
        if (start >= size) return RangeResult.Unsatisfiable
        val end = if (b.isEmpty()) size - 1 else minOf(b.toLongOrNull() ?: return RangeResult.Ignore, size - 1)
        if (end < start) return RangeResult.Ignore
        return RangeResult.Satisfiable(start, end)
    }

    private fun serveApk(s: Socket, out: OutputStream, ip: String, headOnly: Boolean, rangeHeader: String?, method: String, target: String) {
        val size = apk.sizeBytes
        var start = 0L
        var end = size - 1
        var partial = false
        if (rangeHeader != null) {
            when (val r = parseRange(rangeHeader, size)) {
                RangeResult.Ignore -> {}
                RangeResult.Unsatisfiable -> {
                    respond(out, 416, "Range Not Satisfiable", "text/plain; charset=utf-8", "Range not satisfiable.".toByteArray(),
                        headOnly, listOf("Content-Range: bytes */$size"))
                    logRequest(method, target, ip, 416)
                    return
                }
                is RangeResult.Satisfiable -> { start = r.start; end = r.end; partial = true }
            }
        }
        val length = end - start + 1
        val headers = ArrayList<String>()
        headers.add("Accept-Ranges: bytes")
        headers.add("Content-Disposition: attachment; filename=\"${apkPath.substring(1)}\"")
        if (partial) headers.add("Content-Range: bytes $start-$end/$size")
        val status = if (partial) 206 else 200
        val reason = if (partial) "Partial Content" else "OK"

        if (headOnly) {
            writeHead(out, status, reason, APK_MIME, length, headers)
            out.flush()
            logRequest(method, target, ip, status)
            return
        }
        if (downloadsInFlight.incrementAndGet() > MAX_CONCURRENT_DOWNLOADS) {
            downloadsInFlight.decrementAndGet()
            respondText(out, 503, "Service Unavailable", "Too many downloads right now. Try again in a moment.", false, listOf("Retry-After: 5"))
            logRequest(method, target, ip, 503)
            return
        }
        var sent = 0L
        val track = DownloadTrack(s, ip, size)
        downloads[s] = track
        try {
            val raf = try {
                RandomAccessFile(apk.file, "r")
            } catch (e: IOException) {
                respondText(out, 500, "Internal Server Error", "The app file isn't available.", false, emptyList())
                logRequest(method, target, ip, 500)
                return
            }
            raf.use {
                if (it.length() != size) {
                    respondText(out, 500, "Internal Server Error", "The app file changed.", false, emptyList())
                    logRequest(method, target, ip, 500)
                    return
                }
                it.seek(start)
                writeHead(out, status, reason, APK_MIME, length, headers)
                logRequest(method, target, ip, status)
                updateClient(ip, force = true) { c ->
                    c.copy(bytesSent = start, totalBytes = size, active = true, completed = false)
                }
                val buf = ByteArray(BUFFER_BYTES)
                while (sent < length && running) {
                    val want = minOf(buf.size.toLong(), length - sent).toInt()
                    val n = it.read(buf, 0, want)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    sent += n
                    val nowMs = SystemClock.elapsedRealtime()
                    lastActivityAtMs = nowMs
                    val total = start + sent
                    track.sent = total
                    track.lastProgressMs = nowMs
                    updateClient(ip, force = false) { c -> c.copy(bytesSent = total) }
                    logChunkThrottled(ip, total, size)
                }
                out.flush()
            }
        } finally {
            downloads.remove(s)
            downloadsInFlight.decrementAndGet()
            val completed = start + sent >= size
            if (completed && completedClients.add(ip)) {
                Log.d("OFFTRACE", "SHARE: completed client=$ip total=${completedClients.size}")
            }
            updateClient(ip, force = true) { c -> c.copy(active = false, completed = completed || c.completed) }
            Log.d("OFFTRACE", "SHARE: download ended client=$ip sent=$sent of=$length complete=$completed")
        }
    }

    /** Watchdog tick: closes any download that wrote no bytes for [STALL_TIMEOUT_MS]. Closing the socket makes
     *  the blocked write throw, and serveApk's finally frees the download slot. */
    private fun checkStalls() {
        try {
            val now = SystemClock.elapsedRealtime()
            for (t in downloads.values.toList()) {
                if (now - t.lastProgressMs < STALL_TIMEOUT_MS) continue
                if (downloads.remove(t.socket) == null) continue
                Log.d("OFFTRACE", "SHARE: stalled client=${t.ip} sent=${t.sent}/${t.total}")
                try { t.socket.close() } catch (_: Exception) {}
            }
        } catch (e: Exception) {
            Log.w("OFFTRACE", "SHARE: watchdog tick failed ${e.javaClass.simpleName}")
        }
    }

    // ── responses ───────────────────────────────────────────────────────────

    private fun writeHead(out: OutputStream, status: Int, reason: String, contentType: String, length: Long, extra: List<String>) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(length).append("\r\n")
        sb.append("Connection: close\r\n")
        sb.append("Cache-Control: no-store\r\n")
        extra.forEach { sb.append(it).append("\r\n") }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
    }

    private fun respond(out: OutputStream, status: Int, reason: String, contentType: String, body: ByteArray, headOnly: Boolean, extra: List<String>) {
        writeHead(out, status, reason, contentType, body.size.toLong(), extra)
        if (!headOnly) out.write(body)
        out.flush()
    }

    private fun respondText(out: OutputStream, status: Int, reason: String, text: String, headOnly: Boolean, extra: List<String>) {
        respond(out, status, reason, "text/plain; charset=utf-8", text.toByteArray(Charsets.UTF_8), headOnly, extra)
    }

    private fun landingPage(): ByteArray {
        val mb = String.format(Locale.US, "%.1f MB", apk.sizeBytes / (1024.0 * 1024.0))
        val html = """<!doctype html>
<html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>OpenCall</title>
<style>
body{font-family:sans-serif;margin:0;padding:24px;background:#0f1419;color:#e8ecf0;line-height:1.45}
.card{max-width:480px;margin:0 auto}
h1{font-size:28px;margin:0 0 4px}
.meta{color:#9aa5b1;font-size:14px;margin-bottom:20px}
.btn{display:block;text-align:center;background:#f5a524;color:#1a1200;font-size:20px;font-weight:bold;padding:18px;border-radius:12px;text-decoration:none;margin:20px 0}
ol{padding-left:20px}li{margin:8px 0}
.hash{font-family:monospace;font-size:12px;word-break:break-all;color:#9aa5b1}
.note{color:#9aa5b1;font-size:14px;margin-top:20px}
</style></head><body><div class="card">
<h1>OpenCall</h1>
<div class="meta">Version ${apk.versionName} &middot; $mb</div>
<a class="btn" href="$apkPath" download>Download OpenCall</a>
<ol>
<li>Allow your browser to install apps when asked.</li>
<li>Tap the downloaded file.</li>
<li>Tap Install.</li>
</ol>
<div class="note">After installing, open OpenCall → Settings → Share OpenCall to pass it on.</div>
<div class="note">This app is for Android phones only.</div>
<div class="note">SHA-256 of the file (compare with the sharing phone):</div>
<div class="hash">${apk.sha256Hex}</div>
</div></body></html>"""
        return html.toByteArray(Charsets.UTF_8)
    }

    // ── bookkeeping ─────────────────────────────────────────────────────────

    private fun logRequest(method: String, target: String, ip: String, status: Int) {
        Log.d("OFFTRACE", "SHARE: http $method $target from=$ip status=$status")
    }

    private fun logChunkThrottled(ip: String, sent: Long, total: Long) {
        val now = SystemClock.elapsedRealtime()
        val last = lastLogAtMs[ip] ?: 0L
        if (now - last < LOG_INTERVAL_MS) return
        lastLogAtMs[ip] = now
        Log.d("OFFTRACE", "SHARE: client=$ip sent=$sent/$total")
    }

    private fun updateClient(ip: String, force: Boolean, change: (ClientProgress) -> ClientProgress) {
        val now = SystemClock.elapsedRealtime()
        clients.compute(ip) { _, existing ->
            change(existing ?: ClientProgress(ip, 0L, apk.sizeBytes, active = false, completed = false, lastSeenMs = now))
                .copy(lastSeenMs = now)
        }
        notifyClients(force)
    }

    private fun notifyClients(force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        synchronized(this) {
            if (!force && now - lastNotifyAtMs < PROGRESS_NOTIFY_MS) return
            lastNotifyAtMs = now
        }
        onClients(clients.values.sortedBy { it.id }, completedClients.size)
    }
}
