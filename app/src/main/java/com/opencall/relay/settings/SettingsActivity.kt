package com.opencall.relay.settings

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.opencall.relay.account.AccountDeletionClient
import com.opencall.relay.account.AccountStore
import com.opencall.relay.databinding.ActivitySettingsBinding
import com.opencall.relay.dialer.ui.runOffMainThread
import com.opencall.relay.offline.OfflineCallActivity
import com.opencall.relay.offline.OfflineCallService
import com.opencall.relay.offline.OfflineIdentity

/**
 * PART 4.1/4.2: rather than physically relocating OfflineCallActivity's own
 * Settings sub-tab content out of that 6955-line, already-stable Activity
 * (real extraction risk for a two-week-stabilised screen, see the task's
 * report), "Offline mesh settings" below jumps back into OfflineCallActivity
 * pre-selected on that tab — same reachability the brief asks for, zero risk
 * to code the brief explicitly asked not to touch beyond additive chrome.
 *
 * cleanup: Call Bridge (bridge status/Start Bridge/bridge mode/server URL/
 * bridge's own OCP address/OCP credits) was a dropped product direction and
 * has been removed from this screen entirely — it is no longer reachable
 * here at any flag state. The underlying bridge/carrier integration
 * (RelayService/RelayForegroundService, RelaySettingsFragment, the
 * WebSocket signal client) is untouched; this was a Settings-surface-only
 * removal. RelayService/RelayForegroundService stay imported — still used
 * by [performAccountDeletion]'s own cleanup, unrelated to the removed UI.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // PART 2.2: targetSdk 36 — edge-to-edge is mandatory, no opt-out.
        com.opencall.relay.shell.AppShell.applySystemBarInsets(binding.root)

        binding.btnSettingsBack.setOnClickListener { finish() }

        renderAccountSection()
        renderIdentitySection()
        setupIdentitySection()
        binding.tvChangeAccount.setOnClickListener {
            com.opencall.relay.SetupReset.request()
            startActivity(Intent(this, com.opencall.relay.MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                putExtra(com.opencall.relay.MainActivity.EXTRA_RESET_SETUP, true)
            })
            finish()
        }
        binding.rowOfflineMeshSettings.setOnClickListener {
            startActivity(Intent(this, OfflineCallActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                putExtra(OfflineCallActivity.EXTRA_OPEN_SETTINGS_TAB, true)
            })
        }
        binding.tvDeleteAccount.setOnClickListener { confirmDeleteAccount() }
        addShareRow()
        addOnlineAccountRow()
        addAboutRows()
        if (com.opencall.relay.BuildConfig.DEBUG) addBleLinkTestRow()
    }

    /** Developer tool entry: a row right under "Share OpenCall" (same card look) that opens the Bluetooth link
     *  test screen. Built in code like [addShareRow] so activity_settings.xml stays untouched. */
    private fun addBleLinkTestRow() {
        val anchor = binding.rowOfflineMeshSettings
        val parent = anchor.parent as? android.widget.LinearLayout ?: return
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setBackgroundResource(com.opencall.relay.R.drawable.card_bg)
            setPadding(pad, pad, pad, pad)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                // Debug source set only, so it is named rather than referenced.
                startActivity(Intent().setClassName(this@SettingsActivity, "com.opencall.relay.ble.BleLinkTestActivity"))
            }
        }
        row.addView(android.widget.TextView(this).apply {
            text = "Bluetooth link test (developer)"
            textSize = 14f
            setTextColor(androidx.core.content.ContextCompat.getColor(this@SettingsActivity, com.opencall.relay.R.color.text_primary))
        }, android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(android.widget.TextView(this).apply {
            text = "›"
            textSize = 18f
            setTextColor(androidx.core.content.ContextCompat.getColor(this@SettingsActivity, com.opencall.relay.R.color.text_secondary))
        })
        // The share row sits directly after the anchor; this one goes after it.
        parent.addView(
            row,
            parent.indexOfChild(anchor) + 2,
            android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (20 * density).toInt() }
        )
    }
    /** Q7: About — version, privacy policy, terms. Plain rows that open the public pages in the browser. */
    private fun addAboutRows() {
        val anchor = binding.rowOfflineMeshSettings
        val parent = anchor.parent as? android.widget.LinearLayout ?: return
        val d = resources.displayMetrics.density
        val pad = (16 * d).toInt()
        fun row(label: String, url: String?) = android.widget.TextView(this).apply {
            text = label
            textSize = 14f
            minHeight = (48 * d).toInt()                                   // Q2: 48 dp touch target
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(pad, 0, pad, 0)
            setTextColor(androidx.core.content.ContextCompat.getColor(this@SettingsActivity, com.opencall.relay.R.color.text_primary))
            setBackgroundResource(com.opencall.relay.R.drawable.card_bg)
            if (url != null) {
                isClickable = true; isFocusable = true
                contentDescription = "$label, opens in browser"
                setOnClickListener { try { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) } catch (_: Exception) { } }
            }
        }
        val lp = { android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = (8 * d).toInt() } }
        var at = parent.indexOfChild(anchor) + 1
        parent.addView(row("OpenCall ${com.opencall.relay.BuildConfig.VERSION_NAME} \u00B7 Offline mode works without an account", null), at++, lp())
        parent.addView(row("Privacy policy  \u203A", com.opencall.relay.LegalLinks.PRIVACY), at++, lp())
        parent.addView(row("Terms of use  \u203A", com.opencall.relay.LegalLinks.TERMS), at++, lp())
    }

    /** A2.1: "Online account" row — create / sign in with @username, password or the 12 words. */
    private fun addOnlineAccountRow() {
        if (!com.opencall.relay.LaunchFlags.showOnlineAccountEntry()) return           // L1
        val anchor = binding.rowOfflineMeshSettings
        val parent = anchor.parent as? android.widget.LinearLayout ?: return
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setBackgroundResource(com.opencall.relay.R.drawable.card_bg)
            setPadding(pad, pad, pad, pad)
            isClickable = true
            isFocusable = true
            setOnClickListener { startActivity(Intent(this@SettingsActivity, com.opencall.relay.online.AccountActivity::class.java)) }
        }
        val u = com.opencall.relay.online.OnlineAccount.username(this)
        row.addView(android.widget.TextView(this).apply {
            text = if (com.opencall.relay.online.OnlineAccount.isSignedIn(this@SettingsActivity)) "Online account" + (u?.let { " (@$it)" } ?: "") else "Online account — sign in or create"
            textSize = 14f
            setTextColor(androidx.core.content.ContextCompat.getColor(this@SettingsActivity, com.opencall.relay.R.color.text_primary))
        }, android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(android.widget.TextView(this).apply {
            text = "›"
            textSize = 18f
            setTextColor(androidx.core.content.ContextCompat.getColor(this@SettingsActivity, com.opencall.relay.R.color.text_secondary))
        })
        parent.addView(
            row,
            parent.indexOfChild(anchor) + 1,
            android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (20 * density).toInt() }
        )
    }


    /** Share OpenCall: a row under "Offline mesh settings" built here (same card look as that row) rather
     *  than in activity_settings.xml. Launches ShareActivity directly; ShareApkService refuses with a
     *  reason when the mesh/SOS is busy or the install can't be shared. */
    private fun addShareRow() {
        val anchor = binding.rowOfflineMeshSettings
        val parent = anchor.parent as? android.widget.LinearLayout ?: return
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setBackgroundResource(com.opencall.relay.R.drawable.card_bg)
            setPadding(pad, pad, pad, pad)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                startActivity(Intent(this@SettingsActivity, com.opencall.relay.share.ShareActivity::class.java))
            }
        }
        row.addView(android.widget.TextView(this).apply {
            text = "Share OpenCall"
            textSize = 14f
            setTextColor(androidx.core.content.ContextCompat.getColor(this@SettingsActivity, com.opencall.relay.R.color.text_primary))
        }, android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(android.widget.TextView(this).apply {
            text = "›"
            textSize = 18f
            setTextColor(androidx.core.content.ContextCompat.getColor(this@SettingsActivity, com.opencall.relay.R.color.text_secondary))
        })
        parent.addView(
            row,
            parent.indexOfChild(anchor) + 1,
            android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (20 * density).toInt() }
        )
    }

    private fun renderAccountSection() {
        val account = AccountStore.get(this)
        binding.tvAccountNodeId.text = "Device ID: ${account.nodeIdHex}"
        binding.tvAccountDisplayName.text = account.displayName
        binding.tvAccountSim.text = if (account.simNumber != null)
            "SIM: ${account.simNumber}${if (account.simVerified) " (verified)" else " (unverified)"}"
        else "No SIM number on file"
        binding.tvAccountSip.text = if (account.sipUsername != null)
            "International calling: signed in as ${account.sipUsername}"
        else "No international calling account"
    }

    // ── PART 5.1 (batch B): Identity — the NATIVE Ed25519 identity only ──
    // (AccountStore/OfflineIdentity). The PWA's own client-side identity is
    // not surfaced here and not bridged — it does not exist as far as this
    // app is concerned. tv_ocp_address (Relay node > Relay mode card) is
    // NOT wired here: 5.3 says don't touch the Relay node section, and that
    // field is a different address entirely — the relay subsystem's own
    // registration id (RelayService.getRelayId()), not this identity. See
    // the batch report for this conflict between 5.2 and 5.3.

    /** PART 5.1: a native-only display format — "ocp:" + this device's own
     *  8-byte mesh node id (the same [AccountStore.Account.nodeIdHex]
     *  already shown elsewhere in this Activity as "Device ID: ..."). NOT the
     *  same namespace as the PWA's own ocp: addresses (a completely
     *  separate Ed25519 keypair, generated client-side in JS from a BIP-39
     *  mnemonic) — the two are not interchangeable and a peer on one system
     *  cannot be found via the other. */
    private fun nativeOcpAddress(account: AccountStore.Account): String = "ocp:${account.nodeIdHex}"

    private fun renderIdentitySection() {
        val account = AccountStore.get(this)
        binding.tvIdentityDisplayName.text = account.displayName
        binding.tvIdentityNodeId.text = account.nodeIdHex
        // PART 5.2: never left on a permanent loading string — always the
        // real address, or "unavailable" if something (get() itself,
        // OfflineIdentity's own Keystore path) somehow throws.
        binding.tvIdentityOcpAddress.text = try {
            nativeOcpAddress(account)
        } catch (e: Exception) {
            "unavailable"
        }
    }

    private fun setupIdentitySection() {
        binding.tvIdentityEditName.setOnClickListener { showEditDisplayNameDialog() }
        binding.tvIdentityCopyOcp.setOnClickListener {
            val text = binding.tvIdentityOcpAddress.text.toString()
            if (text == "unavailable") return@setOnClickListener
            val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("OCP address", text))
            android.widget.Toast.makeText(this, "OCP address copied", android.widget.Toast.LENGTH_SHORT).show()
        }
        binding.tvIdentityBackup.setOnClickListener { showBackupIdentityDialog() }
        binding.tvIdentityShowQr.setOnClickListener { showIdentityQrDialog() }
    }

    private fun showEditDisplayNameDialog() {
        val input = android.widget.EditText(this).apply {
            setText(AccountStore.get(this@SettingsActivity).displayName)
            setSelection(text.length)
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Display name")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val saved = OfflineIdentity.setDisplayName(this, input.text.toString())
                if (saved == null) {
                    android.widget.Toast.makeText(this, "Enter a name", android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    renderIdentitySection()
                    renderAccountSection()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** PART 5.1: "back up identity" for the NATIVE mesh key means something
     *  different here than on the PWA — OfflineIdentity's private key is
     *  AES-GCM-encrypted with a key that never leaves AndroidKeyStore (see
     *  that class's own doc: "operations on the key, never the key itself")
     *  and has no export path by design; a lost/reinstalled identity is
     *  meant to generate a fresh one, never silently recovered. Rather than
     *  add a new key-export capability (a real change to that security
     *  posture this task didn't ask for), this is honest about that and
     *  backs up the one thing that *can* survive a reinstall: the public
     *  OCP address/node id, so contacts can at least be told "this is who I
     *  was." */
    private fun showBackupIdentityDialog() {
        val account = AccountStore.get(this)
        val address = try { nativeOcpAddress(account) } catch (e: Exception) { "unavailable" }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Back up identity")
            .setMessage(
                "Your OpenCall mesh identity's private key lives in this device's " +
                "hardware-backed keystore and never leaves it — there is no seed " +
                "phrase to export. If you reinstall the app or move to a new " +
                "device, a new identity is generated automatically; your contacts " +
                "will see it as a new device.\n\n" +
                "What you CAN back up is your public address, so you can tell " +
                "contacts who you were:\n\n$address"
            )
            .setPositiveButton("Copy address") { _, _ ->
                if (address != "unavailable") {
                    val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("OCP address", address))
                    android.widget.Toast.makeText(this, "OCP address copied", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    /** PART 5.1: same ZXing encoder (`com.journeyapps.barcodescanner.
     *  BarcodeEncoder`) OfflineCallActivity's own QR screens already use —
     *  no new dependency. */
    private fun showIdentityQrDialog() {
        val account = AccountStore.get(this)
        val address = try { nativeOcpAddress(account) } catch (e: Exception) { null }
        if (address == null) {
            android.widget.Toast.makeText(this, "OCP address unavailable", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val density = resources.displayMetrics.density
        val qrSize = (240 * density).toInt()
        val bitmap = try {
            com.journeyapps.barcodescanner.BarcodeEncoder()
                .encodeBitmap(address, com.google.zxing.BarcodeFormat.QR_CODE, qrSize, qrSize)
        } catch (e: Exception) {
            null
        }
        if (bitmap == null) {
            android.widget.Toast.makeText(this, "Couldn't generate QR code", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val imageView = android.widget.ImageView(this).apply {
            setImageBitmap(bitmap)
            contentDescription = "QR code of your address"                              // B3
            val pad = (24 * density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Your OCP address")
            .setView(imageView)
            .setPositiveButton("Close", null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        renderAccountSection()
        renderIdentitySection()
    }

    // ── PART 5.4: account deletion ──────────────────────────────────────

    /** Names EXACTLY what gets deleted, per that instruction — no vague
     *  "your account and data" wording. */
    private fun confirmDeleteAccount() {
        val username = com.opencall.relay.online.OnlineAccount.username(this)
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Delete account?")
            .setMessage(com.opencall.relay.account.AccountDeletionText.confirmMessage(
                com.opencall.relay.online.OnlineAccount.isSignedIn(this), username))
            .setPositiveButton("Delete account") { _, _ -> performAccountDeletion() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun performAccountDeletion() {
        if (!com.opencall.relay.account.AccountDeletionText.needsServerCall(com.opencall.relay.online.OnlineAccount.isSignedIn(this))) {
            wipeAllLocalData()
            return
        }
        val account = AccountStore.get(this)
        runOffMainThread(
            work = {
                val online = com.opencall.relay.online.OnlineAccount.get(applicationContext)
                online != null && AccountDeletionClient.requestDeletion(online.key, account.nodeIdHex, account.sipUsername)
            },
            onResult = { serverConfirmed ->
                // The local wipe happens regardless of the server result, so an unreachable server
                // never traps a user — but say so first, because the wipe also destroys the account key.
                if (serverConfirmed) wipeAllLocalData()
                else androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("Server not reached")
                    .setMessage("Your online account may still exist on the server. Data on this phone will be erased now.")
                    .setCancelable(false)
                    .setPositiveButton("Erase") { _, _ -> wipeAllLocalData() }
                    .show()
            }
        )
    }

    /** Every file, preference, cache and Keystore key of this app; the system then ends the process. */
    private fun wipeAllLocalData() {
        stopService(Intent(this, OfflineCallService::class.java).apply { action = OfflineCallService.ACTION_STOP })
        val cleared = getSystemService(android.app.ActivityManager::class.java).clearApplicationUserData()
        if (!cleared) android.widget.Toast.makeText(
            this, "Couldn't erase. Use Android Settings > Apps > OpenCall > Clear storage.", android.widget.Toast.LENGTH_LONG
        ).show()
    }
}
