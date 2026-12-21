package com.swonal.kiosk.server

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/** Owns the running socket and the trust material advertised for that exact socket. */
class LocalHttpsListener(
    private val certManager: LocalTlsCertManager,
    private val createServer: (LocalTlsCertManager.Material, ConcurrentHashMap<String, EmbeddedSwonalServer.AuthSession>) -> EmbeddedSwonalServer
) {
    data class Connection(
        val port: Int,
        val lanIps: Set<String>,
        val caPem: String,
        val caFileSha256: String
    )

    private val _connection = MutableStateFlow<Connection?>(null)
    val connection = _connection.asStateFlow()
    private var server: EmbeddedSwonalServer? = null
    private var lastCertificateCheck = 0L
    fun isClockSet() = certManager.isClockSet()
    private var authSessions: ConcurrentHashMap<String, EmbeddedSwonalServer.AuthSession>? = null

    // The app calls this from one worker. Keep the old listener available during certificate
    // generation and publish the replacement only after its socket is bound.
    fun refresh(enabled: Boolean, lanIps: Set<String>, stillWanted: () -> Boolean = { true }) {
        if (!enabled) {
            stop()
            authSessions = null
            return
        }
        val now = System.nanoTime()
        if (_connection.value?.lanIps == lanIps) {
            if (now - lastCertificateCheck < 60_000_000_000L) return
            lastCertificateCheck = now
            if (!certManager.listenerNeedsRefresh(lanIps.toList())) return
        }
        val material = certManager.createMaterial(lanIps.toList())
        if (!stillWanted()) return
        stop()
        val sessions = authSessions ?: ConcurrentHashMap<String, EmbeddedSwonalServer.AuthSession>().also { authSessions = it }
        val next = createServer(material, sessions)
        try {
            next.makeAbortableSecure(material.tls)
            next.startServer()
        } catch (error: Exception) {
            next.stopServer()
            throw error
        }
        if (!stillWanted()) {
            next.stopServer()
            return
        }
        server = next
        certManager.noteServed(material.tls)
        lastCertificateCheck = now
        _connection.value = Connection(next.listeningPort, lanIps, material.caPem, material.caFileSha256)
    }

    private fun stop() {
        _connection.value = null
        server?.stopServer()
        server = null
        certManager.clearServed()
    }
}
