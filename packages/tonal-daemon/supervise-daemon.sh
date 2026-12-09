#!/system/bin/sh
# tonal-daemon supervisor: runs the daemon and starts it again if it exits.
#
# Why: when the daemon process dies (crash, OOM kill, `kill -9`), the motor board keeps the last
# resistance it was given, and nothing on the Android side can turn it off. Every daemon start
# turns resistance off first, so restarting the daemon bounds that to a few seconds.
#
# Started by start-daemon.sh (the Magisk boot script 98-swonal-daemon.sh). POSIX sh only: it must
# run under Android's mksh, Magisk's BusyBox ash and Termux's dash.
#
# Usage: supervise-daemon.sh [run|stop|status]
#   run     (default) run the daemon and restart it when it exits. Replaces a supervisor that is
#           already running, so there is only ever one.
#   stop    stop the supervisor and its daemon without a restart. The daemon gets SIGTERM, so it
#           turns resistance off and closes the motor port; SIGKILL only if it is still up after 15 s.
#   status  print the supervisor's pid; exit 1 if none is running.
#
# To let the daemon exit without being restarted, create the stop file (default
# /data/swonal/supervisor.stop): the loop then exits the next time the daemon exits.
#
# After RESTART_MAX restarts within RESTART_WINDOW seconds the supervisor gives up (logged as
# CRITICAL in the daemon log) instead of restarting a daemon that cannot start.
#
# No restart while Stock Tonal owns the motor: a daemon start always opens the motor port, so if the
# stock motor service (com.riptlabs.mcb.service) is enabled when the daemon exits (the kiosk switched
# to Stock Tonal, or "Take over motor on boot" is off), the supervisor logs it and exits, as the
# daemon would have stayed down before. In Swonal (Custom) mode that service is disabled.
#
# The SWONAL_* variables exist for the tests; on the Tonal the defaults are used.

DAEMON_DIR="${SWONAL_DAEMON_DIR:-/data/swonal/packages/tonal-daemon}"
LOG="${SWONAL_DAEMON_LOG:-/data/swonal/daemon.log}"
PIDFILE="${SWONAL_SUPERVISOR_PIDFILE:-/data/swonal/supervisor.pid}"
STOPFILE="${SWONAL_SUPERVISOR_STOPFILE:-/data/swonal/supervisor.stop}"
DAEMON_CMD="${SWONAL_DAEMON_CMD:-python3 -m src.main}"
RESTART_DELAY="${SWONAL_RESTART_DELAY:-2}"
RESTART_MAX="${SWONAL_RESTART_MAX:-5}"
RESTART_WINDOW="${SWONAL_RESTART_WINDOW:-60}"
STOP_TIMEOUT="${SWONAL_STOP_TIMEOUT:-15}"
LOG_MAX_BYTES="${SWONAL_LOG_MAX_BYTES:-5242880}"
PM="${SWONAL_PM:-pm}"
STOCK_SERVICE="com.riptlabs.mcb.service"

log() {
    echo "$(date '+%Y-%m-%d %H:%M:%S') [$1] tonal-daemon.supervisor: $2" >> "$LOG"
}

now() {
    date +%s 2>/dev/null || echo 0
}

# True if $1 is a running supervisor process (guards against a stale pidfile whose pid was reused).
is_supervisor() {
    [ -n "$1" ] || return 1
    kill -0 "$1" 2>/dev/null || return 1
    if [ -r "/proc/$1/cmdline" ]; then
        grep -q "supervise-daemon" "/proc/$1/cmdline" 2>/dev/null
    else
        ps -p "$1" -o command= 2>/dev/null | grep -q "supervise-daemon"
    fi
}

read_pidfile() {
    cat "$PIDFILE" 2>/dev/null
}

# Remove the pidfile only if it is ours (a newer supervisor may already have written its own).
clear_pidfile() {
    if [ "$(read_pidfile)" = "$$" ]; then
        rm -f "$PIDFILE"
    fi
}

# Same rule start-daemon.sh always used: keep the last 2000 lines once the log passes 5 MB.
rotate_log() {
    if [ -f "$LOG" ] && [ "$(wc -c < "$LOG" 2>/dev/null || echo 0)" -gt "$LOG_MAX_BYTES" ]; then
        tail -n 2000 "$LOG" > "$LOG.tmp" 2>/dev/null && mv "$LOG.tmp" "$LOG" 2>/dev/null
    fi
}

# True if the stock motor service is enabled, i.e. Stock Tonal owns the motor. If pm is missing or
# fails, say no: a daemon that may be holding resistance is the reason this script exists.
stock_owns_motor() {
    command -v "$PM" > /dev/null 2>&1 || return 1
    packages=$("$PM" list packages -e 2>/dev/null) || return 1
    echo "$packages" | tr -d '\r' | grep -q "^package:$STOCK_SERVICE\$"
}

describe_status() {
    if [ "$1" -gt 128 ] 2>/dev/null; then
        echo "status $1, signal $(($1 - 128))"
    else
        echo "status $1"
    fi
}

