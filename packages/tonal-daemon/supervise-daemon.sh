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
# Out of the low-memory killer's reach: at start the supervisor sets its oom_score_adj to -1000
# (never killed for memory), and each daemon it starts to -800. When the motor board is holding
# resistance, a daemon killed for memory leaves it held until the restart. Android's low-memory
# killer only takes processes at 0 or above, so it leaves both alone; the kernel's OOM killer, the
# last resort when memory runs out, can still take a daemon once a leak has it holding most of the
# memory, and the supervisor then restarts it. The daemon sets the librespot player it starts back
# to 0, so music can still be killed. If the supervisor's value can't be set (not root, an old
# kernel), that is logged once, the daemon keeps the value it inherits, and the supervisor runs as
# before. If a daemon's -800 can't be set, that is logged at that start and the daemon runs at
# -1000, out of the kernel OOM killer's reach too.
#
# Logs kept in bounds while the daemon runs: every LOG_TRIM_INTERVAL seconds, a log over
# LOG_MAX_BYTES (5 MB) is cut to its last LOG_KEEP_LINES (2000) lines, in place (see trim_log):
# librespot's log (written by the daemon) from the start of a run, the daemon log once the run has
# lasted RESTART_WINDOW seconds (see trim_while_running). daemon.log is also cut before each start,
# as before, unless an earlier run's trimmer may still be trimming it.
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

# $1 if it is a whole number (0..999999999), else $2: for byte and line counts.
whole_count() {
    case "$1" in
        '' | *[!0-9]* | 0?* | ??????????*) echo "$2" ;;
        *) echo "$1" ;;
    esac
}

# $1 if it is an oom_score_adj of 0..1000, else $2. The SWONAL_*OOM_SCORE_ADJ variables (tests
# only) may set only these: values a process without root can usually raise its own to, unlike the
# negative defaults.
oom_value() {
    case "$1" in
        [0-9] | [1-9][0-9] | [1-9][0-9][0-9] | 1000) echo "$1" ;;
        *) echo "$2" ;;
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
LOG_MAX_BYTES=$(whole_count "${SWONAL_LOG_MAX_BYTES:-}" 5242880)
LOG_KEEP_LINES=$(whole_count "${SWONAL_LOG_KEEP_LINES:-}" 2000)
if [ "$LOG_KEEP_LINES" -lt 1 ]; then
    LOG_KEEP_LINES=1
fi
LOG_TRIM_INTERVAL=$(whole_seconds "${SWONAL_LOG_TRIM_INTERVAL:-}" 60)
if [ "$LOG_TRIM_INTERVAL" -lt 1 ]; then
    LOG_TRIM_INTERVAL=1
fi
# Written by the daemon (LibrespotBridge, its log_path default), which keeps it open for append
# while librespot runs.
LIBRESPOT_LOG="${SWONAL_LIBRESPOT_LOG:-/data/local/swonal-librespot.log}"
OOM_SCORE_ADJ_FILE="${SWONAL_OOM_SCORE_ADJ_FILE:-/proc/$$/oom_score_adj}"
# The lowest value: no low-memory killer ever picks the supervisor.
OOM_SCORE_ADJ=$(oom_value "${SWONAL_OOM_SCORE_ADJ:-}" -1000)
# Written by each daemon's own process before it runs $DAEMON_CMD, so /proc/self is the daemon.
DAEMON_OOM_SCORE_ADJ_FILE="${SWONAL_DAEMON_OOM_SCORE_ADJ_FILE:-/proc/self/oom_score_adj}"
# Below 0, so Android's low-memory killer leaves the daemon alone, but above -1000, so the kernel's
# OOM killer can still take a daemon once a leak has it holding most of the memory.
DAEMON_OOM_SCORE_ADJ=$(oom_value "${SWONAL_DAEMON_OOM_SCORE_ADJ:-}" -800)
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

