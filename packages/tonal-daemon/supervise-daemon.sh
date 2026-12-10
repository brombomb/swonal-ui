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
# Only positive evidence makes a quick exit: an exit the log can't vouch for (unreadable, or
# without the supervisor's own start line for that run) also starts again at RESTART_DELAY.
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
# as before, unless an earlier run's trimmer may still be trimming it or another trim holds its
# trim lock. Nothing is trimmed while a trimmer an earlier supervisor left is still running (see
# stop_old_trimmers); every start logs a WARNING meanwhile.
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
# The supervisor's trimmers that may still be running, "PID STARTTIME BOOTID" a line (see
# save_trimmers).
TRIMMERS_FILE="$PIDFILE.trimmers"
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
# shell. A stop (the trimmer's trim_stop), or a supervisor that is gone, before the truncation
# leaves the log as it is, at once (trim_may_go_on); once the log is emptied, the trim finishes.
# One trim at a time per log, whichever supervisor or trimmer runs it: the trim lock (see
# take_trim_lock) is held from before tail to after the copy back. A trim that can't take it (held
# by a live trim, or its owner line can't be written) leaves the log alone and returns 3; the next
# check trims it. The copy is $1.tmp.PID, PID being the trimming process, so two trims never share
# one.
# If the kept lines can't be appended back once the log is emptied, they are kept in $1.kept.PID
# (the copy renamed) and that is logged.
trim_log() {
    [ -f "$1" ] || return 0
    size=$(wc -c < "$1" 2>/dev/null | tr -d ' ')
    case "$size" in
        '' | *[!0-9]*) return 0 ;;
    esac
    [ "$size" -gt "$LOG_MAX_BYTES" ] || return 0
    trim_may_go_on || return 0
    take_trim_lock "$1"
    if [ $? -eq 1 ]; then
        return 3
    fi
    if ! trim_may_go_on; then
        release_trim_lock "$1"
        return 0
    fi
    tmp="$1.tmp.$trim_pid"
    # tail runs in the background, so a stop (the trimmer's TERM trap SIGKILLs it) ends the wait
    # for it at once, and the log is left as it is. A tail in uninterruptible I/O (D state) dies only
    # once that I/O ends: it is waited for, never left behind. From the truncation on, the trim
    # always finishes: copy back, then release.
    tail -n "$LOG_KEEP_LINES" "$1" > "$tmp" 2>/dev/null &
    trim_tail=$!
    if [ "${trim_stop:-0}" -eq 1 ]; then
        kill -KILL "$trim_tail" 2>/dev/null
    fi
    wait "$trim_tail"
    tail_status=$?
    if [ "$tail_status" -gt 128 ]; then
        # The wait may have been cut short by the trap, which has SIGKILLed tail: reap it.
        wait "$trim_tail" 2>/dev/null
    fi
    trim_tail=""
    if [ "$tail_status" -ne 0 ] || ! trim_may_go_on || ! { true > "$1"; } 2>/dev/null; then
        rm -f "$tmp"
        release_trim_lock "$1"
        return 0
    fi
    if cat "$tmp" >> "$1" 2>/dev/null; then
        rm -f "$tmp"
        release_trim_lock "$1"
        log INFO "trimmed $1 to its last $LOG_KEEP_LINES lines (it was $size bytes)"
        return 0
    fi
    keep_copy "$1" "$trim_pid" "could not copy the last $LOG_KEEP_LINES lines of $1 back after emptying it"
    release_trim_lock "$1"
    return 0
}

# Keep $1.tmp.$2, the copy of $1's kept lines made by process $2, as $1.kept.$2, or
# $1.kept.$2.N if that is taken (so nothing overwrites it, and no later trim's copy either), and
# log a WARNING that starts with $3 and names it.
keep_copy() {
    kept="$1.tmp.$2"
    dest="$1.kept.$2"
    n=0
    while [ -e "$dest" ]; do
        n=$((n + 1))
        dest="$1.kept.$2.$n"
    done
    if mv -f "$1.tmp.$2" "$dest" 2>/dev/null; then
        kept=$dest
    fi
    log WARNING "$3; they are in $kept"
}

