package com.swonal.kiosk.net

import java.io.FilterInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory

/**
 * Plain-socket factory that notes whether any byte was ever read from a socket it made, so a
 * caller can tell "nothing answered" from "something answered, then the reply was cut short".
 * Use one instance per request.
 */
internal class ReadDetectingSocketFactory(
    /** Called once, on the first byte any socket from this factory reads. */
    private val onFirstByte: () -> Unit = {}
) : SocketFactory() {

    private val readFlag = AtomicBoolean(false)

    /** Whether any socket from this factory has read at least one byte. */
    val anyByteRead: Boolean get() = readFlag.get()

    private inner class ReadDetectingSocket : Socket() {
        override fun getInputStream(): InputStream = object : FilterInputStream(super.getInputStream()) {
            override fun read(): Int = super.read().also { if (it >= 0) noteByte() }

            override fun read(b: ByteArray, off: Int, len: Int): Int =
                super.read(b, off, len).also { if (it > 0) noteByte() }
        }
    }

    private fun noteByte() {
        if (readFlag.compareAndSet(false, true)) onFirstByte()
    }

    override fun createSocket(): Socket = ReadDetectingSocket()

    override fun createSocket(host: String, port: Int): Socket =
        ReadDetectingSocket().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        ReadDetectingSocket().apply {
            bind(InetSocketAddress(localHost, localPort))
            connect(InetSocketAddress(host, port))
        }

    override fun createSocket(host: InetAddress, port: Int): Socket =
        ReadDetectingSocket().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        ReadDetectingSocket().apply {
            bind(InetSocketAddress(localAddress, localPort))
            connect(InetSocketAddress(address, port))
        }
}
