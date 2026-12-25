package com.opencall.relay.online

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * A2.1: the Account screen — create @username + password / sign in / 12 words. Programmatic views (no Compose).
 * No phone number is asked for or stored. Heavy work (600k-iteration PBKDF2, HTTP) runs on a background thread.
 */
class AccountActivity : Activity() {
    private lateinit var root: LinearLayout
    private val words by lazy { Bip39.loadWordlist(this) }
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.opencall.relay.SecureScreen.apply(window)
        val scroll = ScrollView(this)
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(24), dp(20), dp(24)) }
        scroll.addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(scroll)
        render()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun text(s: String, size: Float = 15f, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, dp(6), 0, dp(6))
    }

    private fun field(hint: String, password: Boolean = false, multiline: Boolean = false) = EditText(this).apply {
        this.hint = hint
        inputType = when {
            password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            multiline -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        isSingleLine = !multiline
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply { text = label; setOnClickListener { onClick() } }

    private fun render() {
        root.removeAllViews()
        root.addView(text("Online account", 22f, true))
        if (com.opencall.relay.LaunchFlags.showGatewayEntry()) root.addView(button("Gateway & twin groups") { startActivity(android.content.Intent(this, com.opencall.relay.offline.GatewayActivity::class.java)) })
        val acct = OnlineAccount.get(this)
        if (acct != null) renderSignedIn(acct) else renderSignedOut()
    }

    private fun renderSignedIn(acct: OnlineAccount.Loaded) {
        root.addView(text(acct.username?.let { "@$it" } ?: "No @username yet", 18f, true))
        root.addView(text(acct.ocp, 12f))
        root.addView(button("Copy address") {
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("ocp", acct.ocp))
            Toast.makeText(this, "Address copied", Toast.LENGTH_SHORT).show()
        })
        root.addView(button("Show my 12 recovery words") { showPhrase(acct.phrase, firstTime = false) })
        root.addView(button("Sign out of this device") {
            OnlineAccount.signOut(this); DeviceCert.clear(this); OnlineSession.get(this).refresh(); render()
        })
        root.addView(text("Your phone number is never used. Mesh chat and calls keep working without this account."))
    }

    private fun renderSignedOut() {
        root.addView(text("Create an @username, or sign in on this phone. No phone number needed."))
        root.addView(text("Create a new account", 17f, true))
        val cu = field("@username (3–20 letters, digits, _)"); val cp = field("Password (8+ characters)", password = true)
        root.addView(cu); root.addView(cp)
        root.addView(button("Create account") { runCreate(cu.text.toString(), cp.text.toString()) })
        root.addView(text("Sign in", 17f, true))
        val su = field("@username"); val sp = field("Password", password = true)
        root.addView(su); root.addView(sp)
        root.addView(button("Sign in") { runSignIn(su.text.toString(), sp.text.toString()) })
        root.addView(text("Use my 12 words", 17f, true))
        val ph = field("12 recovery words", multiline = true)
        root.addView(ph)
        root.addView(button("Restore from words") { runWords(ph.text.toString()) })
    }

    private fun showPhrase(phrase: String, firstTime: Boolean) {
        root.removeAllViews()
        root.addView(text("Your 12 recovery words", 20f, true))
        root.addView(text(phrase, 18f).apply { gravity = Gravity.CENTER; setPadding(0, dp(16), 0, dp(16)) })
        root.addView(text("Write them down and keep them private. They are the only way to recover this account if you forget the password. Never share them."))
        root.addView(button(if (firstTime) "I wrote them down" else "Done") { render() })
    }

    private fun work(label: String, job: () -> Unit) {
        if (busy) return
        busy = true
        Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
        Thread({
            try { job() } finally { busy = false }
        }, "AccountWork").start()
    }

    private fun errorText(code: String) = when (code) {
        "invalid_username" -> "Username must be 3–20 characters: a–z, 0–9, _"
        "weak_password" -> "Password must be at least 8 characters"
        "username_taken" -> "That @username is taken"
        "invalid_credentials", "bad_blob" -> "Wrong username or password"
        "invalid_phrase" -> "Those are not valid recovery words"
        "network" -> "Can't reach the server — check your connection"
        "rate_limited", "locked" -> "Too many attempts — try again later"
        else -> "Failed ($code)"
    }

    private fun after(outcome: AccountService.Outcome, phraseToShow: String? = null) = runOnUiThread {
        when (outcome) {
            is AccountService.Outcome.Error -> Toast.makeText(this, errorText(outcome.code), Toast.LENGTH_LONG).show()
            is AccountService.Outcome.Ok -> {
                OnlineSession.get(this).refresh()
                if (!outcome.directoryPublished) Toast.makeText(this, "Signed in. Directory not reachable yet — will retry later.", Toast.LENGTH_LONG).show()
                if (phraseToShow != null) showPhrase(phraseToShow, firstTime = true) else render()
            }
        }
    }

    private fun runCreate(user: String, pass: String) = work("Creating account…") {
        val (outcome, phrase) = AccountService.create(applicationContext, user, pass, words)
        after(outcome, phrase)
    }

    private fun runSignIn(user: String, pass: String) = work("Signing in…") { after(AccountService.signInPassword(applicationContext, user, pass)) }

    private fun runWords(phrase: String) = work("Restoring…") { after(AccountService.signInWords(applicationContext, phrase, words)) }
}