# The trim lock of log $1: the file $1.trimlock, holding "PID STARTTIME BOOTID" of the trimming
# process. It is first written as $1.trimlock.PID and then linked to $1.trimlock: ln is atomic,
# so one process gets the lock, and the lock never exists without its owner (a lock directory's
# owner file could only be written after it, and one left without it, by a kill or a power cut,
# couldn't be told from one about to get it). STARTTIME (field 22 of /proc/PID/stat) and BOOTID
# (the kernel's boot id) tell a reused pid, or a lock from before a reboot, from its holder; both
# are empty without /proc.
# The lock outlives a supervisor killed by a stop that timed out, so a trim it left behind keeps
# it until that trim is done; the next supervisor's trims leave that log alone (and retry at
# their next check) until then, never waiting. A lock whose holder is gone (see trim_lock_stale)
# is taken over, and that is logged; the gone trim's copy, if any, is kept as for a failed append
# (it may hold the only copy of the kept lines). The stale lock is removed only if it still holds
# what was judged stale, and a lock is released only by its holder. A supervisor trims nothing
# while a trimmer an earlier one recorded may still run (stop_old_trimmers), and runs its own trims
# one at a time, so takeovers don't race. Only a trim no trimmers file names (the pre-start trim, or
# a trimmer whose supervisor was killed before recording it) could, and it checks that its
# supervisor is still its parent right before the takeover's rm and ln. Nothing kills a trimmer's
# shell while its tail or cat goes on.
# Where no lock can be made ($1.trimlock is not a regular file, or ln fails with none there: no
# hard links), the log is trimmed without one, as before there was a lock, and a WARNING says so
# (once per log in a trimmer, at each start for the pre-start trim).
# Returns 0 with the lock, 1 without it (the trim must wait), 2 to trim without one. Sets
# trim_pid, trim_start and trim_boot (trim_self), stale_pid and trim_locked.
take_trim_lock() {
    trim_self
    trim_locked=0
    if [ -e "$1.trimlock" ] && [ ! -f "$1.trimlock" ]; then
        trim_lock_unavailable "$1" "$1.trimlock is not a regular file"
        return 2
    fi
    mine="$1.trimlock.$trim_pid"
    if ! { printf '%s %s %s\n' "$trim_pid" "$trim_start" "$trim_boot" > "$mine"; } 2>/dev/null; then
        rm -f "$mine"
        return 1
    fi
    if ! ln "$mine" "$1.trimlock" 2>/dev/null; then
        if [ ! -f "$mine" ]; then
            # Its owner line is gone (removed by another process): try again at the next check.
            return 1
        fi
        if [ ! -e "$1.trimlock" ] && ! ln "$mine" "$1.trimlock" 2>/dev/null && [ ! -e "$1.trimlock" ] \
            && [ -f "$mine" ]; then
            rm -f "$mine"
            trim_lock_unavailable "$1" "ln can't make $1.trimlock"
            return 2
        fi
        if [ ! -e "$1.trimlock" ] || [ "$(cat "$1.trimlock" 2>/dev/null)" != "$trim_pid $trim_start $trim_boot" ]; then
            if ! trim_lock_stale "$1"; then
                rm -f "$mine"
                return 1
            fi
            if [ -n "$stale_pid" ] && [ -f "$1.tmp.$stale_pid" ]; then
                keep_copy "$1" "$stale_pid" "a trim of $1 by pid $stale_pid did not finish; its copy of the kept lines may be the only one"
            fi
            # Checked again right before the takeover's rm and ln: a trim whose supervisor is gone
            # (one that no trimmers file names: see stop_old_trimmers) must not remove a lock its
            # successor has taken meanwhile.
            if ! trim_may_go_on; then
                rm -f "$mine"
                return 1
            fi
            if [ "$(cat "$1.trimlock" 2>/dev/null)" = "$owner" ]; then
                rm -f "$1.trimlock"
            fi
            if ! trim_may_go_on || ! ln "$mine" "$1.trimlock" 2>/dev/null; then
                rm -f "$mine"
                return 1
            fi
            log INFO "took over the trim lock of $1: the trim that held it${stale_pid:+ (pid $stale_pid)} is gone"
        fi
    fi
    rm -f "$mine"
    trim_locked=1
    return 0
}

# Release log $1's trim lock, if this process holds it.
release_trim_lock() {
    if [ "${trim_locked:-0}" -eq 1 ] \
        && [ "$(cat "$1.trimlock" 2>/dev/null)" = "$trim_pid $trim_start $trim_boot" ]; then
        rm -f "$1.trimlock"
    fi
    trim_locked=0
}

