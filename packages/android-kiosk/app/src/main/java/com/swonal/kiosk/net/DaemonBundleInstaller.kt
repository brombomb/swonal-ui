package com.swonal.kiosk.net

import android.os.SystemClock
import android.util.Log
import com.swonal.kiosk.util.RootShell
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.zip.GZIPInputStream

/**
 * Safely extracts a release `swonal-tonal-daemon.tar.gz` bundle and deploys its code files into
 * `/data/swonal/packages/tonal-daemon/` without touching the user's `config.yaml`.
 *
 * Pure Java/Kotlin (Android 6.0 / API 23 compatible) so we do not depend on toybox `tar -z`.
 */
object DaemonBundleInstaller {
    private const val TAG = "DaemonBundleInstaller"
    private const val TAR_BLOCK_SIZE = 512
    private const val MAX_EXTRACTED_BYTES = 16L * 1024L * 1024L
    internal const val DAEMON_DIR = "/data/swonal/packages/tonal-daemon"
    internal const val DAEMON_STAGING_DIR = "/data/swonal/packages/tonal-daemon.new"
    internal const val DAEMON_BACKUP_DIR = "/data/swonal/packages/tonal-daemon.bak"
    internal const val BOOT_SCRIPT = "/data/adb/service.d/98-swonal-daemon.sh"

    /**
     * Previous boot script, kept after an update for [rollbackBackup] and manual rollback. Outside
     * `service.d` on purpose: Magisk runs every executable file there at boot, so a copy kept there
     * would start a second, older daemon launcher next to [BOOT_SCRIPT].
     */
    internal const val BOOT_SCRIPT_BACKUP = "/data/adb/98-swonal-daemon.sh.bak"

    /**
     * Written by a swap that installed [BOOT_SCRIPT] on a device that had none, so [rollbackBackup]
     * removes it rather than leaving the new boot script under the previous daemon.
     */
    internal const val BOOT_SCRIPT_CREATED = "/data/adb/98-swonal-daemon.sh.created"

    /** The bundle's boot script while it is being prepared; renamed onto [BOOT_SCRIPT] in one step. */
    internal const val BOOT_SCRIPT_STAGED = "/data/adb/98-swonal-daemon.sh.new"

    /** Where releases before the start check kept [BOOT_SCRIPT_BACKUP]; removed so Magisk can't run a leftover. */
    internal const val LEGACY_BOOT_SCRIPT_BACKUP = "/data/adb/service.d/98-swonal-daemon.sh.bak"

    /** Magisk's BusyBox; Magisk runs [BOOT_SCRIPT] with its `sh`. */
    private const val MAGISK_BUSYBOX = "/data/adb/magisk/busybox"

    /** Termux install that `start-daemon.sh` runs the daemon's Python from. */
    private const val TERMUX_PREFIX = "/data/data/com.termux/files/usr"
    private const val TERMUX_HOME = "/data/data/com.termux/files/home"

    /**
     * The bundle's own start check (`packages/tonal-daemon/check-daemon.sh`). It ships with the code it
     * checks, so a release that changes the entry module, the Python dependencies or the daemon's
     * environment updates its own check instead of being judged by this (older) kiosk's idea of them.
     */
    internal const val BUNDLE_CHECK_SCRIPT = "check-daemon.sh"

    /**
     * The one deadline for the whole start check (the bundle's [BUNDLE_CHECK_SCRIPT], or the built-in
     * check, and everything it starts in its process group). Importing FastAPI/Pydantic on the Tonal's Python 3.8 takes a
     * few seconds; this leaves plenty of room.
     */
    internal const val START_CHECK_TIMEOUT_SEC = 60L

    /**
     * The longest the check's session gets after SIGTERM at the deadline before it is SIGKILLed. In
     * practice it is SIGKILLed as soon as its leader (a shell with no TERM trap) has exited.
     */
    private const val START_CHECK_KILL_AFTER_SEC = 5L

    /** How long a stop waits, per session, for SIGKILLed processes to be gone before it gives up. */
    private const val START_CHECK_STOP_CONFIRM_SEC = 10

    /**
     * Extra time the kiosk waits for the start check to return after its deadline: up to
     * [START_CHECK_KILL_AFTER_SEC] until SIGKILL, the check confirming its session is gone, and `su`.
     */
    internal const val START_CHECK_TIMEOUT_MARGIN_MS = 25_000L

    /**
     * How long the kiosk waits for [buildStopCheckCommand]: enough for one session that is slow to go
     * plus `su`. A stop that takes longer (several stuck sessions) counts as not confirmed.
     */
    internal const val START_CHECK_STOP_TIMEOUT_MS = 30_000L

    /**
     * How long the kiosk waits for [ROLLBACK_COMMAND] to restore the previous daemon tree. A rollback
     * that times out is treated as an unconfirmed restore (not proof the shell stopped), leaving the
     * backups and pending-install record intact for manual recovery.
     */
    internal const val ROLLBACK_TIMEOUT_MS = 30_000L

    /**
     * Root-only directory with the start checks' state:
     * - `attempt.<token>`: written by [buildPrepareCheckCommand] for each deploy (holds the boot id).
     *   A check may start only if its attempt is recorded, not stopped, and no newer attempt is.
     * - `stopped.<token>`: written by [buildStopCheckCommand] once that deploy's check is over.
     * - `session.<id>`: one per running check (its leader's start time, the boot id and the token).
     */
    internal const val START_CHECK_STATE_DIR = "/data/swonal/packages/.tonal-daemon-check"

    /**
     * A deploy's token: `<s>x<ms>x<random>`, the time since boot ([newCheckToken]), so a later deploy's
     * token is newer. Commands compare tokens only with others from the same boot.
     */
    private val CHECK_TOKEN_PATTERN = Regex("[0-9]{1,9}x[0-9]{1,3}x[0-9a-z]{1,32}")

    /** Exit status of the start check when its deadline passed and its session was stopped. */
    private const val TIMEOUT_EXIT_STATUS = 124

    /**
     * Exit status of a check killed by SIGKILL other than by its own deadline (which reports
     * [TIMEOUT_EXIT_STATUS]), e.g. by the low-memory killer.
     */
    private const val KILLED_EXIT_STATUS = 137

    /** No `setsid` to run the check in a session of its own, so it was not run. */
    internal const val NO_SESSION_EXIT_STATUS = 120

    /** Some process of the check's session was still there after SIGKILL. */
    internal const val NOT_STOPPED_EXIT_STATUS = 121

    /** A stop or a newer deploy came first, so the check did not start (see [buildStopCheckCommand]). */
    internal const val STOPPED_EXIT_STATUS = 122

    /** The check could not record its session (or had no boot id to record), so it was not run. */
    internal const val NO_RECORD_EXIT_STATUS = 123

    /**
     * Exit status of the swap ([buildSwapCommand]) when it failed and could not put the previous tree
     * back: [DAEMON_DIR] may be missing. Every tree is kept for manual recovery.
     */
    internal const val RESTORE_FAILED_EXIT_STATUS = 119

    /**
     * Exit status of the swap ([buildSwapCommand]) when it failed with the previous tree in place
     * (a failing `rm`, `mkdir` or `mv`, or its undo's `exit 1`). Any status other than 0, this or
     * [RESTORE_FAILED_EXIT_STATUS] (su killed or not started, or its result not read) leaves the
     * trees unknown, and is handled like [RESTORE_FAILED_EXIT_STATUS]: every tree kept, the motor
     * locked until reboot.
     */
    internal const val SWAP_FAILED_CLEANLY_EXIT_STATUS = 1

