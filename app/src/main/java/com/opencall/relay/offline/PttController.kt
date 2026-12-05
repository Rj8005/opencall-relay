package com.opencall.relay.offline

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.opencall.relay.online.OnlineMessageStore
import com.opencall.relay.online.OnlineMsg
import com.opencall.relay.online.OnlineSession
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A6.1-A6.5: live push-to-talk on the group channel (channel = the group's id = its admin's nodeId).
 *  - Floor: the GROUP OWNER arbitrates locally (PTT_CTRL 48). When the group is bridged the server's decision wins: the active
 *    gateway sends {type:"ptt", channel, op} and rebroadcasts the server's answer into the mesh as a PTT_CTRL it sent itself.
 *  - Audio: PTT_AUDIO 49 = [seq u16][Opus 20 ms, 16 kbps], group-key encrypted like every other frame, unsigned like types 1-3.
 *    Listeners run a ~200 ms jitter buffer and play through the speaker. The mesh foreground service (microphone type) keeps
 *    this alive with the screen off.
 *  - A turn the listener could not play live (muted / audio focus denied) is saved as a voice note (A6.5).
 */
class PttController(context: Context, private val host: Host) {
    interface Host {
        val localNodeId: Long
        val isGroupOwner: Boolean
        fun groupOwnerId(): Long?
        fun channel(): Long?                               // the group's id (admin nodeId), null before a group exists
        fun send(dst: Long, type: Byte, payload: ByteArray)
        fun isBridged(): Boolean
        fun activeGatewayId(): Long?
        /** Gateway only: forward control / audio to the signal server (no-op for non-gateways). */
        fun serverCtrl(channel: Long, op: PttModel.Op)
        fun serverAudio(channel: Long, seq: Int, opus: ByteArray)
        fun displayName(nodeId: Long): String
    }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val audioManager = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var floor: PttModel.Floor? = null
    private val talking = AtomicBoolean(false)
    @Volatile private var wantTalk = false
    private var txSeq = 0
    @Volatile var muted = false

    /** UI callbacks (main thread): who holds the floor now (0 = nobody), and a short status text. */
    @Volatile var onFloor: ((holder: Long, name: String) -> Unit)? = null
    @Volatile var onStatus: ((String) -> Unit)? = null

    private fun floorFor(ch: Long): PttModel.Floor = floor?.takeIf { it.channel == ch } ?: PttModel.Floor(ch).also { floor = it }
    private fun status(s: String) { main.post { onStatus?.invoke(s) } }

    private val ticker = object : Runnable {
        override fun run() {
            val f = floor
            if (f != null && host.isGroupOwner) f.tick(System.currentTimeMillis())?.let { d -> broadcast(f.channel, d); stopListening(f.channel) }
            if (talking.get() && System.currentTimeMillis() - txStartMs >= PttModel.MAX_TURN_MS) release()
            main.postDelayed(this, 1000)
        }
    }
    @Volatile private var txStartMs = 0L
    fun start() { main.removeCallbacks(ticker); main.postDelayed(ticker, 1000) }
    fun stop() { main.removeCallbacks(ticker); release(); stopListening(floor?.channel ?: 0L) }

    // ── holder side ──────────────────────────────────────────────────────────
    /** The button went down. */
    fun press() {
        val ch = host.channel() ?: run { status("Join a group first"); return }
        wantTalk = true
        if (host.isGroupOwner) {
            val d = floorFor(ch).request(host.localNodeId, System.currentTimeMillis())
            broadcast(ch, d)
            if (d.op == PttModel.Op.GRANT) { if (host.isBridged()) host.serverCtrl(ch, PttModel.Op.REQ); beginTx(ch) } else status("${host.displayName(d.holder)} is talking")
        } else {
            val go = host.groupOwnerId() ?: return
            host.send(go, PttModel.TYPE_PTT_CTRL, PttModel.encodeCtrl(PttModel.Ctrl(ch, PttModel.Op.REQ, host.localNodeId, 0)))
            status("Requesting…")
        }
    }

