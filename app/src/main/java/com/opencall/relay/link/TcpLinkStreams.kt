package com.opencall.relay.link

import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket

/**
 * Adapts a connected [Socket] to [LinkStreams]. The constructor applies the same three socket options
 * OfflineMediaTransport.handleNewConnection applies (tcpNoDelay, keepAlive, soTimeout from the policy's
 * 5 s read timeout). A failure to set them is not fatal: it is recorded in [optionsError] for the owner to
 * log, and construction continues, as handleNewConnection does.
 */
class TcpLinkStreams(
    private val socket: Socket,
    policy: LinkPolicy = LinkPolicy.TCP
) : LinkStreams {

    /** Message of the exception thrown while setting socket options, or null if they were all applied. */
    var optionsError: String? = null
        private set

    init {
        try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.soTimeout = policy.readTimeoutMs
        } catch (e: Exception) {
            optionsError = e.message
        }
    }

    override val output: OutputStream = socket.getOutputStream()
    override val input: InputStream = socket.getInputStream()
    override val linkClass: LinkClass = LinkClass.TCP
    override val remoteToken: String = socket.inetAddress?.hostAddress ?: "unknown"

    @Volatile override var remoteNodeId: Long? = null

    /** The peer's IP, used by the tree logic as a dial address. */
    val remoteAddress: InetAddress? get() = socket.inetAddress

    override fun close() {
        try { socket.close() } catch (_: Exception) {}
    }

    override fun quality(): LinkQuality = LinkQuality()
}