# Log, once per log in this process, that log $1 is trimmed without a lock: $2 says why.
trim_lock_warned=""
trim_lock_unavailable() {
    case "$trim_lock_warned " in
        *" $1 "*) return 0 ;;
    esac
    trim_lock_warned="$trim_lock_warned $1"
    log WARNING "cannot take the trim lock of $1 ($2); trimming it without one"
}

# trim_pid, trim_start and trim_boot for this process: a subshell's own pid is not $$. Read with
# the shell's own `read`, /proc/self is this process; without /proc, a child sh's $PPID is.
trim_self() {
    trim_start=""
    trim_boot=""
    if { read -r stat < /proc/self/stat; } 2>/dev/null; then
        trim_pid=${stat%% *}
        # shellcheck disable=SC2086
        set -- ${stat##*") "}
        trim_start=${20:-}
        { read -r trim_boot < /proc/sys/kernel/random/boot_id; } 2>/dev/null
    else
        trim_pid=$(exec sh -c 'echo "$PPID"')
    fi
}

# True if log $1's trim lock was left by a trim that is gone; stale_pid is then its pid (empty if
# the lock names none), and owner what the lock held. Gone: the lock is empty or names no pid (its
# data was lost, as in a power cut: a live lock always has its owner), or another boot, or its pid
# has exited (a zombie, or not there), or was reused (another start time, or none recorded). A
# lock that is no longer there is not stale: it was released, and the next check takes it.
# Without /proc/PID/stat, kill -0 decides.
trim_lock_stale() {
    stale_pid=""
    owner=$(cat "$1.trimlock" 2>/dev/null) || return 1
    # shellcheck disable=SC2086
    set -- $owner
    case "${1:-}" in
        '' | *[!0-9]*) return 0 ;;
    esac
    owner_pid=$1
    owner_start=${2:-}
    owner_boot=${3:-}
    if [ -n "$owner_boot" ] && [ -n "$trim_boot" ] && [ "$owner_boot" != "$trim_boot" ]; then
        stale_pid=$owner_pid
        return 0
    fi
    if { read -r stat < "/proc/$owner_pid/stat"; } 2>/dev/null; then
        # shellcheck disable=SC2086
        set -- ${stat##*") "}
        case "$1" in
            Z | X | x) ;;
            *)
                if [ "${20:-}" = "$owner_start" ]; then
                    return 1
                fi
                ;;
        esac
    elif kill -0 "$owner_pid" 2>/dev/null; then
        return 1
    fi
    stale_pid=$owner_pid
    return 0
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
# 1 for a run started while a "pid:log" trimmer or a trimmer an earlier supervisor left was still
# running, or while a live trim held daemon.log's trim lock (see came_up).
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
#
# Only positive evidence counts a run as a quick exit, since that grows the delay while a daemon
# that did come up may hold weight: the supervisor's own "daemon started (pid $3)" line for this
# run is there after line $2, and uvicorn's line is not. If the log can't be read, or that line is
# missing (the log was cut or replaced during the run, or the supervisor could not write it), the
# run counts as having come up: the base delay. Not covered: a log that becomes unwritable after
# that line was written, before uvicorn's (for one, /data filling up between the two), reads as
# a quick exit.
came_up() {
    [ "$1" -ge "$RESTART_WINDOW" ] && return 0
    # An earlier trim may have moved this run's lines either way (see trim_while_running): count it
    # as having come up, so the error can only give the base delay, never a grown one.
    [ "$log_unsure" -eq 1 ] && return 0
    # The run's lines (a quick exit's are few) are read once, and tail's own status counts: a read
    # that fails, even after it has passed this run's start line, is unknown, so came up. (In a
    # pipeline, grep could find that line in what tail wrote before it failed, and the failure would
    # be lost.)
    run_lines=$(tail -n "+$(($2 + 1))" "$LOG" 2>/dev/null) || return 0
    case "$run_lines" in
        *"$STARTED_LINE"*)
            return 0
            ;;
        *"] tonal-daemon.supervisor: daemon started (pid $3)"*)
            return 1
            ;;
    esac
    return 0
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
# the log (still in tail), in which case trim_log leaves that log alone; no further trim starts.
# The trimmer checks the run's age and then trim_stop before a daemon.log trim, so a trim that
# starts after the daemon's exit was decided before the SIGTERM, before $ran was measured: that
# run counts as having come up.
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
    trim_tail=""
    trap 'trim_stop=1; if [ -n "$trim_sleep" ]; then kill -KILL "$trim_sleep" 2>/dev/null; fi; if [ -n "$trim_tail" ]; then kill -KILL "$trim_tail" 2>/dev/null; fi' TERM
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
        if [ "$trim_stop" -eq 1 ] || ! supervisor_alive; then
            exit 0
        fi
        if [ "$(read_pidfile)" != "$$" ] || ! old_trimmers_gone || ! earlier_trimmers_done; then
            continue
        fi
        # The age first, then trim_stop: see above.
        if [ $(($(now) - started)) -ge "$RESTART_WINDOW" ] && [ "$trim_stop" -eq 0 ]; then
            trim_log "$LOG"
        fi
        # Checked again: a trimmer whose supervisor was killed during the trim above starts no
        # further trim.
        if [ "$trim_stop" -eq 0 ] && supervisor_alive && [ "$(read_pidfile)" = "$$" ]; then
            trim_log "$LIBRESPOT_LOG"
        fi
    done
}

