package com.opencall.relay.dialer.telecom

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat

/**
 * PART 2.4 — the one check in this whole pillar that must never be wrong.
 * An emergency number is NEVER handed to [com.opencall.relay.dialer.route.CallRouteRegistry],
 * NEVER checked against [com.opencall.relay.dialer.route.SimCallRoute]'s
 * permission/airplane-mode gates, and NEVER shown in this app's own in-call
 * UI as if it were an ordinary call this app is managing — it goes straight
 * to the platform's own emergency-call handling, which the Android Telecom
 * stack guarantees runs regardless of which app is the current default
 * dialer (see [placeViaSystem]'s doc for the exact mechanism and why this
 * is true even though the intent originates from this app).
 *
 * EVERY call-initiation path in this pillar — the keypad's dial button
 * (Part 3.1), a contact/call-log row's call button (Part 3.2/3.3), and
 * [com.opencall.relay.dialer.role.DialerRoleManager]'s own dial handling —
 * must call [isEmergencyNumber] FIRST, before ever touching a [com.opencall.relay.dialer.route.CallRoute].
 */
object EmergencyCallGuard {

    /** Only used below [Build.VERSION_CODES.Q], where
     *  [TelephonyManager.isEmergencyNumber] does not exist yet (it landed in
     *  API 29) — minSdk for this app is 26. NOT exhaustive by design: it is
     *  a floor, not the source of truth. The real, authoritative,
     *  country-aware list is [TelephonyManager]'s own, used on every device
     *  that has it (API 29+ — the large majority of this app's supported
     *  range). Numbers below are the ones that appear on virtually every
     *  "list of emergency numbers by country" reference: 911 (NANP), 112
     *  (EU/GSM standard, also accepted by every GSM handset worldwide as an
     *  alias), 999 (UK/Commonwealth), 000 (Australia), 110/119 (Japan
     *  police/fire), 100/101/102/108 (India police/fire/ambulance/medical),
     *  122 (Egypt). */
    private val STATIC_FALLBACK_EMERGENCY_NUMBERS = setOf(
        "911", "112", "999", "000", "110", "119", "100", "101", "102", "108", "122"
    )

    /** Numbers also recognised behind a single leading '+' or '00' (a user "internationalising" them). */
    private val PREFIXABLE_EMERGENCY_NUMBERS = setOf("112", "911", "999", "100", "101", "102", "108")

    /**
     * The dialled digits (with a leading '+' if typed). Accepts `tel:` / `sip:` / `sips:` forms (user part before
     * '@', parameters dropped). Anything else that is not a digit or '+' is ignored, so USSD strings keep matching
     * as they always have.
     */
    fun normalize(number: String): String {
        var s = number.trim()
        val scheme = Regex("^(tel|sips?):", RegexOption.IGNORE_CASE).find(s)
        if (scheme != null) {
            s = s.substring(scheme.range.last + 1).removePrefix("//")
            s = Regex("%([0-9A-Fa-f]{2})").replace(s) { it.groupValues[1].toInt(16).toChar().toString() }
            s = s.substringBefore('@').substringBefore(';').substringBefore('?')
        }
        return s.filter { it.isDigit() || it == '+' }
    }

    /** The emergency number [number] stands for, or null. Pure; the whole static half of the check. */
    fun staticMatch(number: String): String? {
        val cleaned = normalize(number)
        if (cleaned in STATIC_FALLBACK_EMERGENCY_NUMBERS) return cleaned
        val rest = when {
            cleaned.startsWith("+") -> cleaned.substring(1)
            cleaned.startsWith("00") -> cleaned.substring(2)
            else -> return null
        }
        return rest.takeIf { it in PREFIXABLE_EMERGENCY_NUMBERS }
    }

    fun isEmergencyNumberStatic(number: String): Boolean = staticMatch(number) != null

    /** True if [number] is an emergency number — checked against the
     *  platform's own authoritative list on API 29+, [isEmergencyNumberStatic]
     *  below that. Never throws: a [SecurityException] or any other
     *  failure from the platform API falls back to the static list rather
     *  than silently returning false (a false negative here is the one
     *  mistake this function must never make — a false POSITIVE merely
     *  routes an ordinary call through the system dialer instead of this
     *  app's own UI, mildly annoying; a false NEGATIVE could route a real
     *  emergency call into this app's own SIM/permission/airplane-mode gate
     *  logic instead of guaranteed platform handling). */
    fun isEmergencyNumber(context: Context, number: String): Boolean {
        if (isEmergencyNumberStatic(number)) return true
        val cleaned = normalize(number)
        if (cleaned.isBlank()) return false
        // The platform knows country-specific numbers this list does not. Trust its TRUE; its failure means false here
        // only after the static list has already said no.
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContextCompat.getSystemService(context, TelephonyManager::class.java)?.isEmergencyNumber(cleaned) == true
            } else {
                @Suppress("DEPRECATION")
                android.telephony.PhoneNumberUtils.isEmergencyNumber(cleaned)
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Opens the SYSTEM dialer with the number filled in. The package is named explicitly, because this app also handles
     * `DIAL tel:` and an implicit intent could come straight back to it. ACTION_DIAL needs no permission; ACTION_CALL
     * is not used because Android does not let third-party apps place emergency calls with it.
     */
    fun placeViaSystem(context: Context, number: String) {
        val uri = Uri.fromParts("tel", staticMatch(number) ?: normalize(number), null)
        fun dialIntent() = Intent(Intent.ACTION_DIAL, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val target = systemDialerPackage(context)
        if (target != null) {
            try {
                context.startActivity(dialIntent().setPackage(target))
                return
            } catch (e: android.content.ActivityNotFoundException) {
                android.util.Log.w("EmergencyCallGuard", "system dialer did not accept the intent")
            }
        }
        // Last resort, so the attempt never goes nowhere.
        context.startActivity(dialIntent())
    }

    private fun systemDialerPackage(context: Context): String? {
        val named = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContextCompat.getSystemService(context, android.telecom.TelecomManager::class.java)?.systemDialerPackage
        } else null
        return named?.takeIf { it != context.packageName }
            ?: context.packageManager.queryIntentActivities(Intent(Intent.ACTION_DIAL, Uri.parse("tel:")), 0)
                .map { it.activityInfo }
                .firstOrNull {
                    it.packageName != context.packageName &&
                        it.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0
                }?.packageName
    }
}