# Stop the supervisor named in the pidfile, if it is running and is not this process.
stop_supervisor() {
    old=$(read_pidfile)
    if [ -n "$old" ] && [ "$old" != "$$" ] && is_supervisor "$old"; then
        kill -TERM "$old" 2>/dev/null
        i=0
        while is_supervisor "$old" && [ "$i" -lt $((STOP_TIMEOUT + 5)) ]; do
            sleep 1
            i=$((i + 1))
        done
        if is_supervisor "$old"; then
            kill -KILL "$old" 2>/dev/null
            sleep 1
        fi
    fi
    if [ "$(read_pidfile)" = "$old" ]; then
        rm -f "$PIDFILE"
    fi
}

# Wait until daemon pid $1 has really exited; return its exit status. Android's mksh also returns from
# `wait` when the child is only stopped (SIGSTOP, a debugger), with status 128 and the child still alive.
# Treating that as an exit started a second daemon next to the paused one, and both opened the motor port
# (seen on a Tonal V1). So while the pid is still alive, wait again.
wait_for_exit() {
    while :; do
        wait "$1"
        st=$?
        if kill -0 "$1" 2>/dev/null; then
            sleep 1
            continue
        fi
        return "$st"
    done
}

child=""

# SIGTERM / SIGINT: stop the daemon (SIGTERM so it disengages, SIGKILL after STOP_TIMEOUT s), then exit.
on_signal() {
    if [ -n "$child" ]; then
        log INFO "stop requested; sending SIGTERM to daemon pid $child"
        kill -TERM "$child" 2>/dev/null
        (sleep "$STOP_TIMEOUT"; kill -KILL "$child" 2>/dev/null) &
        killer=$!
        wait_for_exit "$child"
        status=$?
        kill "$killer" 2>/dev/null
        log INFO "daemon pid $child stopped ($(describe_status "$status"))"
    fi
    clear_pidfile
    log INFO "supervisor pid $$ stopped; the daemon will not be restarted"
    exit 0
}

run() {
    stop_supervisor
    echo "$$" > "$PIDFILE"
    rm -f "$STOPFILE"
    # HUP is left alone: start-daemon.sh starts us with nohup, so the end of an adb session doesn't stop us.
    trap on_signal TERM INT
    if ! cd "$DAEMON_DIR"; then
        log CRITICAL "cannot cd to $DAEMON_DIR; supervisor exiting"
        clear_pidfile
        exit 1
    fi
    log INFO "supervisor pid $$ started (restart after ${RESTART_DELAY} s, give up after ${RESTART_MAX} restarts in ${RESTART_WINDOW} s)"
    # Tells the daemon that this process restarts it: its loop-stall watchdog ends a stalled
    # daemon only while this is its parent and the stop file is absent
    # (LoopStallWatchdog.restart_blocker() in src/motor_bridge.py).
    SWONAL_SUPERVISED=1
    SWONAL_SUPERVISOR_PID=$$
    SWONAL_SUPERVISOR_STOPFILE=$STOPFILE
    export SWONAL_SUPERVISED SWONAL_SUPERVISOR_PID SWONAL_SUPERVISOR_STOPFILE
    window_start=$(now)
    restarts=0
    while :; do
        rotate_log
        # $DAEMON_CMD is split into words on purpose (default: python3 -m src.main).
        $DAEMON_CMD >> "$LOG" 2>&1 < /dev/null &
        child=$!
        log INFO "daemon started (pid $child)"
        wait_for_exit "$child"
        status=$?
        child=""
        if [ -e "$STOPFILE" ]; then
            log INFO "daemon exited ($(describe_status "$status")); stop file $STOPFILE present, not restarting"
            clear_pidfile
            exit 0
        fi
        if stock_owns_motor; then
            log WARNING "daemon exited ($(describe_status "$status")); not restarting it: $STOCK_SERVICE is enabled, so Stock Tonal owns the motor. To start the daemon again run start-daemon.sh (98-swonal-daemon.sh) or reboot."
            clear_pidfile
            exit 0
        fi
        t=$(now)
        if [ $((t - window_start)) -ge "$RESTART_WINDOW" ]; then
            window_start=$t
            restarts=0
        fi
        restarts=$((restarts + 1))
        if [ "$restarts" -gt "$RESTART_MAX" ]; then
            log CRITICAL "daemon exited ($(describe_status "$status")) $restarts times within ${RESTART_WINDOW} s; giving up. Nothing will restart it: read this log, fix the cause, then run start-daemon.sh or reboot."
            clear_pidfile
            exit 1
        fi
        log WARNING "daemon exited ($(describe_status "$status")); restarting in ${RESTART_DELAY} s (restart $restarts of ${RESTART_MAX} allowed in ${RESTART_WINDOW} s)"
        sleep "$RESTART_DELAY"
    done
}

case "${1:-run}" in
    run)
        run
        ;;
    stop)
        stop_supervisor
        ;;
    status)
        pid=$(read_pidfile)
        if is_supervisor "$pid"; then
            echo "$pid"
        else
            echo "not running"
            exit 1
        fi
        ;;
    *)
        echo "usage: $0 [run|stop|status]" >&2
        exit 2
        ;;
esac
