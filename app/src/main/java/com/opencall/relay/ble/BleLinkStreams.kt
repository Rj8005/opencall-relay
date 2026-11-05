package com.opencall.relay.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothSocket
import com.opencall.relay.link.LinkClass
import com.opencall.relay.link.LinkQuality
import com.opencall.relay.link.LinkStreams
import com.opencall.relay.link.SecureLink
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * An established, authenticated, encrypted BLE L2CAP link as [LinkStreams]: [input] and [output] carry plaintext
 * (the SecureLink record layer sits underneath). [close] tears down the SecureLink, the L2CAP socket and, for a
 * joiner, the GATT connection, exactly once, and reports why through [onClosed].
 */
@SuppressLint("MissingPermission")
class BleLinkStreams internal constructor(
    private val secure: SecureLink,
    private val socket: BluetoothSocket,
    private val gatt: BluetoothGatt?,
    override val remoteToken: String,
    initialRssi: Int?,
    private val onClosed: (BleLinkStreams, String) -> Unit
) : LinkStreams {

    override val input: InputStream = secure.input
    override val output: OutputStream = secure.output
    override val linkClass: LinkClass = LinkClass.BLE_L2CAP
    override val remoteNodeId: Long? = secure.remoteNodeId

    val remoteEdPub: ByteArray get() = secure.remoteEdPub

    /** Last RSSI in dBm: refreshed about every 2 s on the joiner side (GATT client); the host has no RSSI source. */
    @Volatile var rssi: Int? = initialRssi

    /** Set by whoever measures it (the link test tool's pings); null until then. */
    @Volatile var rttMs: Long? = null

    /** Lets the owner report its own send-queue depth (bytes or messages) through [quality]. */
    @Volatile var queueDepthProvider: (() -> Int)? = null

    private val closed = AtomicBoolean(false)

    val isClosed: Boolean get() = closed.get()

    override fun close() {
        close("closed by caller")
    }

    /** Idempotent. [reason] is logged and handed to the manager's link-down callback. */
    fun close(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        try { secure.close() } catch (_: Exception) {}
        try { socket.close() } catch (_: Exception) {}
        gatt?.let {
            try { it.disconnect() } catch (_: Exception) {}
            try { it.close() } catch (_: Exception) {}
        }
        onClosed(this, reason)
    }

    override fun quality(): LinkQuality = LinkQuality(
        rssi = rssi,
        rttMs = rttMs,
        mtu = null, // Android does not expose the L2CAP MTU/MPS
        estBps = null,
        queueDepth = queueDepthProvider?.invoke()
    )
}
