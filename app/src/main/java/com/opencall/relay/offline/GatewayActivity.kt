package com.opencall.relay.offline

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/** A5.2 / A5.6 / A8.4: "Share internet with this group" (off by default), data counter + daily cap, always-on community node, twin links. */
class GatewayActivity : Activity() {
    private lateinit var root: LinearLayout
    private val settings by lazy { GatewaySettings.get(this) }
    private val twins by lazy { TwinGroups(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.opencall.relay.SecureScreen.apply(window)
        val d = resources.displayMetrics.density
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((20 * d).toInt(), (24 * d).toInt(), (20 * d).toInt(), (24 * d).toInt()) }
        setContentView(ScrollView(this).apply { addView(root, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) })
        render()
    }

    private fun tv(s: String, size: Float = 15f) = TextView(this).apply { text = s; textSize = size; setPadding(0, 8, 0, 8) }
    private fun btn(s: String, f: () -> Unit) = Button(this).apply { text = s; setOnClickListener { f() } }
    private fun toast(s: String) = runOnUiThread { Toast.makeText(this, s, Toast.LENGTH_LONG).show() }
    private fun bg(label: String, job: () -> Unit) { Thread({ try { job() } catch (e: Exception) { toast("$label failed") } }, "Twin").start() }

    private fun render() {
        root.removeAllViews()
        root.addView(tv("Gateway", 22f))
        root.addView(tv("Share my internet with this group so phones with no signal can reach online contacts. Off by default."))
        root.addView(Switch(this).apply {
            text = "Share internet with this group"; isChecked = settings.enabled
            setOnCheckedChangeListener { _: CompoundButton, on: Boolean -> settings.enabled = on }
        })
        root.addView(Switch(this).apply {
            text = "Always be the gateway (only while charging)"; isChecked = settings.alwaysGateway
            setOnCheckedChangeListener { _: CompoundButton, on: Boolean -> settings.alwaysGateway = on }
        })
        root.addView(tv("Used today: ${settings.usedToday() / 1024} KB   ·   uplink: ${if (settings.net.validated) "ok" else "none"}${if (settings.net.metered) " (metered)" else ""}   ·   RTT: ${if (settings.rttMs >= 0) "${settings.rttMs} ms" else "?"}"))
        val cap = EditText(this).apply { hint = "Daily cap in MB (0 = none)"; inputType = InputType.TYPE_CLASS_NUMBER; setText(settings.dailyCapMb.toString()) }
        root.addView(cap)
        root.addView(btn("Save cap") { settings.dailyCapMb = cap.text.toString().toIntOrNull() ?: 0; render() })

        root.addView(tv("Bluetooth (iPhone / fallback)", 20f))
        root.addView(tv("A group host also accepts Bluetooth clients. Use this on a phone that should join a Bluetooth host (an iPhone, or when Wi-Fi Direct is not available). Calls and video stay on Wi-Fi Direct."))
        root.addView(btn("Join a Bluetooth host") { com.opencall.relay.ble.BleL2capTransport.get(this).startDiscovery() })
        root.addView(btn("Stop Bluetooth join") { com.opencall.relay.ble.BleL2capTransport.get(this).stopDiscovery() })

        root.addView(tv("Twin groups", 20f))
        root.addView(tv("Link your group with another group so both can message each other. The two group admins exchange two codes in person."))
        if (!twins.isAdmin()) { root.addView(tv("Only a group admin (the phone that started the group) can create a link.")); return }
        val shown = tv("")
        root.addView(btn("1. Create a link offer") { bg("offer") { val t = twins.createOffer(); runOnUiThread { shown.text = t ?: "Could not create an offer"; t?.let { copy(it) } } } })
        val incoming = EditText(this).apply { hint = "Paste the other admin's code" }
        root.addView(incoming)
        root.addView(btn("2. Accept their offer (shows my answer)") { bg("accept") { val t = twins.acceptOffer(incoming.text.toString()); runOnUiThread { shown.text = t ?: "Not a valid offer"; t?.let { copy(it) } } } })
        root.addView(btn("3. Finish with their answer") { bg("finish") { val ok = twins.completeWithAnswer(incoming.text.toString()); toast(if (ok) "Linked" else "Not a valid answer for my offer") } })
        root.addView(btn("4. Check for a completed link") { bg("refresh") { toast("${twins.refresh()} link(s) completed") } })
        root.addView(shown)
    }

    private fun copy(s: String) {
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(com.opencall.relay.SensitiveClip.of("ocp-twin", s))
        toast("Code copied")
    }
}
