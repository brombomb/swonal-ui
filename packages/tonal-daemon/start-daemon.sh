#!/system/bin/sh
# Ensure persistent Wireless ADB on port 5555 without dropping active session
setprop persist.adb.tcp.port 5555
setprop persist.sys.usb.config adb
setprop sys.usb.config adb
# Shorten TCP keepalive timers so half-open ADB sockets from a rebooted PC are reaped quickly
sysctl -w net.ipv4.tcp_keepalive_time=30 net.ipv4.tcp_keepalive_intvl=10 net.ipv4.tcp_keepalive_probes=3 >/dev/null 2>&1 || true
if [ "$(getprop service.adb.tcp.port)" != "5555" ]; then
    setprop service.adb.tcp.port 5555
    stop adbd
    sleep 1
    start adbd
fi

# Early suppression of stock Tonal MCB motor service and stock app before they can touch /dev/ttyACM0
# (disabling the stock app avoids "Unfortunately, Tonal has stopped." background crash dialogs while MCB is disabled)
pm disable com.riptlabs.mcb.service 2>/dev/null || true
am force-stop com.riptlabs.mcb.service 2>/dev/null || true
pm disable com.tonal.app 2>/dev/null || true
am force-stop com.tonal.app 2>/dev/null || true
pm disable com.tonal.apps.machineclient2.beta 2>/dev/null || true
am force-stop com.tonal.apps.machineclient2.beta 2>/dev/null || true

# Restrict motor controller serial device strictly to root (UID 0)
if [ -c /dev/ttyACM0 ]; then
    chown 0:0 /dev/ttyACM0
    chmod 0600 /dev/ttyACM0
fi

# Wait for Android boot completion
while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 2
done

# Secondary enforcement after boot completion
pm disable com.riptlabs.mcb.service 2>/dev/null || true
am force-stop com.riptlabs.mcb.service 2>/dev/null || true
pm disable com.tonal.app 2>/dev/null || true
am force-stop com.tonal.app 2>/dev/null || true
pm disable com.tonal.apps.machineclient2.beta 2>/dev/null || true
am force-stop com.tonal.apps.machineclient2.beta 2>/dev/null || true

if [ -c /dev/ttyACM0 ]; then
    chown 0:0 /dev/ttyACM0
    chmod 0600 /dev/ttyACM0
fi

# Refresh Wi-Fi ADB after network is fully up if needed
if [ "$(getprop service.adb.tcp.port)" != "5555" ]; then
    setprop service.adb.tcp.port 5555
    stop adbd
    sleep 1
    start adbd
fi

