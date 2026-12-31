#!/system/bin/sh
# tonal-daemon supervisor: runs the daemon and starts it again if it exits.
#
# Why: when the daemon process dies (crash, OOM kill, `kill -9`), the motor board keeps the last
# resistance it was given: it has no timeout of its own for a silent host. So the moment the daemon
# has exited, the supervisor writes the board's "resistance off" message to the motor port itself
# (the dead-man write, below), then starts the daemon again, whose startup turns resistance off too
# (a daemon that had come up is always restarted after RESTART_DELAY).
#
# Started by start-daemon.sh (the Magisk boot script 98-swonal-daemon.sh). POSIX sh only: it must
# run under Android's mksh, Magisk's BusyBox ash and Termux's dash.
#
# Usage: supervise-daemon.sh [run|stop|status|disengage]
#   run       (default) run the daemon and restart it when it exits. Replaces a supervisor that is
#             already running, so there is only ever one.
#   stop      stop the supervisor and its daemon without a restart. The daemon gets SIGTERM, so it
#             turns resistance off and closes the motor port; SIGKILL only if it is still up after 15 s.
#   status    print the supervisor's pid; exit 1 if none is running.
#   disengage write the "resistance off" message to the motor port once, now, the same way the
#             supervisor does after a daemon exit (skipped while another process has the port open).
#             Exit 0 written, 1 failed, 2 no motor port, 3 port in use.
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
# resistance, a daemon killed for memory leaves it held until the dead-man write. Android's low-memory
# killer only takes processes at 0 or above, so it leaves both alone; the kernel's OOM killer, the
# last resort when memory runs out, can still take a daemon once a leak has it holding most of the
# memory, and the supervisor then restarts it. The daemon sets the librespot player it starts back
# to 0, so music can still be killed. If the supervisor's value can't be set (not root, an old
# kernel), that is logged once, the daemon keeps the value it inherits, and the supervisor runs as
# before. If a daemon's -800 can't be set, that is logged at that start and the daemon runs at
# -1000, out of the kernel OOM killer's reach too.
#
# Logs: the daemon log is cut before each start, as before (rotate_log). While the daemon runs, the
# daemon itself keeps it bounded: it rotates it (the supervisor appends only its own lines) to LOG.1
# once it reaches its cap (src/log_rotation.py: a link and a rename, so LOG is never missing). The
# supervisor never cuts the log while a daemon is writing it.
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
LOG_MAX_BYTES="${SWONAL_LOG_MAX_BYTES:-5242880}"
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
DEADMAN_PORTS="${SWONAL_DEADMAN_PORTS:-/dev/ttyACM*}"
DEADMAN_TIMEOUT="${SWONAL_DEADMAN_TIMEOUT:-2}"
# Magisk's BusyBox: the Tonal's /system/bin (Android 6 toybox/toolbox) has no stty.
BUSYBOX="${SWONAL_BUSYBOX:-/data/adb/magisk/busybox}"
PROC_DIR="${SWONAL_PROC_DIR:-/proc}"

# The motor board's "resistance off" message: RESISTANCE_TOGGLE (0x1028) with body 01 00 02 00
# (state DISABLED = 1, mode 2), sequence 0, source 7, destination 1, timestamp 0. These are the bytes
# swolectl's Frame(0x1028, encode_resistance_toggle(DISABLED, 2)).encode() gives, the same message
# every new daemon sends first on a board that is still streaming (tests/test_supervisor.py checks
# both strings against swolectl):
#   aa 55 a0 1a | 28 10 | 04 00  | 00 17           | b9 8b | 00 00 00 00 | 01 00 02 00
#   magic       | type  | length | seq 0, 7 -> 1   | CRC   | timestamp   | body
# Nothing in it depends on time or on the session. CRC-16/BUYPASS over the frame: a mangled copy is
# dropped by the board, never misread. Turning resistance off is "set off", not a toggle, so extra
# copies, or one sent when it is already off, change nothing. Written as POSIX printf octal escapes,
# which every printf reads the same way; run() checks the output against DEADMAN_FRAME_HEX before
# relying on it.
DEADMAN_FRAME='\252\125\240\032\050\020\004\000\000\027\271\213\000\000\000\000\001\000\002\000'
DEADMAN_FRAME_HEX="aa55a01a281004000017b98b0000000001000200"

