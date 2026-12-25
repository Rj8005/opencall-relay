package com.opencall.relay.ble

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.opencall.relay.link.SecureLink
import com.opencall.relay.link.SecureLinkIdentity
import com.opencall.relay.offline.MeshBleBeacon
import com.opencall.relay.offline.OfflineCallService
import java.io.IOException
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * OCP BLE link v1 (see docs/ocp-ble-link-v1.md): an L2CAP connection-oriented channel found through a small GATT
 * service, secured by [SecureLink], handed to the caller as [BleLinkStreams].
 *
 * Roles are explicit and exclusive: [startHosting] (GATT server + L2CAP server + connectable advertising, up to
 * `maxLinks` links) or [startJoining] (filtered scan, GATT read of INFO and PSM, L2CAP dial, handshake as
 * initiator, one link). API 29+ only (insecure L2CAP CoC); below that every start reports an error and does
 * nothing.
 *
 * LIFECYCLE: a role anchors the process with OfflineCallService (starts it if it isn't running, remembers that it
 * did, stops it again on [stop] only in that case) and a 3 s watchdog stops the role if that service goes away
 * (the mesh ending, or the user stopping it). Nothing here is wired into OfflineMediaTransport or the call UI.
 *
 * Callbacks arrive on arbitrary threads.
 */