    /** Exit status of a check ended by SIGTERM: the deadline's, also if its marker couldn't be written. */
    private const val TERMINATED_EXIT_STATUS = 143

    /** Exit status of a Python script that ended with an uncaught exception (SyntaxError, ImportError, …). */
    private const val PYTHON_ERROR_EXIT_STATUS = 1

    /** What the update screen says when a release's daemon bundle has no digest to check it against. */
    internal const val MISSING_DIGEST_MESSAGE =
        "Could not verify the tonal-daemon bundle: the release's checksum manifest, or the daemonSha256 digest in it, " +
            "is missing. Nothing was installed. You can retry if its download failed; a release that doesn't ship " +
            "that digest is always refused"

    /**
     * Why a release's daemon bundle is refused before it is downloaded: without an expected SHA-256
     * ([expectedSha256], from the release's checksum manifest) it can't be verified, so it is refused
     * (fail closed). Null if there is one. Every release since 2.29.0 ships the manifest with it.
     */
    internal fun missingDigestRefusal(expectedSha256: String?): String? =
        if (expectedSha256.isNullOrBlank()) MISSING_DIGEST_MESSAGE else null

    /** What the update screen says when the previous daemon tree needs restoring by hand ([AppUpdateManager.deployFailureMessage] adds what to do). */
    internal const val NEEDS_RESTORE_MESSAGE =
        "the previous tonal-daemon couldn't be put back, so the update stopped before installing the app; " +
            "its files are kept under /data/swonal/packages and /data/adb"

    /** What the update screen says when the swap ended without a result that shows where the daemon trees are ([AppUpdateManager.deployFailureMessage] adds what to do). */
    internal const val SWAP_UNKNOWN_MESSAGE =
        "the daemon swap ended without a clear result, so the kiosk can't tell whether the previous tonal-daemon " +
            "is in place; the update stopped before installing the app, and the files are kept under " +
            "/data/swonal/packages and /data/adb"

    /** Longest failure detail passed on to the update screen. */
    private const val MAX_FAILURE_DETAIL_CHARS = 200

    /**
     * What the daemon needs to start: `src.main` (the FastAPI app and everything it imports),
     * `uvicorn` (imported only by the entry point) and the motor link classes `motor_bridge` imports
     * from `swolectl` only when the port opens (named, so an empty `swolectl` directory, which Python
     * imports as a namespace package, doesn't pass). Importing them only sets up logging and builds
     * the FastAPI app: no motor port, no network, no file writes.
     */
    private const val START_CHECK_IMPORTS = "import src.main, uvicorn; from swolectl import Controller, SafetyPolicy"

    /**
     * The check for bundles without a [BUNDLE_CHECK_SCRIPT] (published before it existed), run from
     * the staging directory: the bundle's `start-daemon.sh` (the next boot script) and
     * `supervise-daemon.sh` must pass `sh -n` with the system shell and, when it is there, with
     * [MAGISK_BUSYBOX]'s `sh`, and [START_CHECK_IMPORTS] must import with `start-daemon.sh`'s
     * environment. Bytecode writes are off so the checked tree stays exactly what was copied.
     */
    internal const val START_CHECK_FALLBACK: String =
        "for f in start-daemon.sh supervise-daemon.sh; do " +
            "[ -f \"\$f\" ] || continue; " +
            "if ! sh -n \"\$f\"; then echo \"\$f: shell syntax check failed\" >&2; exit 1; fi; " +
            "if [ -x \"$MAGISK_BUSYBOX\" ] && ! \"$MAGISK_BUSYBOX\" sh -n \"\$f\"; then " +
            "echo \"\$f: shell syntax check failed (Magisk BusyBox sh)\" >&2; exit 1; fi; " +
            "done; " +
            "export HOME=\"$TERMUX_HOME\"; " +
            "export PREFIX=\"$TERMUX_PREFIX\"; " +
            "export LD_LIBRARY_PATH=\"$TERMUX_PREFIX/lib:\${LD_LIBRARY_PATH:-}\"; " +
            "export PATH=\"$TERMUX_PREFIX/bin:/data/local/bin:\$PATH\"; " +
            "export PYTHONHOME=\"$TERMUX_PREFIX\"; " +
            "export PYTHONDONTWRITEBYTECODE=1; " +
            "exec python3 -c '$START_CHECK_IMPORTS'"

    /** `newer A B`: whether token A is newer than token B (shell; 32-bit-safe numbers only). */
    private const val START_CHECK_NEWER: String =
        "newer() { n1=\${1%%x*}; nr=\${1#*x}; n2=\${nr%%x*}; o1=\${2%%x*}; nr=\${2#*x}; o2=\${nr%%x*}; " +
            "[ \"\$n1\" -gt \"\$o1\" ] 2>/dev/null || { [ \"\$n1\" -eq \"\$o1\" ] 2>/dev/null && [ \"\$n2\" -gt \"\$o2\" ] 2>/dev/null; }; }; "

    /**
     * Runs as the leader of the check's own session (`sh -c` under `setsid`, arguments: state
     * directory, token, boot id). It records its session (`session.<id>`: its own start time, the
     * boot id and the token, written in one rename) and only then checks that its attempt may still
     * run, so a stop or a newer deploy either finds the session or makes the check not start
     * ([STOPPED_EXIT_STATUS]). Without a boot id it doesn't start: its record couldn't be told apart
     * from another boot's ([NO_RECORD_EXIT_STATUS]). Then it runs the bundle's [BUNDLE_CHECK_SCRIPT],
     * or the [START_CHECK_FALLBACK], as its child rather than `exec`ing it, so the recorded process
     * stays the session's leader until the check ends (the `exit` keeps a shell from `exec`ing its
     * last command).
     */
    private const val START_CHECK_LEADER: String =
        START_CHECK_NEWER +
            "d=\$1; t=\$2; b=\$3; [ -n \"\$b\" ] || { echo \"start check: no boot id\" >&2; exit $NO_RECORD_EXIT_STATUS; }; " +
            "st=; { read -r st < \"/proc/\$\$/stat\"; } 2>/dev/null; set -- \${st##*) }; " +
            "{ [ -n \"\${20}\" ] && echo \"\${20} \$b \$t\" > \"\$d/.new.\$\$\" && mv -f \"\$d/.new.\$\$\" \"\$d/session.\$\$\"; } || " +
            "{ echo \"start check: could not record its session\" >&2; exit $NO_RECORD_EXIT_STATUS; }; " +
            "{ [ -f \"\$d/attempt.\$t\" ] && [ ! -e \"\$d/stopped.\$t\" ]; } || " +
            "{ echo \"start check: stopped before it began\" >&2; exit $STOPPED_EXIT_STATUS; }; " +
            "for a in \"\$d\"/attempt.*; do [ -f \"\$a\" ] || continue; x=\${a##*/attempt.}; [ \"\$x\" != \"\$t\" ] || continue; " +
            "ab=; read -r ab < \"\$a\"; [ \"\$ab\" = \"\$b\" ] || continue; " +
            "if newer \"\$x\" \"\$t\"; then echo \"start check: a newer update attempt has started\" >&2; exit $STOPPED_EXIT_STATUS; fi; done; " +
            "if [ -f \"$BUNDLE_CHECK_SCRIPT\" ]; then sh \"$BUNDLE_CHECK_SCRIPT\"; else ( " + START_CHECK_FALLBACK + " ); fi; exit \$?"