log() {
    echo "$(date '+%Y-%m-%d %H:%M:%S') [$1] tonal-daemon.supervisor: $2" >> "$LOG"
    if [ -n "$LOG_TO_STDERR" ]; then
        echo "[$1] $2" >&2
    fi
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
        tr '\0' ' ' < "/proc/$1/cmdline" 2>/dev/null | grep -q "supervise-daemon"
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

# Keep the supervisor out of the low-memory killer's reach. Logged once, at start; a failure (not
# root, no such file) changes nothing else, and start_daemon then leaves the daemon's value alone.
oom_protected=0
protect_from_oom_killer() {
    if { echo "$OOM_SCORE_ADJ" > "$OOM_SCORE_ADJ_FILE"; } 2>/dev/null; then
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
# low-memory killer, but a leaking daemon is then never the one the kernel kills. The write uses
# echo, a builtin in every shell this runs under: an external command (printf is one in mksh) would
# be a process of its own, and /proc/self would then name it instead of the daemon.
start_daemon() {
    (
        if [ "$oom_protected" -eq 1 ] \
            && ! { echo "$DAEMON_OOM_SCORE_ADJ" > "$DAEMON_OOM_SCORE_ADJ_FILE"; } 2>/dev/null; then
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
# A TERM or INT of our own also cuts `wait` short (status 128 + signal): wait again at once, for the real
# status. If the first `wait` had already collected it, the second says 127 and the first one counts.
wait_for_exit() {
    before=""
    while :; do
        seen=$signals
        wait "$1"
        st=$?
        [ "$st" -ne 127 ] || st=${before:-127}
        if [ "$signals" != "$seen" ]; then
            before=$st
            continue
        fi
        if kill -0 "$1" 2>/dev/null; then
            sleep 1
            continue
        fi
        return "$st"
    done
}

# ---- Dead-man write ---------------------------------------------------------------------------
# When the daemon is gone, nothing else tells the board to let go: with `kill -9` and weight on, one
# board (rev006) held the load until the next daemon started; another (rev004) let go after 15-25 s.
# So, the moment `wait` says the daemon has exited (its files, the motor port included, are closed by
# then), write the "resistance off" frame to the port, three times in one write: if the dying daemon
# got half a frame out (its largest is 40 bytes), the board's parser may swallow the start of the
# first copy. Nothing slow (package manager, restart delay, Python start-up) comes before it. It is
# skipped while another process has the port open (in Stock Tonal mode the stock motor service
# does), and it is bounded by DEADMAN_TIMEOUT s, so it can never hold up or stop a restart.

DEADMAN_PRINTF=""
DEADMAN_STTY=""
DEADMAN_BB=""
DEADMAN_RESULT=""

# Pick the tools once, at start: a stty for raw mode, and a printf whose output is exactly the frame.
deadman_init() {
    DEADMAN_BB=""
    if [ -x "$BUSYBOX" ]; then
        DEADMAN_BB="$BUSYBOX"
    fi
    if [ -n "${SWONAL_DEADMAN_STTY+set}" ]; then
        DEADMAN_STTY="$SWONAL_DEADMAN_STTY"
    elif [ -n "$DEADMAN_BB" ]; then
        DEADMAN_STTY="$DEADMAN_BB stty"
    elif command -v stty > /dev/null 2>&1; then
        DEADMAN_STTY="stty"
    else
        DEADMAN_STTY=""
    fi
    if command -v od > /dev/null 2>&1; then
        od_cmd="od"
    elif [ -n "$DEADMAN_BB" ]; then
        od_cmd="$DEADMAN_BB od"
    else
        od_cmd=""
    fi
    DEADMAN_PRINTF=""
    got=""
    if [ -z "$od_cmd" ]; then
        DEADMAN_PRINTF="printf"
        log WARNING "dead-man: no od to check the frame bytes with; using printf unchecked (a wrong byte fails the board's CRC check)"
    else
        for p in "printf" "${DEADMAN_BB:+$DEADMAN_BB printf}"; do
            [ -n "$p" ] || continue
            # $p and $od_cmd are split into words on purpose ("<busybox> printf").
            got=$($p "$DEADMAN_FRAME" 2> /dev/null | $od_cmd -An -v -tx1 2> /dev/null | tr -d ' \n')
            if [ "$got" = "$DEADMAN_FRAME_HEX" ]; then
                DEADMAN_PRINTF="$p"
                break
            fi
        done
    fi
    if [ -z "$DEADMAN_PRINTF" ]; then
        log ERROR "dead-man: DISABLED, printf gave '$got' instead of the resistance-off frame $DEADMAN_FRAME_HEX; after a daemon exit only the next daemon start turns resistance off"
    elif [ -z "$DEADMAN_STTY" ]; then
        log ERROR "dead-man: no stty (Magisk BusyBox not found at $BUSYBOX): the frame will be written without setting the port to raw mode"
    else
        log INFO "dead-man ready: frame checked ($DEADMAN_PRINTF), raw mode via $DEADMAN_STTY, ports $DEADMAN_PORTS"
    fi
}

# Pids of the processes that have file $1 open, space-separated ("unknown" if one has it open but its
# pid couldn't be found); empty if none or if it can't tell. Reads /proc (Android, Linux); lsof where
# there is no /proc (macOS test hosts).
port_holders() {
    if [ -d "$PROC_DIR/self/fd" ]; then
        # Whether any process has it open: one ls for all the fd links (a readlink per fd would be
        # thousands of forks, seconds on the Tonal), lines ending "... -> /dev/ttyACM0". Only the
        # link target is read from them: the name column differs between ls versions (Android 6's
        # toolbox ls prints just the fd number, "6", where GNU, BusyBox and toybox print the path).
        # Its status says nothing (a process that ends meanwhile makes it fail), but not one line
        # does: this shell has files open itself.
        # shellcheck disable=SC2010,SC2012
        ls -l "$PROC_DIR"/[0-9]*/fd/* 2> /dev/null | (
            IFS= read -r line || exit 2
            case "$line" in
                *" -> $1") exit 0 ;;
            esac
            grep -q -e " -> $1\$"
        )
        case $? in
            0)
                pids=$(port_holder_pids "$1")
                echo "${pids:-unknown}"
                ;;
            1) ;;
            *)
                log WARNING "dead-man: ls could not list the open files; looking for $1 in $PROC_DIR one by one"
                port_holder_pids "$1"
                ;;
        esac
    elif command -v lsof > /dev/null 2>&1; then
        lsof -t "$1" 2> /dev/null | tr '\n' ' ' | sed 's/ *$//'
    fi
}

# Which pids have file $1 open, from the /proc fd link paths themselves (no ls output parsed): test's
# -ef (same device and inode; stat follows the fd link to the file it has open) is a shell builtin in
# mksh, BusyBox ash, dash and bash, so this forks nothing. Only run once the ls above found a holder,
# or failed. Empty if it finds none.
port_holder_pids() {
    out=""
    for link in "$PROC_DIR"/[0-9]*/fd/*; do
        [ "$link" -ef "$1" ] || continue
        pid=${link%/fd/*}
        pid=${pid##*/}
        case " $out " in
            *" $pid "*) ;;
            *) out="${out:+$out }$pid" ;;
        esac
    done
    echo "$out"
}

# Runs in the background (deadman_disengage bounds it). Exit 0 written to a port, 1 failed, 2 no
# motor port, 3 another process has the port open (not written).
deadman_write() {
    found=0
    held=0
    written=0
    # Out of time (deadman_disengage sends TERM): take the write down too. Left alone it would keep the
    # port open, so the next dead-man would skip it, or write into the next daemon's session.
    writer=""
    trap 'deadman_stop_writer; exit 143' TERM
    for port in $DEADMAN_PORTS; do
        [ -c "$port" ] || continue
        found=1
        holders=$(port_holders "$port")
        if [ -n "$holders" ]; then
            held=1
            log WARNING "dead-man: not writing to $port: it is open in pid $holders (in Stock Tonal mode the stock motor service has it)"
            continue
        fi
        # One open for both steps, so raw mode applies to this open: on a freshly re-plugged port the
        # tty would otherwise echo the board's own messages back to it while the port is open.
        # It, its stty and its printf run in the background, because a shell only acts on TERM while it waits.
        (
            tool=""
            trap '[ -z "$tool" ] || { kill -KILL "$tool"; wait "$tool"; }; exit 143' TERM
            exec 3<> "$port" || exit 1
            # Opening creates a missing file: if the port went away since the check above, this is a
            # new plain file in /dev, which would keep the real port from coming back.
            if [ ! -c "$port" ]; then
                [ ! -f "$port" ] || rm -f "$port"
                exit 1
            fi
            raw=0
            if [ -z "$DEADMAN_STTY" ]; then
                raw=4
            else
                $DEADMAN_STTY raw -echo <&3 &
                tool=$!
                wait "$tool" || raw=5
                tool=""
            fi
            $DEADMAN_PRINTF "$DEADMAN_FRAME$DEADMAN_FRAME$DEADMAN_FRAME" >&3 &
            tool=$!
            wait "$tool" || exit 1
            exit "$raw"
        ) 2> /dev/null &
        writer=$!
        wait "$writer"
        st=$?
        writer=""
        at=""
        if [ -n "$DEADMAN_BB" ]; then
            at=" at $($DEADMAN_BB date +%s.%N 2> /dev/null)"
        fi
        case "$st" in
            0) written=1; log WARNING "dead-man: resistance-off frame x3 written to $port$at" ;;
            4) written=1; log ERROR "dead-man: resistance-off frame x3 written to $port$at without raw mode (no stty)" ;;
            5) written=1; log ERROR "dead-man: resistance-off frame x3 written to $port$at, but stty could not set raw mode" ;;
            *) log ERROR "dead-man: could not open or write $port ($(describe_status "$st"))" ;;
        esac
    done
    if [ "$found" -eq 0 ]; then
        log WARNING "dead-man: no motor port ($DEADMAN_PORTS); nothing written"
        exit 2
    fi
    [ "$held" -eq 0 ] || exit 3
    [ "$written" -eq 1 ] || exit 1
    exit 0
}

