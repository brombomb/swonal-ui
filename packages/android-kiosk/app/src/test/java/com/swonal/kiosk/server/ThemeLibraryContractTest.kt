package com.swonal.kiosk.server

import android.content.Context
import android.content.SharedPreferences
import androidx.sqlite.execSQL
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.net.SwonalPreferences
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.net.SyncMode
import com.swonal.kiosk.theme.ThemePacks
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * The kiosk's embedded server answers /api/themes like server-app (standalone mode): the shared
 * contract cases in `packages/theme-packs/contract/library-cases.json` run here and in server-app's
 * `tests/themeLibrary.test.ts`. Also the repository side: what a change does to the picker and to a
 * profile that chose the theme.
 */
class ThemeLibraryContractTest {

    init {
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
    }

    private class MemoryPrefs : SharedPreferences {
        private val map = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(k: String?, d: String?): String? = map[k] as? String ?: d
        override fun getStringSet(k: String?, d: MutableSet<String>?): MutableSet<String>? = d
        override fun getInt(k: String?, d: Int): Int = map[k] as? Int ?: d
        override fun getLong(k: String?, d: Long): Long = map[k] as? Long ?: d
        override fun getFloat(k: String?, d: Float): Float = map[k] as? Float ?: d
        override fun getBoolean(k: String?, d: Boolean): Boolean = map[k] as? Boolean ?: d
        override fun contains(k: String?): Boolean = map.containsKey(k)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearAll = false
            override fun putString(k: String?, v: String?) = apply { if (k != null) pending[k] = v }
            override fun putStringSet(k: String?, v: MutableSet<String>?) = apply { }
            override fun putInt(k: String?, v: Int) = apply { if (k != null) pending[k] = v }
            override fun putLong(k: String?, v: Long) = apply { if (k != null) pending[k] = v }
            override fun putFloat(k: String?, v: Float) = apply { if (k != null) pending[k] = v }
            override fun putBoolean(k: String?, v: Boolean) = apply { if (k != null) pending[k] = v }
            override fun remove(k: String?) = apply { if (k != null) pending[k] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) map.clear()
                pending.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
            }
        }
    }

    private val contract: JsonObject =
        Json.parseToJsonElement(File("../../theme-packs/contract/library-cases.json").readText()).jsonObject
    private val packs = contract.getValue("packs").jsonObject

    private lateinit var tempDir: File
    private lateinit var scope: CoroutineScope
    private lateinit var prefs: SwonalPreferences
    private lateinit var repo: SwonalRepository
    private lateinit var server: EmbeddedSwonalServer
    private val http = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    @BeforeEach
    fun setUp() {
        tempDir = Files.createTempDirectory("swonal-theme-contract-").toFile()
        val memPrefs = MemoryPrefs()
        val ctx = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = memPrefs
            override fun getApplicationContext(): Context = this
        }
        prefs = SwonalPreferences(ctx)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        repo = SwonalRepository(prefs = prefs, scope = scope, localDbPath = ":memory:", secretCipherOverride = PlaintextTestCipher)
        server = EmbeddedSwonalServer(repo = repo, hostname = "127.0.0.1", port = 0, mediaDir = File(tempDir, "media"), webAssetOpener = { null }, mediaAssetOpener = { null })
        server.startServer()
    }

    @AfterEach
    fun tearDown() {
        server.stopServer()
        scope.cancel()
        repo.localDb.close()
        tempDir.deleteRecursively()
    }

    private data class Reply(val status: Int, val body: JsonObject, val etag: String?)

    private fun call(
        method: String,
        path: String,
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
        contentType: String = "application/json; charset=utf-8"
    ): Reply {
        val req = Request.Builder().url("http://127.0.0.1:${server.listeningPort}/api/themes$path")
            .method(method, body?.toRequestBody(contentType.toMediaType()))
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val obj = if (text.isBlank()) JsonObject(emptyMap()) else Json.parseToJsonElement(text).jsonObject
            return Reply(resp.code, obj, resp.header("ETag"))
        }
    }

    private fun clearLibrary() = runBlocking { repo.localDb.withDb { it.execSQL("DELETE FROM theme_library") } }

    /** The pack text a step sends: `packs[pack]` with `set` merged in (as `{...pack, ...set}`), padded, in a style. */
    private fun packText(step: JsonObject): String {
        step["raw"]?.let { return it.jsonPrimitive.content }
        val merged = LinkedHashMap<String, JsonElement>(packs.getValue(step.getValue("pack").jsonPrimitive.content).jsonObject)
        step["set"]?.jsonObject?.forEach { (k, v) -> merged[k] = v }
        step["padBytes"]?.jsonPrimitive?.int?.let { merged["zz"] = JsonPrimitive("x".repeat(it)) }
        return when (step["style"]?.jsonPrimitive?.content) {
            "pretty" -> Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), JsonObject(merged))
            "reordered" -> Json.encodeToString(JsonObject.serializer(), JsonObject(merged.entries.reversed().associate { it.key to it.value }))
            else -> Json.encodeToString(JsonObject.serializer(), JsonObject(merged))
        }
    }

    private fun body(step: JsonObject): String =
        step["rawBody"]?.jsonPrimitive?.content ?: step["body"]?.let { Json.encodeToString(JsonElement.serializer(), it) }
            ?: Json.encodeToString(JsonObject.serializer(), buildJsonObject { put("json", packText(step)) })

    private fun type(step: JsonObject) = step["contentType"]?.jsonPrimitive?.content ?: "application/json; charset=utf-8"

    private fun run(step: JsonObject): Reply {
        val id = step["id"]?.jsonPrimitive?.content
        return when (val op = step.getValue("op").jsonPrimitive.content) {
            "list" -> call("GET", "")
            "get" -> call("GET", "/$id")
            "delete" -> call("DELETE", "/$id")
            "put" -> call("PUT", "/$id", body(step), contentType = type(step))
            "validate" -> call("POST", "/validate", body(step), contentType = type(step))
            else -> error("unknown op $op")
        }
    }

    private fun check(step: JsonObject, r: Reply) {
        val where = "${step["op"]} ${step["id"] ?: ""}: ${r.body.toString().take(300)}"
        val theme = r.body["theme"] as? JsonObject ?: JsonObject(emptyMap())
        val themes = (r.body["themes"] as? JsonArray).orEmpty().map { it.jsonObject }
        fun ids(list: List<JsonObject>) = list.map { it.getValue("id").jsonPrimitive.content }
        step["expect"]?.jsonObject?.forEach { (key, want) ->
            when (key) {
                "status" -> assertEquals(want.jsonPrimitive.int, r.status, where)
                "code", "error", "reasons", "changed", "warnings", "ok" -> assertEquals(want, r.body[key], where)
                "revision" -> assertEquals(
                    want.jsonPrimitive.long,
                    (if (step.getValue("op").jsonPrimitive.content == "list") r.body["revision"] else theme["revision"])?.jsonPrimitive?.long,
                    where
                )
                "errorStartsWith" -> assertTrue(r.body.getValue("error").jsonPrimitive.content.startsWith(want.jsonPrimitive.content), where)
                "minReasons" -> assertTrue(r.body.getValue("reasons").jsonArray.size >= want.jsonPrimitive.int, where)
                "version", "deleted", "name", "author" -> assertEquals(want, theme[key], where)
                "hasJson" -> assertEquals(want.jsonPrimitive.boolean, (theme["json"] as? JsonPrimitive)?.isString == true, where)
                "themeId" -> assertEquals(want, theme["id"], where)
                "ids" -> assertEquals(want.jsonArray.map { it.jsonPrimitive.content }, ids(themes), where)
                "liveIds" -> assertEquals(
                    want.jsonArray.map { it.jsonPrimitive.content },
                    ids(themes.filter { !it.getValue("deleted").jsonPrimitive.boolean }),
                    where
                )
                "liveCount" -> assertEquals(want.jsonPrimitive.int, themes.count { !it.getValue("deleted").jsonPrimitive.boolean }, where)
                else -> error("unknown expectation $key")
            }
        }
    }

    @Test
    fun `the shared contract cases, standalone`() {
        val cases = contract.getValue("cases").jsonArray.map { it.jsonObject }
        assertTrue(cases.size >= 10)
        cases.forEach { c ->
            clearLibrary()
            val name = c.getValue("name").jsonPrimitive.content
            c.getValue("steps").jsonArray.map { it.jsonObject }.forEach { step ->
                if (step.getValue("op").jsonPrimitive.content == "fill") {
                    val prefix = step.getValue("prefix").jsonPrimitive.content
                    (1..step.getValue("count").jsonPrimitive.int).forEach { n ->
                        val merged = LinkedHashMap<String, JsonElement>(packs.getValue("dusk").jsonObject)
                        merged["id"] = JsonPrimitive("$prefix-$n")
                        merged["name"] = JsonPrimitive("Fill $n")
                        val text = Json.encodeToString(JsonObject.serializer(), JsonObject(merged))
                        val r = call("PUT", "/$prefix-$n", Json.encodeToString(JsonObject.serializer(), buildJsonObject { put("json", text) }))
                        assertEquals(201, r.status, "$name: fill $n ${r.body}")
                    }
                } else {
                    runCatching { check(step, run(step)) }.onFailure { throw AssertionError("case \"$name\": ${it.message}", it) }
                }
            }
        }
    }

    @Test
    fun `a record keeps the uploaded text, and the list has an ETag of the revision`() {
        val text = Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), packs.getValue("sunrise").jsonObject)
        val put = call("PUT", "/sunrise", Json.encodeToString(JsonObject.serializer(), buildJsonObject { put("json", text) }))
        assertEquals(201, put.status)
        assertEquals(JsonPrimitive(text), put.body.getValue("theme").jsonObject["json"])
        val list = call("GET", "")
        assertEquals("\"themes-1\"", list.etag)
        assertEquals(24, list.body.getValue("maxThemes").jsonPrimitive.int)
        assertEquals(304, call("GET", "", headers = mapOf("If-None-Match" to "\"themes-1\"")).status)
        assertEquals(200, call("GET", "", headers = mapOf("If-None-Match" to "\"themes-0\"")).status)
    }

    @Test
    fun `in server sync mode the kiosk only mirrors, so PUT and DELETE are refused and reads and validate answer`() {
        prefs.syncMode = SyncMode.SERVER_SYNC
        val body = Json.encodeToString(JsonObject.serializer(), buildJsonObject { put("json", packText(buildJsonObject { put("pack", "dusk") })) })
        val put = call("PUT", "/dusk", body)
        assertEquals(409, put.status)
        assertEquals(JsonPrimitive("server_managed"), put.body["code"])
        assertEquals(409, call("DELETE", "/dusk").status)
        assertEquals(200, call("GET", "").status)
        assertEquals(JsonPrimitive(true), call("POST", "/validate", body).body["ok"])
    }

    @Test
    fun `a change refreshes the picker list, is broadcast, and applies in place to a profile that chose it`() = runBlocking {
        repo.refreshAppState()
        if (repo.uiStateFlow.value.users.isEmpty()) {
            repo.localEngine.createUser("Lifter", avatarColor = "#00F0FF", accentColor = "#00F0FF")
            repo.refreshAppState()
        }
        val user = repo.uiStateFlow.value.activeUser!!
        // Undispatched: subscribed before the PUT below runs (the broadcast flow doesn't replay).
        val events = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            withTimeout(5_000) { repo.wsBroadcastFlow.first { it.contains("themes_updated") } }
        }
        fun put(set: JsonObject): Reply {
            val text = packText(buildJsonObject { put("pack", "sunrise"); put("set", set) })
            return call("PUT", "/sunrise", Json.encodeToString(JsonObject.serializer(), buildJsonObject { put("json", text) }))
        }
        assertEquals(201, put(buildJsonObject {}).status)
        assertTrue(events.await().contains("\"revision\":1"))

        val entry = repo.uiStateFlow.value.themeLibrary.single()
        assertEquals("sunrise", entry.id)
        assertEquals("barlow", entry.pack!!.fontFamily.id)

        repo.setThemePack(user.id, "sunrise")
        assertEquals("sunrise", repo.uiStateFlow.value.activeThemePackId)
        assertEquals(0xFF0B0A08.toInt(), repo.uiStateFlow.value.palette(systemNight = true).bgCanvas)
        val keyBefore = repo.uiStateFlow.value.activeThemePackKey

        // An update to the chosen theme changes the palette key (the main screen re-renders in place).
        assertEquals(200, put(buildJsonObject { put("version", 2); put("dark", buildJsonObject { put("canvas", "#000000") }) }).status)
        assertNotEquals(keyBefore, repo.uiStateFlow.value.activeThemePackKey)
        assertEquals(0xFF000000.toInt(), repo.uiStateFlow.value.palette(systemNight = true).bgCanvas)

        // Deleted: the profile shows Classic, keeping its choice; a higher version brings it back.
        assertEquals(200, call("DELETE", "/sunrise").status)
        assertEquals(ThemePacks.CLASSIC_ID, repo.uiStateFlow.value.activeThemePackId)
        assertEquals("sunrise", repo.uiStateFlow.value.themePackByUser[user.id])
        assertEquals("sunrise", prefs.getThemePackId(user.id))
        assertTrue(repo.uiStateFlow.value.themeLibrary.isEmpty())
        assertEquals(200, put(buildJsonObject { put("version", 3) }).status)
        assertEquals("sunrise", repo.uiStateFlow.value.activeThemePackId)
    }

    @Test
    fun `a stored pack this kiosk rejects is listed as unusable, can't be picked, and a profile on it shows Classic`() = runBlocking {
        repo.refreshAppState()
        if (repo.uiStateFlow.value.users.isEmpty()) {
            repo.localEngine.createUser("Lifter", avatarColor = "#00F0FF", accentColor = "#00F0FF")
            repo.refreshAppState()
        }
        val user = repo.uiStateFlow.value.activeUser!!
        val good = """{"format":"swonal-theme","schemaVersion":1,"id":"glare","name":"Glare","version":1,"dark":{}}"""
        // As if the server had accepted them (an older or buggy server): a pack that fails this
        // kiosk's contrast check, and one whose id doesn't match its entry, stored directly.
        val bad = """{"format":"swonal-theme","schemaVersion":1,"id":"glare","name":"Glare","version":2,"dark":{"textPrimary":"#10141C"}}"""
        val other = """{"format":"swonal-theme","schemaVersion":1,"id":"elsewhere","name":"Moved","version":1,"dark":{}}"""
        repo.localDb.withDb { c ->
            c.execSQL(
                "INSERT INTO theme_library(id, version, name, author, json, deleted, updated_at, revision) VALUES " +
                    "('glare', 1, 'Glare', '', '$good', 0, '2026-12-12T00:00:00.000Z', 1), " +
                    "('moved', 1, 'Moved', '', '$other', 0, '2026-12-12T00:00:00.000Z', 2)"
            )
        }
        repo.refreshThemeLibrary()
        repo.setThemePack(user.id, "glare")
        assertEquals("glare", repo.uiStateFlow.value.activeThemePackId)

        repo.localDb.withDb { c -> c.execSQL("UPDATE theme_library SET json = '$bad', version = 2, revision = 3 WHERE id = 'glare'") }
        repo.refreshThemeLibrary()
        val lib = repo.uiStateFlow.value.themeLibrary.associateBy { it.id }
        assertNull(lib.getValue("glare").pack)
        assertTrue(lib.getValue("glare").error!!.startsWith("contrast check failed: dark: textPrimary on canvas"), lib.getValue("glare").error)
        assertEquals("the pack's id \"elsewhere\" doesn't match the address's \"moved\"", lib.getValue("moved").error)
        // The profile shows Classic and keeps its choice.
        assertEquals(ThemePacks.CLASSIC_ID, repo.uiStateFlow.value.activeThemePackId)
        assertEquals("glare", repo.uiStateFlow.value.themePackByUser[user.id])
        // Classic clears the dead choice (the picker compares with the stored id).
        assertTrue(!com.swonal.kiosk.theme.ThemeChoices.isCurrentChoice("classic", repo.uiStateFlow.value.themePackByUser[user.id]))
        repo.setThemePack(user.id, "classic")
        assertNull(repo.uiStateFlow.value.themePackByUser[user.id])
        assertNull(prefs.getThemePackId(user.id))
        // Picking an unusable theme does nothing.
        repo.setThemePack(user.id, "moved")
        assertNull(repo.uiStateFlow.value.themePackByUser[user.id]?.takeIf { it == "moved" })
        // The picker lists both, unusable, after the built-ins.
        val choices = com.swonal.kiosk.theme.ThemeChoices.pickerChoices(repo.uiStateFlow.value.themeLibrary)
        assertEquals(listOf("classic", "graphite", "midnight", "high-contrast", "glare", "moved"), choices.map { it.id })
        assertTrue(choices.drop(4).all { it.pack == null && it.error != null })
        // The API still lists both (the Companion shows what the library holds).
        assertEquals(listOf("glare", "moved"), call("GET", "").body.getValue("themes").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content })
    }

    /**
     * A body refused as too large (413 from its Content-Length, before any of it is read) must not
     * stay on the connection: left there, the server parsed it as the next request and answered
     * that in plain text, which a reused keep-alive connection handed to the client's next call
     * (the contract's oversize step, then `list`, failed now and then on CI with a JSON decoding
     * error). On one raw connection: the oversize PUT, then a GET, which must get the list.
     */
    @Test
    fun `a refused oversize body leaves the keep-alive connection ready for the next request`() {
        val pad = "x".repeat(2_200_000)
        val body = "{\"json\":\"$pad\"}".toByteArray(Charsets.UTF_8)
        Socket("127.0.0.1", server.listeningPort).use { socket ->
            socket.soTimeout = 10_000
            val out = socket.getOutputStream()
            val input = BufferedInputStream(socket.getInputStream())
            val writer = Thread {
                runCatching {
                    out.write(("PUT /api/themes/dusk HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\n" +
                        "Content-Length: ${body.size}\r\n\r\n").toByteArray(Charsets.US_ASCII))
                    out.write(body)
                    out.write("GET /api/themes HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                }
            }.apply { start() }
            val (status1, body1) = readResponse(input)
            assertEquals(413, status1, body1)
            assertEquals("too_large", Json.parseToJsonElement(body1).jsonObject.getValue("code").jsonPrimitive.content)
            val (status2, body2) = readResponse(input)
            assertEquals(200, status2, body2)
            assertTrue(Json.parseToJsonElement(body2).jsonObject.containsKey("themes"), body2)
            writer.join(10_000)
        }
    }

    /**
     * A refused body too large to read (or one the client holds back for `Expect: 100-continue`) is
     * answered 413 with `Connection: close`, and the server closes the connection: nothing of the
     * body is ever parsed as a request.
     */
    @Test
    fun `a refused body too large to read closes the connection after the 413`() {
        for (extra in listOf("Content-Length: ${16L * 1024 * 1024}\r\n", "Content-Length: 3000000\r\nExpect: 100-continue\r\n")) {
            Socket("127.0.0.1", server.listeningPort).use { socket ->
                socket.soTimeout = 10_000
                socket.getOutputStream().apply {
                    write(("PUT /api/themes/dusk HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\n$extra\r\n")
                        .toByteArray(Charsets.US_ASCII))
                    flush()
                }
                val input = BufferedInputStream(socket.getInputStream())
                val headers = mutableListOf<String>()
                val (status, body) = readResponse(input, headers)
                assertEquals(413, status, body)
                assertEquals("too_large", Json.parseToJsonElement(body).jsonObject.getValue("code").jsonPrimitive.content)
                assertTrue(headers.any { it.equals("connection: close", ignoreCase = true) }, "$extra: $headers")
                assertEquals(-1, input.read(), "$extra: the server closes the connection")
            }
        }
    }

    /** One HTTP/1.1 response with a Content-Length body: (status, body); its header lines go to [headers]. */
    private fun readResponse(input: InputStream, headers: MutableList<String> = mutableListOf()): Pair<Int, String> {
        fun line(): String {
            val b = ByteArrayOutputStream()
            while (true) {
                val c = input.read()
                if (c < 0) error("connection closed mid-response")
                if (c == '\n'.code) break
                if (c != '\r'.code) b.write(c)
            }
            return b.toString(Charsets.US_ASCII.name())
        }
        val status = line().split(' ')[1].toInt()
        var length = 0
        while (true) {
            val h = line()
            if (h.isEmpty()) break
            headers += h
            if (h.substringBefore(':').trim().equals("content-length", ignoreCase = true)) length = h.substringAfter(':').trim().toInt()
        }
        val bytes = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(bytes, read, length - read)
            if (n < 0) error("connection closed mid-body")
            read += n
        }
        return status to String(bytes, Charsets.UTF_8)
    }

}