@SuppressLint("MissingPermission", "NewApi")
class BleLinkManager(
    context: Context,
    private val identity: SecureLinkIdentity
) {

    enum class Role { NONE, HOST, JOIN }

    data class LinkInfo(val token: String, val nodeId: Long?, val rssi: Int?)

    data class Snapshot(
        val role: Role,
        val state: String,
        val links: List<LinkInfo>,
        val maxLinksSeen: Int
    )

    interface Listener {
        fun onSnapshot(snapshot: Snapshot)
        fun onLinkUp(streams: BleLinkStreams, outbound: Boolean)
        fun onLinkDown(remoteToken: String, remoteNodeId: Long?, reason: String)
        fun onError(reason: String)
    }

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("6f3c1a52-8b7e-4d21-9a63-0c5e7d9b2f41")
        val PSM_CHAR_UUID: UUID = UUID.fromString("6f3c1a53-8b7e-4d21-9a63-0c5e7d9b2f41")
        val INFO_CHAR_UUID: UUID = UUID.fromString("6f3c1a54-8b7e-4d21-9a63-0c5e7d9b2f41")

        const val LINK_VERSION = 1
        const val WIRE_VERSION = 3 // OCP frame version (MeshFrame.VERSION)
        const val INFO_LENGTH = 15
        const val FLAG_HOST_CAPABLE = 0x01
        const val FLAG_GROUP_OPEN = 0x02
        const val FLAG_HOSTING = 0x04
        const val FLAG_FULL = 0x08

        private const val TAG = "OFFTRACE"
        private const val SCAN_FIRST_RESULT_TIMEOUT_MS = 8_000L
        private const val SCAN_COLLECT_MS = 1_200L
        private const val MAX_CANDIDATES = 3
        private const val GATT_CONNECT_TIMEOUT_MS = 8_000L
        private const val GATT_STEP_TIMEOUT_MS = 5_000L
        private const val L2CAP_CONNECT_TIMEOUT_MS = 10_000L
        private const val RSSI_REFRESH_MS = 2_000L
        private const val SERVICE_WATCH_MS = 3_000L
        private const val LOG_INTERVAL_MS = 1_000L
        private val BACKOFF_MS = longArrayOf(1_000L, 2_000L, 4_000L, 10_000L)

        /** The 15-byte INFO characteristic value (see the spec, section 2). */
        fun encodeInfo(nodeId: Long, caps: Int, flags: Int, slotsFree: Int): ByteArray =
            ByteBuffer.allocate(INFO_LENGTH)
                .put(LINK_VERSION.toByte())
                .putLong(nodeId)
                .put(WIRE_VERSION.toByte())
                .put(caps.toByte())
                .put(flags.toByte())
                .put(slotsFree.coerceIn(0, 255).toByte())
                .putShort(0)
                .array()
    }

    private class Info(val nodeId: Long, val wireVer: Int, val caps: Int, val flags: Int, val slotsFree: Int) {
        val hosting get() = flags and FLAG_HOSTING != 0
        val full get() = flags and FLAG_FULL != 0
    }

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()

    private var listener: Listener? = null
    @Volatile private var role = Role.NONE
    @Volatile private var state = "idle"
    @Volatile private var maxLinksSeen = 0
    private var maxLinks = 7
    private val links = CopyOnWriteArrayList<BleLinkStreams>()
    private val handshaking = AtomicInteger(0)
    private val lastLogAtMs = ConcurrentHashMap<String, Long>()

    private var stopSignal = Semaphore(0)
    private var serviceStartedByUs = false
    private var beaconPausedByUs = false
    private var beaconWasRunning = false

    // host
    private var gattServer: BluetoothGattServer? = null
    private var l2capServer: BluetoothServerSocket? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertiseCallback: AdvertiseCallback? = null
    private var psm = 0
    private var hostThread: Thread? = null

    // joiner
    private var scanner: android.bluetooth.le.BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null
    private var joinThread: Thread? = null
    private var scanStartedAtMs = 0L

    private val serviceWatch = object : Runnable {
        override fun run() {
            if (role == Role.NONE) return
            if (!isOfflineServiceRunning()) {
                log("service watchdog: OfflineCallService is gone — stopping")
                stop("service stopped")
                return
            }
            main.postDelayed(this, SERVICE_WATCH_MS)
        }
    }

    // ── public API ──────────────────────────────────────────────────────────

    fun setListener(l: Listener?) {
        listener = l
    }

    fun currentRole(): Role = role

    fun snapshot(): Snapshot = Snapshot(
        role, state,
        links.map { LinkInfo(it.remoteToken, it.remoteNodeId, it.rssi) },
        maxLinksSeen
    )

    /**
     * Starts the host role. [beaconWasRunning] tells this class whether the mesh's MeshBleBeacon was running
     * when hosting began: when the phone cannot run two advertisers the beacon is stopped for the duration and
     * restarted afterwards only if it had been running (this class never starts a beacon the mesh didn't).
     */
    fun startHosting(maxLinks: Int = 7, beaconWasRunning: Boolean = false) {
        if (!com.opencall.relay.BuildConfig.BLE_LINK_HOST) return   // every hosting caller goes through here
        val adapter = preflight() ?: return
        synchronized(lock) {
            if (role != Role.NONE) {
                fail("already ${role.name.lowercase()}ing — stop first")
                return
            }
            role = Role.HOST
            this.maxLinks = maxLinks.coerceIn(1, 7)
            this.beaconWasRunning = beaconWasRunning
            maxLinksSeen = 0
            stopSignal = Semaphore(0)
        }
        anchorService()
        setState("starting host")
        log("host start maxLinks=${this.maxLinks}")
        try {
            val server = adapter.listenUsingInsecureL2capChannel()
            l2capServer = server
            psm = server.psm
            log("l2cap server listening psm=$psm")
            openGattServer()
        } catch (e: Exception) {
            log("host start failed ${e.javaClass.simpleName}:${e.message}")
            fail("couldn't start hosting: ${e.message ?: e.javaClass.simpleName}")
            stop("host start failed")
            return
        }
        val server = l2capServer ?: return
        hostThread = Thread({ acceptLoop(server) }, "BleHostAccept").apply { isDaemon = true; start() }
        main.postDelayed(serviceWatch, SERVICE_WATCH_MS)
    }

    fun startJoining() {
        val adapter = preflight() ?: return
        synchronized(lock) {
            if (role != Role.NONE) {
                fail("already ${role.name.lowercase()}ing — stop first")
                return
            }
            role = Role.JOIN
            maxLinksSeen = 0
            stopSignal = Semaphore(0)
        }
        anchorService()
        setState("joining: scanning")
        log("join start")
        joinThread = Thread({ joinLoop(adapter) }, "BleJoin").apply { isDaemon = true; start() }
        main.postDelayed(serviceWatch, SERVICE_WATCH_MS)
    }

    fun stop() {
        stop("stopped by user")
    }

    fun stop(reason: String) {
        val previous: Role
        synchronized(lock) {
            previous = role
            if (previous == Role.NONE) return
            role = Role.NONE
        }
        log("stop role=${previous.name.lowercase()} reason=$reason")
        main.removeCallbacks(serviceWatch)
        stopSignal.release(1000)
        stopScan()
        links.toList().forEach { it.close("manager stopped: $reason") }
        stopAdvertising()
        try { gattServer?.close() } catch (_: Exception) {}
        gattServer = null
        try { l2capServer?.close() } catch (_: Exception) {}
        l2capServer = null
        hostThread = null
        joinThread = null
        resumeBeaconIfNeeded()
        if (serviceStartedByUs) {
            serviceStartedByUs = false
            try {
                appContext.startService(
                    Intent(appContext, OfflineCallService::class.java).setAction(OfflineCallService.ACTION_STOP)
                )
            } catch (e: Exception) {
                log("service stop request failed ${e.javaClass.simpleName}")
            }
        }
        setState("idle")
    }

    // ── preflight / service anchoring ───────────────────────────────────────

    private fun preflight(): BluetoothAdapter? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            fail("Bluetooth LE links need Android 10 or newer")
            return null
        }
        val missing = missingPermissions()
        if (missing.isNotEmpty()) {
            fail("missing permission: ${missing.joinToString { it.substringAfterLast('.') }}")
            return null
        }
        val adapter = (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            fail("Bluetooth is off")
            return null
        }
        return adapter
    }

    private fun missingPermissions(): List<String> {
        val needed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return needed.filter { ContextCompat.checkSelfPermission(appContext, it) != PackageManager.PERMISSION_GRANTED }
    }

    @Suppress("DEPRECATION")
    private fun isOfflineServiceRunning(): Boolean {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return true
        return try {
            val name = OfflineCallService::class.java.name
            am.getRunningServices(Int.MAX_VALUE).any { it.service.className == name }
        } catch (e: Exception) {
            true // can't tell: don't tear a working link down on a query failure
        }
    }

    private fun anchorService() {
        if (isOfflineServiceRunning()) return
        try {
            ContextCompat.startForegroundService(
                appContext,
                Intent(appContext, OfflineCallService::class.java).setAction(OfflineCallService.ACTION_START)
            )
            serviceStartedByUs = true
            log("started OfflineCallService to anchor the process")
        } catch (e: Exception) {
            log("couldn't start OfflineCallService ${e.javaClass.simpleName}:${e.message}")
        }
    }

    // ── host ────────────────────────────────────────────────────────────────

    private fun slotsFree(): Int = (maxLinks - links.size - handshaking.get()).coerceAtLeast(0)

    private fun infoBytes(): ByteArray {
        val free = slotsFree()
        var flags = FLAG_HOST_CAPABLE or FLAG_HOSTING
        if (free > 0) flags = flags or FLAG_GROUP_OPEN else flags = flags or FLAG_FULL
        return encodeInfo(identity.nodeId, caps = 0, flags = flags, slotsFree = free)
    }

    private fun psmBytes(): ByteArray = byteArrayOf(((psm shr 8) and 0xFF).toByte(), (psm and 0xFF).toByte())

    private fun openGattServer() {
        val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val server = manager.openGattServer(appContext, object : BluetoothGattServerCallback() {
            override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
                logThrottled("gatts-${device.address}", "gatt server ${if (newState == BluetoothProfile.STATE_CONNECTED) "client connected" else "client disconnected"} ${device.address} status=$status")
            }

            override fun onServiceAdded(status: Int, service: BluetoothGattService) {
                log("gatt service added status=$status")
                if (status == BluetoothGatt.GATT_SUCCESS && role == Role.HOST) startAdvertising()
            }

            override fun onCharacteristicReadRequest(
                device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic
            ) {
                val value = when (characteristic.uuid) {
                    INFO_CHAR_UUID -> infoBytes()
                    PSM_CHAR_UUID -> psmBytes()
                    else -> null
                }
                val server = gattServer
                if (value == null || server == null) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, offset, null)
                    return
                }
                if (offset > value.size) {
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                    return
                }
                server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value.copyOfRange(offset, value.size))
                logThrottled("gatts-read-${characteristic.uuid}", "gatt read ${if (characteristic.uuid == INFO_CHAR_UUID) "info" else "psm"} by ${device.address}")
            }
        })
        if (server == null) throw IOException("openGattServer returned null")
        gattServer = server
        val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(
            BluetoothGattCharacteristic(PSM_CHAR_UUID, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ)
        )
        service.addCharacteristic(
            BluetoothGattCharacteristic(INFO_CHAR_UUID, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ)
        )
        if (!server.addService(service)) throw IOException("addService refused")
    }

    private fun startAdvertising() {
        val adapter = (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        val adv = adapter.bluetoothLeAdvertiser
        if (adv == null) {
            fail("this phone can't advertise over Bluetooth LE")
            stop("no advertiser")
            return
        }
        if (!adapter.isMultipleAdvertisementSupported) {
            // One advertiser only: the mesh beacon would fight the host advertisement, so it steps aside.
            MeshBleBeacon.get(appContext).stop()
            beaconPausedByUs = true
            log("beacon paused while hosting (multiple advertisers unsupported) wasRunning=$beaconWasRunning")
        }
        advertiser = adv
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()
        val beaconPayload = MeshBleBeacon.OcpBeaconPayload.encode(
            identity.nodeId, sosActive = false, hasFix = false, batteryLow = false, batteryPercent = null, groupOpen = true
        )
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addManufacturerData(MeshBleBeacon.OcpBeaconPayload.COMPANY_ID, beaconPayload)
            .build()
        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                log("advertising connectable (service uuid + beacon scan response)")
                setState("hosting: advertising, psm=$psm")
            }

            override fun onStartFailure(errorCode: Int) {
                log("advertise failed error=$errorCode")
                fail("advertising failed (error $errorCode)")
                stop("advertise failed")
            }
        }
        advertiseCallback = callback
        try {
            adv.startAdvertising(settings, data, scanResponse, callback)
        } catch (e: Exception) {
            fail("advertising failed: ${e.message ?: e.javaClass.simpleName}")
            stop("advertise threw")
        }
    }

    private fun stopAdvertising() {
        val adv = advertiser
        val cb = advertiseCallback
        if (adv != null && cb != null) {
            try { adv.stopAdvertising(cb) } catch (_: Exception) {}
        }
        advertiser = null
        advertiseCallback = null
    }

    private fun resumeBeaconIfNeeded() {
        if (!beaconPausedByUs) return
        beaconPausedByUs = false
        if (beaconWasRunning) {
            MeshBleBeacon.get(appContext).start(identity.nodeId)
            log("beacon resumed after hosting")
        }
    }

    private fun acceptLoop(server: BluetoothServerSocket) {
        while (role == Role.HOST) {
            val socket = try {
                server.accept()
            } catch (e: IOException) {
                if (role == Role.HOST) log("accept ended: ${e.message}")
                break
            }
            val address = socket.remoteDevice?.address ?: "unknown"
            if (links.size + handshaking.get() >= maxLinks) {
                log("reject $address: at capacity ($maxLinks)")
                try { socket.close() } catch (_: Exception) {}
                continue
            }
            handshaking.incrementAndGet()
            setState("hosting: handshake with $address")
            Thread({
                try {
                    val secure = SecureLink.respond(socket.inputStream, socket.outputStream, identity, abort = { socket.close() })
                    log("handshake ok (responder) $address node=${java.lang.Long.toHexString(secure.remoteNodeId)}")
                    if (role != Role.HOST) {
                        secure.close()
                        socket.close()
                    } else {
                        onLinkEstablished(secure, socket, null, address, null, outbound = false)
                    }
                } catch (e: Exception) {
                    log("handshake fail (responder) $address reason=${e.message ?: e.javaClass.simpleName}")
                    try { socket.close() } catch (_: Exception) {}
                } finally {
                    handshaking.decrementAndGet()
                    if (role == Role.HOST) setState("hosting: ${links.size}/$maxLinks links")
                }
            }, "BleHostHandshake").apply { isDaemon = true; start() }
        }
    }

    // ── joiner ──────────────────────────────────────────────────────────────

    private class Candidate(val device: BluetoothDevice, @Volatile var rssi: Int)

    private fun joinLoop(adapter: BluetoothAdapter) {
        var attempt = 0
        while (role == Role.JOIN) {
            val failure = tryJoinOnce(adapter) ?: return
            if (role != Role.JOIN) return
            val delay = BACKOFF_MS[minOf(attempt, BACKOFF_MS.size - 1)]
            attempt++
            log("join attempt failed: $failure — retry in ${delay}ms")
            setState("retry in ${delay / 1000}s: $failure")
            if (stopSignal.tryAcquire(delay, TimeUnit.MILLISECONDS)) return
            setState("joining: scanning")
        }
    }

    /** Returns null on success, otherwise a short reason for the failure. */
    private fun tryJoinOnce(adapter: BluetoothAdapter): String? {
        val found = ConcurrentHashMap<String, Candidate>()
        val scanner = adapter.bluetoothLeScanner ?: return "this phone can't scan over Bluetooth LE"
        this.scanner = scanner
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val address = result.device.address
                val existing = found[address]
                if (existing == null) {
                    found[address] = Candidate(result.device, result.rssi)
                    log("scan found $address rssi=${result.rssi}")
                } else {
                    existing.rssi = result.rssi
                    logThrottled("scan-$address", "scan rssi $address ${result.rssi}")
                }
            }

            override fun onScanFailed(errorCode: Int) {
                log("scan failed error=$errorCode")
            }
        }
        scanCallback = callback
        scanStartedAtMs = SystemClock.elapsedRealtime()
        try {
            val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build()
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
            scanner.startScan(listOf(filter), settings, callback)
            log("scan start (low latency, service filter)")
        } catch (e: Exception) {
            scanCallback = null
            return "scan couldn't start: ${e.message ?: e.javaClass.simpleName}"
        }
        try {
            val deadline = SystemClock.elapsedRealtime() + SCAN_FIRST_RESULT_TIMEOUT_MS
            while (role == Role.JOIN && found.isEmpty() && SystemClock.elapsedRealtime() < deadline) Thread.sleep(100)
            if (found.isNotEmpty() && role == Role.JOIN) Thread.sleep(SCAN_COLLECT_MS)
        } finally {
            stopScan() // never leave a scan running, whatever happens next
        }
        if (role != Role.JOIN) return "stopped"
        if (found.isEmpty()) return "no host found nearby"

        val ordered = found.values.sortedByDescending { it.rssi }.take(MAX_CANDIDATES)
        var lastReason = "no usable host"
        for (candidate in ordered) {
            if (role != Role.JOIN) return "stopped"
            setState("joining: connecting to ${candidate.device.address}")
            val reason = tryCandidate(adapter, candidate) ?: return null
            lastReason = reason
            log("candidate ${candidate.device.address} failed: $reason")
        }
        return lastReason
    }

    private fun stopScan() {
        val s = scanner
        val cb = scanCallback
        if (s != null && cb != null) {
            try { s.stopScan(cb) } catch (_: Exception) {}
            log("scan stop")
        }
        scanCallback = null
        scanner = null
    }

    private inner class JoinGattCallback : BluetoothGattCallback() {
        val connected = CountDownLatch(1)
        val servicesDiscovered = CountDownLatch(1)
        @Volatile var connectState = BluetoothProfile.STATE_DISCONNECTED
        @Volatile var connectStatus = -1
        @Volatile var servicesStatus = -1
        @Volatile var readLatch = CountDownLatch(1)
        @Volatile var readValue: ByteArray? = null
        @Volatile var readStatus = -1
        @Volatile var streams: BleLinkStreams? = null
        @Volatile var phyDescription = "unknown"

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            connectState = newState
            connectStatus = status
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connected.countDown()
            } else {
                connected.countDown()
                servicesDiscovered.countDown()
                readLatch.countDown()
                val s = streams
                if (s != null) log("gatt disconnected after link was up (l2cap kept) status=$status")
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            servicesStatus = status
            servicesDiscovered.countDown()
        }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            readValue = characteristic.value
            readStatus = status
            readLatch.countDown()
        }

        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            readValue = value
            readStatus = status
            readLatch.countDown()
        }

        override fun onPhyUpdate(gatt: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            phyDescription = "tx=${phyName(txPhy)} rx=${phyName(rxPhy)} status=$status"
            log("phy update $phyDescription")
        }

        override fun onPhyRead(gatt: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            phyDescription = "tx=${phyName(txPhy)} rx=${phyName(rxPhy)} status=$status"
        }

        override fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) streams?.rssi = rssi
        }
    }

    private fun phyName(phy: Int): String = when (phy) {
        BluetoothDevice.PHY_LE_1M -> "1M"
        BluetoothDevice.PHY_LE_2M -> "2M"
        BluetoothDevice.PHY_LE_CODED -> "coded"
        else -> phy.toString()
    }

    /** Returns null on success (link up), otherwise the reason this candidate didn't work. */
    private fun tryCandidate(adapter: BluetoothAdapter, candidate: Candidate): String? {
        val device = candidate.device
        val address = device.address
        val cb = JoinGattCallback()
        val gatt = device.connectGatt(appContext, false, cb, BluetoothDevice.TRANSPORT_LE)
            ?: return "gatt connect refused"
        var socket: BluetoothSocket? = null
        var success = false
        try {
            if (!cb.connected.await(GATT_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS) ||
                cb.connectState != BluetoothProfile.STATE_CONNECTED
            ) {
                return "gatt connect failed (status ${cb.connectStatus})"
            }
            log("gatt connected $address")

            val priority = try { gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) } catch (e: Exception) { false }
            log("connection priority HIGH requested=$priority")
            if (adapter.isLe2MPhySupported) {
                try {
                    gatt.setPreferredPhy(BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED)
                    log("preferred phy 2M requested")
                } catch (e: Exception) {
                    log("setPreferredPhy failed ${e.javaClass.simpleName}")
                }
            } else {
                log("2M phy not supported by this phone")
            }

            if (!gatt.discoverServices()) return "service discovery refused"
            if (!cb.servicesDiscovered.await(GATT_STEP_TIMEOUT_MS, TimeUnit.MILLISECONDS) ||
                cb.servicesStatus != BluetoothGatt.GATT_SUCCESS
            ) {
                return "service discovery failed (status ${cb.servicesStatus})"
            }
            val service = gatt.getService(SERVICE_UUID) ?: return "host service missing"
            val infoChar = service.getCharacteristic(INFO_CHAR_UUID) ?: return "info characteristic missing"
            val psmChar = service.getCharacteristic(PSM_CHAR_UUID) ?: return "psm characteristic missing"

            val infoBytes = readCharacteristic(gatt, cb, infoChar) ?: return "couldn't read info"
            val info = parseInfo(infoBytes) ?: return "unsupported info (link version)"
            log("info read node=${java.lang.Long.toHexString(info.nodeId)} wire=${info.wireVer} flags=0x${Integer.toHexString(info.flags)} slotsFree=${info.slotsFree}")
            if (!info.hosting) return "peer isn't hosting"
            if (info.full) return "host is full"

            val psmBytes = readCharacteristic(gatt, cb, psmChar) ?: return "couldn't read psm"
            if (psmBytes.size != 2) return "bad psm length ${psmBytes.size}"
            val psmValue = ((psmBytes[0].toInt() and 0xFF) shl 8) or (psmBytes[1].toInt() and 0xFF)
            log("psm read $psmValue")

            val sock = device.createInsecureL2capChannel(psmValue)
            socket = sock
            val timeout = Thread({
                try {
                    Thread.sleep(L2CAP_CONNECT_TIMEOUT_MS)
                    try { sock.close() } catch (_: Exception) {}
                } catch (_: InterruptedException) {
                    // connected in time: nothing to abort
                }
            }, "BleL2capTimeout").apply { isDaemon = true; start() }
            try {
                sock.connect()
            } catch (e: IOException) {
                return "l2cap connect failed: ${e.message}"
            } finally {
                timeout.interrupt()
            }
            val upMs = SystemClock.elapsedRealtime() - scanStartedAtMs
            log("l2cap up ${upMs}ms since scan start; mtu/mps not exposed by Android; phy ${cb.phyDescription}")

            val secure = try {
                SecureLink.initiate(sock.inputStream, sock.outputStream, identity, abort = { sock.close() })
            } catch (e: IOException) {
                log("handshake fail (initiator) $address reason=${e.message}")
                return "handshake failed: ${e.message}"
            }
            log("handshake ok (initiator) $address node=${java.lang.Long.toHexString(secure.remoteNodeId)}")
            if (role != Role.JOIN) {
                secure.close()
                return "stopped"
            }
            val streams = onLinkEstablished(secure, sock, gatt, address, candidate.rssi, outbound = true)
            cb.streams = streams
            scheduleRssiRefresh(gatt, streams)
            success = true
            return null
        } finally {
            if (!success) {
                try { socket?.close() } catch (_: Exception) {}
                try { gatt.disconnect() } catch (_: Exception) {}
                try { gatt.close() } catch (_: Exception) {}
            }
        }
    }

    private fun readCharacteristic(gatt: BluetoothGatt, cb: JoinGattCallback, characteristic: BluetoothGattCharacteristic): ByteArray? {
        cb.readLatch = CountDownLatch(1)
        cb.readValue = null
        cb.readStatus = -1
        if (!gatt.readCharacteristic(characteristic)) return null
        if (!cb.readLatch.await(GATT_STEP_TIMEOUT_MS, TimeUnit.MILLISECONDS)) return null
        return if (cb.readStatus == BluetoothGatt.GATT_SUCCESS) cb.readValue else null
    }

    private fun parseInfo(bytes: ByteArray): Info? {
        if (bytes.size < INFO_LENGTH) return null
        val buf = ByteBuffer.wrap(bytes)
        val linkVer = buf.get().toInt() and 0xFF
        if (linkVer != LINK_VERSION) return null
        val nodeId = buf.long
        val wireVer = buf.get().toInt() and 0xFF
        val caps = buf.get().toInt() and 0xFF
        val flags = buf.get().toInt() and 0xFF
        val slots = buf.get().toInt() and 0xFF
        return Info(nodeId, wireVer, caps, flags, slots)
    }

    private fun scheduleRssiRefresh(gatt: BluetoothGatt, streams: BleLinkStreams) {
        val r = object : Runnable {
            override fun run() {
                if (streams.isClosed) return
                try { gatt.readRemoteRssi() } catch (_: Exception) {}
                main.postDelayed(this, RSSI_REFRESH_MS)
            }
        }
        main.postDelayed(r, RSSI_REFRESH_MS)
    }

    // ── shared ──────────────────────────────────────────────────────────────

    private fun onLinkEstablished(
        secure: SecureLink,
        socket: BluetoothSocket,
        gatt: BluetoothGatt?,
        address: String,
        rssi: Int?,
        outbound: Boolean
    ): BleLinkStreams {
        val streams = BleLinkStreams(secure, socket, gatt, address, rssi) { closed, reason -> onLinkClosed(closed, reason) }
        links.add(streams)
        if (links.size > maxLinksSeen) maxLinksSeen = links.size
        log("link up $address node=${java.lang.Long.toHexString(secure.remoteNodeId)} links=${links.size} max=$maxLinksSeen outbound=$outbound")
        setState(if (role == Role.HOST) "hosting: ${links.size}/$maxLinks links" else "linked")
        listener?.onLinkUp(streams, outbound)
        return streams
    }

    private fun onLinkClosed(streams: BleLinkStreams, reason: String) {
        links.remove(streams)
        log("link closed ${streams.remoteToken} reason=$reason links=${links.size} max=$maxLinksSeen")
        listener?.onLinkDown(streams.remoteToken, streams.remoteNodeId, reason)
        if (role == Role.HOST) setState("hosting: ${links.size}/$maxLinks links") else if (role == Role.JOIN) setState("link lost: $reason")
    }

    private fun setState(text: String) {
        state = text
        listener?.onSnapshot(snapshot())
    }

    private fun fail(reason: String) {
        log("error: $reason")
        listener?.onError(reason)
    }

    private fun log(msg: String) {
        Log.d(TAG, "BLE: $msg")
    }

    private fun logThrottled(key: String, msg: String) {
        val now = SystemClock.elapsedRealtime()
        val last = lastLogAtMs[key] ?: 0L
        if (now - last < LOG_INTERVAL_MS) return
        lastLogAtMs[key] = now
        log(msg)
    }
}
