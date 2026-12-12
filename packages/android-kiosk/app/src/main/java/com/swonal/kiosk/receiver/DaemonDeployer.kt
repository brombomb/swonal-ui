package com.swonal.kiosk.receiver

/**
 * Pure logic for shipping the Swonal motor daemon inside the kiosk APK (assets/daemon, built by
 * the `syncDaemonAssets` Gradle task). At boot the kiosk stages those assets, and one root shell
 * command copies them to `/data/swonal/packages/tonal-daemon` when the copy on the Tonal is missing
 * or not the one this APK ships (compared by [BUNDLE_HASH_FILE]'s SHA-256).
 *
 * The command never installs Python packages: it refuses to deploy unless Termux's Python can import
 * the daemon's dependencies, because a daemon that cannot start would otherwise be installed, found by
 * the boot probe, and given the motor. It only touches who owns the motor when "Take over motor on
 * boot" is on (see [deployCommand]).
 *
 * No android.* imports, so it is unit-tested on the JVM.
 */
object DaemonDeployer {
    const val ASSET_DIR = "daemon"
    const val BUNDLE_HASH_FILE = "BUNDLE_SHA256"
    const val INSTALL_DIR = "/data/swonal/packages/tonal-daemon"
    const val HASH_MARKER = "/data/swonal/.daemon-bundle.sha256"
    const val BOOT_SCRIPT = "/data/adb/service.d/98-swonal-daemon.sh"
    private const val TERMUX_PREFIX = "/data/data/com.termux/files/usr"
    private const val PREFIX = "swonal-daemon-deploy:"

    enum class Outcome {
        UP_TO_DATE,
        DEPLOYED,

        /** The code was already current; take-over is on and the boot script was missing or different. */
        BOOT_SCRIPT_INSTALLED,
        NO_PYTHON,
        MISSING_DEPENDENCIES,
        FAILED
    }

    private val HASH_PATTERN = Regex("^[0-9a-f]{64}$")

    fun isValidHash(hash: String): Boolean = HASH_PATTERN.matches(hash)

    /** Stage paths and hashes are interpolated into a root shell command, so reject anything odd. */
    private fun isSafePath(path: String): Boolean = path.matches(Regex("^/[A-Za-z0-9_./-]+$")) && !path.contains("..")

