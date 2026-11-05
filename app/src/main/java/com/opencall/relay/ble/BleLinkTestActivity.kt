package com.opencall.relay.ble

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Developer tool for measuring the BLE L2CAP link (see [BleLinkManager]). Host or Join, watch the live link
 * status, and run a test that measures round-trip time, goodput at four offered rates and the queue it builds,
 * plus the number of links a host can hold at once. Nothing here is part of the OCP wire.
 *
 * PRIVATE TEST MESSAGES, carried inside the SecureLink plaintext stream. A stream needs framing, so each message
 * is `[2B BE length of what follows][1B type][payload]`:
 *   PING   (1): `[seq 4B][sendNanos 8B][padding]`
 *   PONG   (2): the first 12 bytes of the PING or DATA being answered (so the sender gets its own seq and clock back)
 *   DATA   (3): `[seq 4B][sendNanos 8B][kind 1B: 0 audio, 1 video][padding]`; every DATA is answered with a PONG
 *   REPORT (4): UTF-8 text, the sender's test results for the other screen
 * Delay figures are half the echoed round trip (the two phones' clocks aren't synchronised) and include the time
 * a message sat in the sender's own queue, which is what a call would feel.
 */
class BleLinkTestActivity : AppCompatActivity() {

    companion object {
        private const val MSG_PING = 1
        private const val MSG_PONG = 2
        private const val MSG_DATA = 3
        private const val MSG_REPORT = 4
        private const val MAX_MESSAGE = 8_192
        private const val PING_COUNT = 100
        private const val PING_PAYLOAD = 32
        private const val PING_TIMEOUT_MS = 2_000L
        private const val PING_SPACING_MS = 50L
        private const val STEP_MS = 8_000L
        private const val TICK_MS = 20L
        private const val AUDIO_PAYLOAD = 60
        private const val VIDEO_PAYLOAD = 1_200
        private const val AUDIO_PER_SEC = 50
        private const val QUEUE_LIMIT_SECONDS = 2
        private const val DRAIN_WAIT_MS = 5_000L
        private const val ACK_GRACE_MS = 1_500L
        private val STEP_KBPS = intArrayOf(50, 100, 200, 400)
    }

    private class Palette {
        val bg = 0xFF14171c.toInt()
        val raised = 0xFF232932.toInt()
        val accent = 0xFFEF9F27.toInt()
        val onAccent = 0xFF412402.toInt()
        val text = 0xFFdbe3ec.toInt()
        val muted = 0xFF8b96a5.toInt()
    }

    private val palette = Palette()
    private var density = 1f

    private lateinit var manager: BleLinkManager
    private val sessions = ConcurrentHashMap<String, LinkSession>()
    private val seqCounter = AtomicInteger(1)
    private val testRunning = AtomicBoolean(false)
    @Volatile private var testCancel = false

    private lateinit var roleText: TextView
    private lateinit var stateText: TextView
    private lateinit var linksText: TextView
    private lateinit var resultText: TextView
    private lateinit var resultScroll: ScrollView
    private lateinit var hostButton: Button
    private lateinit var joinButton: Button
    private lateinit var stopButton: Button
    private lateinit var runButton: Button

    private var pendingRole: BleLinkManager.Role? = null

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val required = requiredPermissions()
        val denied = required.filter { result[it] == false || ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        val role = pendingRole
        pendingRole = null
        if (denied.isNotEmpty()) {
            appendResult("permission denied: ${denied.joinToString { it.substringAfterLast('.') }}")
        } else if (role != null) {
            startRole(role)
        }
    }

    private val managerListener = object : BleLinkManager.Listener {
        override fun onSnapshot(snapshot: BleLinkManager.Snapshot) {
            runOnUiThread { renderSnapshot(snapshot) }
        }

        override fun onLinkUp(streams: BleLinkStreams, outbound: Boolean) {
            val session = LinkSession(streams)
            sessions[streams.remoteToken] = session
            appendResult("link up with ${shortId(streams.remoteNodeId)} (${if (outbound) "joined" else "accepted"})")
        }

        override fun onLinkDown(remoteToken: String, remoteNodeId: Long?, reason: String) {
            sessions.remove(remoteToken)?.shutdown()
            appendResult("link down ${shortId(remoteNodeId)}: $reason")
        }

        override fun onError(reason: String) {
            appendResult("error: $reason")
            runOnUiThread { Toast.makeText(this@BleLinkTestActivity, reason, Toast.LENGTH_LONG).show() }
        }
    }