# Migrate legacy 00-swonal-adbd.sh (installed by <= v2.55.0 install-device.sh) so OTA upgrades also
# remove the continuous 10 s `pm disable` / `am force-stop` loop that breaks Stock Tonal handoff.
ADBD_BOOT_SCRIPT="${SWONAL_ADBD_BOOT_SCRIPT:-/data/adb/service.d/00-swonal-adbd.sh}"
if [ -f "$ADBD_BOOT_SCRIPT" ] && [ ! -L "$ADBD_BOOT_SCRIPT" ] && grep -q '^    # Continuous hardware serial shield$' "$ADBD_BOOT_SCRIPT" 2>/dev/null; then
    ADBD_DIR=$(dirname "$ADBD_BOOT_SCRIPT")
    ADBD_BASE=$(basename "$ADBD_BOOT_SCRIPT")
    ADBD_TMP="${ADBD_DIR}/.${ADBD_BASE}.migrating.$$"
    rm -f "$ADBD_TMP"
    skip_shield=0
    (
        umask 077
        : > "$ADBD_TMP"
    )
    write_ok=1
    if ! (
        while IFS= read -r line || [ -n "$line" ]; do
            if [ "$skip_shield" -eq 0 ] && [ "$line" = "    # Continuous hardware serial shield" ]; then
                skip_shield=1
                continue
            fi
            if [ "$skip_shield" -eq 1 ]; then
                if [ "$line" = "    done" ]; then
                    skip_shield=0
                fi
                continue
            fi
            printf '%s\n' "$line" || exit 1
        done
        [ "$skip_shield" -eq 0 ] || exit 1
    ) < "$ADBD_BOOT_SCRIPT" > "$ADBD_TMP"; then
        write_ok=0
    fi
    if [ "$write_ok" -eq 1 ] && [ -s "$ADBD_TMP" ] && sh -n "$ADBD_TMP" 2>/dev/null; then
        chown 0:0 "$ADBD_TMP" 2>/dev/null || true
        chmod 0700 "$ADBD_TMP" 2>/dev/null || true
        if mv "$ADBD_TMP" "$ADBD_BOOT_SCRIPT" 2>/dev/null; then
            for proc_dir in /proc/[0-9]*; do
                proc_pid="${proc_dir#/proc/}"
                [ "$proc_pid" = "$$" ] && continue
                [ "$proc_pid" = "$PPID" ] && continue
                proc_cmd=$(tr '\0' ' ' < "$proc_dir/cmdline" 2>/dev/null) || continue
                case "$proc_cmd" in
                    *" -c "*|*"-c "*) continue ;;
                    "$ADBD_BOOT_SCRIPT"|"$ADBD_BOOT_SCRIPT "*|\
                    *sh" $ADBD_BOOT_SCRIPT"|*sh" $ADBD_BOOT_SCRIPT ")
                        kill "$proc_pid" 2>/dev/null || true
                        sleep 1
                        kill -0 "$proc_pid" 2>/dev/null && kill -9 "$proc_pid" 2>/dev/null || true
                        ;;
                esac
            done
        else
            rm -f "$ADBD_TMP"
        fi
    else
        rm -f "$ADBD_TMP"
    fi
fi

# Path initialization for Termux / embedded Python runtime
export HOME="/data/data/com.termux/files/home"
export PREFIX="/data/data/com.termux/files/usr"
export LD_LIBRARY_PATH="/data/data/com.termux/files/usr/lib:${LD_LIBRARY_PATH:-}"
export PATH="/data/data/com.termux/files/usr/bin:/data/local/bin:$PATH"
export PYTHONHOME="/data/data/com.termux/files/usr"

DAEMON_DIR="/data/swonal/packages/tonal-daemon"

if [ -d "$DAEMON_DIR" ]; then
    cd "$DAEMON_DIR" || exit 1
    # The supervisor restarts the daemon if it ever exits: the motor board keeps the last resistance
    # when the daemon dies, and every daemon start turns it off. Stop the old supervisor first (exact
    # pid from its pidfile), so it can't restart the daemon we stop next. Its daemon gets SIGTERM and
    # turns resistance off; the pkill below only catches a daemon nothing supervises.
    SUPERVISOR="$DAEMON_DIR/supervise-daemon.sh"
    if [ -f "$SUPERVISOR" ]; then
        sh "$SUPERVISOR" stop
    fi
    pkill -9 -f "python3 -m src.main" 2>/dev/null || true
    sleep 1
    if [ -f "$SUPERVISOR" ]; then
        # The supervisor rotates the log before each start; while it runs, the daemon rotates its own log.
        nohup sh "$SUPERVISOR" run >/dev/null 2>&1 </dev/null &
    else
        # Rotate log if it exceeds 5 MB to prevent device flash exhaustion
        if [ -f /data/swonal/daemon.log ] && [ "$(wc -c < /data/swonal/daemon.log 2>/dev/null || echo 0)" -gt 5242880 ]; then
            tail -n 2000 /data/swonal/daemon.log > /data/swonal/daemon.log.tmp 2>/dev/null && mv /data/swonal/daemon.log.tmp /data/swonal/daemon.log 2>/dev/null
        fi
        nohup python3 -m src.main >> /data/swonal/daemon.log 2>&1 </dev/null &
    fi
fi
