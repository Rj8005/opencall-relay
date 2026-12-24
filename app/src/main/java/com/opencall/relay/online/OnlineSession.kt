package com.opencall.relay.online

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A2.3: the ONE WebSocket to the signal server (wss://signal.opencall.space), registered with the account key
 * (challenge/proof flow of the PWA; no phone number). It exists only while [SessionPolicy.shouldBeOpen]: signed in,
 * network VALIDATED, and (app in the foreground OR a call active) — FCM wakes the app otherwise. Reconnects with
 * exponential backoff. Everything outgoing is signed with the account key (`signature` over the JSON without it).
 */
class OnlineSession private constructor(context: Context) {
    enum class State { CLOSED, CONNECTING, REGISTERED }

    fun interface MessageListener { fun onMessage(type: String, json: JSONObject) }
    fun interface BinaryListener { fun onBinary(data: ByteArray) }
    /** Like [MessageListener] but also receives the message text EXACTLY as the server sent it (a bridged envelope must stay byte-for-byte). */
    fun interface RawListener { fun onRaw(type: String, text: String, json: JSONObject) }
    fun interface StateListener { fun onState(state: State) }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val messageListeners = CopyOnWriteArrayList<MessageListener>()
    private val binaryListeners = CopyOnWriteArrayList<BinaryListener>()
    private val rawListeners = CopyOnWriteArrayList<RawListener>()
    private val stateListeners = CopyOnWriteArrayList<StateListener>()
    private val monitor = NetworkMonitor.get(app)

    @Volatile var state: State = State.CLOSED
        private set
    private var socket: WebSocket? = null
    private var attempt = 0
    private var foreground = false
    private var callActive = false
    private var wakeUntilMs = 0L
    @Volatile private var gatewayActive = false
    private fun pushWake() = android.os.SystemClock.elapsedRealtime() < wakeUntilMs
    private var retry: Runnable? = null
    private var started = false

    fun addMessageListener(l: MessageListener) { messageListeners.add(l) }
    fun removeMessageListener(l: MessageListener) { messageListeners.remove(l) }
    fun addBinaryListener(l: BinaryListener) { binaryListeners.add(l) }
    fun addRawListener(l: RawListener) { rawListeners.add(l) }
    fun removeBinaryListener(l: BinaryListener) { binaryListeners.remove(l) }
    fun addStateListener(l: StateListener) { stateListeners.add(l) }
    fun removeStateListener(l: StateListener) { stateListeners.remove(l) }

    fun start() {
        main.post {
            if (started) return@post
            started = true
            monitor.addListener { main.post { evaluate() } }
            monitor.start()
            evaluate()
        }
    }

    fun setForeground(value: Boolean) { main.post { foreground = value; evaluate() } }
    fun setCallActive(value: Boolean) { main.post { callActive = value; evaluate() } }

    /** B5: the active mesh gateway keeps the session open in the background (it holds the group's uplink). */
    fun setGatewayActive(value: Boolean) { gatewayActive = value; main.post { evaluate() } }

    /** B5: sends [text] exactly as given (a bridged "msg" envelope must stay byte-for-byte unchanged). */
    fun sendRaw(text: String): Boolean = state == State.REGISTERED && socket?.send(text) == true

    /** A2.4: an FCM wake-up keeps the session open for [ms] so the call / mailbox can arrive, then lets it close. */
    fun wakeFor(ms: Long) {
        main.post {
            wakeUntilMs = android.os.SystemClock.elapsedRealtime() + ms
            evaluate()
            main.postDelayed({ evaluate() }, ms + 100)
        }
    }
    /** Call after signing in / out. */
    fun refresh() { main.post { closeSocket("account changed"); attempt = 0; evaluate() } }

    private fun evaluate() {
        if (!com.opencall.relay.LaunchFlags.mayOpenOnlineSession()) return          // L1: no socket, no retry loop
        val want = SessionPolicy.shouldBeOpen(OnlineAccount.isSignedIn(app), monitor.state.validated, foreground, callActive, pushWake(), gatewayActive)
        if (want && socket == null && retry == null) connect()
        if (!want) { cancelRetry(); closeSocket("not wanted") }
    }

    private fun connect() {
        val acct = OnlineAccount.get(app) ?: return
        setState(State.CONNECTING)
        val req = Request.Builder().url(OcpHttp.SIGNAL_WS).build()
        socket = OcpHttp.client.newWebSocket(req, object : WebSocketListener() {
            override fun onMessage(ws: WebSocket, text: String) {
                val j = try { JSONObject(text) } catch (_: Exception) { return }
                val type = j.optString("type")
                when (type) {
                    "connected" -> {
                        val challenge = j.optString("challenge")
                        if (challenge.isNotEmpty()) ws.send(SessionPolicy.registerJson(acct.key, acct.username, challenge))
                    }
                    "registered" -> main.post { attempt = 0; setState(State.REGISTERED) }
                    "ping" -> ws.send("{\"type\":\"pong\"}")
                    "evicted" -> main.post { closeSocket("evicted") }
                }
                main.post { messageListeners.forEach { it.onMessage(type, j) }; rawListeners.forEach { it.onRaw(type, text, j) } }
            }
            override fun onMessage(ws: WebSocket, bytes: ByteString) { val b = bytes.toByteArray(); binaryListeners.forEach { it.onBinary(b) } }
            override fun onClosed(ws: WebSocket, code: Int, reason: String) = main.post { dropped(ws) }.let { }
            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                OcpHttp.warnOnce("signal ws", t.javaClass.simpleName); main.post { dropped(ws) }
            }
        })
    }

    private fun dropped(ws: WebSocket) {
        if (socket !== ws) return
        socket = null
        setState(State.CLOSED)
        if (SessionPolicy.shouldBeOpen(OnlineAccount.isSignedIn(app), monitor.state.validated, foreground, callActive, pushWake(), gatewayActive)) {
            val delay = SessionPolicy.backoffMs(attempt++, (Math.random() * 500).toLong())
            val r = Runnable { retry = null; evaluate() }
            retry = r
            main.postDelayed(r, delay)
        }
    }

    private fun cancelRetry() { retry?.let { main.removeCallbacks(it) }; retry = null }

    private fun closeSocket(why: String) {
        val s = socket ?: return
        socket = null
        try { s.close(1000, why) } catch (_: Exception) {}
        setState(State.CLOSED)
    }

    private fun setState(s: State) {
        if (state == s) return
        state = s
        Log.d("OnlineSession", "state=$s")
        stateListeners.forEach { it.onState(s) }
    }

    /** Sends a signed envelope. Returns false when not registered (callers queue or fail the action). */
    fun send(fields: LinkedHashMap<String, Any?>): Boolean {
        val acct = OnlineAccount.get(app) ?: return false
        val s = socket ?: return false
        if (state != State.REGISTERED) return false
        fields.putIfAbsent("from", acct.ocp)
        return s.send(JsonOut.signed(fields) { acct.key.signB64(it) })
    }

    /** Raw binary frame (PTT audio). */
    fun sendBinary(data: ByteArray): Boolean = state == State.REGISTERED && socket?.send(ByteString.of(*data)) == true

    companion object {
        @Volatile private var instance: OnlineSession? = null
        fun get(context: Context): OnlineSession =
            instance ?: synchronized(this) { instance ?: OnlineSession(context.applicationContext).also { instance = it } }
    }
}