# If log file $1 is over LOG_MAX_BYTES, keep only its last LOG_KEEP_LINES lines (the rule
# start-daemon.sh always used: the last 2000 lines once it passes 5 MB). A log whose kept lines
# alone are over the limit (very long lines) is rewritten at every check; nothing writes such
# lines. In place, never with mv: the daemon writes its logs through file descriptors opened for
# append, and after a mv it would go on writing to the old file, gone from the directory but still
# filling /data. Like logrotate's
# copytruncate it can't be exact while the daemon writes: a line written between tail's read and
# the truncation is lost. The file is emptied and the kept lines appended (not copied over it), so
# a line written during the copy is kept, before the kept lines or between two of cat's writes.
# `true`, not `:`, empties it: a failed redirection on a special builtin like `:` ends a POSIX
# shell. In the trimmer, a stop that came before or while tail copied leaves the log as it is
# (trim_stop).
# If the kept lines can't be appended back once the log is emptied, they are kept in $1.kept (the
# temporary copy renamed, so the next trim's copy can't overwrite it) and that is logged.
trim_log() {
    [ -f "$1" ] || return 0
    size=$(wc -c < "$1" 2>/dev/null | tr -d ' ')
    case "$size" in
        '' | *[!0-9]*) return 0 ;;
    esac
    [ "$size" -gt "$LOG_MAX_BYTES" ] || return 0
    if [ "${trim_stop:-0}" -eq 1 ]; then
        return 0
    fi
    if ! tail -n "$LOG_KEEP_LINES" "$1" > "$1.tmp" 2>/dev/null \
        || [ "${trim_stop:-0}" -eq 1 ] \
        || ! { true > "$1"; } 2>/dev/null; then
        rm -f "$1.tmp"
        return 0
    fi
    if cat "$1.tmp" >> "$1" 2>/dev/null; then
        rm -f "$1.tmp"
        log INFO "trimmed $1 to its last $LOG_KEEP_LINES lines (it was $size bytes)"
        return 0
    fi
    kept="$1.tmp"
    if mv -f "$1.tmp" "$1.kept" 2>/dev/null; then
        kept="$1.kept"
    fi
    log WARNING "could not copy the last $LOG_KEEP_LINES lines of $1 back after emptying it; they are in $kept"
}

# Keep the supervisor out of the low-memory killer's reach. Logged once, at start; a failure (not
# root, no such file) changes nothing else, and start_daemon then leaves the daemon's value alone.
oom_protected=0
protect_from_oom_killer() {
    if { printf '%s\n' "$OOM_SCORE_ADJ" > "$OOM_SCORE_ADJ_FILE"; } 2>/dev/null; then
        oom_protected=1
        log INFO "oom_score_adj set to $OOM_SCORE_ADJ for the supervisor; each daemon it starts will set $DAEMON_OOM_SCORE_ADJ, so Android's low-memory killer leaves them alone"
    else
        log WARNING "could not set oom_score_adj to $OOM_SCORE_ADJ ($OOM_SCORE_ADJ_FILE); the low-memory killer may kill the daemon, which is then restarted"
    fi
}

# Start the daemon in the background; its pid is in $child. The subshell gives itself the daemon's
# oom_score_adj and then becomes the daemon (exec), so the daemon never runs at the supervisor's
# -1000. Raising the value needs no root, so once the supervisor's own value is set this works. If
# it can't be set, that is logged at this start and the daemon keeps -1000: still safe from the
# low-memory killer, but a leaking daemon is then never the one the kernel kills.
start_daemon() {
    (
        if [ "$oom_protected" -eq 1 ] \
            && ! { printf '%s\n' "$DAEMON_OOM_SCORE_ADJ" > "$DAEMON_OOM_SCORE_ADJ_FILE"; } 2>/dev/null; then
            log WARNING "could not set the daemon's oom_score_adj to $DAEMON_OOM_SCORE_ADJ ($DAEMON_OOM_SCORE_ADJ_FILE); it keeps $OOM_SCORE_ADJ"
        fi
        # $DAEMON_CMD is split into words on purpose (default: python3 -m src.main).
        # shellcheck disable=SC2086
        exec $DAEMON_CMD
    ) >> "$LOG" 2>&1 < /dev/null &
    child=$!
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
trimmer=""
# Trimmers already told to stop that may still be finishing a trim, reaped once they have ended:
# "pid", or "pid:log" for one whose run had reached RESTART_WINDOW, so it may be trimming daemon.log.
trimmers_left=""
# 1 for a run started while a "pid:log" trimmer was still running (see came_up).
log_unsure=0

# SIGTERM / SIGINT: stop the daemon (SIGTERM so it disengages, SIGKILL after STOP_TIMEOUT s), then
# the trimmers, and wait for them (wait_trimmers: the daemon is already down); then exit.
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
    wait_trimmers
    clear_pidfile
    log INFO "supervisor pid $$ stopped; the daemon will not be restarted"
    exit 0
}

# No restart once the stop file exists. $1: the daemon's last exit status.
exit_if_stop_file() {
    if [ -e "$STOPFILE" ]; then
        log INFO "daemon exited ($(describe_status "$1")); stop file $STOPFILE present, not restarting"
        wait_trimmers
        clear_pidfile
        exit 0
    fi
}