    // ── lifecycle ───────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        density = resources.displayMetrics.density
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        manager = BleLinkManager(this, OfflineSecureLinkIdentity(this))
        manager.setListener(managerListener)
        setContentView(buildUi())
        renderSnapshot(manager.snapshot())
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            appendResult("Bluetooth LE links need Android 10 or newer; this phone can't run the test.")
            hostButton.isEnabled = false
            joinButton.isEnabled = false
        }
    }

    override fun onDestroy() {
        if (isFinishing) {
            testCancel = true
            manager.setListener(null)
            manager.stop("test screen closed")
            sessions.values.forEach { it.shutdown() }
            sessions.clear()
        }
        super.onDestroy()
    }

    // ── UI ──────────────────────────────────────────────────────────────────

    private fun dp(v: Int) = (v * density).toInt()

    private fun buildUi(): View {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(16))
        }
        column.addView(label("Bluetooth link test", 22f, palette.text, bold = true))
        column.addView(label("Developer tool: measures the BLE link. Not part of the call path.", 13f, palette.muted))
        roleText = label("Role: idle", 15f, palette.text).apply { setPadding(0, dp(12), 0, 0) }
        stateText = label("State: idle", 14f, palette.muted)
        linksText = label("Links: none", 14f, palette.text)
        column.addView(roleText)
        column.addView(stateText)
        column.addView(linksText)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        hostButton = button("Host", true) { requestStart(BleLinkManager.Role.HOST) }
        joinButton = button("Join", true) { requestStart(BleLinkManager.Role.JOIN) }
        stopButton = button("Stop", false) { stopEverything() }
        listOf(hostButton, joinButton, stopButton).forEachIndexed { i, b ->
            row.addView(b, LinearLayout.LayoutParams(0, dp(48), 1f).apply { if (i > 0) leftMargin = dp(8) })
        }
        column.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })

        runButton = button("Run test", true) { runTestClicked() }
        column.addView(runButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { topMargin = dp(8) })

        resultText = label("", 12f, palette.text).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(palette.raised) }
        }
        resultScroll = ScrollView(this).apply { addView(resultText) }
        column.addView(resultScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(12) })

        return LinearLayout(this).apply {
            setBackgroundColor(palette.bg)
            orientation = LinearLayout.VERTICAL
            addView(column, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
    }

    private fun label(text: String, sizeSp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(2), 0, dp(2))
    }

    private fun button(text: String, filled: Boolean, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        textSize = 15f
        stateListAnimator = null
        setTextColor(if (filled) palette.onAccent else palette.accent)
        background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            if (filled) setColor(palette.accent) else { setColor(Color.TRANSPARENT); setStroke(dp(2), palette.accent) }
        }
        setOnClickListener { onClick() }
    }

    private fun renderSnapshot(s: BleLinkManager.Snapshot) {
        roleText.text = "Role: ${s.role.name.lowercase()}"
        stateText.text = "State: ${s.state}"
        linksText.text = if (s.links.isEmpty()) "Links: none (max seen ${s.maxLinksSeen})" else
            "Links: ${s.links.size} (max seen ${s.maxLinksSeen})\n" +
                s.links.joinToString("\n") { "  ${shortId(it.nodeId)}  ${it.rssi?.let { r -> "$r dBm" } ?: "rssi n/a"}" }
        val idle = s.role == BleLinkManager.Role.NONE && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        hostButton.isEnabled = idle
        joinButton.isEnabled = idle
        stopButton.isEnabled = s.role != BleLinkManager.Role.NONE
    }

    private fun appendResult(line: String) {
        Log.d("OFFTRACE", "BLE: test $line")
        runOnUiThread {
            resultText.append(line + "\n")
            resultScroll.post { resultScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun shortId(id: Long?): String = if (id == null) "?" else String.format("%016x", id).takeLast(6)

    // ── permissions ─────────────────────────────────────────────────────────

    private fun requiredPermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun isLocationEnabled(): Boolean {
        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) lm.isLocationEnabled else true
    }

    private fun requestStart(role: BleLinkManager.Role) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && !isLocationEnabled()) {
            appendResult("turn Location on: Android needs it for Bluetooth scanning on this version")
            return
        }
        val wanted = requiredPermissions() +
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList())
        val missing = wanted.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            startRole(role)
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Bluetooth link test")
            .setMessage("This developer tool needs Bluetooth (and, on older Android, Location) access to find and talk to nearby phones.")
            .setPositiveButton("Continue") { _, _ ->
                pendingRole = role
                permissionLauncher.launch(missing.toTypedArray())
            }
            .setNegativeButton("Not now", null)
            .show()
    }

    private fun startRole(role: BleLinkManager.Role) {
        resultText.text = ""
        when (role) {
            BleLinkManager.Role.HOST -> manager.startHosting(maxLinks = 7)
            BleLinkManager.Role.JOIN -> manager.startJoining()
            BleLinkManager.Role.NONE -> {}
        }
    }

    private fun stopEverything() {
        testCancel = true
        manager.stop("stopped by user")
        sessions.values.forEach { it.shutdown() }
        sessions.clear()
    }

    // ── link session: framing, send queue, echo ─────────────────────────────

    private inner class LinkSession(val streams: BleLinkStreams) {
        private val queue = LinkedBlockingQueue<ByteArray>()
        val queuedBytes = AtomicInteger(0)
        val writtenBytes = AtomicLong(0)
        val rttNs = ConcurrentHashMap<Int, Long>()
        @Volatile var closed = false
        private val din = DataInputStream(streams.input)
        private val writer: Thread
        private val reader: Thread

        init {
            streams.queueDepthProvider = { queuedBytes.get() }
            writer = Thread({ writeLoop() }, "BleTestWriter").apply { isDaemon = true; start() }
            reader = Thread({ readLoop() }, "BleTestReader").apply { isDaemon = true; start() }
        }

        fun send(type: Int, payload: ByteArray) {
            if (closed) return
            val frame = ByteBuffer.allocate(2 + 1 + payload.size)
                .putShort((1 + payload.size).toShort()).put(type.toByte()).put(payload).array()
            queuedBytes.addAndGet(frame.size)
            queue.put(frame)
        }

        private fun writeLoop() {
            try {
                while (!closed) {
                    val frame = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                    streams.output.write(frame)
                    streams.output.flush()
                    writtenBytes.addAndGet(frame.size.toLong())
                    queuedBytes.addAndGet(-frame.size)
                }
            } catch (e: IOException) {
                if (!closed) streams.close("write failed: ${e.message}")
            } catch (e: InterruptedException) {
                // shutting down
            }
        }

        private fun readLoop() {
            try {
                while (!closed) {
                    val len = din.readUnsignedShort()
                    if (len < 1 || len > MAX_MESSAGE) {
                        streams.close("bad test message length $len")
                        return
                    }
                    val type = din.readUnsignedByte()
                    val payload = ByteArray(len - 1)
                    din.readFully(payload)
                    handle(type, payload)
                }
            } catch (e: IOException) {
                if (!closed) streams.close("read ended: ${e.message ?: "peer closed"}")
            }
        }

        private fun handle(type: Int, payload: ByteArray) {
            when (type) {
                MSG_PING, MSG_DATA -> if (payload.size >= 12) send(MSG_PONG, payload.copyOf(12))
                MSG_PONG -> if (payload.size >= 12) {
                    val buf = ByteBuffer.wrap(payload)
                    val seq = buf.int
                    val sentNanos = buf.long
                    val rtt = System.nanoTime() - sentNanos
                    rttNs[seq] = rtt
                    streams.rttMs = rtt / 1_000_000L
                }
                MSG_REPORT -> appendResult("peer report:\n" + String(payload, Charsets.UTF_8))
            }
        }

        fun shutdown() {
            closed = true
            queue.clear()
            writer.interrupt()
            streams.queueDepthProvider = null
        }
    }

    // ── measurements ────────────────────────────────────────────────────────

    private fun runTestClicked() {
        if (sessions.isEmpty()) {
            appendResult("no linked peer: Host or Join first")
            return
        }
        if (!testRunning.compareAndSet(false, true)) {
            appendResult("a test is already running")
            return
        }
        testCancel = false
        runButton.isEnabled = false
        Thread({
            try {
                val targets = sessions.values.filter { !it.closed }
                targets.forEach { session ->
                    if (testCancel) return@forEach
                    runAllOn(session)
                }
                val snap = manager.snapshot()
                appendResult("capacity: ${snap.links.size} links now, ${snap.maxLinksSeen} at most so far")
            } catch (e: Exception) {
                appendResult("test aborted: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                testRunning.set(false)
                runOnUiThread { runButton.isEnabled = true }
            }
        }, "BleLinkTest").start()
    }

    private fun runAllOn(session: LinkSession) {
        val peer = shortId(session.streams.remoteNodeId)
        appendResult("== test with $peer rssi=${session.streams.rssi ?: "n/a"} ==")
        val report = StringBuilder()
        val pingLine = runPings(session)
        appendResult(pingLine)
        report.append(pingLine).append('\n')
        for (kbps in STEP_KBPS) {
            if (testCancel || session.closed) break
            val line = runStep(session, kbps)
            appendResult(line)
            report.append(line).append('\n')
            if (!drain(session)) {
                appendResult("queue did not drain: stopping the remaining steps")
                report.append("queue did not drain: remaining steps skipped\n")
                break
            }
        }
        session.send(MSG_REPORT, report.toString().toByteArray(Charsets.UTF_8).let { if (it.size > MAX_MESSAGE - 8) it.copyOf(MAX_MESSAGE - 8) else it })
    }

    private fun pct(sorted: List<Long>, p: Double): Long =
        if (sorted.isEmpty()) -1L else sorted[((sorted.size - 1) * p).roundToInt()]

    private fun ms(ns: Long) = if (ns < 0) -1.0 else ns / 1_000_000.0

    /** Half the echoed round trip, in ms (-1 when nothing was echoed). */
    private fun halfMs(ns: Long) = if (ns < 0) -1.0 else ns / 2_000_000.0

    private fun runPings(session: LinkSession): String {
        val seqs = ArrayList<Int>()
        for (i in 0 until PING_COUNT) {
            if (testCancel || session.closed) break
            val seq = seqCounter.getAndIncrement()
            seqs.add(seq)
            session.send(MSG_PING, payload(seq, PING_PAYLOAD, kind = null))
            val deadline = SystemClock.elapsedRealtime() + PING_TIMEOUT_MS
            while (!session.rttNs.containsKey(seq) && SystemClock.elapsedRealtime() < deadline && !session.closed) Thread.sleep(2)
            Thread.sleep(PING_SPACING_MS)
        }
        val rtts = seqs.mapNotNull { session.rttNs.remove(it) }.sorted()
        val lost = seqs.size - rtts.size
        return String.format(
            "ping x%d (%dB): ok %d, lost %d, rtt ms p50 %.1f p95 %.1f max %.1f",
            seqs.size, PING_PAYLOAD, rtts.size, lost, ms(pct(rtts, 0.5)), ms(pct(rtts, 0.95)), ms(rtts.lastOrNull() ?: -1L)
        )
    }

    /** One throughput step: audio-sized messages at 50/s plus 1200-byte "video" chunks to fill [kbps]. */
    private fun runStep(session: LinkSession, kbps: Int): String {
        val targetBytesPerSec = kbps * 125
        val audioBytesPerSec = AUDIO_PER_SEC * AUDIO_PAYLOAD
        val videoBytesPerSec = maxOf(0, targetBytesPerSec - audioBytesPerSec)
        val queueLimit = QUEUE_LIMIT_SECONDS * targetBytesPerSec
        val sentSeqs = ArrayList<Int>()
        val sizeBySeq = HashMap<Int, Int>()
        val writtenBefore = session.writtenBytes.get()
        var maxQueue = 0
        var stoppedEarly = false
        var videoBudget = 0.0
        val start = SystemClock.elapsedRealtime()
        var nextTick = start
        while (SystemClock.elapsedRealtime() - start < STEP_MS && !testCancel && !session.closed) {
            val audioSeq = seqCounter.getAndIncrement()
            session.send(MSG_DATA, payload(audioSeq, AUDIO_PAYLOAD, kind = 0))
            sentSeqs.add(audioSeq); sizeBySeq[audioSeq] = AUDIO_PAYLOAD
            videoBudget += videoBytesPerSec * (TICK_MS / 1000.0)
            while (videoBudget >= VIDEO_PAYLOAD) {
                val seq = seqCounter.getAndIncrement()
                session.send(MSG_DATA, payload(seq, VIDEO_PAYLOAD, kind = 1))
                sentSeqs.add(seq); sizeBySeq[seq] = VIDEO_PAYLOAD
                videoBudget -= VIDEO_PAYLOAD
            }
            val queued = session.queuedBytes.get()
            if (queued > maxQueue) maxQueue = queued
            if (queued > queueLimit) {
                stoppedEarly = true
                break
            }
            nextTick += TICK_MS
            val sleep = nextTick - SystemClock.elapsedRealtime()
            if (sleep > 0) Thread.sleep(sleep)
        }
        val sendMs = (SystemClock.elapsedRealtime() - start).coerceAtLeast(1)
        // give the last echoes a moment to arrive
        val grace = SystemClock.elapsedRealtime() + ACK_GRACE_MS
        while (SystemClock.elapsedRealtime() < grace && !session.closed && sentSeqs.any { !session.rttNs.containsKey(it) }) Thread.sleep(20)

        var ackedBytes = 0L
        val rtts = ArrayList<Long>()
        for (seq in sentSeqs) {
            val rtt = session.rttNs.remove(seq) ?: continue
            ackedBytes += sizeBySeq[seq] ?: 0
            rtts.add(rtt)
        }
        rtts.sort()
        val writtenKbps = (session.writtenBytes.get() - writtenBefore) * 8.0 / sendMs
        val goodputKbps = ackedBytes * 8.0 / sendMs
        val lost = sentSeqs.size - rtts.size
        return String.format(
            "%d kbps: wrote %.0f kbps, goodput %.0f kbps, queue max %d B (%.0f ms), delay ms p50 %.1f p95 %.1f, lost %d/%d%s",
            kbps, writtenKbps, goodputKbps, maxQueue, maxQueue * 1000.0 / targetBytesPerSec,
            halfMs(pct(rtts, 0.5)), halfMs(pct(rtts, 0.95)), lost, sentSeqs.size,
            if (stoppedEarly) ", stopped early (queue over ${QUEUE_LIMIT_SECONDS}s)" else ""
        )
    }

    /** Waits for the send queue to empty so the next step starts clean; false if it never does. */
    private fun drain(session: LinkSession): Boolean {
        val deadline = SystemClock.elapsedRealtime() + DRAIN_WAIT_MS
        while (session.queuedBytes.get() > 0 && SystemClock.elapsedRealtime() < deadline && !session.closed) Thread.sleep(50)
        session.rttNs.clear()
        return session.queuedBytes.get() == 0
    }

    /** `[seq 4B][sendNanos 8B]` then (for DATA) `[kind 1B]`, zero-padded to [size] bytes. */
    private fun payload(seq: Int, size: Int, kind: Int?): ByteArray {
        val buf = ByteBuffer.allocate(maxOf(size, 13))
        buf.putInt(seq)
        buf.putLong(System.nanoTime())
        if (kind != null) buf.put(kind.toByte())
        return buf.array().copyOf(size)
    }
}
