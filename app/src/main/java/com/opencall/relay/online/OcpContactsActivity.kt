package com.opencall.relay.online

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.integration.android.IntentIntegrator
import com.opencall.relay.offline.PortraitCaptureActivity
import com.opencall.relay.share.ShareQrBuilder

/**
 * A2.6: OpenCall contacts — add by @username or by scanning a QR / pasting an "ocp:" address, filled from the
 * directory; call one (native WebRTC) or open a chat. Also shows MY address as a QR. No phone numbers.
 */
class OcpContactsActivity : Activity() {
    private lateinit var list: LinearLayout
    private lateinit var input: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((20 * d).toInt(), (24 * d).toInt(), (20 * d).toInt(), (24 * d).toInt()) }
        root.addView(TextView(this).apply { text = "OpenCall contacts"; textSize = 22f })
        input = EditText(this).apply { hint = "@username or ocp: address"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS; isSingleLine = true }
        root.addView(input)
        root.addView(Button(this).apply { text = "Add"; setOnClickListener { addTyped() } })
        root.addView(Button(this).apply { text = "Scan a QR code"; setOnClickListener { scan() } })
        root.addView(Button(this).apply { text = "Show my QR"; setOnClickListener { showMine() } })
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(list)
        setContentView(ScrollView(this).apply { addView(root, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) })
        refresh()
    }

    private fun refresh() {
        list.removeAllViews()
        val contacts = OcpContacts.all(this)
        if (contacts.isEmpty()) list.addView(TextView(this).apply { text = "No OpenCall contacts yet."; setPadding(0, 24, 0, 0) })
        contacts.forEach { c ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 16, 0, 16) }
            row.addView(TextView(this).apply { text = (if (c.name.isNotEmpty()) c.name + "  " else "") + c.label; textSize = 16f }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(Button(this).apply { text = "Message"; setOnClickListener { startActivity(Intent(this@OcpContactsActivity, OnlineThreadActivity::class.java).putExtra(OnlineThreadActivity.EXTRA_PEER, c.ocp)) } })
            row.addView(Button(this).apply { text = "Call"; setOnClickListener { call(c) } })
            row.addView(Button(this).apply { text = "✕"; setOnClickListener { OcpContacts.remove(this@OcpContactsActivity, c.ocp); refresh() } })
            list.addView(row)
        }
    }

    private fun call(c: OcpContacts.Contact) {
        startActivity(Intent(this, OnlineCallActivity::class.java).putExtra(OnlineCallActivity.EXTRA_PLACE_TO, c.ocp))
    }

    private fun addTyped() = addFrom(input.text.toString())

    private fun addFrom(raw: String) {
        val target = OcpContacts.parseTarget(raw)
        if (target == null) { Toast.makeText(this, "Enter an @username or an ocp: address", Toast.LENGTH_LONG).show(); return }
        Toast.makeText(this, "Looking up…", Toast.LENGTH_SHORT).show()
        Thread({
            val rec = OcpContacts.resolve(target)
            runOnUiThread {
                if (rec == null) { Toast.makeText(this, "Not found in the directory", Toast.LENGTH_LONG).show(); return@runOnUiThread }
                OcpContacts.add(this, OcpContacts.Contact(rec.ocp, rec.username, rec.username ?: ""))
                input.setText("")
                refresh()
            }
        }, "OcpLookup").start()
    }

    private fun scan() {
        IntentIntegrator(this).setCaptureActivity(PortraitCaptureActivity::class.java)
            .setDesiredBarcodeFormats(IntentIntegrator.QR_CODE).setPrompt("Scan an OpenCall QR").setBeepEnabled(false).setOrientationLocked(true).initiateScan()
    }

    @Deprecated("zxing IntentIntegrator result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        IntentIntegrator.parseActivityResult(requestCode, resultCode, data)?.contents?.let { addFrom(it) }
    }

    private fun showMine() {
        val acct = OnlineAccount.get(this)
        if (acct == null) { Toast.makeText(this, "Sign in to an online account first", Toast.LENGTH_LONG).show(); return }
        val img = ImageView(this).apply { setImageBitmap(ShareQrBuilder.render(OcpContacts.addressLink(acct.ocp), 720)) }
        android.app.AlertDialog.Builder(this).setTitle(acct.username?.let { "@$it" } ?: "My address")
            .setMessage(acct.ocp).setView(img).setPositiveButton("Close", null).show()
    }
}
