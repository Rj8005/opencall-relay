package com.opencall.relay.online

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.opencall.relay.online.CallSignals.Phase
import com.opencall.relay.push.OcpMessagingService

/**
 * A2.5: the in-call screen for account-to-account calls (incoming full-screen target + active call). Programmatic
 * views. Answer/decline for an incoming call; mute / speaker / hang up while connected.
 */
class OnlineCallActivity : Activity() {
    companion object {
        const val EXTRA_INCOMING = "incoming"
        const val EXTRA_PUSH_CALL_ID = "push_call_id"
        const val EXTRA_PLACE_TO = "place_to"
        private const val REQ_MIC = 71
    }

    private lateinit var engine: OnlineCallEngine
    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var buttons: LinearLayout
    private var muted = false
    private var speaker = false
    private val listener = OnlineCallEngine.Listener { phase, reason -> runOnUiThread { render(phase, reason) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true); setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val d = resources.displayMetrics.density
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding((24 * d).toInt(), (48 * d).toInt(), (24 * d).toInt(), (48 * d).toInt()) }
        title = TextView(this).apply { textSize = 26f; gravity = Gravity.CENTER }
        status = TextView(this).apply { textSize = 16f; gravity = Gravity.CENTER; setPadding(0, (8 * d).toInt(), 0, (32 * d).toInt()) }
        buttons = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        root.addView(title); root.addView(status); root.addView(buttons)
        setContentView(root)
        engine = OnlineCallEngine.get(this)
        OnlineSession.get(this).start()
        handle(intent)
    }

    override fun onNewIntent(intent: android.content.Intent) { super.onNewIntent(intent); handle(intent) }

    private fun handle(i: android.content.Intent) {
        getSystemService(NotificationManager::class.java).cancel(OcpMessagingService.CALL_NOTIF_ID)
        i.getStringExtra(EXTRA_PLACE_TO)?.let { to ->
            i.removeExtra(EXTRA_PLACE_TO)
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                pendingPlace = to; requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            } else engine.placeCall(to)?.let { status.text = it }
        }
    }

    private var pendingPlace: String? = null

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_MIC) return
        val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        if (granted) { pendingPlace?.let { engine.placeCall(it)?.let { r -> status.text = r } }; if (pendingAnswer) engine.answer() }
        else { status.text = "Microphone permission is needed for calls"; if (pendingAnswer) engine.decline() }
        pendingPlace = null; pendingAnswer = false
    }

    private var pendingAnswer = false

    override fun onStart() { super.onStart(); engine.addListener(listener) }
    override fun onStop() { super.onStop(); engine.removeListener(listener) }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply { text = label; setOnClickListener { onClick() } }

    private fun render(phase: Phase, reason: String?) {
        title.text = engine.peerName ?: "OpenCall"
        buttons.removeAllViews()
        when (phase) {
            Phase.IDLE -> { status.text = reason ?: "Call ended"; buttons.addView(button("Close") { finish() }); if (reason != null) window.decorView.postDelayed({ if (!isFinishing) finish() }, 1200) }
            Phase.DIALING -> { status.text = "Calling…"; buttons.addView(button("Cancel") { engine.hangup() }) }
            Phase.RINGING_OUT -> { status.text = "Ringing…"; buttons.addView(button("Cancel") { engine.hangup() }) }
            Phase.INCOMING -> {
                status.text = "Incoming call"
                buttons.addView(button("Answer") {
                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                        pendingAnswer = true; requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
                    } else engine.answer()
                })
                buttons.addView(button("Decline") { engine.decline() })
            }
            Phase.CONNECTING -> { status.text = "Connecting…"; buttons.addView(button("Hang up") { engine.hangup() }) }
            Phase.CONNECTED -> {
                status.text = "Connected"
                buttons.addView(button(if (muted) "Unmute" else "Mute") { muted = !muted; engine.setMuted(muted); render(phase, reason) })
                buttons.addView(button(if (speaker) "Earpiece" else "Speaker") { speaker = !speaker; engine.setSpeaker(speaker); render(phase, reason) })
                buttons.addView(button("Hang up") { engine.hangup() })
            }
        }
    }
}