# Field 22 of /proc/$1/stat, the process's start time; nothing without it.
proc_start() {
    if { read -r stat < "/proc/$1/stat"; } 2>/dev/null; then
        # shellcheck disable=SC2086
        set -- ${stat##*") "}
        echo "${20:-}"
    fi
}

# True if pid $1 is still the process that started at $2 and has not exited. With /proc, only a
# matching start time counts (none recorded: never), so a reused pid is never taken for it;
# without /proc, kill -0 decides.
same_process() {
    sp_start=$2
    if { read -r stat < "/proc/$1/stat"; } 2>/dev/null; then
        # shellcheck disable=SC2086
        set -- ${stat##*") "}
        case "$1" in
            Z | X | x) return 1 ;;
        esac
        [ -n "$sp_start" ] && [ "${20:-}" = "$sp_start" ]
        return
    fi
    kill -0 "$1" 2>/dev/null
}

# This boot's id, or nothing without it.
boot_id() {
    if { read -r bi < /proc/sys/kernel/random/boot_id; } 2>/dev/null; then
        echo "$bi"
    fi
}

# Record the trimmers that may still be running, "PID STARTTIME BOOTID" a line, for the next
# supervisor: this one's (current and stopped) and those carried from an earlier one (see
# stop_old_trimmers). Written when a trimmer starts (after the daemon: never ahead of a restart),
# so it may still name trimmers that have ended, and removed on an exit that has waited for all of
# them.
save_trimmers() {
    st_boot=$(boot_id)
    {
        for t in $trimmer $trimmers_left; do
            echo "${t%%:*} $(proc_start "${t%%:*}") $st_boot"
        done
        for t in $old_trimmers; do
            echo "${t%%:*} ${t#*:} $st_boot"
        done
    } > "$TRIMMERS_FILE.tmp" 2>/dev/null && mv -f "$TRIMMERS_FILE.tmp" "$TRIMMERS_FILE" 2>/dev/null
}

# Before its first trim or start, a supervisor ends the trimmers an earlier one left: a supervisor
# killed by a stop that timed out leaves them. Each process the file names gets SIGTERM if it is
# still that trimmer: same boot, same start time (so a reused pid is never signalled; without /proc,
# kill -0 decides), and a supervise-daemon command line. A trimmer that has not emptied its log
# then ends at once, one that has ends once its copy back is done. Then at most 1 s for them to
# exit, not more: the first start must not wait on log I/O. One still running then (stalled I/O) is
# not killed, which would leave its tail or cat writing on: it is carried in $old_trimmers (and this
# supervisor's trimmers file), and while it runs, nothing is trimmed and every start logs a WARNING
# and counts as having come up (see run). The logs may then grow until it has ended, as they did
# before there was a trimmer. So a stale trim lock is only taken over, and leftover owner lines
# only removed, when no trimmer an earlier supervisor recorded can be running.
old_trimmers=""
old_trimmers_read=0
stop_old_trimmers() {
    old_trimmers=""
    if [ -f "$TRIMMERS_FILE" ]; then
        so_boot=$(boot_id)
        while read -r ot_pid ot_start ot_boot; do
            case "$ot_pid" in
                '' | *[!0-9]*) continue ;;
            esac
            if [ "${ot_boot:-}" != "$so_boot" ] || ! same_process "$ot_pid" "$ot_start"; then
                continue
            fi
            if [ -r "/proc/$ot_pid/cmdline" ] && ! grep -q "supervise-daemon" "/proc/$ot_pid/cmdline" 2>/dev/null; then
                continue
            fi
            kill -TERM "$ot_pid" 2>/dev/null
            old_trimmers="$old_trimmers $ot_pid:$ot_start"
        done < "$TRIMMERS_FILE"
    fi
    old_trimmers_read=1
    if ! old_trimmers_gone; then
        sleep 1
    fi
    if old_trimmers_gone; then
        rm -f "$TRIMMERS_FILE"
        clear_owner_lines
    else
        save_trimmers
    fi
}