    /**
     * Shell setup shared by the start, prepare and stop commands: `S` (the state directory), `boot`
     * (this boot's id), `newer`, `need_boot`, `stop_session RECORD [own]` and
     * `stop_sessions only|before TOKEN` (the records of that deploy, or of every older one of this
     * boot and every record not of this boot).
     *
     * `stop_session` SIGKILLs the recorded session's process group, waits up to
     * [START_CHECK_STOP_CONFIRM_SEC] s for it to be gone, and forgets the record once it is; it fails
     * (and keeps the record) if the group is still there. It signals a group only while it can tell
     * it is the check's:
     * - Forgotten without signalling: a malformed record or id (never 0, 1 or a zero-padded id), a
     *   record from an earlier boot (both boot ids known and different), or an id that now belongs
     *   to a process started at another time. Linux doesn't reuse an id while a process group still
     *   has it, so then the recorded group is gone and the id is someone else's.
     * - Leader gone but the group still there: only the start command that just reaped that leader
     *   (`own`) signals it. Anyone else fails and keeps the record, since a group whose leader
     *   exited long ago can't be told apart from a later one with the same id.
     */
    private const val START_CHECK_SESSIONS: String =
        "S=\"$START_CHECK_STATE_DIR\"; boot=\$(cat /proc/sys/kernel/random/boot_id 2>/dev/null); " + START_CHECK_NEWER +
            "stop_session() { rec=\$1; own=\${2:-}; g=\${rec##*/session.}; " +
            "case \$g in ''|0*|1|*[!0-9]*) rm -f \"\$rec\"; return 0;; esac; " +
            "rs=; rb=; rt=; if ! read -r rs rb rt < \"\$rec\" 2>/dev/null; then " +
            "[ -e \"\$rec\" ] || return 0; " +
            "if [ -z \"\$rs\" ]; then echo \"start check: could not read session record \$rec\" >&2; return 1; fi; fi; " +
            "if [ -z \"\$rs\" ] || { [ -n \"\$rb\" ] && [ -n \"\$boot\" ] && [ \"\$rb\" != \"\$boot\" ]; }; then rm -f \"\$rec\"; return 0; fi; " +
            "st=; { read -r st < \"/proc/\$g/stat\"; } 2>/dev/null; " +
            "if [ -n \"\$st\" ]; then set -- \${st##*) }; " +
            "if [ \"\${20}\" != \"\$rs\" ]; then rm -f \"\$rec\"; return 0; fi; " +
            "elif [ -z \"\$own\" ]; then kill -0 \"-\$g\" 2>/dev/null || { rm -f \"\$rec\"; return 0; }; " +
            "echo \"start check session \$g has outlived its leader; not signalling it\" >&2; return 1; fi; " +
            "kill -KILL \"-\$g\" 2>/dev/null; i=0; " +
            "while kill -0 \"-\$g\" 2>/dev/null && [ \"\$i\" -lt $START_CHECK_STOP_CONFIRM_SEC ]; do sleep 1; i=\$((i+1)); done; " +
            "if kill -0 \"-\$g\" 2>/dev/null; then " +
            "echo \"start check session \$g is still running after SIGKILL\" >&2; return 1; fi; " +
            "rm -f \"\$rec\"; return 0; }; " +
            "stop_sessions() { which=\$1; tok=\$2; ok=0; for f in \"\$S\"/session.*; do [ -f \"\$f\" ] || continue; " +
            "fb=; ft=; if ! read -r _ fb ft < \"\$f\" 2>/dev/null; then " +
            "[ -e \"\$f\" ] || continue; " +
            "if [ -z \"\$fb\" ] && [ -z \"\$ft\" ]; then echo \"start check: could not read session record \$f\" >&2; ok=1; continue; fi; fi; " +
            "if [ \"\$which\" = only ]; then [ \"\$ft\" = \"\$tok\" ] || continue; " +
            // Tokens are only compared within one boot; stop_session judges other boots' records.
            "elif [ \"\$fb\" = \"\$boot\" ]; then [ \"\$ft\" != \"\$tok\" ] || continue; ! newer \"\$ft\" \"\$tok\" || continue; fi; " +
            "stop_session \"\$f\" || ok=1; done; return \"\$ok\"; }; " +
            "need_boot() { [ -n \"\$boot\" ] || { echo \"start check: no boot id\" >&2; exit 1; }; }; "

    /**
     * Checks the staged daemon as root, from the staging directory, before it replaces the running
     * one, so a bundle with a syntax error or a missing Python dependency is refused. Only the check
     * of the deploy that [buildPrepareCheckCommand] recorded as [token], not yet stopped and not
     * followed by a newer deploy, may start.
     *
     * The whole check (the bundle's [BUNDLE_CHECK_SCRIPT] or the [START_CHECK_FALLBACK], and all it
     * starts that doesn't make a process group of its own) runs in a session of its own, under
     * `setsid` (toybox's or BusyBox's, else Magisk's BusyBox; without one the check isn't run:
     * [NO_SESSION_EXIT_STATUS]), with one deadline: after [START_CHECK_TIMEOUT_SEC] the session gets
     * SIGTERM, then SIGKILL once its leader has exited (at most [START_CHECK_KILL_AFTER_SEC] later;
     * [TIMEOUT_EXIT_STATUS]). Whatever is left of its session when the check ends is SIGKILLed, and
     * the command only returns once it is gone ([NOT_STOPPED_EXIT_STATUS] if it isn't). A session is
     * needed because Magisk runs the command from its daemon, so destroying `su` (a cancelled update,
     * or the kiosk giving up after [START_CHECK_TIMEOUT_SEC] plus [START_CHECK_TIMEOUT_MARGIN_MS]) may
     * not stop it; [buildStopCheckCommand] then stops it.
     */
    internal fun buildStartCheckCommand(token: String): String {
        require(CHECK_TOKEN_PATTERN.matches(token)) { "bad check token" }
        return START_CHECK_SESSIONS +
            "cd \"$DAEMON_STAGING_DIR\" || exit 1; " +
            "if command -v setsid >/dev/null 2>&1; then set -- setsid; " +
            "elif [ -x \"$MAGISK_BUSYBOX\" ] && \"$MAGISK_BUSYBOX\" setsid true >/dev/null 2>&1; then " +
            "set -- \"$MAGISK_BUSYBOX\" setsid; " +
            "else echo \"start check: no setsid (toybox, BusyBox or Magisk's BusyBox) to run it in a session of its own\" >&2; " +
            "exit $NO_SESSION_EXIT_STATUS; fi; " +
            "\"\$@\" sh -c ${shQuote(START_CHECK_LEADER)} sh \"\$S\" \"$token\" \"\$boot\" </dev/null & " +
            "starter=\$!; wrapper=\$\$; rm -f \"\$S/timedout.\$starter\"; " +
            // At the deadline: signal the session if it was recorded by this check, and the starter itself (only
            // while it is still this shell's child, so its id can't be someone else's) in case it
            // hasn't set the session up yet.
            "stop_starter() { sig=\$1; rt=; { read -r _ _ rt < \"\$S/session.\$starter\"; } 2>/dev/null; " +
            "[ \"\$rt\" != \"$token\" ] || kill -\"\$sig\" \"-\$starter\" 2>/dev/null; " +
            "st=; { read -r st < \"/proc/\$starter/stat\"; } 2>/dev/null; " +
            "if [ -n \"\$st\" ]; then set -- \${st##*) }; [ \"\$2\" != \"\$wrapper\" ] || kill -\"\$sig\" \"\$starter\" 2>/dev/null; fi; }; " +
            "(sleep $START_CHECK_TIMEOUT_SEC; echo > \"\$S/timedout.\$starter\"; stop_starter TERM; " +
            "sleep $START_CHECK_KILL_AFTER_SEC; stop_starter KILL) >/dev/null 2>&1 & watchdog=\$!; " +
            "wait \"\$starter\"; status=\$?; kill \"\$watchdog\" 2>/dev/null; " +
            "[ ! -f \"\$S/timedout.\$starter\" ] || status=$TIMEOUT_EXIT_STATUS; rm -f \"\$S/timedout.\$starter\"; " +
            // A setsid that forked would have returned before the check ended; the kiosk's stop
            // then finds the session it made.
            "if [ \"\$status\" -eq 0 ] && [ ! -f \"\$S/session.\$starter\" ]; then " +
            "echo \"start check: setsid did not run it as session \$starter\" >&2; status=$NO_SESSION_EXIT_STATUS; fi; " +
            "[ ! -f \"\$S/session.\$starter\" ] || stop_session \"\$S/session.\$starter\" own || status=$NOT_STOPPED_EXIT_STATUS; " +
            "exit \"\$status\""
    }

