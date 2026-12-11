package com.swonal.kiosk.server

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/** Owns the running socket and the trust material advertised for that exact socket. */
class LocalHttpsListener(
    private val certManager: LocalTlsCertManager,
    private val createServer: (LocalTlsCertManager.Material, ConcurrentHashMap<String, Long>) -> EmbeddedSwonalServer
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
    private var renewAfterMillis = 0L
    private var authSessions: ConcurrentHashMap<String, Long>? = null

    // The app calls this from one worker. Keep the old listener available during certificate
    // generation and publish the replacement only after its socket is bound.
    fun refresh(enabled: Boolean, lanIps: Set<String>) {
        if (!enabled) {
            stop()
            authSessions = null
            return
        }
        if (_connection.value?.lanIps == lanIps && System.currentTimeMillis() < renewAfterMillis) return
        val material = certManager.createMaterial(lanIps.toList())
        stop()
        val sessions = authSessions ?: ConcurrentHashMap<String, Long>().also { authSessions = it }
        val next = createServer(material, sessions)
        try {
            next.makeSecure(material.socketFactory, null)
            next.startServer()
        } catch (error: Exception) {
            next.stopServer()
            throw error
        }
        server = next
        renewAfterMillis = material.renewAfterMillis
        _connection.value = Connection(next.listeningPort, lanIps, material.caPem, material.caFileSha256)
    }

    private fun stop() {
        _connection.value = null
        server?.stopServer()
        server = null
    }
}
