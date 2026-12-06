package com.swonal.kiosk.util

import java.io.File

/**
 * [BacklightIo] through `su` ([BoundedShell], bounded by [BacklightOffPolicy.ROOT_TIMEOUT_MS]) and
 * plain file reads. Each method is one `su -c` call. Commands refuse to run unless they are uid 0.
 *
 * No android.* imports; the command builders and parsers are unit tested.
 */
class RootBacklightIo(
    private val su: (String) -> BoundedShell.Result = { BoundedShell.su(it, BacklightOffPolicy.ROOT_TIMEOUT_MS) },
    private val readFile: (String) -> String = { File(it).readText() }
) : BacklightIo {

    override fun listNodes(): List<BacklightNode>? = parseListing(su(listCommand()))

    override fun writeZero(path: String): BacklightWrite? {
        val cmd = writeZeroCommand(path) ?: return null
        return parseWrite(su(cmd))
    }

    override fun restoreIfZero(path: String, value: Int): Int? {
        val cmd = restoreCommand(path, value) ?: return null
        return parseRestore(su(cmd))
    }

    override fun readDirect(path: String): Int? =
        runCatching { readFile(path).trim().toIntOrNull() }.getOrNull()

    companion object {
        private const val TAG = "SWBL"
        private const val END = "${TAG}_END"
        private const val ROOT_GUARD = "if [ \"\$(id -u)\" != \"0\" ]; then echo SWBL_NOT_ROOT; exit 2; fi; "

        /** Lists each existing candidate as `SWBL|path|value|max`, then `SWBL_END`. */
        fun listCommand(): String =
            ROOT_GUARD +
                "for f in ${BacklightOffPolicy.CANDIDATES.joinToString(" ")}; do " +
                "[ -f \"\$f\" ] || continue; " +
                "echo \"$TAG|\$f|\$(cat \"\$f\" 2>/dev/null)|\$(cat \"\${f%/brightness}/max_brightness\" 2>/dev/null)\"; " +
                "done; echo $END"

        /** `SWBL|before|after`. Null for a path that isn't a safe sysfs brightness file. */
        fun writeZeroCommand(path: String): String? {
            if (!isSafePath(path)) return null
            return ROOT_GUARD +
                "f='$path'; b=\$(cat \"\$f\" 2>/dev/null); echo 0 > \"\$f\"; " +
                "echo \"$TAG|\$b|\$(cat \"\$f\" 2>/dev/null)\""
        }

        /** Writes [value] only if the node reads 0; prints `SWBL|now`. */
        fun restoreCommand(path: String, value: Int): String? {
            if (!isSafePath(path) || value <= 0) return null
            return ROOT_GUARD +
                "f='$path'; if [ \"\$(cat \"\$f\" 2>/dev/null)\" = 0 ]; then echo $value > \"\$f\"; fi; " +
                "echo \"$TAG|\$(cat \"\$f\" 2>/dev/null)\""
        }

        /** Only `/sys/class/...` brightness files with plain characters, so quoting can't break. */
        fun isSafePath(path: String): Boolean =
            path.startsWith("/sys/class/") && path.endsWith("/brightness") &&
                !path.contains("..") &&
                path.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "/_-.:" }

        fun parseListing(result: BoundedShell.Result): List<BacklightNode>? {
            if (!result.isSuccess) return null
            val lines = result.stdout.lines().map { it.trim() }
            if (END !in lines) return null
            return lines.filter { it.startsWith("$TAG|") }.mapNotNull { line ->
                val parts = line.split('|')
                if (parts.size != 4 || parts[1].isEmpty()) null
                else BacklightNode(parts[1], parts[2].trim().toIntOrNull(), parts[3].trim().toIntOrNull())
            }
        }

        fun parseWrite(result: BoundedShell.Result): BacklightWrite? {
            if (!result.isSuccess) return null
            val parts = result.stdout.lines().map { it.trim() }.lastOrNull { it.startsWith("$TAG|") }
                ?.split('|') ?: return null
            if (parts.size != 3) return null
            return BacklightWrite(parts[1].trim().toIntOrNull(), parts[2].trim().toIntOrNull())
        }

        fun parseRestore(result: BoundedShell.Result): Int? {
            if (!result.isSuccess) return null
            val parts = result.stdout.lines().map { it.trim() }.lastOrNull { it.startsWith("$TAG|") }
                ?.split('|') ?: return null
            return if (parts.size == 2) parts[1].trim().toIntOrNull() else null
        }
    }
}