    /**
     * Prepares the deploy [token] before it touches the staging tree: records its attempt (so only
     * its check may start, and older deploys' checks won't), then stops every session of an older
     * deploy, forgetting stale records without signalling. It never signals a newer deploy's
     * session, and it does nothing (and fails) if a newer deploy is already recorded, so a prepare
     * that Magisk runs late for an abandoned attempt can't disturb the next one. Succeeds only once
     * no older check is left. Also clears leftovers of earlier attempts.
     */
    internal fun buildPrepareCheckCommand(token: String): String {
        require(CHECK_TOKEN_PATTERN.matches(token)) { "bad check token" }
        return START_CHECK_SESSIONS + "need_boot; " +
            "{ mkdir -p \"\$S\" && chmod 0700 \"\$S\"; } || exit 1; " +
            "for a in \"\$S\"/attempt.*; do [ -f \"\$a\" ] || continue; ab=; read -r ab < \"\$a\"; " +
            "if [ \"\$ab\" = \"\$boot\" ] && newer \"\${a##*/attempt.}\" \"$token\"; then " +
            "echo \"start check: a newer update attempt has started\" >&2; exit 1; fi; done; " +
            "{ echo \"\$boot\" > \"\$S/.new.\$\$\" && mv -f \"\$S/.new.\$\$\" \"\$S/attempt.$token\"; } || " +
            "{ echo \"start check: could not record this update attempt\" >&2; exit 1; }; " +
            "failed=0; stop_sessions before \"$token\" || failed=1; " +
            // Leftover deadline markers and half-written records of processes that are gone.
            "for f in \"\$S\"/timedout.* \"\$S\"/.new.*; do [ -e \"\$f\" ] || continue; p=\${f##*.}; " +
            "case \$p in ''|*[!0-9]*) continue;; esac; [ -d \"/proc/\$p\" ] || rm -f \"\$f\"; done; " +
            // Markers of other boots, and (once their checks are gone) of older attempts; never a
            // newer attempt's, nor one whose boot can't be read.
            "for a in \"\$S\"/attempt.* \"\$S\"/stopped.*; do [ -f \"\$a\" ] || continue; x=\${a##*/attempt.}; x=\${x##*/stopped.}; " +
            "[ \"\$x\" != \"$token\" ] || continue; ab=; read -r ab < \"\$a\"; " +
            "if [ -z \"\$ab\" ]; then :; elif [ \"\$ab\" != \"\$boot\" ]; then rm -f \"\$a\"; " +
            "elif [ \"\$failed\" -eq 0 ] && ! newer \"\$x\" \"$token\"; then rm -f \"\$a\"; fi; done; " +
            "exit \"\$failed\""
    }

    /**
     * Stops the deploy [token]'s start check: marks the attempt stopped first (so a check that hasn't
     * recorded its session yet won't start), then stops that deploy's sessions and waits until they
     * are gone. It acts only on [token]'s own records, so a stop that Magisk runs late for an
     * abandoned attempt can't touch another deploy's check. Succeeds only once none is left.
     */
    internal fun buildStopCheckCommand(token: String): String {
        require(CHECK_TOKEN_PATTERN.matches(token)) { "bad check token" }
        return START_CHECK_SESSIONS + "need_boot; " +
            "[ -d \"\$S\" ] || exit 0; failed=0; " +
            "{ echo \"\$boot\" > \"\$S/.new.\$\$\" && mv -f \"\$S/.new.\$\$\" \"\$S/stopped.$token\"; } || " +
            "{ echo \"start check: could not mark this attempt stopped\" >&2; failed=1; }; " +
            "stop_sessions only \"$token\" || failed=1; exit \"\$failed\""
    }

    /**
     * A new token for one deploy's start check, from [elapsedMs] since boot (monotonic, so a later
     * deploy's token is newer, also across kiosk restarts).
     */
    internal fun newCheckToken(elapsedMs: Long = SystemClock.elapsedRealtime()): String =
        "${elapsedMs / 1000}x${elapsedMs % 1000}x" + UUID.randomUUID().toString().replace("-", "").take(12)

    /** [text] as one single-quoted shell word. */
    private fun shQuote(text: String): String = "'" + text.replace("'", "'\\''") + "'"

    private val ALLOWED_ROOT_FILES = setOf(
        "pyproject.toml",
        "requirements-termux-py38.txt",
        BUNDLE_CHECK_SCRIPT,
        "start-daemon.sh",
        "supervise-daemon.sh"
    )
    private val ALLOWED_PREFIXES = listOf("src/", "swolectl/")

    /**
     * A cancelled update whose undo couldn't put the previous daemon tree back. The update keeps the
     * motor locked as for [DeployResult.Failed.needsRestore], then lets the cancellation through.
     */
    class RestoreFailedCancellation(message: String) : CancellationException(message)

    sealed class DeployResult {
        data object StagedNeedsRestart : DeployResult()
        data object SkippedNotInstalled : DeployResult()
        /**
         * [retryable] is false when trying the same update again can't help: the bundle itself failed
         * its start check or lacks required files, the device can't run the check in a session of its
         * own, or the previous tree needs restoring ([needsRestore]). [needsRestore]:
         * the previous daemon tree couldn't be put back ([RESTORE_FAILED_EXIT_STATUS], or found missing
         * with its backup present), or the swap ended with a status other than 0,
         * [SWAP_FAILED_CLEANLY_EXIT_STATUS] or [RESTORE_FAILED_EXIT_STATUS], so it doesn't show where
         * the previous tree is. Either way the APK must not be installed alone, and the motor stays locked.
         */
        data class Failed(val message: String, val retryable: Boolean = true, val needsRestore: Boolean = false) : DeployResult()
    }

