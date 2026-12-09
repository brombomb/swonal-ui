package com.swonal.kiosk.ui.history

import com.swonal.kiosk.history.MuscleReadiness
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The body map's paths against #231's web map and catalog. PathParser needs Android, so the path
 * strings are checked with a small SVG path-grammar reader here instead.
 */
class BodyMapPathsTest {

    // Unit tests run in packages/android-kiosk/app.
    private val webMap = File("../../server-app/src/client/src/components/MuscleRecoveryMap.tsx").readText().replace("\r\n", "\n")
    private val catalogMuscles: Set<String> =
        MuscleReadiness.parseProfiles(File("../../catalog/exercises.json").readText()).values
            .flatMap { it.primary + it.secondary }.toSet()

    private val kotlinPaths: List<String> =
        BodyMapPaths.OUTLINE + BodyMapPaths.FIGURES.flatMap { f -> f.neutral + f.regions.flatMap { it.paths } }

    @Test
    fun `the map draws exactly the muscles the catalog's profiles name`() {
        assertEquals(20, catalogMuscles.size)
        assertEquals(catalogMuscles, BodyMapPaths.MUSCLES)
        for (muscle in catalogMuscles) {
            val paths = BodyMapPaths.FIGURES.flatMap { f -> f.regions.filter { it.muscle == muscle }.flatMap { it.paths } }
            assertTrue(paths.isNotEmpty(), "$muscle has no front or back path")
        }
    }

    @Test
    fun `each figure's muscles and paths are the web map's, verbatim and in order`() {
        val front = webMap.substring(webMap.indexOf("  Front: {"), webMap.indexOf("  Back: {"))
        val back = webMap.substring(webMap.indexOf("  Back: {"), webMap.indexOf("const neutralAnatomy"))
        assertEquals(webRegions(front), BodyMapPaths.FRONT.regions.map { it.muscle to it.paths })
        assertEquals(webRegions(back), BodyMapPaths.BACK.regions.map { it.muscle to it.paths })

        val neutral = webMap.substring(webMap.indexOf("const neutralAnatomy"), webMap.indexOf("const regionNames"))
        val neutralFront = Regex("""Front: \[(.*?)]""", RegexOption.DOT_MATCHES_ALL).find(neutral)!!.groupValues[1]
        assertEquals(quotedPaths(neutralFront), BodyMapPaths.FRONT.neutral)
        assertTrue(neutral.contains("Back: []"))
        assertTrue(BodyMapPaths.BACK.neutral.isEmpty())

        val outline = Regex("""<path d="(M[^"]*)" />""").findAll(webMap).map { it.groupValues[1] }.toList()
        assertEquals(outline, BodyMapPaths.OUTLINE)
    }

    @Test
    fun `the viewBox and mirror match the web map`() {
        assertTrue(webMap.contains("""viewBox="38 12 164 309""""))
        assertEquals(listOf(38f, 12f, 164f, 309f),
            listOf(BodyMapPaths.VIEW_LEFT, BodyMapPaths.VIEW_TOP, BodyMapPaths.VIEW_WIDTH, BodyMapPaths.VIEW_HEIGHT))
        assertTrue(webMap.contains("translate(240 0) scale(-1 1)"))
        assertEquals(240f, BodyMapPaths.MIRROR_X)
    }

    @Test
    fun `every path is valid SVG path data inside the viewBox`() {
        assertEquals(40, kotlinPaths.size) // 36 muscle paths, 2 neutral, 2 outline.
        val xs = BodyMapPaths.VIEW_LEFT..(BodyMapPaths.VIEW_LEFT + BodyMapPaths.VIEW_WIDTH)
        val ys = BodyMapPaths.VIEW_TOP..(BodyMapPaths.VIEW_TOP + BodyMapPaths.VIEW_HEIGHT)
        for (d in kotlinPaths) {
            val points = SvgPathReader.points(d)
            assertTrue(points.isNotEmpty(), d)
            for ((x, y) in points) {
                assertTrue(x in xs && y in ys, "($x, $y) outside the viewBox in $d")
                // Mirrored too: x -> 240 - x stays inside.
                assertTrue(BodyMapPaths.MIRROR_X - x in xs, "mirrored $x outside the viewBox in $d")
            }
        }
    }

    @Test
    fun `the path reader rejects malformed data`() {
        for (bad in listOf("", "L1 2Z", "M1 2 C3 4 5Z", "M1 2 X3 4", "M1 2 Q3 4 5 6 7Z", "M1 two")) {
            assertTrue(runCatching { SvgPathReader.points(bad) }.isFailure, bad)
        }
        assertEquals(listOf(1f to 2f, 3f to 4f, 5f to 6f), SvgPathReader.points("M1 2 L3 4 5 6Z"))
    }

    private fun webRegions(block: String): List<Pair<String, List<String>>> =
        Regex("""(?:'([^']+)'|([A-Za-z]+)):\s*\[(.*?)]""", RegexOption.DOT_MATCHES_ALL).findAll(block)
            .filter { it.groupValues[1] != "" || it.groupValues[2] !in setOf("Front", "Back") }
            .map { m -> (m.groupValues[1].ifEmpty { m.groupValues[2] }) to quotedPaths(m.groupValues[3]) }
            .toList()

    private fun quotedPaths(text: String): List<String> = Regex("""'(M[^']*)'""").findAll(text).map { it.groupValues[1] }.toList()

    /**
     * The absolute SVG path commands the map uses (M, L, C, Q, Z), with implicit repeats. Returns
     * every coordinate pair, or throws on anything else, so a malformed string fails here as
     * PathParser would fail on the kiosk.
     */
    private object SvgPathReader {
        private val ARGS = mapOf('M' to 2, 'L' to 2, 'C' to 6, 'Q' to 4, 'Z' to 0)
        private val TOKEN = Regex("""[A-Za-z]|-?\d+(?:\.\d+)?|-?\.\d+""")

        fun points(d: String): List<Pair<Float, Float>> {
            val leftover = d.replace(TOKEN, "").replace(",", "").trim()
            require(leftover.isEmpty()) { "unexpected characters: $leftover" }
            val tokens = TOKEN.findAll(d).map { it.value }.toList()
            require(tokens.firstOrNull() == "M") { "must start with M" }
            val out = mutableListOf<Pair<Float, Float>>()
            var i = 0
            while (i < tokens.size) {
                val command = tokens[i++].single()
                val n = requireNotNull(ARGS[command]) { "unsupported command $command" }
                val args = mutableListOf<Float>()
                while (i < tokens.size && !tokens[i][0].isLetter()) args += tokens[i++].toFloat()
                if (n == 0) {
                    require(args.isEmpty()) { "Z takes no arguments" }
                    continue
                }
                require(args.isNotEmpty() && args.size % n == 0) { "$command needs a multiple of $n numbers, got ${args.size}" }
                for (k in args.indices step 2) out += args[k] to args[k + 1]
            }
            return out
        }
    }
}
