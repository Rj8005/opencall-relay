package com.opencall.relay.share

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList

/** One receiver's download progress, keyed by its IP on the hotspot. */
data class ClientProgress(
    val id: String,
    val bytesSent: Long,
    val totalBytes: Long,
    val active: Boolean,
    val completed: Boolean,
    val lastSeenMs: Long
)

/** Which Wi-Fi mechanism is carrying the share. */
enum class ShareEngine { WIFI_DIRECT, HOTSPOT }

/** Immutable snapshots of what the share service is doing. */
sealed class ShareState {
    object Idle : ShareState()
    object Preparing : ShareState()
    object StartingHotspot : ShareState()

    data class Ready(
        val ssid: String,
        val passphrase: String,
        /** "WPA" or "SAE" — the T: value of the Wi-Fi join QR. */
        val securityType: String,
        val url: String,
        val sha256: String,
        val versionName: String,
        val sizeBytes: Long,
        val engine: ShareEngine = ShareEngine.HOTSPOT,
        /** Devices joined to the engine's network, when the engine can tell (Wi-Fi Direct); null otherwise. */
        val engineClients: Int? = null
    ) : ShareState()

    /**
     * At least one receiver has contacted the server. [ready] repeats what the Ready screen shows.
     * [completedDownloads] counts distinct receiver IPs that received the whole file (or a Range
     * request that reached its end).
     */
    data class Active(val ready: Ready, val clients: List<ClientProgress>, val completedDownloads: Int = 0) : ShareState()

    data class Stopped(val reason: String) : ShareState()
    data class Error(val reason: String) : ShareState()

    val isTerminal: Boolean get() = this is Stopped || this is Error || this is Idle
}

/**
 * Share OpenCall: process-singleton state shared between [ShareApkService]
 * (writer) and ShareActivity (reader). Plain immutable snapshots plus a
 * listener list — no binder IPC. Listeners always run on the main thread.
 */
object ShareSession {

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<(ShareState) -> Unit>()

    @Volatile var state: ShareState = ShareState.Idle
        private set

    /** Thread-safe; listeners are notified on the main thread. */
    fun set(newState: ShareState) {
        state = newState
        main.post { listeners.forEach { it(newState) } }
    }

    /** Registers [listener] and immediately delivers the current state (main thread). */
    fun addListener(listener: (ShareState) -> Unit) {
        listeners.add(listener)
        val snapshot = state
        main.post { if (listeners.contains(listener)) listener(snapshot) }
    }

    fun removeListener(listener: (ShareState) -> Unit) {
        listeners.remove(listener)
    }
}
