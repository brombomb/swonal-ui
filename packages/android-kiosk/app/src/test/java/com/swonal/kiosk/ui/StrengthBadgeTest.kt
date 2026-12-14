package com.swonal.kiosk.ui

import androidx.sqlite.execSQL
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.User
import com.swonal.kiosk.theme.SwonalThemeTokens
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.util.Calendar
import kotlin.math.pow

/** The Strength Score badge on the active lifter's pill. */
@OptIn(ExperimentalCoroutinesApi::class)
class StrengthBadgeTest {

    private val bench = Exercise(id = "bench", name = "Bench Press", muscleGroup = "Chest")
    private val row = Exercise(id = "row", name = "Seated Cable Row", muscleGroup = "Back")

    private fun key(user: String, sets: Long = 0, exercises: List<Exercise> = listOf(bench)) =
        StrengthBadge.Key(user, sets, exercises)

    // --- Key, label, colors -------------------------------------------------------------------

    @Test
    fun `no key while nobody is active, else the lifter, set count and exercise list`() {
        val alex = User(id = "alex", name = "Alex", weekStart = Calendar.MONDAY)
        assertNull(StrengthBadge.keyOf(null, 3, listOf(bench)))
        assertEquals(StrengthBadge.Key("alex", 3, listOf(bench, row)), StrengthBadge.keyOf(alex, 3, listOf(bench, row)))
    }

    @Test
    fun `a new read only for another lifter, a logged set or an edited exercise list`() = runTest(UnconfinedTestDispatcher()) {
        val alex = User(id = "alex", name = "Alex", weekStart = Calendar.MONDAY)
        val lifter = MutableStateFlow<User?>(alex)
        val sets = MutableStateFlow(0L)
        val exercises = MutableStateFlow(listOf(bench))
        val keys = mutableListOf<StrengthBadge.Key?>()
        val job = launch { StrengthBadge.keys(lifter, sets, exercises).collect { keys += it } }

        // Other profile edits (name, colour, week start) and an equal list: no read.
        lifter.value = alex.copy(name = "Alex B", accentColor = "#FF0000", weekStart = Calendar.SUNDAY)
        exercises.value = listOf(bench.copy())
        assertEquals(listOf<StrengthBadge.Key?>(key("alex")), keys)

        sets.value = 1
        exercises.value = listOf(bench.copy(muscleGroup = "Back")) // an edited move reclassifies
        exercises.value = listOf(bench.copy(muscleGroup = "Back"), row)
        lifter.value = User(id = "taylor", name = "Taylor")
        lifter.value = null
        assertEquals(
            listOf(
                key("alex"),
                key("alex", sets = 1),
                key("alex", sets = 1, exercises = listOf(bench.copy(muscleGroup = "Back"))),
                key("alex", sets = 1, exercises = listOf(bench.copy(muscleGroup = "Back"), row)),
                key("taylor", sets = 1, exercises = listOf(bench.copy(muscleGroup = "Back"), row)),
                null
            ),
            keys
        )
        job.cancel()
    }

    @Test
    fun `label is the overall score and the description names the Strength Score`() {
        assertEquals("512", StrengthBadge.label(512))
        assertEquals("7", StrengthBadge.label(7))
        assertEquals("1204", StrengthBadge.label(1204))
        assertEquals("Strength Score 512", StrengthBadge.description(512))
        assertEquals("Strength Score 7", StrengthBadge.description(7))
    }

