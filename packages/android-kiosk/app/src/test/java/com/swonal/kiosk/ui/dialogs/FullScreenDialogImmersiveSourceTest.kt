package com.swonal.kiosk.ui.dialogs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't show a dialog or read the system bars, so these guard the source of [BaseSwonalDialog].
 *
 * A dialog shown over a full-screen one (History's award panel) takes focus without immersive flags: the
 * nav bar shows, and the system clears the full-screen window's hide flags. That window keeps its layout
 * flags, so once the panel closed it sat under the nav bar and the Awards tab's last card was cut off.
 * The full-screen dialog now hides the bars again whenever its window gets focus back.
 */
class FullScreenDialogImmersiveSourceTest {

    private val source =
        File("src/main/java/com/swonal/kiosk/ui/dialogs/DialogUiHelper.kt").readText().replace("\r\n", "\n")

    /** The body of the first `fun <name>(` found after [from], up to its matching closing brace. */
    private fun body(name: String, from: Int = 0): String {
        val start = source.indexOf("fun $name(", from).also { assertTrue(it >= 0, "missing: fun $name(") }
        val open = source.indexOf('{', start)
        var depth = 0
        for (i in open until source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return source.substring(open, i + 1)
            }
        }
        error("unbalanced braces after fun $name(")
    }

    private val onCreateDialog = body("onCreateDialog")
    private val onStart = body("onStart")
    private val applyFlags = body("applyImmersiveFlags")

    @Test
    fun `the dialog hides the bars again when a full-screen window gets focus back`() {
        val focus = Regex(
            """override fun onWindowFocusChanged\(hasFocus: Boolean\) \{\s*""" +
                """super\.onWindowFocusChanged\(hasFocus\)\s*""" +
                """if \(hasFocus && isFullScreen\) window\?\.let \{ applyImmersiveFlags\(it\) \}\s*\}"""
        )
        assertTrue(focus.containsMatchIn(onCreateDialog),
            "the dialog built in onCreateDialog must re-apply the immersive flags on focus, full-screen only")
    }

    @Test
    fun `the flags hide both bars, sticky, and keep the full-screen layout`() {
        listOf(
            "SYSTEM_UI_FLAG_IMMERSIVE_STICKY",
            "SYSTEM_UI_FLAG_FULLSCREEN",
            "SYSTEM_UI_FLAG_HIDE_NAVIGATION",
            "SYSTEM_UI_FLAG_LAYOUT_STABLE",
            "SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION",
            "SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN",
        ).forEach { assertTrue(applyFlags.contains("View.$it"), "missing flag: $it") }
        assertTrue(applyFlags.contains("window.decorView.systemUiVisibility = ("))
    }

    @Test
    fun `onStart and the focus callback share one set of flags`() {
        assertEquals(1, Regex("""systemUiVisibility = """).findAll(source).count(),
            "the flags are set in applyImmersiveFlags only")
        assertEquals(2, Regex("""(?<!fun )applyImmersiveFlags\(""").findAll(source).count(),
            "applyImmersiveFlags is called from onStart and from the focus callback")
    }

    @Test
    fun `only full-screen dialogs get the flags in onStart, so dialogs over MainActivity are unchanged`() {
        val fullScreen = Regex("""if \(isFullScreen\) \{([\s\S]*?)\} else \{([\s\S]*)\}""").find(onStart)
        assertTrue(fullScreen != null, "onStart must branch on isFullScreen")
        assertTrue(fullScreen!!.groupValues[1].contains("applyImmersiveFlags(window)"))
        assertFalse(fullScreen.groupValues[2].contains("applyImmersiveFlags"),
            "a dialog that isn't full screen must not set immersive flags in onStart")
    }

    @Test
    fun `the fix keeps keyboard focus, idle tracking and the MainActivity re-apply on close`() {
        assertFalse(source.contains("FLAG_NOT_FOCUSABLE"), "a not-focusable window would block the keyboard")
        assertEquals(2, Regex("""IdleActivityTracker\.noteActivity\(\)""").findAll(onCreateDialog).count(),
            "touches and keys in a dialog still feed the screen-sleep idle clock")
        assertTrue(body("onDismiss").contains("reapplyImmersiveFullscreen()"))
    }

    @Test
    fun `every dialog holds the display on, as a full-screen one hides the main screen that does`() {
        assertTrue(onCreateDialog.contains("dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)"),
            "without it Android times the display out under a full-screen page, which cuts the motor link")
    }
}
