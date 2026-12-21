package com.swonal.kiosk.server

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ReadinessAssetServerTest {
    @Test
    fun `dashboard assets are available without a Companion server or API`() {
        val assets = mapOf(
            "readiness.html" to "<html>Readiness</html>",
            "assets/readiness.js" to "console.log('ready')",
            "fonts/inter_400.ttf" to "font"
        )
        val server = ReadinessAssetServer { path -> assets[path]?.byteInputStream() }
        val client = OkHttpClient()
        try {
            server.start(5_000, true)
            assertTrue(server.isAlive)
            val origin = "http://127.0.0.1:${server.listeningPort}"
            fun get(path: String) = client.newCall(Request.Builder().url("$origin/$path").build()).execute()
            get("readiness.html?theme=dark").use {
                assertEquals(200, it.code)
                assertEquals(assets["readiness.html"], it.body?.string())
            }
            get("assets/readiness.js").use {
                assertEquals(200, it.code)
                assertTrue(it.header("Content-Type")!!.startsWith("application/javascript"))
            }
            get("fonts/inter_400.ttf").use { assertEquals(200, it.code) }
            for (path in listOf("api/readiness/lifter", "index.html", "assets/missing.js")) {
                get(path).use { assertEquals(404, it.code) }
            }
            val post = Request.Builder().url("$origin/readiness.html").post("".toRequestBody()).build()
            client.newCall(post).execute().use { assertEquals(405, it.code) }
        } finally {
            server.stop()
        }
        assertFalse(server.isAlive)
    }
}
