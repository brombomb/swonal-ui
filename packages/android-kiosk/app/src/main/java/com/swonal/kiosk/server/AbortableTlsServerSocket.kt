package com.swonal.kiosk.server

import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** Keeps the raw TCP socket beneath TLS so shutdown never has to wait for a TLS close alert. */
internal class AbortableTlsServerSocket(private val tlsFactory: SSLSocketFactory) : ServerSocket() {
    private val transportLock = Any()
    // The raw TCP socket is registered before TLS wrapping so concurrent shutdown can abort it.
    private val transports = mutableMapOf<Socket, Socket>()

    override fun accept(): Socket {
        val transport = super.accept()
        synchronized(transportLock) {
            if (isClosed) {
                transport.close()
                throw SocketException("TLS listener is closed")
            }
            transports.entries.removeAll { it.value.isClosed }
            transports[transport] = transport
        }
        try {
            val socket = (tlsFactory.createSocket(transport, transport.inetAddress.hostAddress, transport.port, true) as SSLSocket).apply {
                useClientMode = false
                enabledProtocols = supportedProtocols
                wantClientAuth = false
                needClientAuth = false
            }
            synchronized(transportLock) {
                if (isClosed) throw SocketException("TLS listener is closed")
                transports.remove(transport)
                transports[socket] = transport
            }
            return socket
        } catch (error: Exception) {
            synchronized(transportLock) { transports.remove(transport) }
            runCatching { transport.close() }
            throw IOException("Could not establish TLS transport", error)
        }
    }

    fun abort(socket: Socket) {
        val transport = synchronized(transportLock) { transports.remove(socket) }
        // A previously aborted raw transport is already closed.
        transport?.close()
    }

    override fun close() {
        synchronized(transportLock) {
            try {
                super.close()
            } finally {
                transports.values.forEach { runCatching { it.close() } }
                transports.clear()
            }
        }
    }
}