# No restart while Stock Tonal owns the motor. $1: the daemon's last exit status.
exit_if_stock_owns_motor() {
    if stock_owns_motor; then
        log WARNING "daemon exited ($(describe_status "$1")); not restarting it: $STOCK_SERVICE is enabled, so Stock Tonal owns the motor. To start the daemon again run start-daemon.sh (98-swonal-daemon.sh) or reboot."
        wait_trimmers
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
# counts as a quick exit. The log is not trimmed during a run until it has lasted RESTART_WINDOW s
# (see trim_while_running), so in a shorter run the daemon's lines follow line $2.
came_up() {
    [ "$1" -ge "$RESTART_WINDOW" ] && return 0
    # An earlier trimmer may have moved this run's lines either way (see trim_while_running): count it
    # as having come up, so the error can only give the base delay, never a grown one.
    [ "$log_unsure" -eq 1 ] && return 0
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

# The trimmer: runs in the background while a daemon runs (started by start_trimmer). Every
# LOG_TRIM_INTERVAL s it trims the logs. It leaves daemon.log alone until the run has lasted
# RESTART_WINDOW s (same clock and start time the supervisor uses for $ran): came_up looks for the
# started line after line $lines_before, and a trim moves lines up, so before then it could hide a
# daemon that came up. A trim only moves lines up, so it never makes an older run's started line
# look like this run's; from RESTART_WINDOW s on, the run counts as having come up anyway.
# SIGTERM (stop_trimmer, once its daemon has exited) ends it. A restart doesn't wait for it, so it
# never waits for the trimmer's log I/O. A trim in progress finishes, unless it has not yet emptied
# the log (still in tail), in which case trim_log leaves that log alone; no further trim starts. The trimmer checks the run's
# age and then trim_stop before a daemon.log trim, so a trim that starts after the daemon's exit
# was decided before the SIGTERM, before $ran was measured: that run counts as having come up.
# The trap kills the sleep, so the wait returns at once. With SIGKILL: a sleep forked a moment
# before has not yet run `sleep`, and is still a copy of the trimmer whose TERM trap would catch a
# SIGTERM and lose it (seen under dash), leaving the trimmer in a 60 s wait. (A TERM just after
# `wait` reaped a sleep that ended by itself would signal its freed pid; reusing it needs a full
# pid wrap within microseconds.)
# A trimmer started while an earlier one is still finishing (in $trimmers_left, copied at the fork)
# trims nothing until that one has ended, so two never trim at once.
# A SIGTERM that arrives before the trap is set is lost under dash, mksh and BusyBox ash: the
# signal handler inherited from the supervisor catches it (on_signal does not run), and the
# subshell drops it when it resets that trap. stop_trimmer only sends it once the daemon has exited
# and been reaped, so right after setting the trap the trimmer checks for its daemon: one that is
# gone means that signal may have been lost, and the trimmer exits at once. It also ends once its
# supervisor is gone (SIGKILL can't be trapped). While the pidfile names another supervisor (or
# none) it trims nothing, so it never trims next to that one's run, but it stays until SIGTERM, so
# its pid can't be reused before stop_trimmer signals it. (In the at-once exit above that pid may
# already be free when stop_trimmer signals it, microseconds later.)
# A trim of daemon.log still under way when the next daemon starts (I/O stalled for longer than the
# restart delay) can move that run's lines either way: its truncation can erase that run's started
# line, its copy-back can add older ones after $lines_before. So a run started while such a trimmer
# ("pid:log") is still running counts as having come up (log_unsure, see came_up): a daemon that may
# hold weight never gets a grown delay for it.
trim_while_running() {
    trim_stop=0
    trim_sleep=""
    trap 'trim_stop=1; if [ -n "$trim_sleep" ]; then kill -KILL "$trim_sleep" 2>/dev/null; fi' TERM
    if ! kill -0 "$child" 2>/dev/null; then
        exit 0
    fi
    while :; do
        sleep "$LOG_TRIM_INTERVAL" &
        trim_sleep=$!
        if [ "$trim_stop" -eq 0 ]; then
            wait "$trim_sleep"
        else
            # SIGTERM came before $trim_sleep was set, so the trap could not kill this sleep.
            kill -KILL "$trim_sleep" 2>/dev/null
        fi
        trim_sleep=""
        if [ "$trim_stop" -eq 1 ] || ! kill -0 "$$" 2>/dev/null; then
            exit 0
        fi
        if [ "$(read_pidfile)" != "$$" ] || ! earlier_trimmers_done; then
            continue
        fi
        # The age first, then trim_stop: see above.
        if [ $(($(now) - started)) -ge "$RESTART_WINDOW" ] && [ "$trim_stop" -eq 0 ]; then
            trim_log "$LOG"
        fi
        if [ "$trim_stop" -eq 0 ]; then
            trim_log "$LIBRESPOT_LOG"
        fi
    done
}

# In the trimmer: true once none of the trimmers in $trimmers_left (its copy) is still running.
earlier_trimmers_done() {
    still=""
    for t in $trimmers_left; do
        if child_running "${t%%:*}"; then
            still="$still $t"
        fi
    done
    trimmers_left=$still
    [ -z "$still" ]
}

# True if $1 is a child of the supervisor ($$, also in its subshells) that has not exited. A
# zombie has exited; a freed pid taken by a process that is not the supervisor's child has another
# parent (one taken by another child of the supervisor counts as running: that only holds trimming
# back). Without /proc/$1/stat (not on Linux), kill -0 decides, and a zombie counts as running
# until the shell reaps it (most shells reap children as they exit): until then trimming, and for a
# "pid:log" trimmer the pre-start trim, stay held back, never the restart.
child_running() {
    if { read -r stat < "/proc/$1/stat"; } 2>/dev/null; then
        # "pid (comm) state ppid ...": comm may itself contain ") ".
        # shellcheck disable=SC2086
        set -- ${stat##*") "}
        [ "$2" = "$$" ] || return 1
        case "$1" in
            Z | X | x) return 1 ;;
        esac
        return 0
    fi
    kill -0 "$1" 2>/dev/null
}

# A stop handled between the fork and trimmer=$! leaves this trimmer unsignalled: it trims nothing
# once on_signal has cleared the pidfile, and ends within LOG_TRIM_INTERVAL s, its supervisor gone.
start_trimmer() {
    trim_while_running &
    trimmer=$!
}

# Tell the run's trimmer to stop, without waiting for it: it goes to $trimmers_left, and is reaped
# once it has ended (here, before each start, or on stop). Only called once the daemon has exited
# and been reaped (see trim_while_running). The run's age is taken after the SIGTERM: a trimmer
# decides on a daemon.log trim before its trap runs, so at an age no greater than this one, and a
# run still younger than RESTART_WINDOW here had a trimmer that never trims daemon.log.
stop_trimmer() {
    if [ -n "$trimmer" ]; then
        kill -TERM "$trimmer" 2>/dev/null
        if [ $(($(now) - started)) -ge "$RESTART_WINDOW" ]; then
            trimmers_left="$trimmers_left $trimmer:log"
        else
            trimmers_left="$trimmers_left $trimmer"
        fi
        trimmer=""
    fi
    reap_trimmers
}

# Reap the stopped trimmers that have ended; one still running is left for later, never waited for.
reap_trimmers() {
    left=""
    for t in $trimmers_left; do
        if child_running "${t%%:*}"; then
            left="$left $t"
        else
            wait "${t%%:*}" 2>/dev/null
        fi
    done
    trimmers_left=$left
}

# Stop the trimmers and wait for them all, for an exit (stop, stop file, Stock Tonal): no restart
# follows, so this may wait for log I/O, and no trimmer is left to trim next to a later supervisor.
wait_trimmers() {
    stop_trimmer
    for t in $trimmers_left; do
        wait "${t%%:*}" 2>/dev/null
    done
    trimmers_left=""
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
    protect_from_oom_killer
    restarts=0
    quick_exits=0
    while :; do
        # Not while an earlier trimmer may still be trimming daemon.log ("pid:log"): that trim is left
        # to finish, the next check trims it if needed, and the run counts as having come up.
        # In a foreground subshell: the shell runs on_signal for a stop only once the subshell has
        # finished, instead of between the trim's steps, which would leave daemon.log emptied with its
        # kept lines only in daemon.log.tmp. The subshell ignores SIGTERM and SIGINT itself, for a
        # signal sent to the whole process group.
        reap_trimmers
        case "$trimmers_left" in
            *:log*)
                log_unsure=1
                ;;
            *)
                log_unsure=0
                (
                    trap '' TERM INT
                    trim_log "$LOG"
                )
                ;;
        esac
        lines_before=$(log_lines)
        started=$(now)
        start_daemon
        log INFO "daemon started (pid $child)"
        start_trimmer
        wait_for_exit "$child"
        status=$?
        child=""
        # Before $ran is measured: a trim of daemon.log in this run was decided at RESTART_WINDOW s
        # or later by the same clock, before this SIGTERM, so the run then counts as having come up,
        # whatever the trim did to its lines. Not waited for (see stop_trimmer); the exits below
        # (stop file, Stock Tonal) do wait for every trimmer.
        stop_trimmer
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
