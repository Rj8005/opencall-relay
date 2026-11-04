package com.opencall.relay.share

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale

/**
 * Share OpenCall: send this app's own APK to a phone that doesn't have it, by
 * Bluetooth or the system share sheet (see [ShareEntry]). No network of its
 * own. A split install has no single file to send, so only the reason is
 * shown. Portrait only.
 */
class ShareActivity : AppCompatActivity() {

    /** Local copy of the offline screen's palette values (DAY = the slate theme, NIGHT = red monochrome). */
    private class Palette(night: Boolean) {
        val bgBase = if (night) 0xFF0A0000.toInt() else 0xFF14171c.toInt()
        val bgRaised = if (night) 0xFF1E0000.toInt() else 0xFF232932.toInt()
        val accent = if (night) 0xFFD40000.toInt() else 0xFFEF9F27.toInt()
        val onAccent = if (night) 0xFF0A0000.toInt() else 0xFF412402.toInt()
        val textPrimary = if (night) 0xFFC80000.toInt() else 0xFFdbe3ec.toInt()
        val textSecondary = if (night) 0xFF8C0000.toInt() else 0xFF8b96a5.toInt()
        val textMuted = if (night) 0xFF5A0000.toInt() else 0xFF5d6774.toInt()
    }

    private lateinit var palette: Palette
    private var density = 1f

    private lateinit var infoText: TextView
    private lateinit var sendBox: LinearLayout
    private lateinit var reasonText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        density = resources.displayMetrics.density
        val night = getSharedPreferences("opencall", MODE_PRIVATE).getBoolean("night_mode", false)
        palette = Palette(night)
        setContentView(buildUi())

        val splits = applicationInfo.splitSourceDirs
        if (splits != null && splits.isNotEmpty()) {
            showUnavailable("This install of OpenCall comes in several parts, so it can't be sent as a file.")
        } else {
            ShareApkPreparer.prepare(this) { result -> onPrepared(result) }
        }
    }

    private fun onPrepared(result: ShareApkResult) {
        if (isFinishing || isDestroyed) return
        when (result) {
            is ShareApkResult.Ready -> {
                val mb = String.format(Locale.US, "%.1f MB", result.sizeBytes / (1024.0 * 1024.0))
                infoText.text = "OpenCall ${result.versionName} · $mb · SHA-256 ${result.sha256Hex.take(12)}"
            }
            ShareApkResult.Split ->
                showUnavailable("This install of OpenCall comes in several parts, so it can't be sent as a file.")
            is ShareApkResult.Failed -> showUnavailable(result.reason)
        }
    }

    /** Only the reason: no file, no send buttons. */
    private fun showUnavailable(reason: String) {
        sendBox.visibility = View.GONE
        infoText.visibility = View.GONE
        reasonText.text = reason
        reasonText.visibility = View.VISIBLE
    }

    // ── UI ──────────────────────────────────────────────────────────────────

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
        column.addView(body("Send OpenCall to a phone that doesn't have it", palette.textPrimary, 16f).apply {
            setPadding(0, dp(12), 0, dp(6))
        })

        reasonText = body("", palette.textPrimary, 16f).apply { visibility = View.GONE }
        column.addView(reasonText)

        infoText = body("Reading the app file…", palette.textMuted, 13f)
        column.addView(infoText)

        sendBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        sendBox.addView(body(
            "Only share with people you trust. The other phone will install an app from you.",
            palette.textSecondary, 14f
        ))
        sendBox.addView(
            makeButton("Send via Bluetooth", filled = true) { ShareEntry.shareViaBluetooth(this) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)).apply { topMargin = dp(16) }
        )
        sendBox.addView(
            makeButton("Send another way", filled = false) { ShareEntry.shareViaSheet(this) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)).apply { topMargin = dp(10) }
        )
        val help = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(palette.bgRaised)
            }
        }
        help.addView(body(
            "On the other phone: accept the incoming file, open it, and allow installs from that app if asked. Android only.",
            palette.textPrimary, 14f
        ))
        sendBox.addView(
            help,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(16) }
        )
        column.addView(sendBox)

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
            setTextColor(if (filled) palette.onAccent else palette.accent)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                if (filled) {
                    setColor(palette.accent)
                } else {
                    setColor(Color.TRANSPARENT)
                    setStroke(dp(2), palette.accent)
                }
            }
            setOnClickListener { onClick() }
        }

    private fun body(text: String, color: Int, sizeSp: Float): TextView =
        TextView(this).apply {
            this.text = text
            textSize = sizeSp
            setTextColor(color)
            setPadding(0, dp(6), 0, dp(6))
        }
}
