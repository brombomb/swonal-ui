package com.swonal.kiosk.receiver

/**
 * Pure logic for shipping the Swonal motor daemon inside the kiosk APK (assets/daemon, built by
 * the `syncDaemonAssets` Gradle task). At boot the kiosk stages those assets, and one root shell
 * command copies them to `/data/swonal/packages/tonal-daemon` when no daemon is installed, or when
 * this path installed the one there ([HASH_MARKER]) and it is not the one this APK ships (compared by
 * [BUNDLE_HASH_FILE]'s SHA-256). A daemon installed any other way is never overwritten.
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

        /** A daemon install this path didn't write (no [HASH_MARKER]) is there: left alone. */
        FOREIGN_INSTALL,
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
    fun deployCommand(
        stageDir: String,
        bundleHash: String,
        takeOverMotor: Boolean,
        root: String = "",
        force: Boolean = false
    ): String {
        require(isSafePath(stageDir)) { "Unsafe stage dir: $stageDir" }
        require(isValidHash(bundleHash)) { "Invalid bundle hash" }
        require(root.isEmpty() || isSafePath(root)) { "Unsafe root: $root" }
        val d = root + INSTALL_DIR
        val marker = root + HASH_MARKER
        val boot = root + BOOT_SCRIPT
        val bootDir = boot.substringBeforeLast('/')
        val newDir = "$d.new"
        val bakDir = "$d.bak"
        val otherInstalls = BootPlanner.DAEMON_INSTALL_MARKERS.joinToString(" ") { "'$root$it'" }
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
            // An earlier deploy cut off between its two renames below (reboot, power loss) leaves the old tree,
            // with the lifter's config.yaml, only in $bakDir. Put it back before anything else: everything after
            // this (ownership check, config copy, `rm -rf $bakDir`) expects the live tree where it belongs. Only
            // this path creates $bakDir, so this restores the tree that was live, nothing new. Only while the
            // marker reads "pending" (a swap in progress): $bakDir also stays after a finished deploy, and a tree
            // deleted by hand later must be redeployed, not replaced by that older copy.
            "if [ ! -e $d ] && [ -d $bakDir ] && [ \"\$(cat $marker 2>/dev/null)\" = pending ]; then " +
                "mv $bakDir $d || { echo '${PREFIX}failed:restore'; exit 1; }; fi",
            // Whose install is it? Only this path writes [HASH_MARKER]. Without it, any daemon install the
            // boot probe would find (install-device.sh, the RUNBOOK, the OTA daemon sync) is left alone
            // during automatic boot deploys. When the user explicitly requests a sync (force = true),
            // upgrade it in place while preserving config.yaml.
            if (force) {
                "if [ -f $marker ] && [ \"\$(cat $marker)\" = '$bundleHash' ] && [ -f $d/src/main.py ]; then code=current; else code=stale; fi"
            } else {
                "if [ -f $marker ]; then code=stale; " +
                    "if [ \"\$(cat $marker)\" = '$bundleHash' ] && [ -f $d/src/main.py ]; then code=current; fi; " +
                    "else code=new; for f in $otherInstalls; do if [ -e \"\$f\" ]; then code=foreign; fi; done; fi"
            },
            "if [ \"\$code\" = foreign ]; then echo '${PREFIX}foreign-install'; exit 0; fi",
            bootScriptCheck,
            "if [ \"\$code\" = current ] && [ \"\$script\" = ok ]; then echo '${PREFIX}up-to-date'; exit 0; fi",
            "if [ ! -x $py ]; then echo '${PREFIX}no-python'; exit 0; fi",
            "if ! env $env $py -c 'import fastapi, uvicorn, pydantic, websockets, serial, yaml' 2>/dev/null; " +
                "then echo '${PREFIX}missing-deps'; exit 0; fi",
            // The new tree is built in $newDir and swapped in with one rename, as DaemonBundleInstaller does,
            // so the boot probe never sees a copy cut short and files the new bundle dropped are gone. The old
            // tree stays in $bakDir until the next deploy (a daemon still running from it keeps working until
            // it is restarted). The marker reads "pending" (ours, not current) until the swap is done.
            "if [ \"\$code\" != current ]; then " +
                "rm -rf $newDir $bakDir && mkdir -p $newDir/src $newDir/swolectl && echo pending > $marker " +
                "&& cp -R '$stageDir/src/.' $newDir/src/ && cp -R '$stageDir/swolectl/.' $newDir/swolectl/ " +
                "&& cp '$stageDir/pyproject.toml' '$stageDir/requirements-termux-py38.txt' " +
                "'$stageDir/supervise-daemon.sh' '$stageDir/start-daemon.sh' $newDir/ " +
                "|| { rm -rf $newDir; echo '${PREFIX}failed:copy'; exit 1; }; " +
                // A config the user already has is never overwritten. A new one binds loopback only. It is
                // written to a temporary file and moved into place only once complete: a failed write must
                // not leave a partial config, record the hash (the next boot would call it up to date) or
                // report "deployed".
                "if [ -f $d/config.yaml ]; then cp $d/config.yaml $newDir/config.yaml; else " +
                "sed 's/^  host: \"0\\.0\\.0\\.0\"/  host: \"127.0.0.1\"/' " +
                "'$stageDir/config.example.yaml' > $newDir/config.yaml.tmp && chmod 0600 $newDir/config.yaml.tmp " +
                "&& [ -s $newDir/config.yaml.tmp ] && mv $newDir/config.yaml.tmp $newDir/config.yaml; fi " +
                "|| { rm -rf $newDir; echo '${PREFIX}failed:config'; exit 1; }; " +
                "chown -R 0:0 $newDir && chmod -R go-w $newDir && chmod 0600 $newDir/config.yaml " +
                "|| { rm -rf $newDir; echo '${PREFIX}failed:permissions'; exit 1; }; " +
                "if [ -d $d ]; then mv $d $bakDir || { rm -rf $newDir; echo '${PREFIX}failed:swap'; exit 1; }; fi; " +
                "mv $newDir $d || { if [ -d $bakDir ]; then mv $bakDir $d; fi; rm -rf $newDir; " +
                "echo '${PREFIX}failed:swap'; exit 1; }; " +
                "echo '$bundleHash' > $marker || { echo '${PREFIX}failed:marker'; exit 1; }; " +
                "fi",
            "if [ \"\$script\" = install ]; then " +
                "mkdir -p $bootDir && cp '$stageDir/start-daemon.sh' $boot.new && chown 0:0 $boot.new " +
                "&& chmod 0700 $boot.new && mv $boot.new $boot " +
                "|| { rm -f $boot.new; echo '${PREFIX}failed:boot-script'; exit 1; }; " +
                "fi",
            "if [ \"\$code\" != current ]; then echo '${PREFIX}deployed'; else echo '${PREFIX}boot-script-installed'; fi",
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
            "foreign-install" -> Outcome.FOREIGN_INSTALL
            "no-python" -> Outcome.NO_PYTHON
            "missing-deps" -> Outcome.MISSING_DEPENDENCIES
            else -> Outcome.FAILED
        }
    }
}
