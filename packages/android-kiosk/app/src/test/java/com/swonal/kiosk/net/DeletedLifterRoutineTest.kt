package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.db.upsertFriendActivity
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/** A routine that outlived its lifter (an older install, or a stale list) must not log to the removed profile. */
class DeletedLifterRoutineTest {

    private class MemoryPrefs : SharedPreferences {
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
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { data.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
            }
        }
    }

    private fun testContext(dir: File): Context {
        val prefs = MemoryPrefs()
        return object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getApplicationContext(): Context = this
        }
    }

    private val seedJson = """
        {
          "users": [ { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" } ],
          "exercises": [
            { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
          ]
        }
    """.trimIndent()

    /** A repository on an in-memory DB seeded with Alex and Bench Press; [effects] collects its effects. */
    private fun withRepo(
        setupPrefs: (SwonalPreferences) -> Unit = {},
        body: suspend (repo: SwonalRepository, effects: List<KioskEffect>) -> Unit
    ) {
        val tempDir = Files.createTempDirectory("swonal-deleted-lifter-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefs = SwonalPreferences(testContext(tempDir)).also(setupPrefs)
        val repo = SwonalRepository(
            prefs = prefs,
            scope = scope,
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:9" },
                scope = scope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = seedJson,
            secretCipherOverride = PlaintextTestCipher
        )
        val effects = CopyOnWriteArrayList<KioskEffect>()
        val collector = scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            repo.effectsFlow.collect { effects += it }
        }
        try {
            runBlocking {
                repo.localEngine.initialize(seedJson, includeDemoUsersAndRoutines = false)
                repo.refreshAppState()
                body(repo, effects)
            }
        } finally {
            collector.cancel()
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `starting a removed lifter's routine runs it for the active lifter`() = withRepo { repo, _ ->
        val alexId = repo.uiStateFlow.value.users.first { it.name == "Alex" }.id
        val sam = repo.localEngine.createUser("Sam")
        val routine = repo.localEngine.createTemplate(
            userId = sam.id,
            name = "Sam's day",
            description = null,
            blocks = listOf(
                WorkoutBlock(items = listOf(WorkoutBlockItem(exerciseId = "ex-bench", sets = 1, targetReps = 10, targetWeightLb = 30.0)))
            )
        )
        repo.localEngine.setActiveUser(alexId)
        assertTrue(repo.localEngine.deleteUser(sam.id))
        repo.refreshAppState()

        // The routine as a stale list (or a queued copy) still holds it.
        repo.startWorkoutTemplate(routine)
        // Shown first, then admitted (listed) by the start's own write (#73's prepared sessions).
        withTimeout(5_000) {
            while (true) {
                val id = repo.uiStateFlow.value.sessionState.activeSessionId
                if (id != null && repo.localEngine.listSessions(alexId).any { it.id == id }) break
                delay(20)
            }
        }
        val state = repo.uiStateFlow.value.sessionState
        assertEquals(alexId, state.activeUserId)
        assertEquals(alexId, repo.localEngine.listSessions(alexId).single { it.id == state.activeSessionId }.userId)
        assertTrue(repo.localEngine.listSessions(sam.id).isEmpty(), "no session for the removed lifter")
    }

    @Test
    fun `starting a queued workout whose lifter was removed runs it for the active lifter`() = withRepo { repo, _ ->
        val alexId = repo.uiStateFlow.value.users.first { it.name == "Alex" }.id
        val sam = repo.localEngine.createUser("Sam")
        val routine = repo.localEngine.createTemplate(
            userId = sam.id,
            name = "Sam's day",
            description = null,
            blocks = listOf(
                WorkoutBlock(items = listOf(WorkoutBlockItem(exerciseId = "ex-bench", sets = 1, targetReps = 10, targetWeightLb = 30.0)))
            )
        )
        repo.localEngine.setActiveUser(alexId)
        // Queued for Sam (e.g. from the web or MCP), then Sam is removed before it starts.
        assertEquals(sam.id, repo.localEngine.queueTemplate(routine.id)?.userId)
        assertTrue(repo.localEngine.deleteUser(sam.id))
        repo.refreshAppState()
        assertEquals(sam.id, repo.uiStateFlow.value.sessionState.queuedWorkout?.userId)

        repo.startQueuedWorkout()
        // Shown first, then admitted (listed); #73 clears the queued workout only once it is admitted.
        withTimeout(5_000) {
            while (true) {
                val st = repo.uiStateFlow.value.sessionState
                val id = st.activeSessionId
                if (id != null && st.queuedWorkout == null && repo.localEngine.listSessions(alexId).any { it.id == id }) break
                delay(20)
            }
        }
        val state = repo.uiStateFlow.value.sessionState
        assertEquals(alexId, state.activeUserId)
        assertEquals(alexId, repo.localEngine.listSessions(alexId).single { it.id == state.activeSessionId }.userId)
        assertTrue(repo.localEngine.listSessions(sam.id).isEmpty(), "no session for the removed lifter")
    }

    @Test
    fun `a removed lifter can't be given a routine or have one queued`() = withRepo { repo, _ ->
        val alexId = repo.uiStateFlow.value.users.first { it.name == "Alex" }.id
        val sam = repo.localEngine.createUser("Sam")
        val blocks = listOf(
            WorkoutBlock(items = listOf(WorkoutBlockItem(exerciseId = "ex-bench", sets = 1, targetReps = 10, targetWeightLb = 30.0)))
        )
        val routine = repo.localEngine.createTemplate(userId = alexId, name = "Alex's day", description = null, blocks = blocks)
        repo.localEngine.db.upsertFriendActivity("hex", null, "shared", 30102, "x", """{"name":"Shared","blocks":[]}""")
        assertTrue(repo.localEngine.deleteUser(sam.id))

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { repo.localEngine.queueTemplate(routine.id, sam.id) }
        }
        assertNull(repo.localEngine.getSessionState().queuedWorkout)
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { repo.localNostr.importRoutine(sam.id, "shared") }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { repo.localEngine.createTemplate(userId = sam.id, name = "New", description = null, blocks = blocks) }
        }
        assertEquals(listOf(routine.id), repo.localEngine.listTemplates().map { it.id })
    }

    private val benchBlocks = listOf(
        WorkoutBlock(items = listOf(WorkoutBlockItem(exerciseId = "ex-bench", sets = 1, targetReps = 10, targetWeightLb = 30.0)))
    )

    private suspend fun awaitAdmitted(repo: SwonalRepository, lifterId: String) = withTimeout(5_000) {
        while (true) {
            val id = repo.uiStateFlow.value.sessionState.activeSessionId
            if (id != null && repo.localEngine.listSessions(lifterId).any { it.id == id }) break
            delay(20)
        }
    }

    @Test
    fun `a lifter removed since the lists were last read gets no session`() = withRepo { repo, _ ->
        val alexId = repo.uiStateFlow.value.users.first { it.name == "Alex" }.id
        val sam = repo.localEngine.createUser("Sam")
        val routine = repo.localEngine.createTemplate(userId = sam.id, name = "Sam's day", description = null, blocks = benchBlocks)
        repo.localEngine.setActiveUser(alexId)
        repo.refreshAppState()
        // Removed in the database (as by a sync pull); the listed lifters still have Sam.
        assertTrue(repo.localEngine.deleteUser(sam.id))
        assertTrue(repo.uiStateFlow.value.users.any { it.id == sam.id })

        repo.startWorkoutTemplate(routine)
        awaitAdmitted(repo, alexId)
        assertTrue(repo.localEngine.listSessions(sam.id).isEmpty(), "no session for the removed lifter")
    }

    @Test
    fun `a lifter added since the lists were last read gets their own queued workout`() = withRepo { repo, _ ->
        val sam = repo.localEngine.createUser("Sam")
        val routine = repo.localEngine.createTemplate(userId = sam.id, name = "Sam's day", description = null, blocks = benchBlocks)
        repo.localEngine.setActiveUser(repo.uiStateFlow.value.users.first { it.name == "Alex" }.id)
        assertEquals(sam.id, repo.localEngine.queueTemplate(routine.id)?.userId)
        assertTrue(repo.uiStateFlow.value.users.none { it.id == sam.id })
        repo.mirrorSessionStateForTest()

        repo.startQueuedWorkout()
        awaitAdmitted(repo, sam.id)
        assertEquals(sam.id, repo.uiStateFlow.value.sessionState.activeUserId)
    }
}