# True once none of $old_trimmers is still running; drops those that have ended.
old_trimmers_gone() {
    still=""
    for t in $old_trimmers; do
        if same_process "${t%%:*}" "${t#*:}"; then
            still="$still $t"
        fi
    done
    old_trimmers=$still
    [ -z "$still" ]
}

# Owner lines of trim locks that a kill or a power cut left unlinked (take_trim_lock). Called once
# no trimmer an earlier supervisor recorded can be running; one of this supervisor's own may be, and
# a removed owner line of its own only makes it try again at its next check (take_trim_lock).
clear_owner_lines() {
    rm -f "$LOG".trimlock.* "$LIBRESPOT_LOG".trimlock.*
}

# In a trim: true unless it was told to stop (the trimmer's trim_stop) or its supervisor is gone.
trim_may_go_on() {
    [ "${trim_stop:-0}" -eq 0 ] && supervisor_alive
}

# In a trimmer: true while its supervisor ($$) is still its parent. A child is reparented as soon
# as its parent dies, before the parent is reaped, while kill -0 still finds the zombie. Without
# /proc, kill -0 decides.
supervisor_alive() {
    if { read -r stat < /proc/self/stat; } 2>/dev/null; then
        # shellcheck disable=SC2086
        set -- ${stat##*") "}
        [ "$2" = "$$" ]
        return
    fi
    kill -0 "$$" 2>/dev/null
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
    save_trimmers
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
    if [ "$old_trimmers_read" -eq 0 ]; then
        # A stop before stop_old_trimmers has read the file: leave it for the next supervisor.
        :
    elif old_trimmers_gone; then
        rm -f "$TRIMMERS_FILE"
    else
        save_trimmers
    fi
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
    stop_old_trimmers
    restarts=0
    quick_exits=0
    while :; do
        # Not while a trimmer an earlier supervisor left is still running (see stop_old_trimmers),
        # or an earlier trimmer of this one may still be trimming daemon.log ("pid:log"), or another
        # trim holds its trim lock: that trim is left to finish, the next check trims it if needed,
        # and the run counts as having come up.
        # In a foreground subshell: the shell runs on_signal for a stop only once the subshell has
        # finished, instead of between the trim's steps, which would leave daemon.log emptied with its
        # kept lines only in its copy. The subshell ignores SIGTERM and SIGINT itself, for a signal
        # sent to the whole process group.
        reap_trimmers
        log_unsure=0
        if [ -n "$old_trimmers" ]; then
            if old_trimmers_gone; then
                clear_owner_lines
            else
                log WARNING "trimmer(s)$(for t in $old_trimmers; do printf ' %s' "${t%%:*}"; done) left by an earlier supervisor still running (stalled log I/O?); no log is trimmed until they have ended, so the logs may grow meanwhile"
                log_unsure=1
            fi
        fi
        if [ "$log_unsure" -eq 0 ]; then
            case "$trimmers_left" in
                *:log*)
                    log_unsure=1
                    ;;
                *)
                    if ! (
                        trap '' TERM INT
                        trim_log "$LOG"
                    ); then
                        # The trim lock could not be taken: another trim may hold it, and still
                        # move this run's lines.
                        log_unsure=1
                    elif [ -f "$LOG.trimlock" ] && { trim_self; ! trim_lock_stale "$LOG"; }; then
                        # A live trim holds daemon.log's lock, whether or not it needed a trim
                        # here: it may still move this run's lines.
                        log_unsure=1
                    fi
                    ;;
            esac
        fi
        lines_before=$(log_lines)
        started=$(now)
        start_daemon
        run_pid=$child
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
        if came_up "$ran" "$lines_before" "$run_pid"; then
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