    /**
     * Validates a tar entry path against the strict `tonal-daemon` allowlist.
     * Returns the normalized relative path, or `null` if rejected.
     */
    internal fun normalizeAllowedEntryPath(rawPath: String): String? {
        if (rawPath.isBlank() || rawPath.contains('\u0000') || rawPath.contains('\\')) return null
        var path = rawPath.trim()
        while (path.startsWith("./")) {
            path = path.substring(2)
        }
        path = path.trimEnd('/')
        if (path.isEmpty() || path.startsWith("/")) return null
        val segments = path.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
        if (path == "src" || path == "swolectl") return path
        if (path in ALLOWED_ROOT_FILES) return path
        if (ALLOWED_PREFIXES.any { path.startsWith(it) }) return path
        return null
    }

    /**
     * Extracts allowed regular files from a `.tar.gz` archive into [destDir].
     * Returns the number of regular files extracted.
     */
    @Throws(IOException::class)
    internal fun extractTarGz(tarGzFile: File, destDir: File): Int {
        if (destDir.exists()) {
            destDir.deleteRecursively()
        }
        if (!destDir.mkdirs()) {
            throw IOException("Could not create daemon staging directory")
        }
        val canonicalDest = destDir.canonicalFile
        var extractedFiles = 0
        var totalBytes = 0L

        GZIPInputStream(BufferedInputStream(FileInputStream(tarGzFile))).use { gzip ->
            val header = ByteArray(TAR_BLOCK_SIZE)
            while (true) {
                val read = readFully(gzip, header)
                if (read == 0) break
                if (read < TAR_BLOCK_SIZE) {
                    throw IOException("Truncated tar header in daemon bundle")
                }
                if (isZeroBlock(header)) break

                val name = readCString(header, 0, 100)
                val prefix = readCString(header, 345, 155)
                val fullName = if (prefix.isNotEmpty()) "$prefix/$name" else name
                val size = parseOctal(header, 124, 12)
                if (size < 0L || size > MAX_EXTRACTED_BYTES) {
                    throw IOException("Invalid entry size in daemon bundle: $size")
                }
                val typeFlag = header[156].toInt().toChar()

                val isRegular = typeFlag == '\u0000' || typeFlag == '0'
                val isDir = typeFlag == '5'
                val normalized = if (isRegular || isDir) normalizeAllowedEntryPath(fullName) else null

                if (isDir && normalized != null) {
                    val dir = File(canonicalDest, normalized).canonicalFile
                    if (isWithinDir(dir, canonicalDest)) {
                        dir.mkdirs()
                    }
                    skipEntryData(gzip, size)
                    continue
                }

                if (isRegular && normalized != null) {
                    totalBytes += size
                    if (totalBytes > MAX_EXTRACTED_BYTES) {
                        throw IOException("Daemon bundle exceeds maximum extracted size")
                    }
                    val outFile = File(canonicalDest, normalized).canonicalFile
                    if (!isWithinDir(outFile, canonicalDest)) {
                        throw IOException("Blocked path traversal in daemon bundle: $fullName")
                    }
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { out ->
                        copyExact(gzip, out, size)
                    }
                    skipPadding(gzip, size)
                    extractedFiles++
                } else {
                    skipEntryData(gzip, size)
                }
            }
        }
        return extractedFiles
    }

    /** Root shell and logging [deployBundle] uses; unit tests replace it to script and record the commands. */
    internal interface DeployHost {
        suspend fun run(command: String): RootShell.CommandResult

        /** Returns null when [timeoutMs] passed without a result. */
        suspend fun runWithTimeout(command: String, timeoutMs: Long): RootShell.CommandResult?

        fun logError(message: String, error: Throwable? = null)
    }

    private object DeviceDeployHost : DeployHost {
        override suspend fun run(command: String): RootShell.CommandResult = RootShell.run(command)

        override suspend fun runWithTimeout(command: String, timeoutMs: Long): RootShell.CommandResult? =
            RootShell.runWithTimeout(command, timeoutMs)

        override fun logError(message: String, error: Throwable?) {
            if (error != null) Log.e(TAG, message, error) else Log.e(TAG, message)
        }
    }

    /**
     * Extracts [tarGzFile] into [stageDir] and deploys it to `/data/swonal/packages/tonal-daemon`
     * via root while preserving `config.yaml`. The staged tree must pass the start check
     * ([buildStartCheckCommand]) before it replaces the live daemon; if it doesn't, the live daemon
     * is left untouched and [DeployResult.Failed] is returned. Does NOT restart the daemon yet so the
     * caller can keep the motor maintenance lock active until `pm install -r` completes.
     *
     * The staging tree is only built, removed or swapped once no start check is running: a deploy
     * first stops any check an earlier attempt left behind, and stops its own check (confirming it
     * is gone) when it ends, times out or is cancelled. If a check can't be confirmed stopped, the
     * staging tree is left alone and the deploy fails; the next one stops that check first.
     *
     * If the update is cancelled, the staged tree is removed (once no check runs) and the
     * [CancellationException] rethrown; a cancel that arrives while the swap runs lets it finish
     * and then puts the previous daemon back with [rollbackBackup] (if that fails, every tree is
     * left as it is for manual recovery).
     */
    suspend fun deployBundle(tarGzFile: File, stageDir: File): DeployResult =
        deployBundle(tarGzFile, stageDir, DeviceDeployHost)

