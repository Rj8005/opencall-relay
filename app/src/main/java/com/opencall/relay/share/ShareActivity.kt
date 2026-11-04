package com.opencall.relay.share

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * Share OpenCall: the screen for sending this app to a phone that doesn't
 * have it. It only reflects [ShareSession] and asks [ShareApkService] to
 * start or stop — closing this screen never stops sharing; the Stop button,
 * the notification's Stop action, or a timeout does. Portrait only.
 */
class ShareActivity : AppCompatActivity() {

    private enum class Step { WIFI, PAGE }

    /** Local copy of the offline screen's palette values (DAY = the slate theme, NIGHT = red monochrome). */
    private class Palette(night: Boolean) {
        val bgBase = if (night) 0xFF0A0000.toInt() else 0xFF14171c.toInt()
        val bgRaised = if (night) 0xFF1E0000.toInt() else 0xFF232932.toInt()
        val contour = if (night) 0xFF3A0000.toInt() else 0xFF2a3038.toInt()
        val accent = if (night) 0xFFD40000.toInt() else 0xFFEF9F27.toInt()
        val onAccent = if (night) 0xFF0A0000.toInt() else 0xFF412402.toInt()
        val textPrimary = if (night) 0xFFC80000.toInt() else 0xFFdbe3ec.toInt()
        val textSecondary = if (night) 0xFF8C0000.toInt() else 0xFF8b96a5.toInt()
        val textMuted = if (night) 0xFF5A0000.toInt() else 0xFF5d6774.toInt()
        val ok = if (night) 0xFFC80000.toInt() else 0xFF5DCAA5.toInt()
        val warn = if (night) 0xFFE60000.toInt() else 0xFFEF9F27.toInt()
    }

    private lateinit var palette: Palette
    private var density = 1f

    private lateinit var noticeText: TextView
    private lateinit var contentBox: LinearLayout
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private lateinit var otherWayButton: Button
    private lateinit var bluetoothButton: Button
    private lateinit var settingsButton: Button

    private var step = Step.WIFI
    private var userStarted = false
    private var notice: String? = null
    private var showSettingsButton = false
    private var unsupportedReason: String? = null

    private var qrFor: ShareState.Ready? = null
    private var qrWifi: Bitmap? = null
    private var qrPage: Bitmap? = null