# Stop the write under way and wait until it's gone: TERM, so that it stops its stty or printf as well,
# then KILL after 1 s if it is stuck opening the port.
deadman_stop_writer() {
    [ -n "$writer" ] || return 0
    kill -TERM "$writer" 2> /dev/null
    (sleep 1; kill -KILL "$writer") > /dev/null 2>&1 < /dev/null &
    writer_killer=$!
    wait "$writer" 2> /dev/null
    kill "$writer_killer" 2> /dev/null
}

# Bound the write $dm: TERM after DEADMAN_TIMEOUT s (it then ends within about 1 s), KILL 2 s later.
deadman_limit() {
    # The killer's own fds point nowhere, so its leftover `sleep` holds no pipe or log open.
    (sleep "$DEADMAN_TIMEOUT"; kill -TERM "$dm"; sleep 2; kill -KILL "$dm") > /dev/null 2>&1 < /dev/null &
    dm_killer=$!
}

# Write the frame (see above), never taking more than DEADMAN_TIMEOUT + 2 s. Sets DEADMAN_RESULT to
# written, failed, no-port, held or timeout.
deadman_disengage() {
    if [ -z "$DEADMAN_PRINTF" ]; then
        DEADMAN_RESULT="failed"
        log ERROR "dead-man: disabled (frame check failed at start); not written"
        return 0
    fi
    deadman_write &
    dm=$!
    deadman_limit
    wait_for_exit "$dm" # a stop asked for meanwhile lets the write finish
    dm_status=$?
    kill "$dm_killer" 2> /dev/null
    wait "$dm_killer" 2> /dev/null
    case "$dm_status" in
        0) DEADMAN_RESULT="written" ;;
        2) DEADMAN_RESULT="no-port" ;;
        3) DEADMAN_RESULT="held" ;;
        1) DEADMAN_RESULT="failed" ;;
        *)
            DEADMAN_RESULT="timeout"
            log ERROR "dead-man: stopped after ${DEADMAN_TIMEOUT} s ($(describe_status "$dm_status")); going on without it"
            ;;
    esac
    return 0
}

