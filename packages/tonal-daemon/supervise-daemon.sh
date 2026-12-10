#!/system/bin/sh
# tonal-daemon supervisor: runs the daemon and starts it again if it exits.
#
# Why: when the daemon process dies (crash, OOM kill, `kill -9`), the motor board keeps the last
# resistance it was given, and nothing on the Android side can turn it off. Every daemon start
# turns resistance off first, so restarting the daemon bounds that to a few seconds (a daemon that
# had come up is always restarted after RESTART_DELAY).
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
# /data/swonal/supervisor.stop): the loop then exits the next time the daemon exits, or at the end
# of a restart delay if the daemon is already down.
#
# It never gives up: a daemon that keeps failing to start is retried with a growing delay instead.
# The first restart comes RESTART_DELAY seconds after an exit. Each further restart doubles the
# delay, up to RESTART_DELAY_MAX seconds, as long as each daemon exits before it came up (a quick
# exit). Reaching the cap is logged as CRITICAL in the daemon log, once per series. A daemon came up
# when it started serving (uvicorn's "Uvicorn running on ..." line in its log, written after the
# app's startup, including the motor bring-up, and after its port is open) or when it ran
# RESTART_WINDOW seconds or more; its exit starts again at RESTART_DELAY, however short the run.
# A daemon start turns resistance off before anything else, so a retry never engages weight; the
# delay keeps a daemon that cannot start from hammering the motor board.
#
# No restart while Stock Tonal owns the motor: a daemon start always opens the motor port, so if the
# stock motor service (com.riptlabs.mcb.service) is enabled when the daemon exits (the kiosk switched
# to Stock Tonal, or "Take over motor on boot" is off), or at the end of a grown restart delay, the
# supervisor logs it and exits, as the daemon would have stayed down before. In Swonal (Custom)
# mode that service is disabled.
#
# The SWONAL_* variables exist for the tests; on the Tonal the defaults are used.

# $1 if it is a whole number of seconds (0..99999), else $2. Shell arithmetic is integer-only:
# 0.5 or 08 in $(( )) is an error that ends the supervisor under dash.
whole_seconds() {
    case "$1" in
        '' | *[!0-9]* | 0?* | ??????*) echo "$2" ;;
        *) echo "$1" ;;
    esac
}

DAEMON_DIR="${SWONAL_DAEMON_DIR:-/data/swonal/packages/tonal-daemon}"
LOG="${SWONAL_DAEMON_LOG:-/data/swonal/daemon.log}"
PIDFILE="${SWONAL_SUPERVISOR_PIDFILE:-/data/swonal/supervisor.pid}"
STOPFILE="${SWONAL_SUPERVISOR_STOPFILE:-/data/swonal/supervisor.stop}"
DAEMON_CMD="${SWONAL_DAEMON_CMD:-python3 -m src.main}"
RESTART_DELAY=$(whole_seconds "${SWONAL_RESTART_DELAY:-}" 2)
RESTART_DELAY_MAX=$(whole_seconds "${SWONAL_RESTART_DELAY_MAX:-}" 60)
# A run this long counts as having come up even when the started line can't be found (the disk was
# full, the log was replaced during the run, or uvicorn worded it differently): on the Tonal the
# daemon starts within a few seconds.
RESTART_WINDOW=$(whole_seconds "${SWONAL_RESTART_WINDOW:-}" 15)
if [ "$RESTART_WINDOW" -lt 1 ]; then
    RESTART_WINDOW=1
fi
# The cap is at least 1 s (so a 0 s base still backs off) and never below the base delay.
if [ "$RESTART_DELAY_MAX" -lt 1 ]; then
    RESTART_DELAY_MAX=1
fi
if [ "$RESTART_DELAY_MAX" -lt "$RESTART_DELAY" ]; then
    RESTART_DELAY_MAX=$RESTART_DELAY
fi
STOP_TIMEOUT="${SWONAL_STOP_TIMEOUT:-15}"
LOG_MAX_BYTES="${SWONAL_LOG_MAX_BYTES:-5242880}"
PM="${SWONAL_PM:-pm}"
STOCK_SERVICE="com.riptlabs.mcb.service"
# Logged by uvicorn once the daemon serves on its port; see came_up.
STARTED_LINE="Uvicorn running on "

log() {
    echo "$(date '+%Y-%m-%d %H:%M:%S') [$1] tonal-daemon.supervisor: $2" >> "$LOG"
}

# Whole seconds for measuring how long a run lasted: the time since boot when /proc/uptime is
# readable (the Tonal's wall clock can jump when it is set from the network after boot), else the
# wall clock.
now() {
    if { read -r up < /proc/uptime; } 2>/dev/null && [ -n "$up" ]; then
        echo "${up%%.*}"
    else
        date +%s 2>/dev/null || echo 0
    fi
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
sleeper=""

# SIGTERM / SIGINT: stop the daemon (SIGTERM so it disengages, SIGKILL after STOP_TIMEOUT s), then exit.
on_signal() {
    if [ -n "$sleeper" ]; then
        kill "$sleeper" 2>/dev/null
    fi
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

# No restart once the stop file exists. $1: the daemon's last exit status.
exit_if_stop_file() {
    if [ -e "$STOPFILE" ]; then
        log INFO "daemon exited ($(describe_status "$1")); stop file $STOPFILE present, not restarting"
        clear_pidfile
        exit 0
    fi
}

# No restart while Stock Tonal owns the motor. $1: the daemon's last exit status.
exit_if_stock_owns_motor() {
    if stock_owns_motor; then
        log WARNING "daemon exited ($(describe_status "$1")); not restarting it: $STOCK_SERVICE is enabled, so Stock Tonal owns the motor. To start the daemon again run start-daemon.sh (98-swonal-daemon.sh) or reboot."
        clear_pidfile
        exit 0
    fi
}

# Number of lines in the log (0 if it can't be read), so came_up can look only at what follows.
log_lines() {
    n=$(wc -l < "$LOG" 2>/dev/null | tr -d ' ')
    case "$n" in
        '' | *[!0-9]*) echo 0 ;;
        *) echo "$n" ;;
    esac
}