    /** The button came up (or the 30 s turn ended). */
    fun release() {
        wantTalk = false
        if (!talking.getAndSet(false)) return
        val ch = host.channel() ?: return
        if (host.isGroupOwner) {
            floorFor(ch).release(host.localNodeId)?.let { broadcast(ch, it); if (host.isBridged()) host.serverCtrl(ch, PttModel.Op.RELEASE) }
        } else host.groupOwnerId()?.let { host.send(it, PttModel.TYPE_PTT_CTRL, PttModel.encodeCtrl(PttModel.Ctrl(ch, PttModel.Op.RELEASE, host.localNodeId, 0))) }
        status("")
    }

    private fun broadcast(ch: Long, d: PttModel.Floor.Decision) {
        val frame = PttModel.encodeCtrl(PttModel.Ctrl(ch, d.op, d.holder, d.seq))
        if (d.op == PttModel.Op.DENY) { /* denies go to the asker only, see onCtrl */ return }
        host.send(MeshFrame.BROADCAST_ID, PttModel.TYPE_PTT_CTRL, frame)
        main.post { onFloor?.invoke(if (d.op == PttModel.Op.GRANT) d.holder else 0L, if (d.op == PttModel.Op.GRANT) host.displayName(d.holder) else "") }
    }

    // ── control frames ───────────────────────────────────────────────────────
    fun onCtrl(srcId: Long, payload: ByteArray) {
        val c = PttModel.decodeCtrl(payload) ?: return
        val mine = host.channel() ?: return
        if (c.channel != mine) return
        val f = floorFor(mine)
        val now = System.currentTimeMillis()
        if (host.isGroupOwner && (c.op == PttModel.Op.REQ || c.op == PttModel.Op.RELEASE) && srcId == c.holder) {
            // a member asks the owner
            if (c.op == PttModel.Op.REQ) {
                val d = f.request(srcId, now)
                if (d.op == PttModel.Op.GRANT) { broadcast(mine, d); startListening(mine); if (host.isBridged()) host.serverCtrl(mine, PttModel.Op.REQ) }
                else host.send(srcId, PttModel.TYPE_PTT_CTRL, PttModel.encodeCtrl(PttModel.Ctrl(mine, PttModel.Op.DENY, d.holder, d.seq)))
            } else f.release(srcId)?.let { broadcast(mine, it); stopListening(mine); if (host.isBridged()) host.serverCtrl(mine, PttModel.Op.RELEASE) }
            return
        }
        // a decision from the owner (or, for a bridged group, from the active gateway relaying the SERVER's decision)
        val fromAuthority = srcId == host.groupOwnerId() || srcId == host.activeGatewayId()
        if (!fromAuthority) return
        when (c.op) {
            PttModel.Op.GRANT -> {
                f.applyServer(PttModel.Op.GRANT, c.holder, now)
                main.post { onFloor?.invoke(c.holder, host.displayName(c.holder)) }
                if (c.holder == host.localNodeId && wantTalk) beginTx(mine)
                else if (c.holder != host.localNodeId) { startListening(mine) }
            }
            PttModel.Op.RELEASE -> { f.applyServer(PttModel.Op.RELEASE, 0L, now); main.post { onFloor?.invoke(0L, "") }; if (c.holder == host.localNodeId) { talking.set(false) }; stopListening(mine) }
            PttModel.Op.DENY -> { wantTalk = false; status("${host.displayName(c.holder)} is talking") }
            PttModel.Op.REQ -> Unit
        }
    }

    /** The signal server's decision for a bridged group (called by the gateway). Server wins. */
    fun onServerCtrl(j: JSONObject) {
        val ch = host.channel() ?: return
        val op = PttModel.Op.ofServer(j.optString("op")) ?: return
        if (!host.isGroupOwner && host.activeGatewayId() != host.localNodeId) return
        val holder = if (op == PttModel.Op.GRANT) (host.activeGatewayId() ?: host.localNodeId) else 0L   // a remote speaker's audio enters through the gateway
        val f = floorFor(ch)
        f.applyServer(op, holder, System.currentTimeMillis())
        // the server's answer becomes a mesh-wide PTT_CTRL (sent by the gateway); the GO sees and applies it too
        host.send(MeshFrame.BROADCAST_ID, PttModel.TYPE_PTT_CTRL, PttModel.encodeCtrl(PttModel.Ctrl(ch, if (op == PttModel.Op.DENY) PttModel.Op.RELEASE else op, holder, f.seq)))
        if (op == PttModel.Op.DENY && talking.get()) release()
    }

