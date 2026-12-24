package com.opencall.relay.onboarding

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.appcompat.app.AlertDialog
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * L2: first-run permission rationale. One plain-language screen per permission group, shown BEFORE the system prompt, in order.
 * The pure part ([stepsFor]) is unit-tested; [run] shows them as dialogs and ends with the battery-optimisation prompt.
 * Declining any step never blocks the app: the feature asks again at its point of use.
 */
object PermissionRationale {
    data class Step(val id: String, val title: String, val why: String, val permissions: List<String>)

    fun stepsFor(sdk: Int): List<Step> {
        val s = ArrayList<Step>()
        s.add(Step("mic", "Microphone", "To talk in calls and push-to-talk with people nearby. Audio goes straight to them, never to a server.", listOf(Manifest.permission.RECORD_AUDIO)))
        s.add(Step("camera", "Camera", "To send video in a call and to scan QR codes that join a group.", listOf(Manifest.permission.CAMERA)))
        val nearby = ArrayList<String>()
        if (sdk >= 33) nearby.add("android.permission.NEARBY_WIFI_DEVICES")
        if (sdk >= 31) { nearby.add("android.permission.BLUETOOTH_ADVERTISE"); nearby.add("android.permission.BLUETOOTH_CONNECT"); nearby.add("android.permission.BLUETOOTH_SCAN") }
        if (sdk < 33) nearby.add(Manifest.permission.ACCESS_FINE_LOCATION)           // Wi-Fi Direct discovery needs location before Android 13
        s.add(Step("nearby", "Nearby devices", "To find and connect to other phones around you without internet. OpenCall does not track where you are for this.", nearby))
        s.add(Step("location", "Location (for SOS)", "Only used when you send an SOS, so nearby phones can see where you are. Never uploaded.", listOf(Manifest.permission.ACCESS_FINE_LOCATION)))
        if (sdk >= 33) s.add(Step("notifications", "Notifications", "To show incoming calls, chat messages and SOS alerts while the app is in the background.", listOf("android.permission.POST_NOTIFICATIONS")))
        return s.map { it.copy(permissions = it.permissions.distinct()) }
    }

    fun run(activity: Activity, onDone: () -> Unit) {
        val steps = stepsFor(Build.VERSION.SDK_INT).filter { st -> st.permissions.any { ContextCompat.checkSelfPermission(activity, it) != android.content.pm.PackageManager.PERMISSION_GRANTED } }
        fun next(i: Int) {
            if (activity.isFinishing) return
            if (i >= steps.size) { batteryPrompt(activity, onDone); return }
            val st = steps[i]
            AlertDialog.Builder(activity).setTitle(st.title).setMessage(st.why)
                .setPositiveButton("Continue") { _, _ ->
                    ActivityCompat.requestPermissions(activity, st.permissions.toTypedArray(), 6100 + i)
                    activity.window.decorView.postDelayed({ next(i + 1) }, 600)
                }
                .setNegativeButton("Not now") { _, _ -> next(i + 1) }
                .setCancelable(false).show()
        }
        next(0)
    }

    private fun batteryPrompt(activity: Activity, onDone: () -> Unit) {
        val pm = activity.getSystemService(PowerManager::class.java)
        if (pm == null || pm.isIgnoringBatteryOptimizations(activity.packageName)) { onDone(); return }
        AlertDialog.Builder(activity).setTitle("Keep calls and SOS alive")
            .setMessage("Android may stop OpenCall in the background to save battery, and then calls, chat and SOS from nearby phones would not reach you. Allow OpenCall to run unrestricted?")
            .setPositiveButton("Allow") { _, _ ->
                try { activity.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + activity.packageName))) } catch (_: Exception) { }
                onDone()
            }
            .setNegativeButton("Not now") { _, _ -> onDone() }
            .setCancelable(false).show()
    }
}