    /**
     * Root command that deploys the staged bundle.
     *
     * [takeOverMotor] ("Take over motor on boot") decides the Magisk boot script [BOOT_SCRIPT], a copy
     * of start-daemon.sh. Magisk runs it at every boot: it disables the stock motor service and apps,
     * makes the motor port root-only and starts the daemon. So:
     * - Off: the daemon code may be deployed, but `/data/adb/service.d` is never written and nothing is
     *   started, so a lifter who chose stock Tonal keeps it.
     * - On: the boot script is installed whenever it is missing or differs from the bundled one, also when
     *   the code is already current (take-over turned on after an earlier deploy), and the daemon is
     *   (re)started from it, since Magisk ran service.d before this boot hook.
     *
     * The boot script is written after the code (it is one of [BootPlanner.DAEMON_INSTALL_MARKERS], so it
     * must not appear before the daemon it starts), through a temporary file so Magisk never runs half a script.
     *
     * [root] prefixes every device path. Only tests set it, to run the command in a temporary directory.
     */
    fun deployCommand(stageDir: String, bundleHash: String, takeOverMotor: Boolean, root: String = ""): String {
        require(isSafePath(stageDir)) { "Unsafe stage dir: $stageDir" }
        require(isValidHash(bundleHash)) { "Invalid bundle hash" }
        require(root.isEmpty() || isSafePath(root)) { "Unsafe root: $root" }
        val d = root + INSTALL_DIR
        val marker = root + HASH_MARKER
        val boot = root + BOOT_SCRIPT
        val bootDir = boot.substringBeforeLast('/')
        val termux = root + TERMUX_PREFIX
        val py = "$termux/bin/python3"
        val env = "HOME=$root/data/data/com.termux/files/home PREFIX=$termux " +
            "LD_LIBRARY_PATH=$termux/lib PYTHONHOME=$termux"
        val restart = if (takeOverMotor) "nohup sh $boot >/dev/null 2>&1 & " else ""
        val bootScriptCheck = if (takeOverMotor) {
            "script=ok; [ \"\$(cat $boot 2>/dev/null)\" = \"\$(cat '$stageDir/start-daemon.sh')\" ] || script=install"
        } else {
            // Take-over off: never written, whatever is there.
            "script=ok"
        }
        return listOf(
            "if [ \"\$(id -u)\" != \"0\" ]; then echo '${PREFIX}not-root'; exit 2; fi",
            "if [ ! -f '$stageDir/src/main.py' ]; then echo '${PREFIX}failed:no-stage'; exit 1; fi",
            "code=stale; if [ \"\$(cat $marker 2>/dev/null)\" = '$bundleHash' ] && [ -f $d/src/main.py ]; then code=current; fi",
            bootScriptCheck,
            "if [ \"\$code\" = current ] && [ \"\$script\" = ok ]; then echo '${PREFIX}up-to-date'; exit 0; fi",
            "if [ ! -x $py ]; then echo '${PREFIX}no-python'; exit 0; fi",
            "if ! env $env $py -c 'import fastapi, uvicorn, pydantic, websockets, serial, yaml' 2>/dev/null; " +
                "then echo '${PREFIX}missing-deps'; exit 0; fi",
            "if [ \"\$code\" = stale ]; then " +
                "mkdir -p $d/src $d/swolectl " +
                "&& cp -R '$stageDir/src/.' $d/src/ && cp -R '$stageDir/swolectl/.' $d/swolectl/ " +
                "&& cp '$stageDir/pyproject.toml' '$stageDir/requirements-termux-py38.txt' " +
                "'$stageDir/supervise-daemon.sh' '$stageDir/start-daemon.sh' $d/ " +
                "|| { echo '${PREFIX}failed:copy'; exit 1; }; " +
                // A config the user already has is never overwritten. A new one binds loopback only. It is
                // written to a temporary file and moved into place only once complete: a failed write must
                // not leave a partial config, record the hash (the next boot would call it up to date) or
                // report "deployed".
                "if [ ! -f $d/config.yaml ]; then " +
                "sed 's/^  host: \"0\\.0\\.0\\.0\"/  host: \"127.0.0.1\"/' " +
                "'$stageDir/config.example.yaml' > $d/config.yaml.tmp && chmod 0600 $d/config.yaml.tmp " +
                "&& [ -s $d/config.yaml.tmp ] && mv $d/config.yaml.tmp $d/config.yaml " +
                "|| { rm -f $d/config.yaml.tmp; echo '${PREFIX}failed:config'; exit 1; }; fi; " +
                "chown -R 0:0 $d; chmod -R go-w $d; chmod 0600 $d/config.yaml; " +
                "echo '$bundleHash' > $marker; " +
                "fi",
            "if [ \"\$script\" = install ]; then " +
                "mkdir -p $bootDir && cp '$stageDir/start-daemon.sh' $boot.new && chown 0:0 $boot.new " +
                "&& chmod 0700 $boot.new && mv $boot.new $boot " +
                "|| { rm -f $boot.new; echo '${PREFIX}failed:boot-script'; exit 1; }; " +
                "fi",
            "if [ \"\$code\" = stale ]; then echo '${PREFIX}deployed'; else echo '${PREFIX}boot-script-installed'; fi",
            "${restart}true"
        ).joinToString("; ")
    }

    fun parseOutcome(exitCode: Int, stdout: String, timedOut: Boolean = false): Outcome {
        if (timedOut) return Outcome.FAILED
        val line = stdout.lineSequence().map { it.trim() }.lastOrNull { it.startsWith(PREFIX) }
            ?: return Outcome.FAILED
        return when (line.removePrefix(PREFIX)) {
            "up-to-date" -> if (exitCode == 0) Outcome.UP_TO_DATE else Outcome.FAILED
            "deployed" -> if (exitCode == 0) Outcome.DEPLOYED else Outcome.FAILED
            "boot-script-installed" -> if (exitCode == 0) Outcome.BOOT_SCRIPT_INSTALLED else Outcome.FAILED
            "no-python" -> Outcome.NO_PYTHON
            "missing-deps" -> Outcome.MISSING_DEPENDENCIES
            else -> Outcome.FAILED
        }
    }
}