    internal suspend fun deployBundle(
        tarGzFile: File,
        stageDir: File,
        host: DeployHost,
        checkToken: String = newCheckToken()
    ): DeployResult {
        val existsRes = host.run("[ -d \"$DAEMON_DIR\" ]")
        if (!existsRes.isSuccess) {
            // No live tree, but a rollback backup: an earlier swap couldn't put it back. Installing the
            // APK alone would leave no daemon after the next restart, so refuse until it is restored.
            if (host.run("[ -d \"$DAEMON_BACKUP_DIR\" ]").isSuccess) {
                host.logError("$DAEMON_DIR is missing but $DAEMON_BACKUP_DIR is there: refusing the update until it is restored")
                return DeployResult.Failed(NEEDS_RESTORE_MESSAGE, retryable = false, needsRestore = true)
            }
            return DeployResult.SkippedNotInstalled
        }

        // Whether this deploy has confirmed no earlier start check runs in the root staging tree, and
        // so owns it; until then (e.g. a bundle that fails to extract) only the app-side copy is
        // cleaned up.
        var ownsStaging = false
        // False while this deploy's own start check may still be running in the staging tree.
        var stagingFree = false
        return try {
            val count = extractTarGz(tarGzFile, stageDir)
            val mainPy = File(stageDir, "src/main.py")
            val bridgePy = File(stageDir, "src/motor_bridge.py")
            if (count == 0 || !mainPy.isFile || !bridgePy.isFile) {
                return DeployResult.Failed("Daemon bundle missing required source files", retryable = false)
            }

            // 1. Stop any start check an earlier attempt left running, and let only this deploy's
            // check start, before the staging tree is touched.
            if (!stopStartChecks(host, buildPrepareCheckCommand(checkToken))) {
                host.logError("Left $DAEMON_STAGING_DIR alone: an earlier start check could not be stopped")
                return DeployResult.Failed(
                    "a start check from an earlier update could not be stopped; the installed version was kept " +
                        "(restarting the Tonal stops it)"
                )
            }
            ownsStaging = true
            stagingFree = true

            // 2. Build the replacement tree next to the live one, preserving the existing config.yaml.
            val buildRes = host.run(buildStagingCommand(stageDir.absolutePath))
            if (!buildRes.isSuccess) {
                return failDeploy(host, "Daemon deploy failed: ${describeFailure(buildRes)}")
            }

            // 3. Refuse a tree that can't even be imported: swapping it in would leave no motor control.
            stagingFree = false
            val checkRes = try {
                host.runWithTimeout(
                    buildStartCheckCommand(checkToken),
                    START_CHECK_TIMEOUT_SEC * 1000L + START_CHECK_TIMEOUT_MARGIN_MS
                )
            } finally {
                // Also when the update is cancelled or the kiosk stopped waiting: destroying su may
                // leave the check running.
                stagingFree = stopStartChecks(host, buildStopCheckCommand(checkToken))
            }
            if (!stagingFree) {
                host.logError("Left $DAEMON_STAGING_DIR alone: its start check could not be stopped")
                return DeployResult.Failed(
                    "the new version's start check could not be stopped; the installed version was kept, " +
                        "and the next update stops it first (restarting the Tonal stops it)"
                )
            }
            if (checkRes == null || !checkRes.isSuccess) {
                return failStartCheck(host, checkRes)
            }

            // A cancel that came during the stop: don't swap in only to roll back.
            currentCoroutineContext().ensureActive()

            // 4. Swap it in, keeping the previous tree and boot script as rollback backups. Not
            // cancellable half-way: the root command runs to the end either way, and a swap that
            // completed is rolled back below if the update was cancelled meanwhile.
            val swapRes = withContext(NonCancellable) { host.run(buildSwapCommand()) }
            if (!swapRes.isSuccess && swapRes.exitCode != SWAP_FAILED_CLEANLY_EXIT_STATUS) {
                // The previous tree couldn't be put back ([RESTORE_FAILED_EXIT_STATUS]), or the swap
                // ended some other way (su killed, maybe between its two moves, or its result
                // unreadable): only exit 1 proves the previous tree is in place. Keep every tree
                // (live, staging, backup) for manual recovery, and stop the update (no APK alone, the
                // motor stays locked).
                ownsStaging = false
                val restoreFailed = swapRes.exitCode == RESTORE_FAILED_EXIT_STATUS
                val what = if (restoreFailed) {
                    "Root deploy of tonal-daemon failed and the previous tree couldn't be put back"
                } else {
                    "The tonal-daemon swap's outcome is unknown (exit ${swapRes.exitCode}): " +
                        "it may not have run, stopped part-way, or finished"
                }
                host.logError(
                    "$what; left $DAEMON_DIR, $DAEMON_STAGING_DIR and $DAEMON_BACKUP_DIR as they are: ${describeFailure(swapRes)}"
                )
                val message = if (restoreFailed) NEEDS_RESTORE_MESSAGE else SWAP_UNKNOWN_MESSAGE
                return DeployResult.Failed(message, retryable = false, needsRestore = true)
            }
            if (!swapRes.isSuccess) {
                return failDeploy(host, "Daemon deploy failed: ${describeFailure(swapRes)}")
            }
            if (!currentCoroutineContext().isActive) {
                // The update was cancelled, so the matching APK won't be installed: put the previous daemon back.
                if (!rollbackBackup(host)) {
                    // Keep whatever trees are left (live, staging, backup) for manual recovery.
                    ownsStaging = false
                    host.logError("Left $DAEMON_DIR, $DAEMON_STAGING_DIR and $DAEMON_BACKUP_DIR as they are for manual recovery")
                    // Another update's swap would delete the kept backup first.
                    AppUpdateManager.blockUpdatesUntilRestart(
                        "a cancelled update couldn't put the previous tonal-daemon back; its files are kept under " +
                            "/data/swonal/packages and /data/adb for manual recovery (see the README)"
                    )
                    throw RestoreFailedCancellation("Daemon deploy cancelled; putting the previous daemon back failed")
                }
                throw CancellationException("Daemon deploy cancelled; the previous daemon was restored")
            }
            DeployResult.StagedNeedsRestart
        } catch (e: CancellationException) {
            // The update was cancelled (e.g. WEIGHT OFF on the update screen): don't leave a staged tree behind.
            if (ownsStaging) removeStagingTreeIf(host, stagingFree)
            throw e
        } catch (e: Exception) {
            if (ownsStaging) removeStagingTreeIf(host, stagingFree)
            host.logError("Failed to extract/deploy daemon bundle", e)
            DeployResult.Failed(e.message ?: "Failed to extract daemon bundle")
        } finally {
            runCatching { stageDir.deleteRecursively() }
        }
    }

    /**
     * Runs [command] ([buildPrepareCheckCommand] or [buildStopCheckCommand]) and returns whether the
     * start checks it stops are confirmed gone. Finishes even if the caller is being cancelled.
     */
    private suspend fun stopStartChecks(host: DeployHost, command: String): Boolean =
        withContext(NonCancellable) {
            try {
                val res = host.runWithTimeout(command, START_CHECK_STOP_TIMEOUT_MS)
                if (res?.isSuccess == true) {
                    true
                } else {
                    host.logError(
                        "Could not confirm the tonal-daemon start check stopped: " +
                            (res?.let { describeFailure(it) } ?: "no answer within ${START_CHECK_STOP_TIMEOUT_MS} ms")
                    )
                    false
                }
            } catch (e: Exception) {
                host.logError("Could not stop the tonal-daemon start check", e)
                false
            }
        }

    private suspend fun removeStagingTreeIf(host: DeployHost, stagingFree: Boolean) {
        if (stagingFree) {
            removeStagingTree(host)
        } else {
            host.logError("Left $DAEMON_STAGING_DIR in place: this deploy didn't confirm no start check runs in it")
        }
    }

    /**
     * Copies the extracted bundle at [stagePath] into [DAEMON_STAGING_DIR] with the live
     * `config.yaml`, owned by root. Leaves the live daemon and the previous rollback backups alone.
     */
    internal fun buildStagingCommand(stagePath: String): String = buildString {
        append("rm -rf \"$DAEMON_STAGING_DIR\" && ")
        append("mkdir -p \"$DAEMON_STAGING_DIR/src\" \"$DAEMON_STAGING_DIR/swolectl\" && ")
        append("cp -R \"$stagePath/src/.\" \"$DAEMON_STAGING_DIR/src/\" && ")
        append("([ ! -d \"$stagePath/swolectl\" ] || cp -R \"$stagePath/swolectl/.\" \"$DAEMON_STAGING_DIR/swolectl/\") && ")
        for (f in ALLOWED_ROOT_FILES) {
            append("([ ! -f \"$stagePath/$f\" ] || cp \"$stagePath/$f\" \"$DAEMON_STAGING_DIR/$f\") && ")
        }
        append("([ ! -f \"$DAEMON_DIR/config.yaml\" ] || cp \"$DAEMON_DIR/config.yaml\" \"$DAEMON_STAGING_DIR/config.yaml\") && ")
        append("chown -R 0:0 \"$DAEMON_STAGING_DIR\" && ")
        append("chmod -R go-w \"$DAEMON_STAGING_DIR\" && ")
        append("([ ! -f \"$DAEMON_STAGING_DIR/config.yaml\" ] || chmod 0600 \"$DAEMON_STAGING_DIR/config.yaml\")")
    }

