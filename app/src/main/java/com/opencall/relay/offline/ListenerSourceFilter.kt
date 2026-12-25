package com.opencall.relay.offline

import android.util.Log
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicInteger

/**
 * The mesh listeners (8888, 8889) bind the wildcard address, so every accepted socket is checked here: the remote
 * address must be inside an IPv4 subnet of a Wi-Fi Direct / hotspot interface (p2p*, ap*, swlan*) or of the interface
 * that holds the group owner address. Evaluated at accept time; anything unknown is refused.
 */
object ListenerSourceFilter {
    class IfaceAddr(val name: String, val address: InetAddress, val prefixLength: Int)

    private val GROUP_IFACE_PREFIXES = listOf("p2p", "ap", "swlan")
    private val rejected = AtomicInteger(0)

    fun inSubnet(a: InetAddress, b: InetAddress, prefixLength: Int): Boolean {
        if (a !is Inet4Address || b !is Inet4Address || prefixLength !in 1..32) return false
        val x = java.nio.ByteBuffer.wrap(a.address).int
        val y = java.nio.ByteBuffer.wrap(b.address).int
        return (x xor y) ushr (32 - prefixLength) == 0 || (prefixLength == 32 && x == y)
    }

    /** Subnets a mesh peer may connect from. */
    fun groupSubnets(ifaces: List<IfaceAddr>, groupOwnerAddress: InetAddress?): List<IfaceAddr> {
        val names = ifaces.filter { i ->
            GROUP_IFACE_PREFIXES.any { i.name.startsWith(it) } ||
                (groupOwnerAddress != null && inSubnet(groupOwnerAddress, i.address, i.prefixLength))
        }.map { it.name }.toSet()
        return ifaces.filter { it.name in names && it.address is Inet4Address }
    }

    fun allowed(remote: InetAddress?, ifaces: List<IfaceAddr>, groupOwnerAddress: InetAddress?): Boolean =
        remote != null && groupSubnets(ifaces, groupOwnerAddress).any { inSubnet(remote, it.address, it.prefixLength) }

    fun localInterfaces(): List<IfaceAddr> = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().filter { it.isUp && !it.isLoopback }.flatMap { ni ->
            ni.interfaceAddresses.mapNotNull { ia -> ia.address?.let { IfaceAddr(ni.name, it, ia.networkPrefixLength.toInt()) } }
        }
    } catch (e: Exception) {
        emptyList()
    }

    /** Accept-time check against the live interfaces. Logs a count only. */
    fun accepts(remote: InetAddress?, groupOwnerAddress: InetAddress?): Boolean {
        if (allowed(remote, localInterfaces(), groupOwnerAddress)) return true
        Log.w("OFFTRACE", "LISTEN: refused connections from outside the group subnet count=${rejected.incrementAndGet()}")
        return false
    }
}
