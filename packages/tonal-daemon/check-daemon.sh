#!/system/bin/sh
# Start check for this tonal-daemon tree.
#
# The kiosk's in-app update (DaemonBundleInstaller) runs it as root from a staged copy of a new
# release, before that copy replaces the running daemon, and refuses the update unless it exits 0.
# It ships with the code it checks, so each release checks itself: when the entry module, the Python
# dependencies or start-daemon.sh's environment change, update this file in the same change
# (tests/test_check_daemon.py compares its environment with start-daemon.sh's).
#
# Checks: start-daemon.sh (the next boot script) and supervise-daemon.sh parse with the system shell
# and, when it is there, with Magisk's BusyBox sh (Magisk runs boot scripts with it); and the
# daemon's Python code and dependencies import with the environment start-daemon.sh gives the
# daemon. Importing only sets up logging and builds the FastAPI app: no motor port, no network, and
# no file writes (bytecode writes are off).
#
# No time limit of its own: the kiosk runs this whole script, and everything it starts (don't start a
# process group or session of your own), in a session of its own with one deadline (SIGTERM after
# 60 s, then SIGKILL within 5 s), and kills that session when the check ends, times out or the update
# is cancelled, before it touches the staged copy again.
#
# The in-app update copies files only; it never installs Python packages. A release that needs a new
# package fails this check on devices that don't have it yet, and the update is refused (install the
# package first, e.g. with scripts/install-device.sh): better than a daemon that can't start.
#
# POSIX sh only: runs under Android's mksh as root.

cd "$(dirname "$0")" || exit 1

MAGISK_BUSYBOX=/data/adb/magisk/busybox

# With the caller's PATH, i.e. the system shell, before Termux's PATH is exported below.
for f in start-daemon.sh supervise-daemon.sh; do
    [ -f "$f" ] || continue
    if ! sh -n "$f"; then
        echo "$f: shell syntax check failed" >&2
        exit 1
    fi
    if [ -x "$MAGISK_BUSYBOX" ] && ! "$MAGISK_BUSYBOX" sh -n "$f"; then
        echo "$f: shell syntax check failed (Magisk BusyBox sh)" >&2
        exit 1
    fi
done

# Same environment as start-daemon.sh gives the daemon.
export HOME="/data/data/com.termux/files/home"
export PREFIX="/data/data/com.termux/files/usr"
export LD_LIBRARY_PATH="/data/data/com.termux/files/usr/lib:${LD_LIBRARY_PATH:-}"
export PATH="/data/data/com.termux/files/usr/bin:/data/local/bin:$PATH"
export PYTHONHOME="/data/data/com.termux/files/usr"
export PYTHONDONTWRITEBYTECODE=1

# src.main is the FastAPI app and everything it imports; uvicorn is imported only by its entry point,
# and the swolectl classes only when the motor port opens.
CHECK='import src.main, uvicorn; from swolectl import Controller, SafetyPolicy'

exec python3 -c "$CHECK"