child=""
sleeper=""
killer=""
stopping=""
stop_sent=""
signals=0

# SIGTERM / SIGINT only ask for the stop; the script then goes on and does the work outside the trap.
# Nothing is written from in here: the Tonal runs this in Termux's dash 0.5.10.2, where a builtin run in
# the background inside a trap (the dead-man's printf) ends with the interrupted `wait`'s status, 143,
# instead of its own. The frame went out, but every stop logged "could not open or write".
on_signal() {
    signals=$((signals + 1))
    stopping=1
    if [ -n "$sleeper" ]; then
        kill -KILL "$sleeper" 2>/dev/null # KILL: a child just forked can still swallow a TERM
    fi
    stop_daemon
}

# Stop the daemon, if one is running: SIGTERM so it disengages, SIGKILL after STOP_TIMEOUT s. Once only.
stop_daemon() {
    [ -n "$child" ] && [ -z "$stop_sent" ] || return 0
    stop_sent=1 # before anything slow: a second signal can come in here
    log INFO "stop requested; sending SIGTERM to daemon pid $child"
    kill -TERM "$child" 2>/dev/null || return 0 # already gone: nothing to follow up on
    (sleep "$STOP_TIMEOUT"; kill -KILL "$child" 2>/dev/null) &
    killer=$!
}

