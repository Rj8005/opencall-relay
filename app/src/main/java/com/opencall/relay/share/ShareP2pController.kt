package com.opencall.relay.share

import android.content.Context
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom

/** What the service needs once the Wi-Fi Direct group is up. [ssid]/[passphrase] are the group's own (system-reported) values. */
data class P2pGroupInfo(
    val ssid: String,
    val passphrase: String,
    val address: Inet4Address
)

/**
 * Share OpenCall: the primary share engine — an autonomous Wi-Fi Direct group
 * owner ("legacy AP") that a plain phone can join as an ordinary Wi-Fi
 * network. Owns its own WifiP2pManager channel (same pattern as
 * SosSsidBroadcast, never the mesh's), and closes it on stop. API 29+ only;
 * below that [start] reports a failure without touching the API.
 *
 * The network name and passphrase are generated here, but the values the
 * framework reports back from requestGroupInfo are the ones that are
 * published. Passphrase values are never logged.
 */
class ShareP2pController(
    context: Context,
    private val callbacks: Callbacks
) {

    interface Callbacks {
        fun onGroupReady(info: P2pGroupInfo)
        /** Start-up failed (any step) — the caller may fall back to another engine. */
        fun onFailed(reason: String)
        /** Number of devices currently joined to the group. */
        fun onClientsChanged(count: Int)
        /** The group disappeared after it was ready. */
        fun onGroupStopped()
    }

    companion object {
        private const val QUIET_SETTLE_MS = 500L
        private const val BUSY_RETRY_DELAY_MS = 1_000L
        private const val GROUP_POLL_INTERVAL_MS = 250L
        private const val GROUP_POLL_BUDGET_MS = 3_000L
        private const val IP_POLL_INTERVAL_MS = 250L
        private const val IP_POLL_BUDGET_MS = 3_000L
        private const val CLIENT_POLL_INTERVAL_MS = 3_000L
        private const val CHANNEL_CLOSE_FALLBACK_MS = 2_000L
        private const val ALNUM = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

        fun failureReason(code: Int): String = when (code) {
            WifiP2pManager.P2P_UNSUPPORTED -> "This phone doesn't support Wi-Fi Direct sharing."
            WifiP2pManager.BUSY -> "Wi-Fi Direct is busy right now."
            WifiP2pManager.ERROR -> "Wi-Fi Direct couldn't create the network."
            else -> "Wi-Fi Direct couldn't create the network (code $code)."
        }
    }

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val random = SecureRandom()

    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var started = false
    private var stopped = false
    private var groupCreated = false
    private var ready = false
    private var lastClientCount = -1
    private var expectedName = ""
    private var expectedPass = ""
    private var pending: Runnable? = null
    private var clientPoll: Runnable? = null

    private fun randomAlnum(n: Int): String {
        val sb = StringBuilder(n)
        repeat(n) { sb.append(ALNUM[random.nextInt(ALNUM.length)]) }
        return sb.toString()
    }

    /** Main thread. */
    fun start() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Log.d("OFFTRACE", "SHARE: p2p unsupported sdk=${Build.VERSION.SDK_INT}")
            callbacks.onFailed("Wi-Fi Direct sharing needs Android 10 or newer.")
            return
        }
        if (started) return
        started = true
        stopped = false
        val mgr = appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        if (mgr == null) {
            fail("This phone doesn't support Wi-Fi Direct sharing.")
            return
        }
        manager = mgr
        channel = try {
            mgr.initialize(appContext, Looper.getMainLooper(), WifiP2pManager.ChannelListener {
                Log.w("OFFTRACE", "SHARE: p2p channel disconnected")
                if (stopped) return@ChannelListener
                if (ready) {
                    callbacks.onGroupStopped()
                } else {
                    fail("Wi-Fi Direct stopped unexpectedly.")
                }
            })
        } catch (e: SecurityException) {
            Log.w("OFFTRACE", "SHARE: p2p initialize denied ${e.javaClass.simpleName}")
            null
        }
        if (channel == null) {
            fail("Wi-Fi Direct isn't available (permission or Wi-Fi is off).")
            return
        }
        Log.d("OFFTRACE", "SHARE: p2p quieting before createGroup")
        quiet()
        schedule(QUIET_SETTLE_MS) { createGroup(attempt = 0) }
    }

    /** Fire-and-forget: results are ignored, this only clears whatever the mesh or a previous session left. */
    private fun quiet() {
        val mgr = manager ?: return
        val ch = channel ?: return
        val ignore = object : WifiP2pManager.ActionListener {
            override fun onSuccess() {}
            override fun onFailure(reason: Int) {}
        }
        try { mgr.stopPeerDiscovery(ch, ignore) } catch (e: Exception) { logQuietFail("stopPeerDiscovery", e) }
        try { mgr.clearLocalServices(ch, ignore) } catch (e: Exception) { logQuietFail("clearLocalServices", e) }
        try { mgr.clearServiceRequests(ch, ignore) } catch (e: Exception) { logQuietFail("clearServiceRequests", e) }
        try { mgr.cancelConnect(ch, ignore) } catch (e: Exception) { logQuietFail("cancelConnect", e) }
        try { mgr.removeGroup(ch, ignore) } catch (e: Exception) { logQuietFail("removeGroup", e) }
    }

    private fun logQuietFail(call: String, e: Exception) {
        Log.w("OFFTRACE", "SHARE: p2p quiet $call threw ${e.javaClass.simpleName}")
    }

    private fun createGroup(attempt: Int) {
        if (stopped) return
        val mgr = manager ?: return
        val ch = channel ?: return
        expectedName = "DIRECT-oc-" + randomAlnum(6)
        expectedPass = randomAlnum(12)
        val config = WifiP2pConfig.Builder()
            .setNetworkName(expectedName)
            .setPassphrase(expectedPass)
            .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)
            .enablePersistentMode(false)
            .build()
        Log.d("OFFTRACE", "SHARE: p2p createGroup attempt=${attempt + 1}")
        try {
            mgr.createGroup(ch, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (stopped) return
                    groupCreated = true
                    Log.d("OFFTRACE", "SHARE: p2p createGroup ok")
                    pollGroupInfo(SystemClock.elapsedRealtime())
                }

                override fun onFailure(reason: Int) {
                    if (stopped) return
                    Log.w("OFFTRACE", "SHARE: p2p createGroup failed reason=$reason")
                    if (reason == WifiP2pManager.BUSY && attempt == 0) {
                        schedule(BUSY_RETRY_DELAY_MS) { createGroup(attempt = 1) }
                    } else {
                        fail(failureReason(reason))
                    }
                }
            })
        } catch (e: SecurityException) {
            Log.w("OFFTRACE", "SHARE: p2p createGroup denied ${e.javaClass.simpleName}")
            fail("Permission needed: allow Nearby devices (or Location) and turn Location on.")
        } catch (e: Exception) {
            Log.w("OFFTRACE", "SHARE: p2p createGroup threw ${e.javaClass.simpleName}:${e.message}")
            fail("Wi-Fi Direct couldn't create the network.")
        }
    }

    /** createGroup's onSuccess can precede the group being queryable; poll briefly for a group we own. */
    private fun pollGroupInfo(startedAtMs: Long) {
        if (stopped) return
        val mgr = manager ?: return
        val ch = channel ?: return
        try {
            mgr.requestGroupInfo(ch) { group ->
                if (stopped) return@requestGroupInfo
                if (group != null && group.isGroupOwner && !group.networkName.isNullOrEmpty() && !group.passphrase.isNullOrEmpty()) {
                    onGroupInfo(group)
                } else if (SystemClock.elapsedRealtime() - startedAtMs >= GROUP_POLL_BUDGET_MS) {
                    fail("Wi-Fi Direct didn't report its network.")
                } else {
                    schedule(GROUP_POLL_INTERVAL_MS) { pollGroupInfo(startedAtMs) }
                }
            }
        } catch (e: Exception) {
            Log.w("OFFTRACE", "SHARE: p2p requestGroupInfo threw ${e.javaClass.simpleName}")
            fail("Wi-Fi Direct didn't report its network.")
        }
    }

    private fun onGroupInfo(group: WifiP2pGroup) {
        val name = group.networkName
        val pass = group.passphrase
        val iface = group.`interface`
        Log.d(
            "OFFTRACE",
            "SHARE: p2p group iface=$iface nameMatchesConfig=${name == expectedName} passMatchesConfig=${pass == expectedPass} clients=${group.clientList.size}"
        )
        pollForAddress(name, pass, iface, SystemClock.elapsedRealtime())
    }

    private fun pollForAddress(ssid: String, pass: String, iface: String?, startedAtMs: Long) {
        if (stopped) return
        val address = findGroupAddress(iface)
        if (address != null) {
            Log.d("OFFTRACE", "SHARE: p2p address found iface=$iface")
            ready = true
            callbacks.onGroupReady(P2pGroupInfo(ssid, pass, address))
            startClientPolling()
            return
        }
        if (SystemClock.elapsedRealtime() - startedAtMs >= IP_POLL_BUDGET_MS) {
            fail("Couldn't find the Wi-Fi Direct network's address.")
            return
        }
        schedule(IP_POLL_INTERVAL_MS) { pollForAddress(ssid, pass, iface, startedAtMs) }
    }

    /** A site-local IPv4 on the interface the group reports (typically p2p-*, usually 192.168.49.1). Never a wildcard. */
    private fun findGroupAddress(iface: String?): Inet4Address? {
        return try {
            val candidates = ArrayList<NetworkInterface>()
            if (!iface.isNullOrEmpty()) {
                NetworkInterface.getByName(iface)?.let { candidates.add(it) }
            }
            if (candidates.isEmpty()) {
                NetworkInterface.getNetworkInterfaces()?.toList()
                    ?.filter { it.name?.startsWith("p2p") == true }
                    ?.let { candidates.addAll(it) }
            }
            for (ni in candidates) {
                if (!ni.isUp) continue
                val addr = ni.inetAddresses.toList()
                    .filterIsInstance<Inet4Address>()
                    .firstOrNull { it.isSiteLocalAddress && !it.isAnyLocalAddress }
                if (addr != null) return addr
            }
            null
        } catch (e: Exception) {
            Log.w("OFFTRACE", "SHARE: p2p interface scan failed ${e.javaClass.simpleName}")
            null
        }
    }

    private fun startClientPolling() {
        val r = object : Runnable {
            override fun run() {
                if (stopped) return
                val mgr = manager
                val ch = channel
                if (mgr != null && ch != null) {
                    try {
                        mgr.requestGroupInfo(ch) { group ->
                            if (stopped) return@requestGroupInfo
                            if (group == null) {
                                Log.d("OFFTRACE", "SHARE: p2p group gone")
                                callbacks.onGroupStopped()
                                return@requestGroupInfo
                            }
                            val n = group.clientList.size
                            if (n != lastClientCount) {
                                lastClientCount = n
                                Log.d("OFFTRACE", "SHARE: p2p clients=$n")
                                callbacks.onClientsChanged(n)
                            }
                        }
                    } catch (e: Exception) {
                        Log.w("OFFTRACE", "SHARE: p2p client poll threw ${e.javaClass.simpleName}")
                    }
                }
                if (!stopped) main.postDelayed(this, CLIENT_POLL_INTERVAL_MS)
            }
        }
        clientPoll = r
        main.postDelayed(r, CLIENT_POLL_INTERVAL_MS)
    }

    private fun schedule(delayMs: Long, action: () -> Unit) {
        val r = Runnable { pending = null; action() }
        pending = r
        main.postDelayed(r, delayMs)
    }

    private fun fail(reason: String) {
        if (stopped) return
        callbacks.onFailed(reason)
    }

    /** Idempotent. Removes the group (if one was made) and closes the channel. */
    fun stop() {
        if (stopped) return
        stopped = true
        pending?.let { main.removeCallbacks(it) }
        pending = null
        clientPoll?.let { main.removeCallbacks(it) }
        clientPoll = null
        val mgr = manager
        val ch = channel
        manager = null
        channel = null
        if (mgr == null || ch == null) return
        var closed = false
        val closeOnce = Runnable {
            if (closed) return@Runnable
            closed = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                try { ch.close() } catch (_: Exception) {}
            }
            Log.d("OFFTRACE", "SHARE: p2p channel closed")
        }
        if (groupCreated) {
            try {
                mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() { Log.d("OFFTRACE", "SHARE: p2p group removed"); main.post(closeOnce) }
                    override fun onFailure(reason: Int) { Log.d("OFFTRACE", "SHARE: p2p removeGroup failed reason=$reason"); main.post(closeOnce) }
                })
                main.postDelayed(closeOnce, CHANNEL_CLOSE_FALLBACK_MS)
            } catch (e: Exception) {
                Log.w("OFFTRACE", "SHARE: p2p removeGroup threw ${e.javaClass.simpleName}")
                closeOnce.run()
            }
        } else {
            closeOnce.run()
        }
        groupCreated = false
        ready = false
    }
}
