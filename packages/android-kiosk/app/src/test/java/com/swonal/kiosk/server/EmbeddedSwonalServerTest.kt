package com.swonal.kiosk.server

import com.swonal.kiosk.net.useLegacyWeightRangeForTest
import com.swonal.kiosk.db.state
import com.swonal.kiosk.db.ProgramDeletion
import com.swonal.kiosk.db.collectSyncPushRequest
import com.swonal.kiosk.db.listPrograms
import com.swonal.kiosk.db.history.deleteHistoryWorkout
import com.swonal.kiosk.engine.LocalWorkoutEngine
import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.db.RestoreBundleDto
import com.swonal.kiosk.db.upsertFriendActivity
import com.swonal.kiosk.db.upsertHevyExerciseMapping
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.net.LocalDaemonFailSafeClient
import com.swonal.kiosk.net.SwonalPreferences
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.IsoTime
import com.swonal.kiosk.util.PlaintextTestCipher
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Cookie
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.ByteArrayInputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class EmbeddedSwonalServerTest {

    init {
        // The server notes Companion activity for the screen sleep timeout; SystemClock is stubbed on the JVM.
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
            }
        }
    }

    private fun testContext(dir: File): Context {
        val prefs = InMemorySharedPreferences()
        return object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getApplicationContext(): Context = this
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `HTTPS shutdown or session revocation releases a stalled websocket writer`(revoke: Boolean) {
        val tempDir = Files.createTempDirectory("swonal-websocket-stop-").toFile()
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repo = SwonalRepository(
            prefs = SwonalPreferences(testContext(tempDir)),
            scope = testScope,
            localDbPath = ":memory:",
            secretCipherOverride = PlaintextTestCipher
        )
        val server = EmbeddedSwonalServer(repo, 0, tempDir, { null }, { null }, secureCompanion = true)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val material = LocalTlsCertManager(tempDir).createMaterial(emptyList())
            server.makeAbortableSecure(material.tls)
            val ca = CertificateFactory.getInstance("X.509")
                .generateCertificate(material.caPem.byteInputStream())
            val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setCertificateEntry("trainer", ca)
            }
            val trustManager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(trust)
            }
            val ssl = SSLContext.getInstance("TLS").apply { init(null, trustManager.trustManagers, null) }
            server.startServer()
            ssl.socketFactory.createSocket().use { client ->
                client.receiveBufferSize = 1024
                client.soTimeout = 5000
                client.connect(InetSocketAddress("127.0.0.1", server.listeningPort))
                val request = "GET /ws HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:${server.listeningPort}\r\n" +
                    "Upgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
                    "Sec-WebSocket-Version: 13\r\n\r\n"
                client.getOutputStream().write(request.toByteArray())
                val input = client.getInputStream().buffered()
                // Read the upgrade header without consuming any bytes from the initial frames.
                val headers = StringBuilder()
                while (!headers.endsWith("\r\n\r\n")) {
                    val byte = input.read()
                    check(byte >= 0) { "WebSocket closed before upgrade" }
                    headers.append(byte.toChar())
                }
                assertTrue(headers.startsWith("HTTP/1.1 101"))
                repeat(3) { NanoWSD.WebSocketFrame.read(input) }

                // A frame larger than the socket buffers blocks sendFrame while this client stops reading.
                val writer = executor.submit { server.broadcastRawWsFrame("x".repeat(16 * 1024 * 1024)) }
                assertThrows(TimeoutException::class.java) { writer.get(500, TimeUnit.MILLISECONDS) }
                val disconnect = executor.submit {
                    if (revoke) {
                        runBlocking { repo.localEngine.configureAuth(passcode = "2468") }
                        server.broadcastRawWsFrame("""{"type":"revocation_probe"}""")
                    } else {
                        server.stopServer()
                    }
                }
                disconnect.get(5, TimeUnit.SECONDS)
                writer.get(5, TimeUnit.SECONDS)
            }
        } finally {
            server.stopServer()
            executor.shutdownNow()
            testScope.cancel()
            repo.localDb.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `HTTPS refresh keeps the verified root and keeps login cookies off HTTP`() = runBlocking {
        val tempDir = Files.createTempDirectory("swonal-https-test-").toFile()
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repo = SwonalRepository(
            prefs = SwonalPreferences(testContext(tempDir)),
            scope = testScope,
            localDbPath = ":memory:",
            secretCipherOverride = PlaintextTestCipher
        )
        fun server(
            port: Int,
            secure: Boolean,
            sessions: ConcurrentHashMap<String, EmbeddedSwonalServer.AuthSession> = ConcurrentHashMap(),
            ca: () -> String?
        ) = EmbeddedSwonalServer(
            repo, port, tempDir, { null }, { null }, allowTestRemoteIpHeader = true,
            caCertPemProvider = ca, secureCompanion = secure, authSessions = sessions
        )
        var httpsPort = 0
        val listener = LocalHttpsListener(LocalTlsCertManager(tempDir)) { material, sessions ->
            server(httpsPort, true, sessions) { material.caPem }
        }
        val http = server(0, false) { listener.connection.value?.caPem }
        val plain = OkHttpClient()
        val json = "application/json".toMediaType()
        fun request(url: String) = Request.Builder().url(url)
        try {
            http.startServer()
            val httpBase = "http://127.0.0.1:${http.listeningPort}"
            fun downloadCa() = plain.newCall(request("$httpBase/api/tls/ca.crt").build()).execute().use {
                assertEquals(200, it.code)
                it.body!!.string()
            }
            listener.refresh(true, setOf("192.168.0.140"))
            val first = checkNotNull(listener.connection.value)
            httpsPort = first.port
            val caPem = downloadCa()
            assertEquals(first.caPem, caPem)
            val ca = CertificateFactory.getInstance("X.509").generateCertificate(caPem.byteInputStream())
            val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setCertificateEntry("trainer", ca)
            }
            val tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
                .trustManagers.filterIsInstance<X509TrustManager>().single()
            val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
            val https = OkHttpClient.Builder().sslSocketFactory(ssl.socketFactory, tm).build()
            val httpsBase = "https://127.0.0.1:$httpsPort"
            fun peerCertificate(): X509Certificate {
                https.connectionPool.evictAll()
                return https.newCall(request("$httpsBase/api/health").build()).execute().use {
                    assertEquals(200, it.code)
                    it.handshake!!.peerCertificates.first() as X509Certificate
                }
            }

            assertTrue(peerCertificate().subjectAlternativeNames.any { it[1] == "192.168.0.140" })
            fun loginRequest(base: String, passcode: String = "2468") = request("$base/api/auth/login")
                .header("x-swonal-test-remote-ip", "192.168.0.142")
                .post("""{"passcode":"$passcode"}""".toRequestBody(json)).build()
            fun trainerCamera(cookie: String? = null) = request("$httpsBase/api/trainer-camera")
                .header("x-swonal-test-remote-ip", "192.168.0.142")
                .apply { if (cookie != null) header("Cookie", cookie) }
            https.newCall(trainerCamera()
                .header("Origin", httpsBase)
                .post("{}".toRequestBody(json)).build()).execute().use {
                assertEquals(401, it.code)
                assertEquals("close", it.header("Connection"))
            }
            https.newCall(loginRequest(httpsBase)).execute().use {
                assertEquals(401, it.code)
                assertFalse(it.headers.names().contains("Set-Cookie"))
            }
            fun configure() = request("$httpBase/api/auth/configure")
                .post("""{"enabled":true,"passcode":"2468","trustLocalhost":true}""".toRequestBody(json))
            plain.newCall(configure().header("x-swonal-test-remote-ip", "192.168.0.142").build())
                .execute().use { assertEquals(403, it.code) }
            plain.newCall(configure().build()).execute().use { assertEquals(200, it.code) }

            fun cookie(client: OkHttpClient, req: Request): Cookie = client.newCall(req).execute().use {
                assertEquals(200, it.code)
                checkNotNull(Cookie.parse(req.url, it.header("Set-Cookie")!!))
            }
            val login = loginRequest(httpsBase)
            val secureCookie = cookie(https, login)
            val plainCookie = cookie(plain, loginRequest(httpBase))
            assertEquals("__Host-swonal_session", secureCookie.name)
            assertTrue(secureCookie.secure)
            assertTrue(secureCookie.matches(login.url))
            assertFalse(secureCookie.matches(loginRequest(httpBase).url))
            assertEquals("swonal_session", plainCookie.name)
            assertFalse(plainCookie.secure)
            val secureHeader = "${secureCookie.name}=${secureCookie.value}"
            val plainHeader = "${plainCookie.name}=${plainCookie.value}"
            fun assertCameraAccess(header: String?, status: Int) {
                https.newCall(trainerCamera(header).build()).execute().use { assertEquals(status, it.code) }
            }
            assertCameraAccess(secureHeader, 204)
            assertCameraAccess(plainHeader, 401)
            assertCameraAccess("${secureCookie.name}=${plainCookie.value}", 401)

            listener.refresh(true, setOf("192.168.0.141", "10.0.0.12"))
            val refreshed = checkNotNull(listener.connection.value)
            assertEquals(httpsPort, refreshed.port)
            assertEquals(first.caFileSha256, refreshed.caFileSha256)
            assertEquals(caPem, downloadCa())
            val sans = peerCertificate().subjectAlternativeNames.map { it[1] }.toSet()
            assertTrue(sans.containsAll(listOf("192.168.0.141", "10.0.0.12")))
            assertFalse("192.168.0.140" in sans)
            assertCameraAccess(secureHeader, 204)

            // Login cookies also authorize established WebSockets on both listeners.
            fun connectSocket(client: OkHttpClient, base: String, header: String): Pair<WebSocket, CountDownLatch> {
                val initialFrames = CountDownLatch(3)
                val disconnected = CountDownLatch(1)
                val socket = client.newWebSocket(
                    request("$base/ws").header("x-swonal-test-remote-ip", "192.168.0.142")
                        .header("Cookie", header).build(),
                    object : WebSocketListener() {
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            initialFrames.countDown()
                        }

                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                            disconnected.countDown()
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                            disconnected.countDown()
                        }
                    }
                )
                assertTrue(initialFrames.await(5, TimeUnit.SECONDS), "Expected authenticated initial frames")
                return socket to disconnected
            }
            val (httpSocket, httpDisconnected) = connectSocket(plain, httpBase, plainHeader)
            val (httpsSocket, httpsDisconnected) = connectSocket(https, httpsBase, secureHeader)
            try {
                // Revocation must reject both outbound broadcasts and inbound commands.
                repo.localEngine.configureAuth(passcode = "1357")
                http.broadcastRawWsFrame("""{"type":"revocation_probe"}""")
                httpsSocket.send("""{"type":"ping"}""")
                assertTrue(httpDisconnected.await(5, TimeUnit.SECONDS), "HTTP WebSocket was not revoked")
                assertTrue(httpsDisconnected.await(5, TimeUnit.SECONDS), "HTTPS WebSocket was not revoked")
            } finally {
                httpSocket.cancel()
                httpsSocket.cancel()
            }

            // A replacement listener must not restore a cookie issued under the previous passcode.
            assertCameraAccess(secureHeader, 401)
            listener.refresh(true, setOf("192.168.0.142"))
            assertCameraAccess(secureHeader, 401)
            val staleConfigure = request("$httpsBase/api/auth/configure")
                .header("x-swonal-test-remote-ip", "192.168.0.142")
                .header("Cookie", secureHeader)
                .post("""{"enabled":false}""".toRequestBody(json)).build()
            https.newCall(staleConfigure).execute().use { assertEquals(401, it.code) }
            val newCookie = cookie(https, loginRequest(httpsBase, "1357"))
            val newHeader = "${newCookie.name}=${newCookie.value}"
            assertCameraAccess(newHeader, 204)
            repo.localEngine.configureAuth(enabled = false)
            assertCameraAccess(newHeader, 401)
            repo.localEngine.configureAuth(enabled = true, passcode = "1357")
            assertCameraAccess(newHeader, 401)
            val currentCookie = cookie(https, loginRequest(httpsBase, "1357"))
            val currentHeader = "${currentCookie.name}=${currentCookie.value}"
            assertCameraAccess(currentHeader, 204)

            val logoutRequest = request("$httpsBase/api/auth/logout")
                .header("x-swonal-test-remote-ip", "192.168.0.142")
                .header("Cookie", currentHeader)
                .post("".toRequestBody()).build()
            val logout = cookie(https, logoutRequest)
            assertEquals(secureCookie.name, logout.name)
            assertTrue(logout.secure)
            assertEquals(Long.MIN_VALUE, logout.expiresAt)
            assertCameraAccess(currentHeader, 401)

            listener.refresh(false, emptySet())
            plain.newCall(request("$httpBase/api/tls/ca.crt").build()).execute().use { assertEquals(404, it.code) }
        } finally {
            listener.refresh(false, emptySet())
            http.stopServer()
            testScope.cancel()
            repo.localDb.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `a Companion weight profile is one of the existing modes or exactly one of the six combined modes`() {
        assertEquals(
            setOf(
                "STANDARD", "ECCENTRIC", "CHAINS", "SPOTTER", "BURNOUT", "SMART_FLEX",
                "BELL_ECCENTRIC", "REVERSE_CHAINS_ECCENTRIC", "CHAINS_ECCENTRIC", "QUADRATIC_ECCENTRIC",
                "PERTURBATION", "REVERSE_CHAINS", "ECCENTRIC_REDUCTION",
                "ECCENTRIC+SPOTTER", "ECCENTRIC+BURNOUT", "CHAINS+SPOTTER", "CHAINS+BURNOUT",
                "SMART_FLEX+SPOTTER", "SMART_FLEX+BURNOUT"
            ),
            EmbeddedSwonalServer.VALID_WEIGHT_PROFILES
        )
    }

    @Test
    fun `only authenticated requests can occupy the readiness slot`() = runBlocking {
        val tempDir = Files.createTempDirectory("swonal-readiness-test-").toFile()
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repo = SwonalRepository(
            prefs = SwonalPreferences(testContext(tempDir)),
            scope = testScope,
            localDbPath = ":memory:",
            secretCipherOverride = PlaintextTestCipher
        )
        repo.useLegacyWeightRangeForTest()
        val server = EmbeddedSwonalServer(
            repo = repo,
            port = 0,
            mediaDir = tempDir,
            webAssetOpener = { null },
            mediaAssetOpener = { null }
        )
        val http = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
        try {
            repo.localEngine.configureAuth(enabled = true, passcode = "2468", trustLocalhost = false)
            val token = repo.localEngine.getOrCreateLocalApiToken()
            val cookie = "${EmbeddedSwonalServer.COOKIE_NAME}=${server.issueAuthSessionCookie()}"
            assertNull(server.runningWebPort)
            server.startServer()
            assertTrue(server.listeningPort > 0)
            assertEquals(server.listeningPort, server.runningWebPort)
            fun readiness(userId: String, bearer: String? = null, sessionCookie: String? = null) = http.newCall(
                Request.Builder().url("http://127.0.0.1:${server.listeningPort}/api/readiness/$userId")
                    .apply {
                        if (bearer != null) header("Authorization", "Bearer $bearer")
                        if (sessionCookie != null) header("Cookie", sessionCookie)
                    }.build()
            ).execute()

            // Credential rejection should work even while a workout database operation holds the lock.
            val dbBusy = CountDownLatch(1)
            val finishWrite = CountDownLatch(1)
            val workoutDb = async(Dispatchers.IO) {
                repo.localDb.withDb {
                    dbBusy.countDown()
                    check(finishWrite.await(15, TimeUnit.SECONDS))
                }
            }
            try {
                assertTrue(dbBusy.await(5, TimeUnit.SECONDS))
                readiness("other-lifter").use { assertEquals(401, it.code) }
                readiness("other-lifter", bearer = "invalid-token").use { assertEquals(401, it.code) }
            } finally {
                finishWrite.countDown()
            }
            workoutDb.await()

            val reading = CountDownLatch(1)
            val finishRead = CountDownLatch(1)
            repo.localDb.beforeReadinessQueryForTest = {
                reading.countDown()
                check(finishRead.await(15, TimeUnit.SECONDS))
            }
            val first = async(Dispatchers.IO) { readiness("first-lifter", bearer = token).use { it.code } }
            try {
                assertTrue(reading.await(5, TimeUnit.SECONDS))
                readiness("second-lifter").use { assertEquals(401, it.code) }
                readiness("second-lifter", sessionCookie = cookie).use { busy ->
                    assertEquals(503, busy.code)
                    assertEquals("1", busy.header("Retry-After"))
                    assertEquals("no-store", busy.header("Cache-Control"))
                }
            } finally {
                finishRead.countDown()
            }
            assertEquals(200, first.await())
            readiness("second-lifter", sessionCookie = cookie).use { later ->
                assertEquals(200, later.code)
                val response = SwonalJson.parseToJsonElement(later.body!!.string()).jsonObject
                assertEquals(0, response["muscles"]!!.jsonArray.size)
            }

            // The native dashboard takes the same permit before launching its database read.
            assertTrue(repo.readinessReadMutex.tryLock())
            try {
                readiness("second-lifter", sessionCookie = cookie).use { busy ->
                    assertEquals(503, busy.code)
                    assertEquals("1", busy.header("Retry-After"))
                }
            } finally {
                repo.readinessReadMutex.unlock()
            }
            readiness("second-lifter", sessionCookie = cookie).use { assertEquals(200, it.code) }

            // The in-memory policy must reflect committed credential and passcode changes.
            repo.localDb.setSetting(LocalWorkoutEngine.SETTING_LOCAL_API_TOKEN, "replacement-test-token")
            readiness("second-lifter", bearer = token).use { assertEquals(401, it.code) }
            readiness("second-lifter", bearer = "replacement-test-token").use { assertEquals(200, it.code) }
            assertTrue(repo.localEngine.configureAuth(enabled = false).authenticated)
            readiness("second-lifter").use { assertEquals(200, it.code) }
            server.stopServer()
            assertNull(server.runningWebPort)
        } finally {
            server.stopServer()
            testScope.cancel()
            repo.localDb.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `REST CRUD, PATCH, CSV export, restore bundle, path traversal guard, auth lock, and WebSocket work cleanly`() {
        val tempDir = Files.createTempDirectory("swonal-embedded-test-").toFile()
        val mediaDir = File(tempDir, "media").apply { mkdirs() }
        val prefs = SwonalPreferences(testContext(tempDir))
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val disableCalls = AtomicInteger(0)
        val mockDaemon = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                if (session.uri == "/api/motor/disable") {
                    disableCalls.incrementAndGet()
                }
                return newFixedLengthResponse(Response.Status.OK, "application/json", """{"ok":true,"status":"ok","mock_mode":true}""")
            }
        }
        mockDaemon.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        prefs.localDaemonUrl = "http://127.0.0.1:${mockDaemon.listeningPort}"

        val seedJson = """
            {
              "users": [
                { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" }
              ],
              "exercises": [
                { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
              ]
            }
        """.trimIndent()

        val repo = SwonalRepository(
            prefs = prefs,
            scope = testScope,
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:${mockDaemon.listeningPort}" },
                scope = testScope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = seedJson,
            secretCipherOverride = PlaintextTestCipher
        )
        repo.useLegacyWeightRangeForTest()

        runBlocking {
            repo.localEngine.initialize(seedJson, includeDemoUsersAndRoutines = true)
            repo.refreshAppState()
        }

        val server = EmbeddedSwonalServer(
            repo = repo,
            port = 0,
            mediaDir = mediaDir,
            webAssetOpener = { rel ->
                if (rel == "index.html") ByteArrayInputStream("<html><body>Swonal SPA</body></html>".toByteArray()) else null
            },
            mediaAssetOpener = { name ->
                if (name == "bench.svg") ByteArrayInputStream("""<svg xmlns="http://www.w3.org/2000/svg"></svg>""".toByteArray()) else null
            },
            allowTestRemoteIpHeader = true
        )
        server.startServer()

        val http = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
        val baseUrl = "http://127.0.0.1:${server.listeningPort}"
        val jsonType = "application/json; charset=utf-8".toMediaType()

        try {
            // 0. Health endpoint includes syncProtocolVersion
            http.newCall(Request.Builder().url("$baseUrl/api/health").get().build()).execute().use { r ->
                assertEquals(200, r.code)
                val body = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                assertEquals("ok", body["status"]?.jsonPrimitive?.contentOrNull)
                assertEquals(
                    com.swonal.kiosk.sync.CloudSyncManager.SYNC_PROTOCOL_VERSION,
                    body["syncProtocolVersion"]?.jsonPrimitive?.int
                )
            }

            // 1. SPA HTML + bundled SVG asset
            http.newCall(Request.Builder().url("$baseUrl/companion").get().build()).execute().use { r ->
                assertEquals(200, r.code)
                assertTrue(r.body?.string().orEmpty().contains("Swonal SPA"))
            }
            http.newCall(Request.Builder().url("$baseUrl/media/bench.svg").get().build()).execute().use { r ->
                assertEquals(200, r.code)
                assertTrue(r.header("Content-Type").orEmpty().contains("image/svg+xml"))
            }

            // 2. Strict path traversal rejection
            http.newCall(Request.Builder().url("$baseUrl/media/..%2f..%2fetc%2fpasswd").get().build()).execute().use { r ->
                assertEquals(403, r.code)
            }
            http.newCall(Request.Builder().url("$baseUrl/media/../secret.txt").get().build()).execute().use { r ->
                assertTrue(r.code in listOf(400, 403, 404))
            }

            // 3. GET /api/state, POST /api/users, and PATCH /api/users/:id
            val routineModes: List<String>
            http.newCall(Request.Builder().url("$baseUrl/api/state").get().build()).execute().use { r ->
                assertEquals(200, r.code)
                val obj = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                assertTrue(obj["users"]?.jsonArray?.isNotEmpty() == true)
                // The Companion's routine builder offers only the modes listed here: the kiosk saves the
                // experimental ones too (server-app doesn't), and the combined ones.
                routineModes = obj["routineModes"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
                assertEquals(
                    listOf(
                        "standard", "chains", "eccentric", "spotter", "burnout", "smart_flex",
                        "bell_eccentric", "reverse_chains_eccentric", "chains_eccentric", "quadratic_eccentric",
                        "perturbation", "reverse_chains", "eccentric_reduction",
                        "eccentric+spotter", "eccentric+burnout", "chains+spotter", "chains+burnout",
                        "smart_flex+spotter", "smart_flex+burnout"
                    ),
                    routineModes
                )
            }
            // 3a. A routine saves a step in every listed mode (what the Companion builder can send), each with its %.
            val modeItems = routineModes.joinToString(",") { mode ->
                """{"exerciseId":"ex-bench","sets":3,"targetReps":10,"mode":"$mode","modifierPct":35,"targetWeightLb":40}"""
            }
            http.newCall(
                Request.Builder().url("$baseUrl/api/templates")
                    .post(
                        (
                            """{"userId":"u-alex","name":"Every mode","unit":"LB","blocks":[{"blockType":"CIRCUIT",""" +
                                """"restSeconds":60,"items":[$modeItems]}]}"""
                            ).toRequestBody(jsonType)
                    )
                    .build()
            ).execute().use { r ->
                assertEquals(201, r.code)
                val tpl = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                val items = tpl["blocks"]!!.jsonArray[0].jsonObject["items"]!!.jsonArray.map { it.jsonObject }
                assertEquals(routineModes, items.map { it["mode"]!!.jsonPrimitive.content })
                // Every step in a mode with a modifier keeps its %, the experimental and combined ones included.
                val modifierPcts = items
                    .filter { com.swonal.kiosk.model.Units.modeSupportsModifier(it["mode"]!!.jsonPrimitive.content) }
                    .map { it["modifierPct"]!!.jsonPrimitive.int }
                assertEquals(List(16) { 35 }, modifierPcts)
            }
            // Creating a custom plan from a companion invalidates the trainer calendar
            // even when the lifter, session and list of templates have not changed.
            val calendarVersion = repo.setsLoggedFlow.value
            val routineId = repo.uiStateFlow.value.templates.first { it.userId == "u-alex" }.id
            http.newCall(
                Request.Builder().url("$baseUrl/api/programs")
                    .post("""{"userId":"u-alex","name":"Calendar","weeks":[["$routineId"]]}""".toRequestBody(jsonType))
                    .build()
            ).execute().use { r ->
                assertEquals(201, r.code)
                assertTrue(repo.setsLoggedFlow.value > calendarVersion)
            }
            // Deleting it: same checks as the other program actions, and the calendar redraws.
            val calendarPlan = runBlocking { repo.localDb.listPrograms("u-alex") }.single { it.name == "Calendar" }
            fun deleteProgram(id: String, query: String = "?userId=u-alex") = http.newCall(
                Request.Builder().url("$baseUrl/api/programs/$id$query").delete().build()
            ).execute().use { r -> r.code to r.body?.string().orEmpty() }
            assertEquals(404, deleteProgram(java.util.UUID.randomUUID().toString()).first)
            assertEquals(400, deleteProgram(calendarPlan.id, "").first, "no lifter named")
            for (revision in listOf("1", "x", "", "%20")) {
                assertEquals(400, deleteProgram(calendarPlan.id, "?userId=u-alex&revision=$revision").first, "revision=$revision")
            }
            http.newCall(
                Request.Builder().url("$baseUrl/api/programs")
                    .post("""{"action":"delete","userId":"u-alex","programId":"${calendarPlan.id}"}""".toRequestBody(jsonType))
                    .build()
            ).execute().use { r -> assertEquals(400, r.code, "delete is not a POST action") }
            assertEquals(1, runBlocking { repo.localDb.listPrograms("u-alex") }.size)
            val beforeDelete = repo.setsLoggedFlow.value
            val current = calendarPlan.state.revision
            assertEquals(200 to """{"deleted":true}""", deleteProgram(calendarPlan.id, "?userId=u-alex&revision=$current"))
            assertTrue(repo.setsLoggedFlow.value > beforeDelete)
            assertEquals(200, deleteProgram(calendarPlan.id).first)
            assertTrue(runBlocking { repo.localDb.listPrograms("u-alex") }.isEmpty())
            assertTrue(repo.uiStateFlow.value.templates.any { it.id == routineId })
            val createdUserId: String
            http.newCall(
                Request.Builder().url("$baseUrl/api/users")
                    .post("""{"name":"Jordan","weightUnit":"KG"}""".toRequestBody(jsonType))
                    .build()
            ).execute().use { r ->
                assertEquals(201, r.code)
                val u = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                createdUserId = u["id"]!!.jsonPrimitive.content
                assertEquals("Jordan", u["name"]!!.jsonPrimitive.content)
            }
            http.newCall(
                Request.Builder().url("$baseUrl/api/users/$createdUserId")
                    .patch("""{"name":"Jordan Updated","accentColor":"#FF5500"}""".toRequestBody(jsonType))
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                val u = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                assertEquals("Jordan Updated", u["name"]!!.jsonPrimitive.content)
                assertEquals("#FF5500", u["accentColor"]!!.jsonPrimitive.content)
            }
            // Week start: set by PATCH, kept when left out, 400 outside 1..7.
            fun patchUser(body: String) = http.newCall(
                Request.Builder().url("$baseUrl/api/users/$createdUserId").patch(body.toRequestBody(jsonType)).build()
            ).execute().use { r -> r.code to r.body?.string().orEmpty() }
            patchUser("""{"weekStart":2}""").let { (code, body) ->
                assertEquals(200, code)
                assertEquals(2, SwonalJson.parseToJsonElement(body).jsonObject["weekStart"]!!.jsonPrimitive.content.toInt())
            }
            patchUser("""{"name":"Jordan Updated"}""").let { (code, body) ->
                assertEquals(200, code)
                assertEquals(2, SwonalJson.parseToJsonElement(body).jsonObject["weekStart"]!!.jsonPrimitive.content.toInt())
            }
            for (bad in listOf("9", "0", "2.5", "7.5", "2147483648", "\"2\"", "true", "{}", "[2]")) {
                assertEquals(400, patchUser("""{"weekStart":$bad}""").first, bad)
            }
            // Integral numbers in any JSON spelling count, as on the server (zod).
            for ((spelled, day) in listOf("3.0" to 3, "4e0" to 4, "50e-1" to 5)) {
                patchUser("""{"weekStart":$spelled}""").let { (code, body) ->
                    assertEquals(200, code, spelled)
                    assertEquals(day, SwonalJson.parseToJsonElement(body).jsonObject["weekStart"]!!.jsonPrimitive.content.toInt())
                }
            }
            assertEquals(200, patchUser("""{"weekStart":2}""").first)
            patchUser("""{"weekStart":null}""").let { (code, body) ->
                assertEquals(200, code)
                assertEquals(2, SwonalJson.parseToJsonElement(body).jsonObject["weekStart"]!!.jsonPrimitive.content.toInt())
            }

            // POST /api/users takes a week start too, with the same checks.
            fun postUser(body: String) = http.newCall(
                Request.Builder().url("$baseUrl/api/users").post(body.toRequestBody(jsonType)).build()
            ).execute().use { r -> r.code to r.body?.string().orEmpty() }
            postUser("""{"name":"Sam","weekStart":7}""").let { (code, body) ->
                assertEquals(201, code)
                assertEquals(7, SwonalJson.parseToJsonElement(body).jsonObject["weekStart"]!!.jsonPrimitive.content.toInt())
            }
            // Left out or null: none stored (each device shows its region's first day), as on the server.
            for (noDay in listOf("""{"name":"Kim","weekStart":null}""", """{"name":"Lee"}""")) {
                postUser(noDay).let { (code, body) ->
                    assertEquals(201, code, noDay)
                    assertEquals(JsonNull, SwonalJson.parseToJsonElement(body).jsonObject["weekStart"], noDay)
                }
            }
            for (bad in listOf("8", "2.5", "\"2\"")) {
                assertEquals(400, postUser("""{"name":"Bad","weekStart":$bad}""").first, bad)
            }
            assertTrue(runBlocking { repo.localEngine.listUsers() }.none { it.name == "Bad" })

            // 3b. Exercise ?q= filter and Transfer-Encoding: chunked PATCH body support
            http.newCall(Request.Builder().url("$baseUrl/api/exercises?q=bench").get().build()).execute().use { r ->
                assertEquals(200, r.code)
                val arr = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonArray
                assertTrue(arr.any { it.jsonObject["id"]?.jsonPrimitive?.content == "ex-bench" })
            }
            http.newCall(Request.Builder().url("$baseUrl/api/exercises?q=nonexistent").get().build()).execute().use { r ->
                assertEquals(200, r.code)
                val arr = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonArray
                assertEquals(0, arr.size)
            }
            val chunkedPatch = object : RequestBody() {
                override fun contentType(): MediaType = jsonType
                override fun writeTo(sink: BufferedSink) {
                    sink.writeUtf8("""{"name":"Jordan Chunked"}""")
                }
            }
            http.newCall(Request.Builder().url("$baseUrl/api/users/$createdUserId").patch(chunkedPatch).build()).execute().use { r ->
                assertEquals(200, r.code)
                val u = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                assertEquals("Jordan Chunked", u["name"]!!.jsonPrimitive.content)
            }

            // 3c. Shared routines match exercises by name; unknown ones (import or queue) get the
            //     server app's 400 body: error + unknownExerciseIds + missingExercises.
            val refusedEventId = "e".repeat(64)
            val matchedEventId = "f".repeat(64)
            runBlocking {
                repo.localDb.upsertFriendActivity(
                    "cd".repeat(32), "Remote Friend", refusedEventId, 30102, IsoTime.nowIso(),
                    """{"type":"routine_share","name":"Remote","blocks":[{"items":[{"exerciseId":"remote-bench"},{"exerciseId":"remote-gone"}]}],""" +
                        """"exercises":[{"id":"remote-bench","name":" bench press "},{"id":"remote-gone","name":"Zercher Moonwalk"}]}"""
                )
                repo.localDb.upsertFriendActivity(
                    "cd".repeat(32), "Remote Friend", matchedEventId, 30102, IsoTime.nowIso(),
                    """{"type":"routine_share","name":"Remote","blocks":[{"items":[{"exerciseId":"remote-bench"}]}],"exercises":[{"id":"remote-bench","name":"BENCH PRESS"}]}"""
                )
            }
            http.newCall(
                Request.Builder().url("$baseUrl/api/friends/import-routine/u-alex/$refusedEventId").post("".toRequestBody(jsonType)).build()
            ).execute().use { r ->
                assertEquals(400, r.code)
                val body = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                assertEquals(listOf("remote-gone"), body["unknownExerciseIds"]!!.jsonArray.map { it.jsonPrimitive.content })
                val missing = body["missingExercises"]!!.jsonArray.single().jsonObject
                assertEquals("Zercher Moonwalk", missing["name"]!!.jsonPrimitive.content)
                assertTrue(body["error"]!!.jsonPrimitive.content.contains("Zercher Moonwalk (remote-gone)"))
            }
            http.newCall(
                Request.Builder().url("$baseUrl/api/friends/import-routine/u-alex/$matchedEventId").post("".toRequestBody(jsonType)).build()
            ).execute().use { r ->
                assertEquals(201, r.code)
                val tpl = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                val item = tpl["blocks"]!!.jsonArray[0].jsonObject["items"]!!.jsonArray[0].jsonObject
                assertEquals("ex-bench", item["exerciseId"]!!.jsonPrimitive.content)
            }
            val staleTplId = runBlocking {
                // Lenient write (like sync/restore) so the routine can point at an exercise that doesn't exist.
                repo.localDb.createTemplate(
                    "u-alex", "Stale", null,
                    listOf(WorkoutBlock(items = listOf(WorkoutBlockItem(exerciseId = "ex-gone"))))
                ).id
            }
            http.newCall(
                Request.Builder().url("$baseUrl/api/templates/$staleTplId/queue").post("{}".toRequestBody(jsonType)).build()
            ).execute().use { r ->
                assertEquals(400, r.code)
                val body = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                assertEquals(listOf("ex-gone"), body["unknownExerciseIds"]!!.jsonArray.map { it.jsonPrimitive.content })
                assertTrue(body["error"]!!.jsonPrimitive.content.startsWith("Can't queue this routine"))
            }
            assertEquals(null, repo.localEngine.getSessionState().queuedWorkout)

            // 3d. Exercise notes: saved trimmed on create and PATCH; null or "" clears them; leaving them out keeps them.
            fun exerciseCall(method: String, path: String, body: String): Pair<Int, String?> =
                http.newCall(
                    Request.Builder().url("$baseUrl$path").method(method, body.toRequestBody(jsonType)).build()
                ).execute().use { r ->
                    val obj = if (r.code in 200..299) SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject else null
                    r.code to (if (method == "POST") obj?.get("id") else obj?.get("notes"))?.jsonPrimitive?.contentOrNull
                }
            fun storedNotes(id: String): String? =
                http.newCall(Request.Builder().url("$baseUrl/api/state").get().build()).execute().use { r ->
                    SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject["exercises"]!!.jsonArray
                        .single { it.jsonObject["id"]?.jsonPrimitive?.content == id }
                        .jsonObject["notes"]?.jsonPrimitive?.contentOrNull
                }
            val (createCode, notesExId) = exerciseCall("POST", "/api/exercises", """{"name":"Notes Curl","muscleGroup":"Arms","notes":"  Keep elbows pinned.  "}""")
            assertEquals(201, createCode)
            val notesId = notesExId!!
            assertEquals("Keep elbows pinned.", storedNotes(notesId))
            assertEquals(200 to "Slow eccentric.", exerciseCall("PATCH", "/api/exercises/$notesId", """{"notes":"Slow eccentric."}"""))
            assertEquals(200 to "Slow eccentric.", exerciseCall("PATCH", "/api/exercises/$notesId", """{"muscleGroup":"Back"}"""))
            assertEquals("Slow eccentric.", storedNotes(notesId))
            assertEquals(200 to null, exerciseCall("PATCH", "/api/exercises/$notesId", """{"notes":null}"""))
            assertEquals(null, storedNotes(notesId))
            exerciseCall("PATCH", "/api/exercises/$notesId", """{"notes":"Back again."}""")
            assertEquals(200 to null, exerciseCall("PATCH", "/api/exercises/$notesId", """{"notes":"   "}"""))
            assertEquals(null, storedNotes(notesId))
            val (blankCode, blankId) = exerciseCall("POST", "/api/exercises", """{"name":"Blank Notes Row","muscleGroup":"Back","notes":""}""")
            assertEquals(201, blankCode)
            assertEquals(null, storedNotes(blankId!!))
            val tooLong = "x".repeat(501)
            assertEquals(400, exerciseCall("POST", "/api/exercises", """{"name":"Too Long","muscleGroup":"Arms","notes":"$tooLong"}""").first)
            exerciseCall("PATCH", "/api/exercises/$notesId", """{"notes":"Short."}""")
            assertEquals(400, exerciseCall("PATCH", "/api/exercises/$notesId", """{"notes":"$tooLong"}""").first)
            assertEquals("Short.", storedNotes(notesId))

            // 3e. muscleGroups must be strings, and place/sides/tracking strings from their lists: anything
            //     else is a 400 that changes nothing (as server-app's REST); null or left out keeps the value.
            fun storedField(id: String, field: String): String =
                http.newCall(Request.Builder().url("$baseUrl/api/exercises").get().build()).execute().use { r ->
                    SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonArray
                        .single { it.jsonObject["id"]?.jsonPrimitive?.content == id }
                        .jsonObject[field].toString()
                }
            assertEquals(200, exerciseCall("PATCH", "/api/exercises/$notesId", """{"muscleGroups":["Arms","Back"],"place":"off-tonal","sides":"alternating","tracking":"time"}""").first)
            for (bad in listOf(
                """{"muscleGroups":["Back",{}]}""",
                """{"muscleGroups":["Back",7]}""",
                """{"muscleGroups":["Back",null]}""",
                """{"place":{}}""",
                """{"sides":["together"]}""",
                """{"tracking":7}""",
                """{"place":true}"""
            )) {
                assertEquals(400, exerciseCall("PATCH", "/api/exercises/$notesId", bad).first, bad)
            }
            assertEquals(400, exerciseCall("POST", "/api/exercises", """{"name":"Bad Groups","muscleGroups":["Arms",{}]}""").first)
            assertEquals(200, exerciseCall("PATCH", "/api/exercises/$notesId", """{"place":null,"notes":"Short."}""").first)
            assertEquals("""["Arms","Back"]""", storedField(notesId, "muscleGroups"))
            assertEquals("\"off-tonal\"", storedField(notesId, "place"))
            assertEquals("\"alternating\"", storedField(notesId, "sides"))
            assertEquals("\"time\"", storedField(notesId, "tracking"))

            // 3f. Archive / unarchive and the list options (?archived=, ?sort=), as on the server app.
            val archTplId = runBlocking { repo.localDb.createTemplate("u-alex", "Archive Me", null, emptyList()).id }
            fun listIds(query: String): List<String> =
                http.newCall(Request.Builder().url("$baseUrl/api/templates?userId=u-alex$query").get().build()).execute().use { r ->
                    assertEquals(200, r.code)
                    SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
                }
            http.newCall(
                Request.Builder().url("$baseUrl/api/templates/$archTplId/archive").post("".toRequestBody(jsonType)).build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                val tpl = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                assertNotNull(tpl["archivedAt"]?.jsonPrimitive?.contentOrNull)
            }
            assertTrue(archTplId in listIds(""))
            assertFalse(archTplId in listIds("&archived=exclude"))
            assertEquals(listOf(archTplId), listIds("&archived=only"))
            assertEquals(listIds("&sort=name"), listIds("&sort=name&archived=include"))
            http.newCall(Request.Builder().url("$baseUrl/api/templates?sort=sideways").get().build()).execute().use { r ->
                assertEquals(400, r.code)
            }
            // /api/state (what the bundled web UI loads) flags it too.
            http.newCall(Request.Builder().url("$baseUrl/api/state").get().build()).execute().use { r ->
                val tpl = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject["templates"]!!.jsonArray
                    .single { it.jsonObject["id"]?.jsonPrimitive?.content == archTplId }.jsonObject
                assertNotNull(tpl["archivedAt"]?.jsonPrimitive?.contentOrNull)
            }
            http.newCall(
                Request.Builder().url("$baseUrl/api/templates/$archTplId/unarchive").post("".toRequestBody(jsonType)).build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                assertEquals(null, SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject["archivedAt"]?.jsonPrimitive?.contentOrNull)
            }
            assertTrue(archTplId in listIds("&archived=exclude"))
            http.newCall(
                Request.Builder().url("$baseUrl/api/templates/no-such-routine/archive").post("".toRequestBody(jsonType)).build()
            ).execute().use { r ->
                assertEquals(404, r.code)
            }

            // 4. Create session, log set, export CSV
            val sessId: String
            http.newCall(
                Request.Builder().url("$baseUrl/api/sessions")
                    .post("""{"userId":"u-alex"}""".toRequestBody(jsonType))
                    .build()
            ).execute().use { r ->
                assertEquals(201, r.code)
                sessId = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject["id"]!!.jsonPrimitive.content
            }
            // No rest sent (a Companion Free Lift set): the lifter's Default Rest starts.
            runBlocking { repo.localEngine.setDefaultRestSec("u-alex", 25) }
            val beforeFreeSet = System.currentTimeMillis()
            http.newCall(
                Request.Builder().url("$baseUrl/api/sessions/$sessId/sets")
                    .post("""{"exerciseId":"ex-bench","setNumber":1,"weightLb":135,"repsCompleted":8}""".toRequestBody(jsonType))
                    .build()
            ).execute().use { r ->
                assertEquals(201, r.code)
                // No plan or lighter-rep fields (a free lift, or an older client): stored as null.
                val setLog = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject["setLog"]!!.jsonObject
                assertEquals(JsonNull, setLog["targetReps"])
                assertEquals(JsonNull, setLog["assistedReps"])
                assertEquals(JsonNull, setLog["assistedVolumeLb"])
                assertEquals(1080.0, setLog["volumeLb"]!!.jsonPrimitive.double)
            }
            val afterFreeSet = System.currentTimeMillis()
            val freeRestEndsAt = repo.localEngine.getSessionState().restTimerEndsAt
            assertNotNull(freeRestEndsAt, "the Default Rest started")
            // Started while the request ran: 25 s from some moment between the two clock reads.
            assertTrue(
                freeRestEndsAt!! in (beforeFreeSet + 25_000L)..(afterFreeSet + 25_000L),
                "a 25 s rest (ends ${freeRestEndsAt - beforeFreeSet} ms after the request started)"
            )
            runBlocking { repo.localEngine.setDefaultRestSec("u-alex", 60) }
            // A routine set carries its plan (web kiosk / companion through the embedded server).
            http.newCall(
                Request.Builder().url("$baseUrl/api/sessions/$sessId/sets")
                    .post(
                        """{"exerciseId":"ex-bench","setNumber":2,"weightLb":135,"repsCompleted":7,"targetReps":10,"targetWeightLb":135,"blockIndex":0,"stepIndex":1,"assistedReps":3.0,"assistedVolumeLb":300}"""
                            .toRequestBody(jsonType)
                    )
                    .build()
            ).execute().use { r ->
                assertEquals(201, r.code)
                val setLog = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject["setLog"]!!.jsonObject
                assertEquals(10, setLog["targetReps"]!!.jsonPrimitive.int)
                assertEquals(1, setLog["stepIndex"]!!.jsonPrimitive.int)
                // Lighter reps are saved apart (3.0 is a count, as server-app reads it); the volume counts them: 7 x 135 + 300.
                assertEquals(3, setLog["assistedReps"]!!.jsonPrimitive.int)
                assertEquals(300.0, setLog["assistedVolumeLb"]!!.jsonPrimitive.double)
                assertEquals(1245.0, setLog["volumeLb"]!!.jsonPrimitive.double)
            }
            http.newCall(Request.Builder().url("$baseUrl/api/export/sessions.csv?userId=u-alex").get().build()).execute().use { r ->
                assertEquals(200, r.code)
                val csv = r.body?.string().orEmpty()
                assertTrue(csv.contains("SessionId,Routine,StartedAt"))
                assertTrue(csv.contains("Bench Press"))
                assertTrue(csv.contains("135"))
            }

            // 5. GET + POST /api/admin/restore/json roundtrip
            val bundleRaw: String
            http.newCall(Request.Builder().url("$baseUrl/api/admin/restore/json").get().build()).execute().use { r ->
                assertEquals(200, r.code)
                bundleRaw = r.body?.string().orEmpty()
                val bundle = SwonalJson.decodeFromString(RestoreBundleDto.serializer(), bundleRaw)
                assertTrue(bundle.sessions.any { it.id == sessId })
                val planned = bundle.setLogs.single { it.sessionId == sessId && it.setNumber == 2 }
                assertEquals(listOf(10, 0, 1), listOf(planned.targetReps, planned.blockIndex, planned.stepIndex))
                assertEquals(135.0, planned.targetWeightLb)
                assertEquals(listOf<Any?>(3, 300.0), listOf(planned.assistedReps, planned.assistedVolumeLb))
                assertEquals(null, bundle.setLogs.single { it.sessionId == sessId && it.setNumber == 1 }.targetReps)
            }
            // The backup also knows a deletion from another trainer. The server still has to hear of it.
            val deletion = ProgramDeletion(java.util.UUID.randomUUID().toString(), "u-alex", 5)
            val backup = SwonalJson.decodeFromString(RestoreBundleDto.serializer(), bundleRaw)
                .let { it.copy(programDeletions = it.programDeletions + deletion) }
            http.newCall(
                Request.Builder().url("$baseUrl/api/admin/restore/json")
                    .post(SwonalJson.encodeToString(RestoreBundleDto.serializer(), backup).toRequestBody(jsonType))
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                assertTrue(r.body?.string().orEmpty().contains(""""ok":true"""))
            }
            assertTrue(deletion in runBlocking { repo.localDb.collectSyncPushRequest() }.programDeletions)

            // 6. Real OkHttp WebSocket on /ws + ping/pong + safe close while Kiosk UI alive
            repo.markUiHeartbeat(true)
            val wsMessages = CopyOnWriteArrayList<String>()
            val initLatch = CountDownLatch(2)
            val pongLatch = CountDownLatch(1)
            val closedLatch = CountDownLatch(1)
            val ws = http.newWebSocket(
                Request.Builder().url("ws://127.0.0.1:${server.listeningPort}/ws").build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send("""{"type":"ping"}""")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        wsMessages += text
                        initLatch.countDown()
                        if (text.contains(""""type":"pong"""")) {
                            pongLatch.countDown()
                        }
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        closedLatch.countDown()
                    }
                }
            )
            assertTrue(initLatch.await(5, TimeUnit.SECONDS))
            assertTrue(pongLatch.await(5, TimeUnit.SECONDS))
            assertTrue(wsMessages.any { it.contains(""""type":"session_state"""") })
            assertTrue(wsMessages.any { it.contains(""""type":"telemetry"""") })

            // 6b. Companion set_weight profile reaches the daemon path in lower case (the daemon refuses
            // "ECCENTRIC"), smart_flex is accepted, and an unknown profile gets an error frame.
            // repo.setWeight records the profile it sends in the optimistic telemetry.
            fun awaitProfileMode(expected: String): String {
                val deadline = System.currentTimeMillis() + 3000
                while (System.currentTimeMillis() < deadline && repo.telemetryFlow.value.profileMode != expected) {
                    Thread.sleep(20)
                }
                return repo.telemetryFlow.value.profileMode
            }
            ws.send("""{"type":"set_weight","weight_lb":20,"profile":"eccentric","modifier_pct":25}""")
            assertEquals("eccentric", awaitProfileMode("eccentric"))
            ws.send("""{"type":"set_weight","weight_lb":20,"profile":"SMART_FLEX","modifier_pct":25}""")
            assertEquals("smart_flex", awaitProfileMode("smart_flex"))
            ws.send("""{"type":"set_weight","weight_lb":20,"profile":"bogus"}""")
            val errDeadline = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < errDeadline && wsMessages.none { it.contains("Invalid weight profile") }) {
                Thread.sleep(20)
            }
            assertTrue(wsMessages.any { it.contains("Invalid weight profile") })
            assertEquals("smart_flex", repo.telemetryFlow.value.profileMode)
            // A combined mode goes out whole, in lower case, with its weight mode's modifier.
            ws.send("""{"type":"set_weight","weight_lb":20,"profile":"CHAINS+BURNOUT","modifier_pct":80}""")
            assertEquals("chains+burnout", awaitProfileMode("chains+burnout"))
            assertEquals(80, repo.telemetryFlow.value.modifierPct)
            // An experimental mode with an assist, or Standard written out, is no mode: refused, nothing sent.
            for (profile in listOf("perturbation+spotter", "standard+spotter", "chains+burnout+spotter")) {
                val errorsBefore = wsMessages.count { it.contains("Invalid weight profile") }
                ws.send("""{"type":"set_weight","weight_lb":20,"profile":"$profile"}""")
                val refusedDeadline = System.currentTimeMillis() + 3000
                while (System.currentTimeMillis() < refusedDeadline &&
                    wsMessages.count { it.contains("Invalid weight profile") } == errorsBefore
                ) {
                    Thread.sleep(20)
                }
                assertEquals(errorsBefore + 1, wsMessages.count { it.contains("Invalid weight profile") }, profile)
                assertEquals("chains+burnout", repo.telemetryFlow.value.profileMode, profile)
            }

            ws.close(1000, "phone locked")
            closedLatch.await(3, TimeUnit.SECONDS)
            Thread.sleep(150)
            // Kiosk UI heartbeat is alive -> phone WS disconnect must NEVER disable Kiosk weight!
            assertEquals(0, disableCalls.get())

            // 7. Passcode lock blocks non-loopback requests until /api/auth/login succeeds
            http.newCall(
                Request.Builder().url("$baseUrl/api/auth/configure")
                    .post("""{"enabled":true,"passcode":"2468","trustLocalhost":true}""".toRequestBody(jsonType))
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
            }
            for (path in listOf("users", "readiness/$createdUserId")) {
                http.newCall(
                    Request.Builder().url("$baseUrl/api/$path")
                        .header("x-swonal-test-remote-ip", "192.168.1.42")
                        .get()
                        .build()
                ).execute().use { r ->
                    assertEquals(401, r.code, path)
                }
            }
            val sessionCookie: String
            http.newCall(
                Request.Builder().url("$baseUrl/api/auth/login")
                    .header("x-swonal-test-remote-ip", "192.168.1.42")
                    .post("""{"passcode":"2468"}""".toRequestBody(jsonType))
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                val setCookie = r.header("Set-Cookie")
                assertNotNull(setCookie)
                sessionCookie = setCookie!!.substringBefore(';')
            }
            http.newCall(
                Request.Builder().url("$baseUrl/api/users")
                    .header("x-swonal-test-remote-ip", "192.168.1.42")
                    .header("Cookie", sessionCookie)
                    .get()
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                assertFalse(r.body?.string().isNullOrBlank())
            }

            // 8. CSWSH WebSocket Origin check rejects evil external origins with 403
            val cswshLatch = CountDownLatch(1)
            val cswshCode = AtomicInteger(0)
            http.newWebSocket(
                Request.Builder()
                    .url("ws://127.0.0.1:${server.listeningPort}/ws")
                    .header("Origin", "https://evil.example")
                    .build(),
                object : WebSocketListener() {
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        cswshCode.set(response?.code ?: -1)
                        cswshLatch.countDown()
                    }
                }
            )
            assertTrue(cswshLatch.await(3, TimeUnit.SECONDS))
            assertEquals(403, cswshCode.get())

            // 9. Loopback logged-in client sees authenticated=true even when trustLocalhost=false
            http.newCall(
                Request.Builder().url("$baseUrl/api/auth/configure")
                    .post("""{"enabled":true,"passcode":"2468","trustLocalhost":false}""".toRequestBody(jsonType))
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
            }
            val localCookie: String
            http.newCall(
                Request.Builder().url("$baseUrl/api/auth/login")
                    .post("""{"passcode":"2468"}""".toRequestBody(jsonType))
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                localCookie = r.header("Set-Cookie")!!.substringBefore(';')
            }
            http.newCall(
                Request.Builder().url("$baseUrl/api/auth/status")
                    .header("Cookie", localCookie)
                    .get()
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                val st = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                assertEquals("true", st["authenticated"]?.jsonPrimitive?.content)
            }

            // 10. Read-only Hevy integration routes store API key locally and never expose it in status
            http.newCall(
                Request.Builder().url("$baseUrl/api/integrations/hevy/config")
                    .header("Cookie", localCookie)
                    .post("""{"apiKey":"hevy-secret-key-xyz"}""".toRequestBody(jsonType))
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                val body = r.body?.string().orEmpty()
                assertFalse(body.contains("hevy-secret-key-xyz"))
                val obj = SwonalJson.parseToJsonElement(body).jsonObject
                assertEquals("true", obj["configured"]?.jsonPrimitive?.content)
                assertEquals("true", obj["readOnly"]?.jsonPrimitive?.content)
            }
            http.newCall(
                Request.Builder().url("$baseUrl/api/integrations/hevy/status")
                    .header("Cookie", localCookie)
                    .get()
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                val body = r.body?.string().orEmpty()
                assertFalse(body.contains("hevy-secret-key-xyz"))
                val obj = SwonalJson.parseToJsonElement(body).jsonObject
                assertEquals("true", obj["configured"]?.jsonPrimitive?.content)
            }
            http.newCall(
                Request.Builder().url("$baseUrl/api/integrations/hevy/config")
                    .header("Cookie", localCookie)
                    .post("""{"clearApiKey":true}""".toRequestBody(jsonType))
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                val obj = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                assertEquals("false", obj["configured"]?.jsonPrimitive?.content)
            }

            // 11. Phase 2 Hevy Exercise Mapping endpoints: list, PUT override, POST reset
            val seededEx = runBlocking {
                repo.localDb.createExercise(
                    name = "Hevy Phase2 Tonal Bench",
                    muscleGroup = "Chest",
                    accessory = "HANDLES",
                    place = "tonal"
                )
            }
            runBlocking {
                repo.localDb.upsertHevyExerciseMapping(
                    com.swonal.kiosk.integrations.HevyExerciseMapping(
                        hevyTemplateId = "HEVY_DB_BENCH",
                        hevyTitle = "Bench Press (Dumbbell)",
                        hevyEquipment = "dumbbell",
                        swonalExerciseId = null,
                        isOffTonal = true,
                        weightMode = com.swonal.kiosk.integrations.HevyWeightMode.PER_ARM,
                        lastWeightKg = 22.6796185, // 50.0 lb
                        lastWeightLb = 50.0,
                        autoMapped = true
                    )
                )
            }
            http.newCall(
                Request.Builder().url("$baseUrl/api/integrations/hevy/mappings")
                    .header("Cookie", localCookie)
                    .get()
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                val body = r.body?.string().orEmpty()
                assertTrue(body.contains("HEVY_DB_BENCH"))
                assertTrue(body.contains("Bench Press (Dumbbell)"))
            }
            http.newCall(
                Request.Builder().url("$baseUrl/api/integrations/hevy/mappings/HEVY_DB_BENCH")
                    .header("Cookie", localCookie)
                    .put("""{"swonalExerciseId":"${seededEx.id}","weightMode":"total","isOffTonal":false}""".toRequestBody(jsonType))
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                val obj = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                assertEquals(seededEx.id, obj["swonalExerciseId"]?.jsonPrimitive?.content)
                assertEquals("total", obj["weightMode"]?.jsonPrimitive?.content)
                assertEquals("false", obj["isOffTonal"]?.jsonPrimitive?.content)
                assertEquals("false", obj["autoMapped"]?.jsonPrimitive?.content)
                assertEquals(25.0, obj["lastWeightLb"]?.jsonPrimitive?.content?.toDouble())
            }
            http.newCall(
                Request.Builder().url("$baseUrl/api/integrations/hevy/mappings/HEVY_DB_BENCH/reset")
                    .header("Cookie", localCookie)
                    .post("{}".toRequestBody(jsonType))
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                val obj = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                assertEquals("true", obj["autoMapped"]?.jsonPrimitive?.content)
                assertEquals("true", obj["isOffTonal"]?.jsonPrimitive?.content)
                assertEquals("per_arm", obj["weightMode"]?.jsonPrimitive?.content)
                assertEquals(50.0, obj["lastWeightLb"]?.jsonPrimitive?.content?.toDouble())
            }
        } finally {
            server.stopServer()
            mockDaemon.stop()
            testScope.cancel()
            tempDir.deleteRecursively()
        }
    }
}