    // ── TX ───────────────────────────────────────────────────────────────────
    @SuppressLint("MissingPermission")
    private fun beginTx(ch: Long) {
        if (!talking.compareAndSet(false, true)) return
        txStartMs = System.currentTimeMillis()
        Thread({
            var rec: AudioRecord? = null
            var enc: MediaCodec? = null
            try {
                val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, FRAME_BYTES * 4))
                enc = createEncoder()
                rec.startRecording()
                val pcm = ByteArray(FRAME_BYTES)
                val info = MediaCodec.BufferInfo()
                while (talking.get() && wantTalk) {
                    var read = 0
                    while (read < FRAME_BYTES && talking.get()) { val n = rec.read(pcm, read, FRAME_BYTES - read); if (n <= 0) break; read += n }
                    if (read < FRAME_BYTES) break
                    val i = enc.dequeueInputBuffer(5_000)
                    if (i >= 0) { val b = enc.getInputBuffer(i)!!; b.clear(); b.put(pcm); enc.queueInputBuffer(i, 0, FRAME_BYTES, System.nanoTime() / 1000, 0) }
                    while (true) {
                        val o = enc.dequeueOutputBuffer(info, 0)
                        if (o < 0) break
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                            val out = ByteArray(info.size); enc.getOutputBuffer(o)!!.apply { position(info.offset); limit(info.offset + info.size); get(out) }
                            val seq = txSeq++ and 0xFFFF
                            host.send(MeshFrame.BROADCAST_ID, PttModel.TYPE_PTT_AUDIO, PttModel.encodeAudio(seq, out))
                            if (host.isBridged()) host.serverAudio(ch, seq, out)
                        }
                        enc.releaseOutputBuffer(o, false)
                    }
                }
            } catch (e: Exception) {
                Log.w("PTT", "tx failed: ${e.javaClass.simpleName}")
                status("Microphone unavailable")
            } finally {
                try { rec?.stop(); rec?.release() } catch (_: Exception) {}
                try { enc?.stop(); enc?.release() } catch (_: Exception) {}
                if (talking.get()) main.post { release() }
            }
        }, "PttTx").start()
    }

    private fun createEncoder(): MediaCodec {
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, RATE, 1).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, PttModel.OPUS_BITRATE)
            setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        }
        return MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).also { it.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); it.start() }
    }

    // ── RX ───────────────────────────────────────────────────────────────────
    private val jitter = PttModel.Jitter()
    private var rx: Thread? = null
    private val rxRun = AtomicBoolean(false)
    private val turnPcm = java.io.ByteArrayOutputStream()
    @Volatile private var turnHeard = false
    @Volatile private var turnSpeaker = 0L

    private fun startListening(ch: Long) {
        if (!rxRun.compareAndSet(false, true)) return
        jitter.reset(); turnPcm.reset(); turnHeard = false
        rx = Thread({ playLoop() }, "PttRx").also { it.start() }
    }

    private fun stopListening(ch: Long) {
        if (!rxRun.getAndSet(false)) return
        try { rx?.join(500) } catch (_: Exception) {}
        saveMissedTurnIfAny()
    }

    fun onAudio(srcId: Long, payload: ByteArray) {
        val f = floor ?: return
        if (srcId == host.localNodeId || !f.mayPlay(srcId)) return
        val a = PttModel.decodeAudio(payload) ?: return
        turnSpeaker = srcId
        synchronized(jitter) { jitter.push(a.seq, a.opus) }
    }

    /** Server audio for a bridged group (gateway): becomes PTT_AUDIO in the mesh, sent by the gateway. */
    fun onServerAudio(b: ByteArray) {
        val s = PttModel.decodeServerAudio(b) ?: return
        if (s.channel != host.channel() || host.activeGatewayId() != host.localNodeId) return
        host.send(MeshFrame.BROADCAST_ID, PttModel.TYPE_PTT_AUDIO, PttModel.encodeAudio(s.seq, s.opus))
    }

    private fun playLoop() {
        var dec: MediaCodec? = null
        var track: AudioTrack? = null
        var focus = false
        try {
            dec = createDecoder()
            val canPlay = !muted && requestFocus()
            focus = canPlay
            if (canPlay) {
                val buf = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                track = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(maxOf(buf, FRAME_BYTES * 8)).build().also { it.play() }
            }
            val info = MediaCodec.BufferInfo()
            while (rxRun.get()) {
                val frame = synchronized(jitter) { jitter.poll() }
                if (frame != null) {
                    val i = dec.dequeueInputBuffer(5_000)
                    if (i >= 0) { val b = dec.getInputBuffer(i)!!; b.clear(); b.put(frame); dec.queueInputBuffer(i, 0, frame.size, System.nanoTime() / 1000, 0) }
                    while (true) {
                        val o = dec.dequeueOutputBuffer(info, 0)
                        if (o < 0) break
                        val pcm = ByteArray(info.size); dec.getOutputBuffer(o)!!.apply { position(info.offset); limit(info.offset + info.size); get(pcm) }
                        dec.releaseOutputBuffer(o, false)
                        if (turnPcm.size() < MAX_TURN_BYTES) synchronized(turnPcm) { turnPcm.write(pcm) }
                        if (track != null) { track.write(pcm, 0, pcm.size); turnHeard = true }
                    }
                }
                Thread.sleep(PttModel.FRAME_MS.toLong())
            }
        } catch (e: Exception) {
            Log.w("PTT", "rx failed: ${e.javaClass.simpleName}")
        } finally {
            try { track?.stop(); track?.release() } catch (_: Exception) {}
            try { dec?.stop(); dec?.release() } catch (_: Exception) {}
            if (focus) audioManager.abandonAudioFocus(null)
        }
    }

    @Suppress("DEPRECATION")
    private fun requestFocus(): Boolean =
        audioManager.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED

    private fun createDecoder(): MediaCodec {
        val head = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OpusHead".toByteArray(Charsets.US_ASCII)); put(1); put(1); putShort(0); putInt(RATE); putShort(0); put(0)
        }.array()
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, RATE, 1).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(head))
            setByteBuffer("csd-1", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(0).array().let { ByteBuffer.wrap(it) })
            setByteBuffer("csd-2", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(0).array().let { ByteBuffer.wrap(it) })
        }
        return MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).also { it.configure(fmt, null, null, 0); it.start() }
    }

    /** A6.5: a turn we did not play live (muted, audio focus denied, or the output failed) becomes an ordinary voice note. */
    private fun saveMissedTurnIfAny() {
        val played = turnHeard
        val pcm = synchronized(turnPcm) { turnPcm.toByteArray().also { turnPcm.reset() } }
        turnHeard = false
        if (played || pcm.size < RATE * 2 / 2) return           // heard it, or shorter than half a second
        val speaker = turnSpeaker
        Thread({
            val m4a = PcmToM4a.encode(pcm, app.cacheDir) ?: return@Thread
            val ch = host.channel()?.let { "%016x".format(it) } ?: return@Thread
            val id = OnlineMsg.newId()
            OnlineMessageStore.get(app).voiceFile(id).writeBytes(m4a)
            OnlineMessageStore.get(app).add(OnlineMessageStore.Msg(id, "ptt:$ch", host.displayName(speaker), System.currentTimeMillis() / 1000, OnlineMsg.Kind.VOICE, null,
                (pcm.size / 2 * 1000L / RATE).toInt(), false, OnlineMsg.State.DELIVERED, false, null))
            Log.d("PTT", "missed turn saved as a voice note")
        }, "PttMissed").start()
    }

    companion object {
        const val RATE = 16000
        const val FRAME_BYTES = RATE / 1000 * PttModel.FRAME_MS * 2          // 20 ms of 16-bit mono = 640 bytes
        private const val MAX_TURN_BYTES = RATE * 2 * 31                       // a 30 s turn
    }
}
