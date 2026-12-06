package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.db.ExerciseCatalog
import com.swonal.kiosk.ui.history.PrCelebration
import androidx.sqlite.execSQL
import com.swonal.kiosk.util.IsoTime
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.Collections

/** PR 13: a set the companion logs (embedded API) celebrates like one logged on the kiosk. */
class CompanionPrCelebrationTest {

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

    private val seedJson = File("src/main/assets/seed/seed_catalog.json").readText()

    /** Built-in exercises from packages/catalog (the APK gets a copy at build time). */
    private fun loadCatalog() = ExerciseCatalog.load(
        File("../../catalog/exercises.json").readText(),
        File("../../catalog/legacy-seed.json").readText()
    )

    @Test
    fun `companion sets get the first-time note, then a PR celebration that joins the summary`() {
        val tempDir = Files.createTempDirectory("swonal-companion-pr-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repo = SwonalRepository(
            prefs = SwonalPreferences(testContext(tempDir)),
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
        val effects = Collections.synchronizedList(mutableListOf<KioskEffect>())
        val collector = scope.launch(Dispatchers.Unconfined) { repo.effectsFlow.collect { effects += it } }
        try {
            runBlocking {
                val engine = repo.localEngine
                engine.initialize(seedJson, includeDemoUsersAndRoutines = true, catalog = loadCatalog())
                val users = engine.listUsers()
                val alex = users.first { it.name == "Alex" }.id
                val taylor = users.first { it.name == "Taylor" }.id
                val bench = engine.getAppState(daemonConnected = false).exercises.first { it.name == "Bench Press" }.id
                val session = engine.createSession(alex, null)
                engine.setPartnerMode(true, listOf(alex, taylor))
                repo.refreshAppState()
                var second = 0
                fun log(user: String, w: Double, reps: Int, locked: Boolean = false) = runBlocking {
                    val res = engine.logSet(sessionId = session.id, userId = user, exerciseId = bench,
                        setNumber = 1, mode = "standard", weightLb = w, repsCompleted = reps, restSeconds = 0)
                    // Sets in one millisecond replay in set-id order (random): give each its own past
                    // second, in log order, so the next set always replays last. No sleeps.
                    second++
                    val iso = String.format(java.util.Locale.US, "2026-01-01T00:00:%02d.000Z", second)
                    repo.localDb.withDb { c ->
                        c.execSQL("UPDATE set_logs SET timestamp = '$iso' WHERE id = '${res.setLog.id}'")
                        c.execSQL("UPDATE pr_events SET achieved_at = '$iso', achieved_at_ms = ${IsoTime.parseUtcMs(iso)} WHERE set_log_id = '${res.setLog.id}'")
                    }
                    repo.refreshAppState()
                    repo.noteSetLoggedElsewhere(res, kioskLocked = locked)
                }
                fun celebrations() = effects.filterIsInstance<KioskEffect.CelebratePr>().map { it.event }

                log(alex, 100.0, 8)
                assertEquals(listOf<PrCelebration.Event>(PrCelebration.FirstTime("First time for Alex! Bench Press", "#FF007A")), celebrations())

                log(alex, 90.0, 5) // ordinary set: nothing
                assertEquals(1, celebrations().size)

                log(alex, 110.0, 8)
                val pr = celebrations().last() as PrCelebration.Celebrate
                assertEquals("New PR for Alex!", pr.headline)
                assertEquals("Bench Press · 110 lb × 8 · +10 lb", pr.detail)

                val hits = repo.uiStateFlow.value.sessionPrHits
                assertEquals(listOf("Bench Press" to alex), hits.map { it.exerciseName to it.userId })
                assertTrue(effects.none { it is KioskEffect.ShowMessage })

                // Locked kiosk: nothing shown or announced, but the PR still joins the workout's summary.
                val shown = celebrations().size
                log(alex, 120.0, 8, locked = true)
                assertEquals(shown, celebrations().size)
                assertEquals(2, repo.uiStateFlow.value.sessionPrHits.size)

                // The router's path: unlocked throughout, the PR celebrates ...
                var lockedNow = false
                fun logViaRouter(w: Double, lockDuringWrite: Boolean) = runBlocking {
                    repo.logSetFromCompanion({ lockedNow }) { afterSave ->
                        val res = engine.logSet(sessionId = session.id, userId = alex, exerciseId = bench,
                            setNumber = 1, mode = "standard", weightLb = w, repsCompleted = 8, restSeconds = 0)
                        second++
                        val iso = String.format(java.util.Locale.US, "2026-01-01T00:00:%02d.000Z", second)
                        repo.localDb.withDb { c ->
                            c.execSQL("UPDATE set_logs SET timestamp = '$iso' WHERE id = '${res.setLog.id}'")
                            c.execSQL("UPDATE pr_events SET achieved_at = '$iso', achieved_at_ms = ${IsoTime.parseUtcMs(iso)} WHERE set_log_id = '${res.setLog.id}'")
                        }
                        if (lockDuringWrite) lockedNow = true
                        afterSave(res)
                        // As logRemoteSet does after the save: the refresh clears the lock flag.
                        repo.refreshAppState()
                        Result.success(res)
                    }.getOrThrow()
                }
                val beforeRouter = celebrations().size
                logViaRouter(125.0, lockDuringWrite = false)
                assertEquals(beforeRouter + 1, celebrations().size)
                // ... but a lock that engages while the set is written: nothing shown or announced,
                // though the PR still joins the summary.
                logViaRouter(130.0, lockDuringWrite = true)
                assertEquals(beforeRouter + 1, celebrations().size)
                assertEquals(4, repo.uiStateFlow.value.sessionPrHits.size)
                lockedNow = false

                // A heavier set added to an older, non-active workout: no overlay, not in this summary.
                val before = celebrations().size
                val old = engine.createSession(taylor, null) // becomes the active one ...
                engine.createSession(alex, null)              // ... and is replaced: "old" is not active
                repo.refreshAppState()
                val backDated = engine.logSet(sessionId = old.id, userId = alex, exerciseId = bench,
                    setNumber = 1, mode = "standard", weightLb = 150.0, repsCompleted = 8, restSeconds = 0)
                assertTrue(backDated.newPr)
                repo.refreshAppState()
                repo.noteSetLoggedElsewhere(backDated, kioskLocked = false)
                assertEquals(before, celebrations().size)
                assertEquals(4, repo.uiStateFlow.value.sessionPrHits.size)
            }
        } finally {
            collector.cancel()
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `a companion PR saved just before Finish is in that workout's summary`() {
        val tempDir = Files.createTempDirectory("swonal-companion-pr-finish-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repo = SwonalRepository(
            prefs = SwonalPreferences(testContext(tempDir)),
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
        val effects = Collections.synchronizedList(mutableListOf<KioskEffect>())
        val collector = scope.launch(Dispatchers.Unconfined) { repo.effectsFlow.collect { effects += it } }
        try {
            runBlocking {
                val engine = repo.localEngine
                engine.initialize(seedJson, includeDemoUsersAndRoutines = true, catalog = loadCatalog())
                val alex = engine.listUsers().first { it.name == "Alex" }.id
                val bench = engine.getAppState(daemonConnected = false).exercises.first { it.name == "Bench Press" }.id
                val session = engine.createSession(alex, null)
                repo.refreshAppState()
                fun save(w: Double) = runBlocking {
                    engine.logSet(sessionId = session.id, userId = alex, exerciseId = bench,
                        setNumber = 1, mode = "standard", weightLb = w, repsCompleted = 8, restSeconds = 0)
                }
                repo.noteSetLoggedElsewhere(save(100.0), kioskLocked = false) // the lifter's first set
                val finished = CompletableDeferred<Unit>()
                repo.afterFinishWorkoutForTest = { finished.complete(Unit) }
                repo.logSetFromCompanion({ false }) { afterSave ->
                    val res = save(110.0)
                    assertTrue(res.newPr)
                    afterSave(res)
                    // The lifter taps Finish while logRemoteSet refreshes app state after the save.
                    repo.finishWorkout()
                    withTimeout(10_000) { finished.await() }
                    Result.success(res)
                }.getOrThrow()
                val summary = effects.filterIsInstance<KioskEffect.ShowWorkoutSummary>().single()
                assertEquals(session.id, summary.session.id)
                assertEquals(listOf("Bench Press"), summary.prHits.map { it.exerciseName })
                // Not carried into whatever comes next, and no overlay for a workout already finished.
                assertTrue(repo.uiStateFlow.value.sessionPrHits.isEmpty())
                assertTrue(effects.none { it is KioskEffect.CelebratePr && it.event is PrCelebration.Celebrate })
            }
        } finally {
            repo.afterFinishWorkoutForTest = null
            collector.cancel()
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }
}