    private val sessionListener: (ShareState) -> Unit = { render(it) }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result -> onPermissionResult(result) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        density = resources.displayMetrics.density
        val night = getSharedPreferences("opencall", MODE_PRIVATE).getBoolean("night_mode", false)
        palette = Palette(night)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        unsupportedReason = computeUnsupportedReason()
        setContentView(buildUi())
    }

    override fun onStart() {
        super.onStart()
        ShareSession.addListener(sessionListener)
    }

    override fun onStop() {
        super.onStop()
        ShareSession.removeListener(sessionListener)
    }

    // ── UI construction ─────────────────────────────────────────────────────

    private fun dp(v: Int): Int = (v * density).toInt()

    private fun buildUi(): View {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
        }
        column.addView(TextView(this).apply {
            text = "Share the app"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.textPrimary)
        })
        noticeText = TextView(this).apply {
            textSize = 14f
            setTextColor(palette.warn)
            setPadding(0, dp(8), 0, 0)
            visibility = View.GONE
        }
        column.addView(noticeText)
        contentBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(16), 0, dp(8))
        }
        column.addView(contentBox)

        startButton = makeButton("Start sharing", filled = true) { onStartClicked() }
        stopButton = makeButton("Stop sharing", filled = true) { onStopClicked() }
        settingsButton = makeButton("Open app settings", filled = false) { openAppSettings() }
        bluetoothButton = makeButton("Send via Bluetooth", filled = false) { ShareEntry.shareViaBluetooth(this) }
        otherWayButton = makeButton("Send another way", filled = false) { ShareEntry.shareViaSheet(this) }
        listOf(startButton, stopButton, settingsButton, bluetoothButton, otherWayButton).forEach { b ->
            column.addView(b, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52)
            ).apply { topMargin = dp(10) })
        }

        return ScrollView(this).apply {
            setBackgroundColor(palette.bgBase)
            isFillViewport = true
            addView(column, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun makeButton(label: String, filled: Boolean, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 16f
            stateListAnimator = null
            applyButtonStyle(this, filled)
            setOnClickListener { onClick() }
        }

    private fun applyButtonStyle(b: Button, filled: Boolean) {
        b.setTextColor(if (filled) palette.onAccent else palette.accent)
        b.background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            if (filled) {
                setColor(palette.accent)
            } else {
                setColor(Color.TRANSPARENT)
                setStroke(dp(2), palette.accent)
            }
        }
    }

    private fun body(text: String, color: Int = palette.textSecondary, sizeSp: Float = 15f): TextView =
        TextView(this).apply {
            this.text = text
            textSize = sizeSp
            setTextColor(color)
            setPadding(0, dp(6), 0, dp(6))
        }

    private fun card(): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(palette.bgRaised)
            }
        }

    // ── rendering ───────────────────────────────────────────────────────────

    private fun render(raw: ShareState) {
        if (!::contentBox.isInitialized) return
        // A Stopped/Error left over from an earlier session isn't news on a fresh open.
        val state = if (!userStarted && raw.isTerminal) ShareState.Idle else raw
        contentBox.removeAllViews()

        when (state) {
            ShareState.Idle -> showIntro()
            ShareState.Preparing -> showBusy("Preparing the app file…")
            ShareState.StartingHotspot -> showBusy("Starting the share network…")
            is ShareState.Ready -> showReady(state, emptyList(), 0)
            is ShareState.Active -> showReady(state.ready, state.clients, state.completedDownloads)
            is ShareState.Stopped -> showEnded(state.reason, isError = false)
            is ShareState.Error -> showEnded(state.reason, isError = true)
        }

        val running = !state.isTerminal
        stopButton.visibility = if (running) View.VISIBLE else View.GONE
        startButton.visibility = if (!running && unsupportedReason == null) View.VISIBLE else View.GONE
        startButton.text = if (state is ShareState.Stopped || state is ShareState.Error) "Share again" else "Start sharing"
        settingsButton.visibility = if (showSettingsButton && !running) View.VISIBLE else View.GONE
        bluetoothButton.visibility = if (!running) View.VISIBLE else View.GONE
        noticeText.text = notice ?: ""
        noticeText.visibility = if (notice.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    private fun showIntro() {
        val reason = unsupportedReason
        if (reason != null) {
            contentBox.addView(body(reason, palette.textPrimary, 16f))
            contentBox.addView(body("You can still send the app through another app."))
            return
        }
        contentBox.addView(body(
            "Send OpenCall to a phone that doesn't have it. This phone makes a temporary Wi-Fi hotspot " +
                "(no internet needed); the other phone joins it and downloads the app from here.",
            palette.textPrimary, 16f
        ))
        contentBox.addView(body("Only share with people you trust. The other phone will install an app from you."))
    }

    private fun showBusy(text: String) {
        contentBox.addView(body(text, palette.textPrimary, 18f))
        contentBox.addView(body("Keep this screen open."))
    }

    private fun showEnded(reason: String, isError: Boolean) {
        contentBox.addView(body(
            if (isError) "Couldn't start sharing" else "Sharing ended",
            if (isError) palette.warn else palette.textPrimary, 18f
        ))
        contentBox.addView(body(reason, palette.textSecondary, 15f))
    }

    private fun showReady(ready: ShareState.Ready, clients: List<ClientProgress>, completedDownloads: Int) {
        // Step switch
        val switchRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val wifiBtn = makeButton("1  Join Wi-Fi", filled = step == Step.WIFI) { step = Step.WIFI; render(ShareSession.state) }
        val pageBtn = makeButton("2  Open page", filled = step == Step.PAGE) { step = Step.PAGE; render(ShareSession.state) }
        switchRow.addView(wifiBtn, LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(6) })
        switchRow.addView(pageBtn, LinearLayout.LayoutParams(0, dp(48), 1f).apply { leftMargin = dp(6) })
        contentBox.addView(switchRow)

        // QR
        ensureQrFor(ready)
        val bmp = if (step == Step.WIFI) qrWifi else qrPage
        val qrFrame = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, dp(8))
        }
        if (bmp != null) {
            qrFrame.addView(ImageView(this).apply {
                setImageBitmap(bmp)
                setBackgroundColor(Color.WHITE)
                setPadding(dp(12), dp(12), dp(12), dp(12))
                contentDescription = if (step == Step.WIFI) "Wi-Fi join code" else "Download page code"
            })
        } else {
            qrFrame.addView(body("Couldn't draw the code. Type the address below instead.", palette.warn))
        }
        contentBox.addView(qrFrame)
        contentBox.addView(body(
            if (step == Step.WIFI) "Code 1: join this phone's Wi-Fi (${ready.ssid})" else "Code 2: open the download page",
            palette.textSecondary, 14f
        ).apply { gravity = Gravity.CENTER })
        contentBox.addView(body(
            "Sharing over ${if (ready.engine == ShareEngine.WIFI_DIRECT) "Wi-Fi Direct" else "Hotspot"}",
            palette.textMuted, 13f
        ).apply { gravity = Gravity.CENTER })

        // URL, fingerprint, version/size
        contentBox.addView(TextView(this).apply {
            text = ready.url
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.textPrimary)
            gravity = Gravity.CENTER
            setTextIsSelectable(true)
            setPadding(0, dp(10), 0, dp(4))
        })
        val mb = String.format(Locale.US, "%.1f MB", ready.sizeBytes / (1024.0 * 1024.0))
        contentBox.addView(body(
            "OpenCall ${ready.versionName} · $mb · fingerprint ${ready.sha256.take(12)}",
            palette.textMuted, 13f
        ).apply { gravity = Gravity.CENTER })

        // Connected / progress
        val engineCount = ready.engineClients ?: 0
        if (clients.isNotEmpty() || engineCount > 0) {
            val box = card()
            box.addView(body("${maxOf(engineCount, clients.size)} connected", palette.ok, 16f))
            if (completedDownloads > 0) {
                box.addView(body("Sent to $completedDownloads ${if (completedDownloads == 1) "phone" else "phones"}", palette.ok, 16f))
            }
            clients.forEachIndexed { i, c ->
                val line = when {
                    c.active -> "Phone ${i + 1}: downloading ${percent(c)}%"
                    c.completed -> "Phone ${i + 1}: download finished"
                    else -> "Phone ${i + 1}: connected"
                }
                box.addView(body(line, palette.textPrimary, 14f))
            }
            contentBox.addView(box, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) })
        }

        // Receiver instructions + trust line
        val help = card()
        val joinHint = if (ready.engine == ShareEngine.WIFI_DIRECT) {
            "Scan code 1 with the camera and join (the network name starts with DIRECT-); if asked, "
        } else {
            "Scan code 1 with the camera and join; if asked, "
        }
        help.addView(body(
            "On the other phone: turn off mobile data. " + joinHint +
                "choose to stay connected. Then scan code 2 (or type the address) and download. " +
                "Allow your browser to install apps when asked.",
            palette.textPrimary, 14f
        ))
        help.addView(body(
            "Only share with people you trust. The other phone will install an app from you.",
            palette.textSecondary, 13f
        ))
        contentBox.addView(help, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) })
    }

    private fun percent(c: ClientProgress): Int =
        if (c.totalBytes <= 0L) 0 else ((c.bytesSent * 100L) / c.totalBytes).toInt().coerceIn(0, 100)

    private fun ensureQrFor(ready: ShareState.Ready) {
        val cached = qrFor
        if (qrWifi != null && cached != null && cached.ssid == ready.ssid && cached.passphrase == ready.passphrase &&
            cached.securityType == ready.securityType && cached.url == ready.url
        ) return
        val side = minOf(resources.displayMetrics.widthPixels - dp(40 + 24), dp(300))
        qrWifi = ShareQrBuilder.render(ShareQrBuilder.wifiPayload(ready.securityType, ready.ssid, ready.passphrase), side)
        qrPage = ShareQrBuilder.render(ShareQrBuilder.urlPayload(ready.url), side)
        qrFor = ready
    }

    // ── actions ─────────────────────────────────────────────────────────────

    private fun computeUnsupportedReason(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return "Sharing over Wi-Fi needs Android 10 or newer."
        }
        val splits = applicationInfo.splitSourceDirs
        if (splits != null && splits.isNotEmpty()) {
            return "This install of OpenCall comes in several parts, so it can't be sent directly over Wi-Fi."
        }
        return null
    }

    private fun requiredPermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            listOf(Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.POST_NOTIFICATIONS)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun onStartClicked() {
        notice = null
        showSettingsButton = false
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Share the app")
                .setMessage(
                    "OpenCall needs permission to create a Wi-Fi hotspot for the other phone" +
                        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) " and to show a sharing notification." else ".")
                )
                .setPositiveButton("Continue") { _, _ -> permissionLauncher.launch(missing.toTypedArray()) }
                .setNegativeButton("Not now", null)
                .show()
            return
        }
        proceedToStart()
    }

    private fun onPermissionResult(result: Map<String, Boolean>) {
        // Notifications are optional: the service runs without them, the status just isn't shown.
        val blockingDenied = result.filter { (perm, granted) ->
            !granted && perm != Manifest.permission.POST_NOTIFICATIONS
        }
        if (blockingDenied.isNotEmpty()) {
            Log.d("OFFTRACE", "SHARE: permission denied ${blockingDenied.keys.joinToString { it.substringAfterLast('.') }}")
            notice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                "Allow Nearby devices, or sharing can't start."
            } else {
                "Allow Location, or sharing can't start."
            }
            showSettingsButton = true
            render(ShareSession.state)
            return
        }
        proceedToStart()
    }

    private fun proceedToStart() {
        // Copy of OfflineCallActivity's check: with the Location switch off the hotspot call is refused.
        if (!isLocationEnabled()) {
            Log.d("OFFTRACE", "SHARE: location services off — not starting")
            Toast.makeText(this, "Turn on Location — required to start the hotspot", Toast.LENGTH_LONG).show()
            notice = "Turn on Location, then tap Start sharing again."
            render(ShareSession.state)
            try { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) } catch (_: Exception) {}
            return
        }
        // "Share again" right after a stop: the previous service instance may still be winding down, and a
        // start sent to it would be swallowed — wait for it to finish rather than hang on Preparing.
        if (ShareApkService.isRunning && ShareSession.state.isTerminal) {
            notice = "Still wrapping up the last session. Try again in a moment."
            render(ShareSession.state)
            return
        }
        notice = null
        userStarted = true
        step = Step.WIFI
        ShareSession.set(ShareState.Preparing)
        try {
            ShareApkService.start(this)
        } catch (e: Exception) {
            Log.w("OFFTRACE", "SHARE: service start failed ${e.javaClass.simpleName}:${e.message}")
            ShareSession.set(ShareState.Error("Couldn't start sharing."))
        }
    }

    private fun onStopClicked() {
        notice = null
        if (ShareApkService.isRunning) {
            ShareApkService.stop(this)
        } else {
            // Nothing is running (a start that never got going) — just clear the screen.
            ShareSession.set(ShareState.Stopped("Stopped."))
        }
    }

    private fun openAppSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            )
        } catch (_: Exception) {}
    }

    private fun isLocationEnabled(): Boolean {
        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lm.isLocationEnabled
        } else {
            @Suppress("DEPRECATION")
            val mode = Settings.Secure.getInt(contentResolver, Settings.Secure.LOCATION_MODE, Settings.Secure.LOCATION_MODE_OFF)
            mode != Settings.Secure.LOCATION_MODE_OFF
        }
    }
}