# True if the daemon that just exited came up: it ran $1 s, and the log had $2 lines before it
# started. uvicorn logs STARTED_LINE once the app's startup (the motor bring-up, which turns
# resistance off first, or leaves the motor in FAULT) has finished and its port is open, so apps
# could connect and engage weight. A daemon whose startup or port bind failed never logs it, so it
# counts as a quick exit. The log is only rotated before a start, so the daemon's lines follow
# line $2.
came_up() {
    [ "$1" -ge "$RESTART_WINDOW" ] && return 0
    tail -n "+$(($2 + 1))" "$LOG" 2>/dev/null | grep -q -F "$STARTED_LINE"
}

# Set $delay for the next restart; $1 is 1 if the daemon that exited came up, else 0. $restarts
# counts the restarts since a daemon last came up or since the supervisor started: the first one
# waits RESTART_DELAY, each further one doubles the delay (at least 1 s), up to RESTART_DELAY_MAX.
# $quick_exits counts the quick exits in a row, for the log. $cap_reached is 1 when this restart is
# the first of the series to reach the cap.
next_delay() {
    if [ "$1" -eq 1 ]; then
        restarts=0
        quick_exits=0
    else
        quick_exits=$((quick_exits + 1))
    fi
    restarts=$((restarts + 1))
    cap_reached=0
    if [ "$restarts" -eq 1 ]; then
        delay=$RESTART_DELAY
        at_cap=0
        return
    fi
    delay=$((delay * 2))
    if [ "$delay" -lt 1 ]; then
        delay=1
    fi
    if [ "$delay" -ge "$RESTART_DELAY_MAX" ]; then
        delay=$RESTART_DELAY_MAX
        if [ "$at_cap" -eq 0 ]; then
            at_cap=1
            cap_reached=1
        fi
    fi
}

# Wait $1 s before the next start. The sleep runs in the background so a SIGTERM (stop) is handled
# at once instead of after up to RESTART_DELAY_MAX s.
backoff() {
    sleep "$1" &
    sleeper=$!
    wait_for_exit "$sleeper"
    sleeper=""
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
    log INFO "supervisor pid $$ started (restart after ${RESTART_DELAY} s, doubled after each further exit before the daemon came up, up to ${RESTART_DELAY_MAX} s)"
    # Tells the daemon that this process restarts it: its loop-stall watchdog ends a stalled
    # daemon only while this is still its parent
    # (LoopStallWatchdog.restart_blocker() in src/motor_bridge.py).
    SWONAL_SUPERVISED=1
    SWONAL_SUPERVISOR_PID=$$
    export SWONAL_SUPERVISED SWONAL_SUPERVISOR_PID
    restarts=0
    quick_exits=0
    while :; do
        rotate_log
        lines_before=$(log_lines)
        started=$(now)
        # $DAEMON_CMD is split into words on purpose (default: python3 -m src.main).
        $DAEMON_CMD >> "$LOG" 2>&1 < /dev/null &
        child=$!
        log INFO "daemon started (pid $child)"
        wait_for_exit "$child"
        status=$?
        child=""
        ran=$(($(now) - started))
        if [ "$ran" -lt 0 ]; then
            ran=0
        fi
        exit_if_stop_file "$status"
        exit_if_stock_owns_motor "$status"
        if came_up "$ran" "$lines_before"; then
            next_delay 1
        else
            next_delay 0
        fi
        if [ "$quick_exits" -gt 1 ]; then
            log WARNING "daemon exited ($(describe_status "$status")) after ${ran} s; restarting in ${delay} s ($quick_exits quick exits in a row)"
        else
            log WARNING "daemon exited ($(describe_status "$status")) after ${ran} s; restarting in ${delay} s"
        fi
        if [ "$cap_reached" -eq 1 ]; then
            log CRITICAL "daemon keeps exiting before it comes up ($quick_exits times in a row); restarting it every ${RESTART_DELAY_MAX} s until it stays up. Read this log for the cause; once it is fixed the next restart brings the daemon back."
        fi
        backoff "$delay"
        # A grown delay can be a minute: look again, so a stop file or a switch to Stock Tonal made
        # meanwhile is honoured. The stock check runs pm, which is slow on the Tonal, so it is not
        # repeated after the first restart's delay: a single crash restarts as fast as before.
        exit_if_stop_file "$status"
        if [ "$restarts" -gt 1 ]; then
            exit_if_stock_owns_motor "$status"
        fi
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