    /**
     * Replaces the live daemon with the checked [DAEMON_STAGING_DIR] (the old tree becomes
     * [DAEMON_BACKUP_DIR]) and, if the new tree has a `start-daemon.sh`, installs that checked,
     * root-owned copy as the boot script (an existing boot script becomes [BOOT_SCRIPT_BACKUP]; if
     * there was none, [BOOT_SCRIPT_CREATED] records that). The backups of the deploy before are
     * deleted first (also when this swap then fails), so [rollbackBackup] only ever undoes what this
     * deploy changed.
     *
     * The boot script is prepared as [BOOT_SCRIPT_STAGED] and renamed onto [BOOT_SCRIPT] last, so
     * [BOOT_SCRIPT] is either the old or the complete new one. If preparing it fails, the daemon tree
     * swap is undone too, so a failed swap leaves the old tree live. If a rename in that undo fails as
     * well (or putting the old tree back after the new one couldn't be moved in), it exits
     * [RESTORE_FAILED_EXIT_STATUS]: the live tree may be missing, and no daemon tree is deleted
     * (only the boot-script files it staged; the live boot script was never replaced). Every other
     * failure leaves the previous tree live and exits with the failing `rm`, `mkdir` or `mv`'s status
     * or the undo's `exit 1`: [SWAP_FAILED_CLEANLY_EXIT_STATUS]. Any other status is taken as unknown.
     */
    internal fun buildSwapCommand(): String = buildString {
        append("rm -rf \"$DAEMON_BACKUP_DIR\" \"$BOOT_SCRIPT_BACKUP\" \"$BOOT_SCRIPT_CREATED\" \"$LEGACY_BOOT_SCRIPT_BACKUP\" \"$BOOT_SCRIPT_STAGED\" && ")
        append("mkdir -p /data/adb/service.d && ")
        append("mv \"$DAEMON_DIR\" \"$DAEMON_BACKUP_DIR\" && ")
        append("(mv \"$DAEMON_STAGING_DIR\" \"$DAEMON_DIR\" || (mv \"$DAEMON_BACKUP_DIR\" \"$DAEMON_DIR\" && exit 1; exit $RESTORE_FAILED_EXIT_STATUS)) && ")
        append("([ ! -f \"$DAEMON_DIR/start-daemon.sh\" ] || ")
        append("(cp \"$DAEMON_DIR/start-daemon.sh\" \"$BOOT_SCRIPT_STAGED\" && chown 0:0 \"$BOOT_SCRIPT_STAGED\" && ")
        append("chmod 0700 \"$BOOT_SCRIPT_STAGED\" && ")
        append("(if [ -f \"$BOOT_SCRIPT\" ]; then cp \"$BOOT_SCRIPT\" \"$BOOT_SCRIPT_BACKUP\"; else echo > \"$BOOT_SCRIPT_CREATED\"; fi) && ")
        append("mv \"$BOOT_SCRIPT_STAGED\" \"$BOOT_SCRIPT\") || ")
        append("(rm -f \"$BOOT_SCRIPT_STAGED\" \"$BOOT_SCRIPT_BACKUP\" \"$BOOT_SCRIPT_CREATED\"; ")
        append("mv \"$DAEMON_DIR\" \"$DAEMON_STAGING_DIR\" && mv \"$DAEMON_BACKUP_DIR\" \"$DAEMON_DIR\" && exit 1; exit $RESTORE_FAILED_EXIT_STATUS))")
    }

    /**
     * Refuses the deploy after a failed or timed-out start check ([checkRes] null: the kiosk stopped
     * waiting). Not retryable: a check that ran and failed on the bundle itself, or no `setsid`.
     */
    private suspend fun failStartCheck(host: DeployHost, checkRes: RootShell.CommandResult?): DeployResult {
        val output = checkRes?.let { describeFailure(it) }.orEmpty()
        val kept = "the installed version was kept"
        val (message, retryable) = when {
            checkRes == null || checkRes.exitCode == TIMEOUT_EXIT_STATUS || checkRes.exitCode == TERMINATED_EXIT_STATUS ->
                "the new version failed its start check (it did not finish loading within " +
                    "$START_CHECK_TIMEOUT_SEC s); $kept" to true
            checkRes.exitCode == KILLED_EXIT_STATUS ->
                "the new version's start check was killed (exit $KILLED_EXIT_STATUS: out of time or memory); $kept" to true
            checkRes.exitCode == NO_SESSION_EXIT_STATUS ->
                "could not run the start check in a session of its own (${describeCheckFailure(checkRes)}); $kept" to false
            checkRes.exitCode == NOT_STOPPED_EXIT_STATUS || checkRes.exitCode == STOPPED_EXIT_STATUS ||
                checkRes.exitCode == NO_RECORD_EXIT_STATUS ->
                "the start check did not run to the end (${describeCheckFailure(checkRes)}); $kept" to true
            checkRes.exitCode < 0 ->
                "could not run the start check as root (${describeCheckFailure(checkRes)}); $kept" to true
            else ->
                "the new version failed its start check (${describeCheckFailure(checkRes)}); $kept" to false
        }
        return failDeploy(host, message, logDetail = output, retryable = retryable)
    }

    /**
     * Removes the root staging tree, logs [message] (plus [logDetail], e.g. a full traceback, when
     * given) and returns [message] as [DeployResult.Failed] with [retryable].
     */
    private suspend fun failDeploy(
        host: DeployHost,
        message: String,
        logDetail: String = "",
        retryable: Boolean = true
    ): DeployResult {
        removeStagingTree(host)
        val logged = if (logDetail.isBlank()) message else "$message\n$logDetail"
        host.logError("Root deploy of tonal-daemon failed: $logged")
        return DeployResult.Failed(message, retryable)
    }

    /** Best-effort removal of [DAEMON_STAGING_DIR]; finishes even if the caller is being cancelled. */
    private suspend fun removeStagingTree(host: DeployHost) {
        withContext(NonCancellable) {
            try {
                host.run("rm -rf \"$DAEMON_STAGING_DIR\"")
            } catch (e: Exception) {
                host.logError("Could not remove $DAEMON_STAGING_DIR", e)
            }
        }
    }

    /** stderr, else stdout, else the exit status of a failed root command. */
    private fun describeFailure(res: RootShell.CommandResult): String =
        res.stderr.ifBlank { res.stdout }.ifBlank { "exit ${res.exitCode}" }

    /**
     * Short reason a start check failed, for the update screen: the last non-blank output line (for
     * a Python traceback it names the error, e.g. "SyntaxError: invalid syntax"), prefixed with the
     * exit status unless it is Python's usual [PYTHON_ERROR_EXIT_STATUS] (a crash or a missing
     * `python3` would otherwise show only an unrelated last line).
     */
    private fun describeCheckFailure(res: RootShell.CommandResult): String {
        val lastLine = res.stderr.ifBlank { res.stdout }
            .lineSequence()
            .lastOrNull { it.isNotBlank() }
            ?.trim()
            .orEmpty()
        val detail = when {
            lastLine.isEmpty() -> "exit ${res.exitCode}"
            res.exitCode == PYTHON_ERROR_EXIT_STATUS -> lastLine
            else -> "exit ${res.exitCode}: $lastLine"
        }
        return detail.take(MAX_FAILURE_DETAIL_CHARS)
    }

