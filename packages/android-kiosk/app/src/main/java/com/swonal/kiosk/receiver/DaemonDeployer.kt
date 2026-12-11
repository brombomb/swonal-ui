package com.swonal.kiosk.receiver

/**
 * Pure logic for shipping the Swonal motor daemon inside the kiosk APK (assets/daemon, built by
 * the `syncDaemonAssets` Gradle task). At boot the kiosk stages those assets, and one root shell
 * command copies them to `/data/swonal/packages/tonal-daemon` when the copy on the Tonal is missing
 * or not the one this APK ships (compared by [BUNDLE_HASH_FILE]'s SHA-256).
 *
 * The command never touches who owns the motor and never installs Python packages: it refuses to
 * deploy unless Termux's Python can import the daemon's dependencies, because a daemon that cannot
 * start would otherwise be installed, found by the boot probe, and given the motor.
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

    enum class Outcome { UP_TO_DATE, DEPLOYED, NO_PYTHON, MISSING_DEPENDENCIES, FAILED }

    private val HASH_PATTERN = Regex("^[0-9a-f]{64}$")

    fun isValidHash(hash: String): Boolean = HASH_PATTERN.matches(hash)

    /** Stage paths and hashes are interpolated into a root shell command, so reject anything odd. */
    private fun isSafePath(path: String): Boolean = path.matches(Regex("^/[A-Za-z0-9_./-]+$")) && !path.contains("..")

    /**
     * Root command that deploys the staged bundle. [restartDaemon] runs the boot script again after a
     * deploy (only when the kiosk owns the motor, since that script disables the stock motor service).
     */
    fun deployCommand(stageDir: String, bundleHash: String, restartDaemon: Boolean): String {
        require(isSafePath(stageDir)) { "Unsafe stage dir: $stageDir" }
        require(isValidHash(bundleHash)) { "Invalid bundle hash" }
        val d = INSTALL_DIR
        val py = "$TERMUX_PREFIX/bin/python3"
        val env = "HOME=/data/data/com.termux/files/home PREFIX=$TERMUX_PREFIX " +
            "LD_LIBRARY_PATH=$TERMUX_PREFIX/lib PYTHONHOME=$TERMUX_PREFIX"
        val restart = if (restartDaemon) "nohup sh $BOOT_SCRIPT >/dev/null 2>&1 & " else ""
        return listOf(
            "if [ \"\$(id -u)\" != \"0\" ]; then echo '${PREFIX}not-root'; exit 2; fi",
            "if [ ! -f '$stageDir/src/main.py' ]; then echo '${PREFIX}failed:no-stage'; exit 1; fi",
            "if [ \"\$(cat $HASH_MARKER 2>/dev/null)\" = '$bundleHash' ] && [ -f $d/src/main.py ]; " +
                "then echo '${PREFIX}up-to-date'; exit 0; fi",
            "if [ ! -x $py ]; then echo '${PREFIX}no-python'; exit 0; fi",
            "if ! env $env $py -c 'import fastapi, uvicorn, pydantic, websockets, serial, yaml' 2>/dev/null; " +
                "then echo '${PREFIX}missing-deps'; exit 0; fi",
            "mkdir -p $d/src $d/swolectl /data/adb/service.d",
            "cp -R '$stageDir/src/.' $d/src/ && cp -R '$stageDir/swolectl/.' $d/swolectl/ " +
                "&& cp '$stageDir/pyproject.toml' '$stageDir/requirements-termux-py38.txt' " +
                "'$stageDir/supervise-daemon.sh' '$stageDir/start-daemon.sh' $d/ " +
                "&& cp '$stageDir/start-daemon.sh' $BOOT_SCRIPT || { echo '${PREFIX}failed:copy'; exit 1; }",
            // A config the user already has is never overwritten. A new one binds loopback only.
            "[ -f $d/config.yaml ] || sed 's/^  host: \"0\\.0\\.0\\.0\"/  host: \"127.0.0.1\"/' " +
                "'$stageDir/config.example.yaml' > $d/config.yaml",
            "chown -R 0:0 $d $BOOT_SCRIPT; chmod 0700 $BOOT_SCRIPT; chmod -R go-w $d; chmod 0600 $d/config.yaml",
            "echo '$bundleHash' > $HASH_MARKER",
            "echo '${PREFIX}deployed'",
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
            "no-python" -> Outcome.NO_PYTHON
            "missing-deps" -> Outcome.MISSING_DEPENDENCIES
            else -> Outcome.FAILED
        }
    }
}
