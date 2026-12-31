package com.swonal.kiosk.audio

import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.RestTimerPrefs
import com.swonal.kiosk.model.SharedSessionState
import com.swonal.kiosk.model.User
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.net.KioskUiState
import com.swonal.kiosk.net.SwonalPreferences
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class CueClipsTest {

    @TempDir
    lateinit var dir: File
    private val web = MockWebServer()
    private val clips by lazy { CueClips(dir, OkHttpClient()) }

    @AfterEach
    fun close() = web.shutdown()

    private fun wav(size: Int = 100) = MockResponse().setBody(Buffer().writeUtf8("RIFF").write(ByteArray(size)))
    /** An older voice service, or another speech server: it knows no list. */
    private fun noList() = web.enqueue(MockResponse().setResponseCode(404))
    private fun readyList(vararg ready: Boolean) = web.enqueue(MockResponse().setBody("""{"ready":${ready.toList()}}"""))
    private fun missing(vararg texts: String, voice: CueVoice = CueVoice.MALE, into: CueClips = clips) =
        runBlocking { into.fetch(web.url("/"), texts.map { CueLine(voice, it) }) }
    private fun fetch(vararg texts: String, into: CueClips = clips) = missing(*texts, into = into) == 0

    @Test
    fun `a clip is asked for once, then read from the Tonal`() {
        noList()
        web.enqueue(wav())
        web.enqueue(wav())
        assertNull(clips.ready(CueVoice.MALE, listOf("One.", "Two.")))
        assertTrue(fetch("One.", "Two.", "One."))
        assertTrue(fetch("One.", "Two."))
        assertEquals(3, web.requestCount)
        assertEquals("/v1/clips/prepare", web.takeRequest().path)
        val request = web.takeRequest()
        assertEquals("/v1/audio/speech", request.path)
        assertEquals("""{"model":"kokoro","input":"One.","voice":"male","response_format":"wav","speed":1.28}""", request.body.readUtf8())
        assertEquals(2, clips.ready(CueVoice.MALE, listOf("One.", "Two."))?.size)
        assertNull(clips.ready(CueVoice.FEMALE, listOf("One.")), "another voice is another recording")
        assertNull(clips.ready(CueVoice.MALE, listOf("One.", "Three.")), "one part missing: the built-in voice reads it all")
        assertNull(clips.ready(CueVoice.BUILT_IN, listOf("One.")))
    }

    @Test
    fun `the server records a list by itself, and what is ready is collected`() {
        readyList(false, true, false)
        web.enqueue(wav())
        assertEquals(2, missing("One.", "Two.", "Three."))
        val list = web.takeRequest()
        assertEquals("/v1/clips/prepare", list.path)
        val clip = """{"model":"kokoro","input":"%s","voice":"male","response_format":"wav","speed":1.28}"""
        assertEquals("""{"clips":[${listOf("One.", "Two.", "Three.").joinToString(",") { clip.format(it) }}]}""", list.body.readUtf8())
        assertEquals(clip.format("Two."), web.takeRequest().body.readUtf8())
        assertNotNull(clips.ready(CueVoice.MALE, listOf("Two.")))
        readyList(true, true)
        web.enqueue(wav())
        web.enqueue(wav())
        assertTrue(fetch("One.", "Two.", "Three."), "only the two still missing are asked for")
        assertEquals(5, web.requestCount)
    }

    @Test
    fun `an answer that is no recording is not kept, and the rest are still fetched`() {
        noList()
        web.enqueue(MockResponse().setResponseCode(500))
        web.enqueue(MockResponse().setBody("<html>".repeat(50)))
        web.enqueue(wav())
        assertFalse(fetch("One.", "Two.", "Three."))
        assertNull(clips.ready(CueVoice.MALE, listOf("One.")))
        assertNull(clips.ready(CueVoice.MALE, listOf("Two.")))
        assertNotNull(clips.ready(CueVoice.MALE, listOf("Three.")))
        assertEquals(1, dir.list()?.size)
    }

    @Test
    fun `no server means try again later`() {
        val url = web.url("/")
        web.shutdown()
        assertFalse(runBlocking { clips.fetch(url, listOf(CueLine(CueVoice.MALE, "One."))) == 0 })
    }

    @Test
    fun `one lost connection doesn't cost the rest`() {
        noList()
        web.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        web.enqueue(wav())
        val once = CueClips(dir, OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        assertFalse(fetch("One.", "Two.", into = once))
        assertNotNull(once.ready(CueVoice.MALE, listOf("Two.")))
    }

    @Test
    fun `old clips go when the folder is full, not the ones in use`() {
        val small = CueClips(dir, OkHttpClient(), maxBytes = 250)
        noList()
        web.enqueue(wav())
        noList()
        repeat(2) { web.enqueue(wav()) }
        assertTrue(fetch("Old.", into = small))
        dir.listFiles()!!.forEach { it.setLastModified(1_000) }
        assertTrue(fetch("One.", "Two.", into = small))
        assertNull(small.ready(CueVoice.MALE, listOf("Old.")))
        assertNotNull(small.ready(CueVoice.MALE, listOf("One.", "Two.")))
    }

    @Test
    fun `no weight-off phrase is recorded`() {
        readyList(true)
        web.enqueue(wav())
        assertTrue(fetch("Turn the weight off."))
        repeat(2) { assertFalse("weight off" in web.takeRequest().body.readUtf8()) }
    }

    @Test
    fun `a line no server would read doesn't cost the others`() {
        readyList(true)
        web.enqueue(wav())
        assertTrue(fetch("x".repeat(2_001), " ", "One."))
        assertEquals(1, Regex("\"input\"").findAll(web.takeRequest().body.readUtf8()).count())
    }

    @Test
    fun `everyone with a voice gets their routines recorded, the active lifter's first`() {
        val row = Exercise(id = "row", name = "Seated Cable Row", muscleGroup = "Back", notes = "Pull to your ribs.")
        val fly = Exercise(id = "fly", name = "Chest Fly", muscleGroup = "Chest", notes = "Hug a barrel.")
        fun routine(id: String, exercise: String, user: String, archivedAt: String? = null) = WorkoutTemplate(
            id = id, userId = user, name = id, archivedAt = archivedAt,
            blocks = listOf(WorkoutBlock("STRAIGHT_SET", 45, listOf(WorkoutBlockItem(exerciseId = exercise, sets = 2))))
        )
        val ui = KioskUiState(
            exercises = listOf(row, fly),
            users = listOf("sam", "alex", "kim").map { User(id = it, name = it) },
            sessionState = SharedSessionState(activeUserId = "alex"),
            restTimerPrefsByUser = mapOf("alex" to RestTimerPrefs(enabled = false)),
            templates = listOf(
                routine("a", "row", "sam"), routine("b", "fly", "alex"), routine("c", "fly", "sam", archivedAt = "2026-12-01"),
                routine("d", "row", "kim")
            )
        )
        fun row(voice: CueVoice, rest: String = "") =
            listOf(CueLine(voice, "2 sets of Seated Cable Row.$rest"), CueLine(voice, "Seated Cable Row. Pull to your ribs."))
        fun fly(voice: CueVoice, rest: String = "") =
            listOf(CueLine(voice, "2 sets of Chest Fly.$rest"), CueLine(voice, "Chest Fly. Hug a barrel."))
        val rests = " Rest 45 seconds between sets."
        assertEquals(
            fly(CueVoice.FEMALE) + row(CueVoice.MALE, rests) + row(CueVoice.FEMALE) + fly(CueVoice.MALE, rests),
            cueLines(ui, mapOf("sam" to CueVoice.MALE, "alex" to CueVoice.FEMALE))
        )
        val shared = cueLines(ui, mapOf("sam" to CueVoice.MALE, "alex" to CueVoice.MALE))
        assertEquals(fly(CueVoice.MALE) + row(CueVoice.MALE, rests), shared.take(4))
        assertEquals(6, shared.size, "one voice shares its recordings")

        // The whole way: nobody but Alex logs in, and Sam's are recorded too
        val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
        var recorded = 0
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                if (request.path != "/v1/clips/prepare") return wav()
                asked += body
                recorded += 3 // the server got further since the last time
                val size = Regex("\"input\"").findAll(body).count()
                return MockResponse().setBody("""{"ready":${List(size) { it < recorded }}}""")
            }
        }
        runBlocking {
            val voices = mapOf("sam" to CueVoice.MALE, "alex" to CueVoice.FEMALE)
            val job = prepareCueClips(
                MutableStateFlow(ui), MutableStateFlow(0), clips, voiceOf = voices::get, firstRetryMs = 10, settleMs = 1
            ) { web.url("/") }
            withTimeout(10_000) {
                while (clips.ready(CueVoice.MALE, row(CueVoice.MALE, rests).map { it.text }) == null ||
                    clips.ready(CueVoice.FEMALE, fly(CueVoice.FEMALE).map { it.text }) == null || dir.list()?.size != 8) delay(10)
            }
            job.cancelAndJoin()
        }
        assertTrue(asked.size > 1, "it kept coming back for the rest")
    }

    @Test
    fun `the voices are on the sync server's machine`() {
        assertEquals("http://192.0.2.5:8880/", SwonalPreferences.cueVoiceServerOf("http://192.0.2.5:3000/x?y=1").toString())
        assertNull(SwonalPreferences.cueVoiceServerOf(""))
    }
}