    /**
     * Restores the previous daemon tree (and boot script) if APK installation fails after staging the
     * daemon, and returns whether it did ([ROLLBACK_COMMAND]; a failure is logged). Call it only
     * after this update's [deployBundle] returned [DeployResult.StagedNeedsRestart]: the backups now
     * outlive an update, so at any other time they hold an older update's tree.
     */
    suspend fun rollbackBackup(): Boolean = rollbackBackup(DeviceDeployHost)

    internal suspend fun rollbackBackup(
        host: DeployHost,
        timeoutMs: Long = ROLLBACK_TIMEOUT_MS
    ): Boolean =
        // Runs with a bounded timeout even if the caller is being cancelled: a half-done rollback is
        // worse than none, and a hung `su` must not hold update ownership forever. A timeout is
        // treated as an unconfirmed restore (not proof the shell stopped).
        withContext(NonCancellable) {
            try {
                val res = host.runWithTimeout(ROLLBACK_COMMAND, timeoutMs)
                if (res == null) {
                    host.logError("Rollback of tonal-daemon timed out after ${timeoutMs / 1000}s; restore is unconfirmed")
                    false
                } else {
                    if (!res.isSuccess) host.logError("Rollback of tonal-daemon failed: ${describeFailure(res)}")
                    res.isSuccess
                }
            } catch (e: Exception) {
                host.logError("Rollback of tonal-daemon failed", e)
                false
            }
        }

    /**
     * Puts [DAEMON_BACKUP_DIR] and [BOOT_SCRIPT_BACKUP] back in place, or removes the boot script the
     * swap created ([BOOT_SCRIPT_CREATED]); a boot script the swap didn't replace is left alone.
     * The new tree is moved to [DAEMON_STAGING_DIR] first and removed only once the previous tree
     * is back at [DAEMON_DIR]. If the previous tree can't be put back, it stops before the boot
     * script: the new tree goes back to [DAEMON_DIR] (if it can), the trees that are left are kept
     * for manual recovery, and it fails. It also fails, changing nothing, without a
     * [DAEMON_BACKUP_DIR]. See [rollbackBackup].
     */
    internal const val ROLLBACK_COMMAND: String =
        "[ -d \"$DAEMON_BACKUP_DIR\" ] || { echo \"rollback: no previous daemon tree at $DAEMON_BACKUP_DIR\" >&2; exit 1; }; " +
            "rm -rf \"$DAEMON_STAGING_DIR\" || { echo \"rollback: could not clear $DAEMON_STAGING_DIR\" >&2; exit 1; }; " +
            "if [ -e \"$DAEMON_DIR\" ] && ! mv \"$DAEMON_DIR\" \"$DAEMON_STAGING_DIR\"; then " +
            "echo \"rollback: could not move the new daemon tree aside\" >&2; exit 1; fi; " +
            "if ! mv \"$DAEMON_BACKUP_DIR\" \"$DAEMON_DIR\" || [ ! -d \"$DAEMON_DIR\" ]; then " +
            "if [ ! -e \"$DAEMON_DIR\" ] && [ -d \"$DAEMON_STAGING_DIR\" ]; then mv \"$DAEMON_STAGING_DIR\" \"$DAEMON_DIR\"; fi; " +
            "echo \"rollback: could not put the previous daemon tree back\" >&2; exit 1; fi; " +
            "rm -rf \"$DAEMON_STAGING_DIR\"; " +
            "if [ -f \"$BOOT_SCRIPT_BACKUP\" ]; then mv \"$BOOT_SCRIPT_BACKUP\" \"$BOOT_SCRIPT\" && chmod 0700 \"$BOOT_SCRIPT\"; " +
            "elif [ -f \"$BOOT_SCRIPT_CREATED\" ]; then rm -f \"$BOOT_SCRIPT\"; fi && " +
            "rm -f \"$BOOT_SCRIPT_CREATED\""

    /**
     * Shell snippet appended after `pm install -r` succeeds to restart the updated daemon. It keeps
     * [DAEMON_BACKUP_DIR] and [BOOT_SCRIPT_BACKUP], so the previous daemon can still be restored by hand
     * if the new one won't run; the next deploy's [buildSwapCommand] replaces them.
     */
    const val POST_INSTALL_RESTART_SNIPPET: String =
        "([ ! -f \"$BOOT_SCRIPT\" ] || nohup sh \"$BOOT_SCRIPT\" >/dev/null 2>&1 &)"

    private fun isWithinDir(target: File, root: File): Boolean {
        val rootPath = root.path
        val targetPath = target.path
        return targetPath == rootPath || targetPath.startsWith("$rootPath${File.separator}")
    }

    private fun isZeroBlock(block: ByteArray): Boolean {
        for (b in block) {
            if (b.toInt() != 0) return false
        }
        return true
    }

    private fun readCString(buf: ByteArray, offset: Int, maxLen: Int): String {
        var end = offset
        val limit = (offset + maxLen).coerceAtMost(buf.size)
        while (end < limit && buf[end].toInt() != 0) {
            end++
        }
        return String(buf, offset, end - offset, Charsets.UTF_8)
    }

    private fun parseOctal(buf: ByteArray, offset: Int, length: Int): Long {
        var result = 0L
        val limit = (offset + length).coerceAtMost(buf.size)
        var i = offset
        while (i < limit && (buf[i].toInt() == ' '.code || buf[i].toInt() == 0)) {
            i++
        }
        while (i < limit) {
            val b = buf[i].toInt()
            if (b == 0 || b == ' '.code) break
            if (b < '0'.code || b > '7'.code) return -1L
            result = (result shl 3) + (b - '0'.code)
            i++
        }
        return result
    }

    private fun readFully(input: InputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val n = input.read(buf, total, buf.size - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private fun copyExact(input: InputStream, out: FileOutputStream, size: Long) {
        val buf = ByteArray(8192)
        var remaining = size
        while (remaining > 0L) {
            val toRead = if (remaining < buf.size) remaining.toInt() else buf.size
            val n = input.read(buf, 0, toRead)
            if (n <= 0) throw IOException("Unexpected EOF while extracting daemon bundle")
            out.write(buf, 0, n)
            remaining -= n
        }
    }

    private fun skipEntryData(input: InputStream, size: Long) {
        val pad = paddingBytes(size)
        skipExact(input, size + pad)
    }

    private fun skipPadding(input: InputStream, size: Long) {
        skipExact(input, paddingBytes(size))
    }

    private fun paddingBytes(size: Long): Long {
        val rem = size % TAR_BLOCK_SIZE
        return if (rem == 0L) 0L else (TAR_BLOCK_SIZE - rem)
    }

    private fun skipExact(input: InputStream, bytes: Long) {
        val scratch = ByteArray(4096)
        var remaining = bytes
        while (remaining > 0L) {
            val toRead = if (remaining < scratch.size) remaining.toInt() else scratch.size
            val n = input.read(scratch, 0, toRead)
            if (n <= 0) break
            remaining -= n
        }
    }
}
