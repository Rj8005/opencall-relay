package com.opencall.relay.dialer.identity

import android.content.Context
import com.opencall.relay.account.AccountStore
import com.opencall.relay.offline.OfflineIdentity

/**
 * PART 5.1: the dialer never invents a second notion of "who the user is."
 * [OfflineIdentity]'s Ed25519 nodeId (already the mesh pillar's root
 * identity — see that object's own doc) stays the ONE root identity for the
 * whole app; this object only ever READS it via [OfflineIdentity]'s already-
 * public API ([OfflineIdentity.nodeId]/[OfflineIdentity.hex]) — nothing here
 * touches a file under offline/, and nothing here generates or stores any
 * competing key/id.
 *
 * A SIM number (MSISDN) is an ATTRIBUTE of the account this device happens
 * to be running on right now, not an identity — a user who swaps SIMs, or
 * runs this app on a Wi-Fi-only tablet with no SIM at all, is still the
 * exact same nodeId. This object's only job is storing that attribute
 * alongside the nodeId, honestly marked as verified or not (see
 * [readOwnMsisdn]'s doc for why it is ALWAYS read as unverified).
 */
object DialerIdentity {

    // PART 5.2: the number itself + verified flag now live in AccountStore —
    // the one account store shared by all three tabs — so a SIM number
    // learned here and one edited from Settings can never disagree. This
    // prefs store now holds ONLY the "how did we learn this" provenance
    // (Source), which AccountStore has no concept of and doesn't need one.
    private const val PREFS_NAME = "opencall_dialer_identity"
    private const val KEY_SOURCE = "own_msisdn_source"

    /** The root identity this whole app is keyed on — delegates straight to
     *  [OfflineIdentity], never a second key. */
    fun rootNodeIdHex(context: Context): String = OfflineIdentity.hex(OfflineIdentity.nodeId(context))

    /** A stored MSISDN plus how it got there. [verified] is true ONLY for a
     *  number the user typed in and explicitly confirmed as their own
     *  (there is no OTP/verification flow in this pillar — "verified" here
     *  means "user-attested," not "network-proven"); a number read straight
     *  off [TelephonyManager] is ALWAYS [Source.PLATFORM_READ] and ALWAYS
     *  unverified — see [readOwnMsisdn]'s doc for why that platform value
     *  itself cannot be trusted as ground truth. */
    enum class Source { PLATFORM_READ, USER_ENTERED }
    data class OwnNumber(val msisdn: String, val verified: Boolean, val source: Source)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // A1.5: readOwnMsisdn()/refreshFromPlatform() (TelephonyManager.getLine1Number) are removed — this app
    // no longer reads the SIM's phone number at all. See clearStoredOwnNumber for the upgrade wipe.

    /** Explicit user entry — still stored as [verified]=true only when the
     *  caller has actually confirmed it with the user (e.g. a "yes, this is
     *  my number" screen); this function does not itself impose that
     *  confirmation step, it just records whatever the caller asserts. */
    fun storeUserEntered(context: Context, msisdn: String, verified: Boolean) {
        store(context, msisdn, verified, Source.USER_ENTERED)
    }

    private fun store(context: Context, msisdn: String, verified: Boolean, source: Source) {
        AccountStore.setSimNumber(context, msisdn, verified)
        prefs(context).edit().putString(KEY_SOURCE, source.name).apply()
    }

    fun getStoredOwnNumber(context: Context): OwnNumber? {
        val account = AccountStore.get(context)
        val number = account.simNumber ?: return null
        val source = prefs(context).getString(KEY_SOURCE, null)
            ?.let { runCatching { Source.valueOf(it) }.getOrNull() }
            ?: Source.PLATFORM_READ
        return OwnNumber(number, account.simVerified, source)
    }

    fun clearStoredOwnNumber(context: Context) {
        AccountStore.clearSimNumber(context)
        prefs(context).edit().remove(KEY_SOURCE).apply()
    }

    /** A1.5: one-shot upgrade wipe, run at every process start (idempotent and cheap) — deletes any personal
     *  phone number an earlier build stored: the AccountStore SIM number, its provenance, and the legacy
     *  relay's raw `user_number` pref. Nothing in this build writes either again. */
    fun wipeLegacyPersonalNumbers(context: Context) {
        clearStoredOwnNumber(context)
        context.applicationContext.getSharedPreferences("opencall", Context.MODE_PRIVATE)
            .edit().remove("user_number").apply()
    }
}
