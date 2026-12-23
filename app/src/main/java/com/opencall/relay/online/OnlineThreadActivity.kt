package com.opencall.relay.online

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.opencall.relay.offline.VoiceNoteRecorder

/** A3.1/A3.3/A3.4: one online conversation — text, ticks, read receipts on open, hold-to-record voice notes (AAC in MP4). */
class OnlineThreadActivity : Activity() {
    companion object { const val EXTRA_PEER = "peer"; private const val REQ_MIC = 91 }

    private lateinit var peer: String
    private lateinit var body: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText
    private val store by lazy { OnlineMessageStore.get(this) }
    private val messaging by lazy { OnlineMessaging.get(this) }
    private val recorder by lazy { VoiceNoteRecorder(applicationContext) }
    private val changed: () -> Unit = { runOnUiThread { render() } }
    private var player: MediaPlayer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        peer = intent.getStringExtra(EXTRA_PEER) ?: run { finish(); return }
        val d = resources.displayMetrics.density
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(TextView(this).apply { text = OnlineThreadRows.titleFor(this@OnlineThreadActivity, peer); textSize = 20f; setPadding((16 * d).toInt(), (16 * d).toInt(), (16 * d).toInt(), (8 * d).toInt()) })
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((12 * d).toInt(), 0, (12 * d).toInt(), 0) }
        scroll = ScrollView(this).apply { addView(body) }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        input = EditText(this).apply { hint = "Message"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE; maxLines = 4 }
        val voice = Button(this).apply { text = "🎤" }
        voice.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { startRecording(voice); true }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { stopRecording(voice, e.action == MotionEvent.ACTION_UP); true }
                else -> false
            }
        }
        val send = Button(this).apply { text = "Send"; setOnClickListener { sendText() } }
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)); addView(voice); addView(send)
        })
        setContentView(root)
        render()
    }

    override fun onStart() { super.onStart(); store.addListener(changed); messaging.markThreadRead(peer); OnlineSession.get(this).start() }
    override fun onStop() { super.onStop(); store.removeListener(changed); player?.release(); player = null }

    private fun render() {
        body.removeAllViews()
        store.messages(peer).forEach { m ->
            val row = TextView(this).apply {
                textSize = 15f
                gravity = if (m.outgoing) Gravity.END else Gravity.START
                setPadding(0, 10, 0, 10)
                text = when (m.kind) {
                    OnlineMsg.Kind.TEXT -> m.text ?: ""
                    OnlineMsg.Kind.VOICE -> "🎤 voice note · ${(m.durationMs / 1000)}s  (tap to play)"
                    OnlineMsg.Kind.FILE -> m.text ?: "📎 file"
                    else -> "(unsupported message)"
                } + if (m.outgoing) "   " + OnlineMsg.ticks(m.state) else ""
                if (m.kind == OnlineMsg.Kind.VOICE) setOnClickListener { play(m.id) }
            }
            body.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
        messaging.markThreadRead(peer)
    }

    private fun sendText() {
        val t = input.text.toString()
        if (t.isBlank()) return
        input.setText("")
        Thread({ messaging.sendText(peer, t)?.let { r -> runOnUiThread { Toast.makeText(this, r, Toast.LENGTH_LONG).show() } } }, "OnlineSend").start()
    }

    private var thin: OpusVoiceRecorder? = null

    private fun startRecording(btn: Button) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC); return }
        val mode = messaging.thinMode()
        if (!ThinPipe.allowsVoice(mode)) { Toast.makeText(this, "This connection is text-only — voice notes are off", Toast.LENGTH_LONG).show(); return }
        if (ThinPipe.voiceMustBeOpusThin(mode)) {
            // A8.1: slow or metered link — Opus at 8 kbps in Ogg
            val r = OpusVoiceRecorder().also { thin = it }
            btn.text = "●"
            Thread({
                val res = r.record()
                runOnUiThread { btn.text = "🎤" }
                if (res != null) messaging.sendVoice(peer, res.ogg, res.durationMs, OnlineMsg.VOICE_OGG_OPUS)?.let { e -> runOnUiThread { Toast.makeText(this, e, Toast.LENGTH_LONG).show() } }
            }, "OnlineThinVoice").start()
            return
        }
        btn.text = if (recorder.start { r -> sendVoice(r) }) "●" else "🎤"
    }

    private fun stopRecording(btn: Button, send: Boolean) {
        btn.text = "🎤"
        thin?.let { it.requestStop(); thin = null; return }
        if (!recorder.isRecording) return
        if (send) recorder.stop()?.let { sendVoice(it) } else recorder.cancel()
    }

    private fun sendVoice(r: VoiceNoteRecorder.Result) {
        Thread({ messaging.sendVoice(peer, r.audioBytes, r.durationMs)?.let { e -> runOnUiThread { Toast.makeText(this, e, Toast.LENGTH_LONG).show() } } }, "OnlineSend").start()
    }

    private fun play(id: String) {
        val f = store.voiceFile(id)
        if (!f.exists()) return
        player?.release()
        // S7: the sender declares the codec in "mime"; the player takes AAC/MP4 and Opus in Ogg or WebM (MediaPlayer sniffs the container).
        val declared = store.get(id)?.text
        if (declared != null && !OnlineMsg.isPlayableAudioMime(declared)) { Toast.makeText(this, "Can't play this voice note ($declared)", Toast.LENGTH_LONG).show(); return }
        try {
            player = MediaPlayer().apply { setDataSource(f.absolutePath); setOnCompletionListener { it.release() }; prepare(); start() }
        } catch (e: Exception) {
            player?.release(); player = null
            Toast.makeText(this, "Can't play this voice note", Toast.LENGTH_LONG).show()
        }
    }
}