    private fun luminance(c: Int): Double {
        fun lin(v: Int): Double = (v / 255.0).let { s -> if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4) }
        return 0.2126 * lin((c shr 16) and 0xFF) + 0.7152 * lin((c shr 8) and 0xFF) + 0.0722 * lin(c and 0xFF)
    }

    private fun contrast(a: Int, b: Int): Double {
        val (hi, lo) = luminance(a).let { la -> luminance(b).let { lb -> if (la > lb) la to lb else lb to la } }
        return (hi + 0.05) / (lo + 0.05)
    }

    /** [top] (with its alpha) over the opaque [bottom]. */
    private fun over(top: Int, bottom: Int): Int {
        val a = ((top ushr 24) and 0xFF) / 255.0
        fun ch(shift: Int) = (((top shr shift) and 0xFF) * a + ((bottom shr shift) and 0xFF) * (1 - a)).toInt()
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /** The active pill's background tint over the bar: the lifter's accent at this alpha (profilePill). */
    private val activePillTint = 0.16f

    @Test
    fun `the badge text and icon keep 4,5 to 1 contrast on the active pill in both themes`() {
        for (accent in listOf("#F97316", "#00F0FF", "#FACC15", "#EF4444")) {
            for (dark in listOf(false, true)) {
                val p = SwonalThemeTokens.resolve(if (dark) "dark" else "light", accent, systemNight = dark)
                for (bar in listOf(p.bgCanvas, over(p.bgSurfaceTop, p.bgCanvas), over(p.bgSurfaceBottom, p.bgCanvas))) {
                    val pill = over(ColorMath.withAlpha(ColorMath.parseHexColor(accent), activePillTint), bar)
                    val ratio = contrast(StrengthBadge.badgeColor(p), pill)
                    assertTrue(ratio >= 4.5, "accent $accent dark=$dark: $ratio")
                }
            }
        }
    }

    // --- Position: name → Strength Score → flame --------------------------------------------------

    @Test
    fun `a new badge goes just before the flame, or at the end without one`() {
        // A pill holds the initial circle and the name (2 children), then maybe the flame.
        assertEquals(2, StrengthBadge.placement(childCount = 3, badgeIndex = -1, flameIndex = 2)) // flame present
        assertEquals(2, StrengthBadge.placement(childCount = 2, badgeIndex = -1, flameIndex = -1)) // flame absent
        assertEquals(1, StrengthBadge.placement(childCount = 1, badgeIndex = -1, flameIndex = -1)) // only the name
        // A flame index that isn't a child of this pill counts as no flame.
        assertEquals(2, StrengthBadge.placement(childCount = 2, badgeIndex = -1, flameIndex = 5))
    }

    @Test
    fun `a badge already on the pill stays while it is before the flame and moves before it otherwise`() {
        assertNull(StrengthBadge.placement(childCount = 3, badgeIndex = 2, flameIndex = -1)) // no flame
        assertNull(StrengthBadge.placement(childCount = 4, badgeIndex = 2, flameIndex = 3)) // before the flame
        // After the flame: taken off ([initial, name, flame]) and added back at the flame's index.
        assertEquals(2, StrengthBadge.placement(childCount = 4, badgeIndex = 3, flameIndex = 2))
    }

    @Test
    fun `with three or more lifters the badge goes on the single trigger pill, before its flame`() {
        val three = listOf("a", "b", "c")
        // The pills container holds one dropdown trigger for the active lifter ("Sam ▾"): circle + name.
        assertEquals(0, StreakFlame.activePillIndex(1, three, "c"))
        assertEquals(2, StrengthBadge.placement(childCount = 3, badgeIndex = -1, flameIndex = 2))
        assertEquals(2, StrengthBadge.placement(childCount = 2, badgeIndex = -1, flameIndex = -1))
    }

    @Test
    fun `either read can land first and the order is name, Strength Score, flame`() {
        // The pill's children under the views' own rules: the flame appends itself, the badge uses placement().
        fun placeBadge(children: MutableList<String>) {
            val at = StrengthBadge.placement(children.size, children.indexOf("badge"), children.indexOf("flame")) ?: return
            children.remove("badge")
            children.add(at, "badge")
        }
        val flameFirst = mutableListOf("initial", "name", "flame").also { placeBadge(it) }
        val badgeFirst = mutableListOf("initial", "name").also { placeBadge(it) }.also { it += "flame"; placeBadge(it) }
        val misplaced = mutableListOf("initial", "name", "flame", "badge").also { placeBadge(it) }
        for (pill in listOf(flameFirst, badgeFirst, misplaced)) {
            assertEquals(listOf("initial", "name", "badge", "flame"), pill)
        }
    }

    // --- Lookups ---------------------------------------------------------------------------------

    @Test
    fun `a lifter change clears the badge at once and a stale read never shows`() = runTest(UnconfinedTestDispatcher()) {
        val keys = MutableStateFlow<StrengthBadge.Key?>(key("alex"))
        val pending = mutableMapOf<String, CompletableDeferred<Int?>>()
        val shown = mutableListOf<StrengthBadge.Shown?>()
        val job = launch {
            StrengthBadge.keyScores(keys) { k -> CompletableDeferred<Int?>().also { pending[k.lifterId + k.setsLogged] = it }.await() }
                .collect { shown += it }
        }
        pending.getValue("alex0").complete(512)
        assertEquals(StrengthBadge.Shown("alex", 512), shown.last())

        // Alex logs a set; Taylor's turn comes before the refresh returns.
        keys.value = key("alex", sets = 1)
        assertEquals(StrengthBadge.Shown("alex", 512), shown.last())
        keys.value = key("taylor", sets = 1)
        assertNull(shown.last(), shown.toString())
        pending.getValue("alex1").complete(530)
        assertNull(shown.last(), shown.toString())
        pending.getValue("taylor1").complete(301)
        assertEquals(listOf(null, StrengthBadge.Shown("alex", 512), null, StrengthBadge.Shown("taylor", 301)), shown)
        job.cancel()
    }

    @Test
    fun `a stale read that can't be cancelled still never shows`() = runTest(UnconfinedTestDispatcher()) {
        val keys = MutableStateFlow<StrengthBadge.Key?>(key("alex"))
        val alexRead = CompletableDeferred<Int?>()
        val taylorRead = CompletableDeferred<Int?>()
        val shown = mutableListOf<StrengthBadge.Shown?>()
        val job = launch {
            StrengthBadge.keyScores(keys) { k ->
                withContext(NonCancellable) { (if (k.lifterId == "alex") alexRead else taylorRead).await() }
            }.collect { shown += it }
        }
        try {
            keys.value = key("taylor")
            alexRead.complete(900)
            assertEquals(listOf<StrengthBadge.Shown?>(null), shown)
            taylorRead.complete(250)
            assertEquals(listOf(null, StrengthBadge.Shown("taylor", 250)), shown)
        } finally {
            // Reads that ignore cancellation must end, or a failing assertion would hang the test.
            alexRead.complete(null)
            taylorRead.complete(null)
            job.cancel()
        }
    }

    @Test
    fun `a burst of sets leaves only the latest read to show`() = runTest(UnconfinedTestDispatcher()) {
        val keys = MutableStateFlow<StrengthBadge.Key?>(key("alex"))
        val pending = mutableMapOf<Long, CompletableDeferred<Int?>>()
        val shown = mutableListOf<StrengthBadge.Shown?>()
        val job = launch {
            StrengthBadge.keyScores(keys) { k -> CompletableDeferred<Int?>().also { pending[k.setsLogged] = it }.await() }
                .collect { shown += it }
        }
        pending.getValue(0).complete(500)
        for (n in 1L..4L) keys.value = key("alex", sets = n)
        // The earlier reads finish late: none of them shows; the badge keeps 500 meanwhile.
        for (n in 1L..3L) pending.getValue(n).complete(500 + n.toInt())
        assertEquals(listOf(null, StrengthBadge.Shown("alex", 500)), shown)
        pending.getValue(4).complete(520)
        assertEquals(listOf(null, StrengthBadge.Shown("alex", 500), StrengthBadge.Shown("alex", 520)), shown)
        job.cancel()
    }

    @Test
    fun `a restart keeps the badge already shown for the same lifter until the new value arrives`() = runTest(UnconfinedTestDispatcher()) {
        val read = CompletableDeferred<Int?>()
        val shown = mutableListOf<StrengthBadge.Shown?>()
        val job = launch {
            StrengthBadge.keyScores(MutableStateFlow(key("alex", sets = 5)), initiallyShownFor = "alex") { read.await() }
                .collect { shown += it }
        }
        assertEquals(emptyList<StrengthBadge.Shown?>(), shown) // no blink off while the read runs
        read.complete(512)
        assertEquals(listOf(StrengthBadge.Shown("alex", 512)), shown)
        job.cancel()

        // Another lifter became active while stopped: the old badge goes at once.
        val other = mutableListOf<StrengthBadge.Shown?>()
        val job2 = launch {
            StrengthBadge.keyScores(MutableStateFlow(key("taylor")), initiallyShownFor = "alex") { CompletableDeferred<Int?>().await() }
                .collect { other += it }
        }
        assertEquals(listOf<StrengthBadge.Shown?>(null), other)
        job2.cancel()
    }

    @Test
    fun `no active lifter, no score or a failed read shows nothing`() = runTest(UnconfinedTestDispatcher()) {
        val keys = MutableStateFlow<StrengthBadge.Key?>(key("alex"))
        val results = ArrayDeque(listOf<() -> Int?>({ 410 }, { null }, { error("db closed") }, { 415 }))
        val shown = mutableListOf<StrengthBadge.Shown?>()
        val job = launch {
            StrengthBadge.keyScores(keys) { results.removeFirst()() }.collect { shown += it }
        }
        assertEquals(StrengthBadge.Shown("alex", 410), shown.last())
        keys.value = null // nobody active
        assertNull(shown.last())
        keys.value = key("alex", sets = 1) // no score (current == null, or a null report)
        assertNull(shown.last())
        keys.value = key("alex", sets = 2) // a failed read hides it (never a false number)
        assertNull(shown.last())
        keys.value = key("alex", sets = 3)
        assertEquals(listOf(null, StrengthBadge.Shown("alex", 410), null, StrengthBadge.Shown("alex", 415)), shown)
        job.cancel()
    }

    @Test
    fun `reads the lifter's overall Strength Score, and nothing for a lifter without one`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val alex = db.createUser("Alex", weekStart = Calendar.MONDAY).id
            val sam = db.createUser("Sam", weekStart = Calendar.MONDAY).id
            suspend fun exec(sql: String) = db.withDb { it.execSQL(sql) }
            exec(
                "INSERT INTO exercises(id, name, muscle_group, accessory, updated_at_ms, catalog_key) " +
                    "VALUES ('bench', 'Bench Press', 'Chest', 'HANDLES', 0, 'bench-press')"
            )
            exec("INSERT INTO workout_sessions(id, user_id, started_at, updated_at_ms) VALUES ('w1', '$alex', '2026-11-02T09:00:00.000Z', 0)")
            exec(
                "INSERT INTO set_logs(id, session_id, exercise_id, set_number, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms, user_id) " +
                    "VALUES ('s1', 'w1', 'bench', 1, 100, 1, 100, '2026-11-02T09:00:00.000Z', 0, '$alex')"
            )
            // Bench Press: 500 × 100 lb ÷ its 120 lb baseline = 416.67 → 417 (Chest is the only part trained).
            assertEquals(417, StrengthBadge.read(db, key(alex)))
            assertNull(StrengthBadge.read(db, key(sam)))
        } finally {
            db.close()
        }
    }

    // --- Placement in MainActivity and the view code ---------------------------------------------

    private fun source(name: String) = File("src/main/java/com/swonal/kiosk/ui/$name").readText().replace("\r\n", "\n")
    private val main by lazy { source("MainActivity.kt") }
    private val badge by lazy { source("StrengthBadge.kt") }

    @Test
    fun `MainActivity adds the badge right after the flame when the pills are rebuilt, never inside the pill builder`() {
        assertTrue(
            Regex(
                """rebuildProfilePills\(ui\)\n\s*StreakFlame\.onPillsRebuilt\(binding\.profilePillsContainer, ui, currentPalette\)\n""" +
                    """\s*StrengthBadge\.onPillsRebuilt\(binding\.profilePillsContainer, ui, currentPalette\)\n\s*}"""
            ).containsMatchIn(main),
            "StrengthBadge.onPillsRebuilt must come right after StreakFlame.onPillsRebuilt inside the usersKey check"
        )
        val builder = main.substringAfter("private fun rebuildProfilePills(").substringBefore("\n    private fun showProfileMenu(")
        assertTrue("StrengthBadge" !in builder, "the badge must never be built inside the pill builder")
        assertEquals(1, Regex("""StrengthBadge\.onPillsRebuilt\(""").findAll(main).count())
    }

    @Test
    fun `MainActivity collects the badge in the STARTED block, right before the streak flame block`() {
        val started = main.substringAfter("private fun observeStateFlows()")
            .substringAfter("repeatOnLifecycle(Lifecycle.State.STARTED) {")
            .substringBefore("\n    private fun resetHotPathCaches()")
        val collector = started.indexOf("StrengthBadge.scores(pills, repo.localDb, repo.uiStateFlow, repo.setsLoggedFlow)")
        val flame = started.indexOf("// 6. Weekly streak flame")
        val autoComplete = started.indexOf("// 5. Auto-Complete countdown")
        assertTrue(collector > autoComplete && autoComplete >= 0, "the badge collector must follow 5. Auto-Complete")
        assertTrue(flame > collector, "the badge collector must sit before 6. Weekly streak flame")
        // Its own launch block, the last one before the flame's comment, and it shows what it collects.
        val ownBlock = started.substring(started.lastIndexOf("launch {", collector), flame)
        assertTrue("val pills = binding.profilePillsContainer" in ownBlock, ownBlock)
        assertTrue("StrengthBadge.show(pills, shown, currentPalette)" in ownBlock, ownBlock)
        assertEquals(-1, started.substring(collector, flame).indexOf("launch {"), "nothing else may sit between it and 6.")
        assertEquals(1, Regex("""StrengthBadge\.scores\(""").findAll(main).count())
        assertEquals(1, Regex("""StrengthBadge\.show\(""").findAll(main).count())
    }

    @Test
    fun `the badge reads on IO through the Strength Score read and rethrows cancellation`() {
        assertTrue(
            Regex("""withContext\(Dispatchers\.IO\) \{ db\.strengthReportFor\(key\.lifterId\)\?\.current\?\.overall }""").containsMatchIn(badge)
        )
        assertTrue(Regex("""catch \(e: CancellationException\) \{\s*throw e\s*}""").containsMatchIn(badge))
        // The view code places the badge with the tested placement(), finding the flame by its tag.
        assertTrue(Regex("""placement\(pill\.childCount, badgeIndex, flameIndexIn\(pill\)\)""").containsMatchIn(badge))
        assertTrue("StreakFlame.FLAME_VIEW_TAG" in badge)
        // Report-only: nothing here touches weight, motor or daemon state.
        for (word in listOf("disableWeight", "setWeight", "daemon", "resistance")) {
            assertTrue(word !in badge.substringAfter("object StrengthBadge"), word)
        }
    }

    @Test
    fun `the dumbbell drawable is a tag key only for the badge state`() {
        val mainSrc = File("src/main/java")
        val users = mainSrc.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { Regex("""[sg]etTag\(R\.drawable\.ic_dumbbell""").containsMatchIn(it.readText()) }
            .map { it.name }.toList()
        assertEquals(listOf("StrengthBadge.kt"), users)
    }
}