# The end of a requested stop.
finish_stop() {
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

# The inode of file $1 ("" if it can't be read), so came_up can tell whether the daemon rotated the
# log during a run: a link keeps the inode, so LOG.1 then has the one LOG had at the start. Parsed
# with parameter expansion (some ls pad the number with blanks), not a here-document, which mksh
# writes to a temporary file.
file_inode() {
    listing=$(ls -di "$1" 2>/dev/null) || listing=
    ino=${listing#"${listing%%[! ]*}"}
    ino=${ino%% *}
    case "$ino" in
        '' | *[!0-9]*) echo "" ;;
        *) echo "$ino" ;;
    esac
}

# True if the daemon that just exited came up: it ran $1 s, and the log (inode $4, "" if unknown)
# had $2 lines before it started. uvicorn logs STARTED_LINE once the app's startup (the motor
# bring-up, which turns resistance off first, or leaves the motor in FAULT) has finished and its
# port is open, so apps could connect and engage weight. A daemon whose startup or port bind failed
# never logs it, so it counts as a quick exit. The supervisor cuts the log only before a start, so
# the run's lines follow line $2 of the file the run started in. If the daemon rotated the log once
# during the run (src/log_rotation.py), that file is now LOG.1 (same inode $4), and the run's lines
# are its lines after $2, then all of LOG. A rotation links LOG as LOG.1 before it puts the new LOG
# in place, so LOG is never missing (a line appended here lands in one of the two); caught between
# the two steps, LOG is still the inode $4 and is read as the file the run started in.
#
# Only positive evidence counts a run as a quick exit, since that grows the delay while a daemon
# that did come up may hold weight: the supervisor's own "daemon started (pid $3)" line for this
# run is in the run's lines, and uvicorn's line is not. If they can't be read, or that line is
# missing (the log was cut or replaced during the run, rotated more than once, or the supervisor
# could not write it), the run counts as having come up: the base delay. Not covered: a log that
# becomes unwritable after that line was written, before uvicorn's (for one, /data filling up
# between the two and freed again by the exit), reads as a quick exit. If the inode can't be read (the log missing at the start,
# or no ls), the log is read as before, so a rotation during that run reads as unknown.
#
# The run's lines are copied to a file next to the log, not held in memory, and each step's own
# status counts: a read that fails, even after it has passed this run's start line, is unknown,
# so came up. (In a pipeline, grep could find that line in what tail wrote before it failed, and
# the failure would be lost.) A grep that fails (status 2) is unknown too.
came_up() {
    [ "$1" -ge "$RESTART_WINDOW" ] && return 0
    run_log="$LOG.run.$$"
    if [ -n "$4" ] && [ "$(file_inode "$LOG")" != "$4" ]; then
        # Not the file the run started in: rotated once (it is LOG.1), else unknown.
        [ "$(file_inode "$LOG.1")" = "$4" ] || return 0
        if ! tail -n "+$(($2 + 1))" "$LOG.1" > "$run_log" 2>/dev/null || ! cat "$LOG" >> "$run_log" 2>/dev/null; then
            rm -f "$run_log"
            return 0
        fi
    elif ! tail -n "+$(($2 + 1))" "$LOG" > "$run_log" 2>/dev/null; then
        rm -f "$run_log"
        return 0
    fi
    grep -q -F "$STARTED_LINE" "$run_log" 2>/dev/null
    ready=$?
    grep -q -F "] tonal-daemon.supervisor: daemon started (pid $3)" "$run_log" 2>/dev/null
    mine=$?
    rm -f "$run_log"
    if [ "$ready" -eq 1 ] && [ "$mine" -eq 0 ]; then
        return 1
    fi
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
    [ -z "$stopping" ] || return 0
    sleep "$1" &
    sleeper=$!
    # A stop that came before $sleeper was set has not ended this sleep.
    [ -z "$stopping" ] || kill -KILL "$sleeper" 2>/dev/null
    wait_for_exit "$sleeper"
    sleeper=""
}

run() {
    stop_supervisor
    echo "$$" > "$PIDFILE"
    rm -f "$STOPFILE"
    # Copies of a run's lines (came_up) that a killed supervisor left.
    rm -f "$LOG".run.*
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
    protect_from_oom_killer
    deadman_init
    restarts=0
    quick_exits=0
    while :; do
        [ -z "$stopping" ] || finish_stop
        rotate_log
        lines_before=$(log_lines)
        inode_before=$(file_inode "$LOG")
        started=$(now)
        [ -z "$stopping" ] || finish_stop # a stop during the steps above
        start_daemon
        run_pid=$child
        log INFO "daemon started (pid $child)"
        # A stop that came before $child was set has not reached this daemon.
        [ -z "$stopping" ] || stop_daemon
        wait_for_exit "$child"
        status=$?
        child=""
        if [ -n "$killer" ]; then
            kill -KILL "$killer" 2>/dev/null
            killer=""
        fi
        if [ -n "$stopping" ]; then
            log INFO "daemon pid $run_pid stopped ($(describe_status "$status"))"
        fi
        # First, before anything that takes time (the package manager, the restart delay): tell the
        # board to let go. After a stop too: a daemon that handled SIGTERM has turned resistance off
        # itself; one that needed SIGKILL, or got SIGTERM too early, has not. Its exit status doesn't
        # tell which, and one more "off" is harmless.
        deadman_disengage
        [ -z "$stopping" ] || finish_stop
        ran=$(($(now) - started))
        if [ "$ran" -lt 0 ]; then
            ran=0
        fi
        exit_if_stop_file "$status"
        exit_if_stock_owns_motor "$status"
        if came_up "$ran" "$lines_before" "$run_pid" "$inode_before"; then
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
        [ -z "$stopping" ] || finish_stop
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
    disengage)
        LOG_TO_STDERR=1
        deadman_init
        # A TERM or INT lets the write finish, as in run(): ending here would leave it running, and it
        # could reach a daemon started right after.
        trap 'signals=$((signals + 1))' TERM INT
        deadman_disengage
        case "$DEADMAN_RESULT" in
            written) exit 0 ;;
            no-port) exit 2 ;;
            held) exit 3 ;;
            *) exit 1 ;;
        esac
        ;;
    *)
        echo "usage: $0 [run|stop|status|disengage]" >&2
        exit 2
        ;;
esac
