# **Tonal V1 Rooting & On-Device Setup Runbook (Zero External Hardware)**

Complete Guide to Rooting Tonal V1 (`tonal-freedom`), Blocking OTA Updates, and Installing the On-Device `swonal-ui` Stack

> [!CAUTION]
> **Use at Your Own Risk:** Rooting, flashing partitions, and running community-maintained motor-control software carry real risks of **personal injury (up to 200 lb motorized force)**, **permanently bricking your device**, and **voiding manufacturer warranty/support**. This software and guide are provided **AS IS** with no warranty ([LICENSE](LICENSE)) and are **not affiliated with or endorsed by Tonal Systems, Inc.** Read [DISCLAIMER.md](DISCLAIMER.md) before proceeding.

# **Hardware & High-Force Motor Safety Warnings**

1. **Unplug Power Before Opening:** Always switch off the Tonal's power switch and unplug the AC cord before removing the front panel's screws (position the right arm first, see Phase 1 step 1).  
2. **USB VBUS Triggers Motor Initialization:** Even with the Android tablet being flashed, applying 5V USB VBUS to the internal motor controller can cause initialization and sudden arm movement. Keep the Tonal's main AC power **OFF** while flashing the MediaTek board over micro-USB if your board powers up from your laptop's USB port in BROM mode.  
3. **If BROM Needs the Tonal Switched On, Treat the Machine as Live:** On the Tonal V1 units reported so far, the MediaTek board does **not** come up on USB power alone (no USB device appears with AC off, across several cables). BROM is then reached by starting `mtkclient` first and **switching the Tonal on** while it waits, which also powers the motor controller. Before switching on: close and secure the service door with the micro-USB cable routed out (no high voltage exposed), fold both arms in, keep hands and body clear, and keep your laptop outside the cabinet. Switch the Tonal off as soon as each `mtkclient` command finishes.  
4. **Never Lose Your Original Dump:** Do not flash anything until your virgin `boot.bin` and partition backups are verified (exact sizes and SHA-256 checksums, see Phase 1 step 3) and copied off the flashing machine.

# **Prerequisites**

* **A Linux or macOS Laptop** (Ubuntu/Debian works cleanly with `mtkclient` and `udev` rules; on macOS Apple Silicon/Intel, use Homebrew `python@3.12` + `libusb` + `--serialport DETECT` as shown in Step 2 below).
* **Micro-USB Data Cable** (verify it passes data, not just power) + **Security (tamper-resistant) Torx bit** for the 4 front-panel screws: a **T15** security Torx bit seated snugly on the V1s this was written on (tonal-freedom's guide calls it "#4"; if T15 is loose, try the neighbouring sizes before forcing anything). Use a hand driver, not a power drill, so you don't strip them.
* **Files downloaded to your laptop:**
  * `mtkclient` repository
  * **Either** `sedwardsnowden-hub/tonal-freedom` (for Linux/Raspberry Pi boot patching) **or** any Android phone/tablet + `scripts/patch-tonal-boot.py` from this repo (for macOS/Windows without Linux)
  * **Magisk v27.0 APK** (`Magisk-v27.0.apk`)
  * **Termux APK** (Android 5/6 legacy compatible build — bundled in `packages/device-assets/` and auto-downloaded/installed by `scripts/install-device.sh`)
  * **Swonal Native Kiosk APK** (`swonal-kiosk.apk` from [GitHub Releases](https://github.com/brombomb/swonal-ui/releases) — 100% native Android UI with `:53013` embedded Companion server & QR-code Spotify pairing; Firefox/Bromite are no longer required)

# **Phase 1: Dump Partitions & Root with `mtkclient` (`tonal-freedom`)**

## **1\. Open the Front Panel & Expose the MediaTek Service Port**

The Android board is mounted on the back of the screen, and the whole front panel (screen included) is a door hinged on its left side. It is held shut by **4 security Torx screws** hidden inside the black bezel edge behind the right arm.

* **Move the right arm out of the way while the Tonal is on** (the arms are locked in place when it's off). Rotate the **right** arm all the way inward toward the center, then lift it upward (parallel or above horizontal) until it clears the right screen edge.

![Right arm rotated inward and lifted to expose the right screen bezel](docs/hardware/right-arm-rotated-torx-access.jpg)

* **Then turn off the Tonal power switch and unplug the AC power cable from the wall** (Safety Warning 1).
* Look inside the **black inner bezel lip** on the right side of the screen (to the left of the silver vertical rail and its larger silver hex/socket bolts — do **not** unscrew the rail bolts). Remove the **4 recessed T15 security Torx screws** carefully with a hand driver, keeping the bit squarely seated so you don't strip them. Keep the screws together; you will put them back before switching on for BROM.

![Close-up of the recessed black bezel security Torx screw next to the silver arm rail](docs/hardware/torx-screw-location.jpg)

* Swing the front panel open from right to left like a cabinet door. It needs almost no force. Support it as it opens: the screen and Android board ride on it.
* The **MediaTek (Android) board** (`Hercules-MB-008`) is on the inside of the door behind the screen. Its **micro-USB port** is at the board's **bottom-left corner** (silkscreen `USB`); on Tonal V1 units inspected so far it is empty. **If yours already has a cable in it, stop here:** don't unplug it, close the panel, and open an issue. Wait for instructions for your board before continuing. **Touch only this board and its port.** The lower/right compartment inside the cabinet holds the motor drive and power electronics: **high voltage, hands off.**
* Plug a **micro-USB data cable** into the `USB` port at the bottom-left of the board and route it neatly out of the cabinet without pinching it or pulling on the fragile black `Hercules_Camera` ribbon cable:
  1. Give the micro-USB plug a gentle downward/left stress-relief loop and tape the cable flat against the back panel up along the left side of the board toward the top-left hinge corner.
  2. Feed the USB-A end through the **rectangular cutout above the left hinge** at the top inside corner of the cabinet so it clears the hinge and door frame cleanly when closed.
  3. Close the front door with the USB-A plug exiting behind the left wall bracket/arm, and **reinstall all 4 Torx screws** before plugging the AC cord back in (keep the power switch off for now).

| Interior board & cable taping | Top-left exit above hinge | Exterior closed-door routing |
|:---:|:---:|:---:|
| ![Micro-USB plugged into Hercules-MB-008 board and taped cleanly](docs/hardware/usb-routing-interior.jpg) | ![Top-left cutout above the cabinet hinge where the cable exits](docs/hardware/usb-routing-top-exit.jpg) | ![USB-A end routed outside with the front panel closed](docs/hardware/usb-routing-exterior.jpg) |

## **2\. Install `mtkclient` on Your Laptop**

### Linux (Ubuntu / Debian / Raspberry Pi)

```bash
git clone https://github.com/bkerler/mtkclient.git
cd mtkclient
pip install -r requirements.txt
```

### macOS (Apple Silicon / Intel)

1. Install **Python 3.12**, **`libusb`**, and **`android-platform-tools`** (`adb`) via Homebrew:

```bash
brew install python@3.12 libusb android-platform-tools
```

2. Clone `mtkclient` into a Python 3.12 virtual environment and **uninstall `mfusepy`**:

```bash
git clone https://github.com/bkerler/mtkclient.git
cd mtkclient
python3.12 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
# mfusepy raises OSError at import time if macFUSE isn't installed (mtkclient only catches ImportError).
# Uninstalling it avoids installing macFUSE or lowering Apple Silicon security settings.
pip uninstall -y mfusepy
```

3. **Export `DYLD_LIBRARY_PATH` when running `mtk.py`** (or save a small wrapper script `mtk.sh` so Homebrew's `libusb` dylib is always found):

```bash
cat > mtk.sh <<'EOF'
#!/usr/bin/env bash
export DYLD_LIBRARY_PATH="$(brew --prefix libusb)/lib:${DYLD_LIBRARY_PATH:-}"
exec "$(dirname "$0")/.venv/bin/python" "$(dirname "$0")/mtk.py" "$@"
EOF
chmod +x mtk.sh
```

4. **Quit virtualization apps** (VMware Fusion, Parallels, VirtualBox) before connecting the Tonal — their USB arbiters can silently hijack `0e8d:2000` (MediaTek Preloader).
5. **Use Serial Mode on macOS (`--serialport DETECT` *after* the subcommand):** macOS's `AppleUSBCDC` kernel driver claims MediaTek Preloader (`0e8d:2000`) and prevents raw `libusb` kernel-driver detachment (`Handshake failed`). Pass `--serialport DETECT` **after** the `mtk.py` subcommand (never before it, because `mtk.py`'s subparsers share `parents=[base]` and overwrite flags placed before the subcommand back to `None`):

```bash
./mtk.sh printgpt --serialport DETECT
```

6. **If macOS hits `Sync error` right after `Port - Handshake successful.`:** `pyserial` on macOS has two small timing/buffer issues with MediaTek Preloader (`Port.echo(0xFD)` passes `maxtimeout=0` which `seriallib.py` clamps to 20 ms, and stale RX bytes / unbound `_reset_input_buffer` trip the next read). If you hit `Sync error`, apply these two small fixes inside your `mtkclient` clone:
   - In `mtkclient/Library/Connection/seriallib.py` inside `usbread()`, change `if timeout == 0 and maxtimeout != 0: timeout = maxtimeout / 1000` to `if timeout == 0: timeout = (maxtimeout / 1000) if maxtimeout != 0 else 0.5`.
   - In `mtkclient/Library/Port.py` inside `run_serial_handshake()`, drain `self.cdc.device.read(self.cdc.device.in_waiting)` after the `0x05 -> 0xFA` handshake instead of relying on `_reset_input_buffer`, and treat two `0xA0` echoes as `Device detected (already handshaken)`.

## **3\. Enter BROM Mode & Back Up Your Stock Partitions**

*(On macOS, substitute `./mtk.sh ... --serialport DETECT` for `python3 mtk.py ...`, and `shasum -a 256` for `sha256sum` below.)*

* Start `mtkclient` in read-all/backup mode on your laptop so it waits for the device (`--serialport DETECT` goes at the end on macOS):

```bash
mkdir -p ~/tonal-backup
python3 mtk.py rl ~/tonal-backup
# macOS example: ./mtk.sh rl ~/tonal-backup --skip userdata --serialport DETECT
```

* Plug the micro-USB cable from your laptop into the Tonal's MediaTek board (following the `tonal-freedom` BROM pin/button sequence if your board revision doesn't auto-enter BROM on USB plug).
* **If nothing happens on USB power alone** (standard on Tonal V1 `MT8163` / `hwcode 0x8163`, `SBC/SLA/DAA: False`): with `mtkclient` still waiting, **switch the Tonal on** (Safety Warning 3). `mtkclient` catches Preloader/BROM within a few seconds (Linux `lsusb` shows `0e8d:2000 MediaTek MT65xx Preloader`; macOS shows `/dev/cu.usbmodem*`) and the Tonal's screen stays dark. If no device appears, switch it off, wait about 10 seconds and switch it on again. `device not accepting address, error -71` in `dmesg` means a poor USB connection: reseat the cable or try another USB port. Switch the Tonal off when the command finishes: every `mtkclient` command needs its own *start command → switch on → switch off* cycle.
* Wait for the full partition dump to finish. **It is slow:** about 30 GB, mostly `userdata` (~25 GiB), at roughly 3 MB/s, so plan for 2.5–3 hours. To get the small partitions safe first, you can dump everything except `userdata` (`python3 mtk.py rl ~/tonal-backup --skip userdata`, 22 partitions + GPT, ~4 GB, ~25 min), then `userdata` on its own straight to an external drive (`python3 mtk.py r userdata /media/<drive>/userdata.bin`).
* **Verification:**
  1. Verify `boot.bin` exists and is **exactly** `16777216` bytes (`16 MiB`) using `wc -c < ~/tonal-backup/boot.bin` (don't rely on rounded `ls -lh` output). Better, save the partition table (`python3 mtk.py printgpt > ~/tonal-backup/gpt.txt`) and check that **every** `.bin` file's byte size matches `Length * 512` (or `Length` if printed in bytes) in the GPT.
  2. Record checksums in a subshell so your terminal stays inside `mtkclient` (`(cd ~/tonal-backup && sha256sum -- *.bin > SHA256SUMS)`, or `(cd ~/tonal-backup && shasum -a 256 -- *.bin > SHA256SUMS)` on macOS), copy the entire `~/tonal-backup` folder (plus `userdata.bin`) to a second safe drive or NAS, and verify the copy in a subshell (`(cd /path/to/backup-copy && sha256sum -c SHA256SUMS)`, or `(cd /path/to/backup-copy && shasum -a 256 -c SHA256SUMS)` on macOS) before continuing. If you dumped `userdata.bin` separately to an external drive, record and verify its SHA-256 (`sha256sum /media/<drive>/userdata.bin > /media/<drive>/userdata.sha256`) as well.
  3. Prove reads are repeatable: read `boot` once more to a different path (`python3 mtk.py r boot ~/boot-check.bin`) and confirm its SHA-256 matches `boot.bin`.
* **`userdata` is encrypted** (Android full-disk encryption), so `userdata.bin` looks like random data with no filesystem signature. That is expected. Its key lives in the crypto footer in the `metadata` partition: keep `metadata.bin` with it, and only ever restore the two together, to the same Tonal.
* **Optional:** the eMMC boot areas (MediaTek preloader) are not part of `rl`. Read them with `mkdir -p ~/tonal-boot-areas` and then `python3 mtk.py rf ~/tonal-boot-areas/boot1.bin --parttype boot1` (and the same with `boot2`). Keep them, but **never write them back**.

## **4\. Patch `boot.bin` with Magisk v27.0**

> [!NOTE]
> This repository intentionally does **not** distribute pre-patched `boot.img` binaries: stock `boot.bin` contains copyrighted Tonal/MediaTek kernel code, varies across OTA builds, and any pre-patched ADB boot image would either expose ADB without authentication or embed someone else's `~/.android/adbkey.pub`. Instead, patch your own dumped `boot.bin` in ~2 minutes using the reproducible steps below.

* Copy `~/tonal-backup/boot.bin` to a working copy (`cp ~/tonal-backup/boot.bin ~/boot-to-patch.img`) — never touch your original backup.

### Option A (Linux / Raspberry Pi 5 with `tonal-freedom`)

* Patch `~/boot-to-patch.img` using the `tonal-freedom` `patcher.sh` routine, which outputs a Magisk-patched boot image (for example, `~/magisk_patched.img`).
* **Patching on a Raspberry Pi 5:** its default kernel uses 16 KB memory pages and Magisk's tools crash (`Segmentation fault ./magiskboot unpack`). Add `kernel=kernel8.img` under `[all]` in `/boot/firmware/config.txt`, reboot, and check `getconf PAGESIZE` prints `4096` before patching.
* **Recommended next step for Tonal V1 Android 6.0 `user` builds:** pass the `patcher.sh` output image through **Option B, step 2** below (`scripts/patch-tonal-boot.py --input ~/magisk_patched.img --output ~/magisk_patched_adb.img`) so your image includes the Magisk v27 `u:r:magisk:s0` ADB/kiosk-unlock rules before flashing. (If you instead flash `patcher.sh`'s output directly, pass that file's path to `mtk.py w boot` and use the manual fallback in Step 5 if `bypass_kiosk` fails.)

### Option B (macOS / Windows / Any Host Using an Android Phone or Tablet + `scripts/patch-tonal-boot.py`)

If you are on **macOS (Apple Silicon)** or don't have a Linux host for `patcher.sh`, use any spare Android phone or tablet to run Magisk v27.0's patcher, then run `scripts/patch-tonal-boot.py` on your laptop to inject persistent ADB + kiosk unlock:

1. **Create a temporary Magisk-patched image on any Android phone/tablet:**
   - Enable **USB Debugging** on the helper Android device.
   - **Samsung Galaxy phones/tablets:** if **USB Debugging** or APK sideloading is blocked/grayed out, temporarily turn off **Settings → Security and privacy → Auto Blocker** (you can turn it back on as soon as you're done).
   - Check whether **Magisk** is already installed on the helper device before installing it. **This procedure requires Magisk v27.0:** if the helper already has a *different* Magisk version installed, use another helper device instead of overwriting it; if it already runs v27.0, keep it and skip uninstalling it afterward:
     ```bash
     # Only install Magisk v27.0 if com.topjohnwu.magisk is not already present (grep avoids Android 6 exit-0 quirks):
     adb shell pm path com.topjohnwu.magisk | grep -q '^package:' || adb install Magisk-v27.0.apk
     adb push ~/boot-to-patch.img /sdcard/Download/boot-to-patch.img
     ```
   - Open **Magisk** on the helper device → tap **Install** (next to Magisk) → **Select and Patch a File** → choose `boot-to-patch.img` → tap **LET'S GO**.
   - Pull the exact newly created `magisk_patched-27000_*.img` back to your laptop, then delete **only** the two files created by this procedure (and only uninstall Magisk if you installed it specifically for this step):
     ```bash
     adb shell ls -t /sdcard/Download/magisk_patched-*.img
     PATCHED_IMG="magisk_patched-27000_xxxxx.img"   # replace with the newest filename shown above
     adb pull "/sdcard/Download/${PATCHED_IMG}" ~/magisk_patched_plain.img
     adb shell rm -f /sdcard/Download/boot-to-patch.img "/sdcard/Download/${PATCHED_IMG}"
     # Only run this if you installed Magisk temporarily on the helper device:
     adb uninstall com.topjohnwu.magisk
     ```
2. **Inject ADB authorization, kiosk unlock, and shell `su` pre-grant with `scripts/patch-tonal-boot.py`:**
   - **Why a plain Magisk-patched boot image is not enough on Tonal V1:** flashing `magisk_patched_plain.img` by itself boots straight back into the locked stock Tonal login UI with no Magisk app icon and `unauthorized`/disabled ADB, because:
     1. Stock `default.prop` ships with `ro.adb.secure=1`, `ro.debuggable=0`, and `persist.sys.usb.config=mtp`.
     2. `com.tonal.tonallauncher` is Device Owner holding Android **LockTask** mode (`LOCKED`), which hides the "Allow USB debugging?" dialog and blocks launching `com.topjohnwu.magisk` (`Error 5`).
     3. Tonal's Android 6.0 `user`-build `sbin/adbd` authenticates strictly against `/data/misc/adb/adb_keys` on full-disk-encrypted `/data` (which isn't mounted when `adbd` first starts), and requires a trailing newline (`\n`), `0644` `system:shell`, and `restorecon` (`u:object_r:adb_keys_file:s0`) after `sys.boot_completed=1`, followed by an `adbd` restart.
     4. Magisk v27's root domain is **`u:r:magisk:s0`** (not legacy `u:r:su:s0`), so pre-granting ADB shell `uid 2000` requires `exec u:r:magisk:s0`.
   - Ensure your computer has an ADB key (`adb start-server` creates `~/.android/adbkey.pub` if missing), then run the zero-dependency Python script **from your `swonal-ui` checkout** (not from inside `mtkclient`):
     ```bash
     cd /path/to/swonal-ui
     python3 scripts/patch-tonal-boot.py \
       --input ~/magisk_patched_plain.img \
       --output ~/magisk_patched_adb.img
     ```
   - The script keeps `ro.adb.secure=1`, `ro.secure=1`, and SELinux `Enforcing` (so ADB still requires your embedded host RSA key — unauthenticated LAN hosts cannot connect), enables `ro.debuggable=1` + `persist.sys.usb.config=mtp,adb`, embeds your public key at `/adb_keys` and `overlay.d/adb_keys` (with trailing `\n`), injects `overlay.d/init.tonal_adb.rc` (clearing `/data/system/{device_policies,device_owner,device_owner_2,profile_owner}.xml` on `post-fs-data`, syncing + `restorecon`'ing `adb_keys` on `boot_completed=1`, pre-granting `uid 2000` once via `INSERT OR IGNORE` unless `--no-pregrant-shell-su` is passed, and restarting `adbd`), repacks the MediaTek `ROOTFS` ramdisk, updates the Android boot SHA-1, and self-verifies the output image before returning.

### Flash `magisk_patched_adb.img` to `boot`

* Switch back to your `mtkclient` directory, re-connect in BROM mode (the same way as for the backup), and flash your patched boot image to the `boot` partition:

```bash
cd /path/to/mtkclient
python3 mtk.py w boot ~/magisk_patched_adb.img
# macOS example: ./mtk.sh w boot ~/magisk_patched_adb.img --serialport DETECT
```

* **If the patched boot fails** (boot loop or black screen), restore your original the same way: enter BROM and run `python3 mtk.py w boot ~/tonal-backup/boot.bin`. `w` looks `boot` up in the partition table and writes only within that partition; BROM lives in the chip's ROM, so a failed or interrupted write can simply be repeated. Consider rehearsing this once **before** flashing the patch: write your original `boot.bin` back (identical bytes), read it back with `python3 mtk.py r boot ~/boot-check.bin`, and confirm the SHA-256 still matches. That proves the restore path works on your unit.
* **Do not run `python3 mtk.py wl ~/tonal-backup` on the backup folder as-is.** `wl` writes each file to the partition named after it, and the folder also holds `gpt.bin` / `gpt_backup.bin` (written at address 0, over the partition table) and other non-partition files. For a multi-partition restore, copy only the images you mean to restore into a new folder, and never include the boot areas.

## **5\. Boot Up, Unlock Kiosk Mode & Enable Persistent ADB**

* **Leave the micro-USB cable plugged into the board**, routed out of the closed panel: the steps below use USB again. If you used the AC-on flow (Safety Warning 3), the panel is already closed with all 4 screws in. If the panel is still open, close it with all 4 screws and the cable routed out before plugging the AC cord back in. Then flip the power switch on: with no `mtkclient` command waiting, the Tonal boots normally.
* Once booted, connect the routed-out cable to your laptop and confirm ADB is authorized (`adb devices` shows `device`, not `unauthorized`).
* **Finish Magisk v27.0 first-time setup:** install the Magisk APK and launch it once on the Tonal screen (if using `patch-tonal-boot.py`, `device_owner*.xml` was cleared on boot so LockTask won't block it):
  ```bash
  adb install -r Magisk-v27.0.apk
  adb shell am start -n com.topjohnwu.magisk/.ui.MainActivity
  ```
  **Required, not optional:** when Magisk shows its **"Requires Additional Setup"** dialog, tap **OK**. Despite the dialog's name, this step installs Magisk's own files under `/data/adb/magisk`, which the boot scripts from Phase 3 depend on. Skip it and the daemon may never start on boot, even though root seems to work. The Tonal reboots once to finish.
* After the reboot, verify persistent root works over ADB, and that the additional setup really ran:
  ```bash
  adb shell "su -c id"
  # Expect: uid=0(root) gid=0(root) context=u:r:magisk:s0
  adb shell "su -c 'ls /data/adb/magisk'"
  # Expect a list including busybox, magisk32 or magisk64, and util_functions.sh. "No such file or directory" means
  # the additional setup didn't run: open Magisk on the Tonal again and accept the dialog.
  ```
  *(Note: Android 6.0 `adb shell` always exits `0` on the host even if the inner command fails, so always read the printed `uid=0(root)` line rather than relying solely on the shell return code.)*
* **Fallback if booting with a plain patch that still has the stock Kiosk LockTask or unapproved ADB key:**
  1. Switch the Tonal off and on once more. On the second boot Android shows **"Allow USB debugging?"** for your computer: tick **Always allow from this computer** and tap **OK**.
  2. `adb install Magisk-v27.0.apk`, open Magisk on the Tonal and accept **"Requires Additional Setup"** (it reboots).
  3. Run `adb shell su -c id` and grant the prompt on the Tonal. If the prompt ignores taps, the Tonal app's overlay is triggering Magisk's tapjacking protection: turn off *Magisk → Settings → Superuser → Tapjacking protection*, grant, then turn it back on. If `su` is refused instantly, an earlier timed-out prompt saved a *deny*: switch **Shell** on in Magisk's Superuser tab.
* **Switch ADB to Wi-Fi safely:** Restarting `adbd` (`adb tcpip 5555` or `stop adbd && start adbd`) directly inside a USB shell cuts off the shell mid-command and can leave ADB off or `unauthorized` until reboot. Run it detached with `nohup`:

```bash
printf 'setprop service.adb.tcp.port 5555\nstop adbd\nsleep 2\nstart adbd\n' > wifi-adb.sh
adb push wifi-adb.sh /data/local/tmp/wifi-adb.sh
rm -f wifi-adb.sh
adb shell "su -c 'nohup sh /data/local/tmp/wifi-adb.sh >/dev/null 2>&1 &'"
```

* **Verification:** Unplug the USB cable from your laptop (it can stay in the board, routed out, for later USB access) and run `adb connect <TONAL_LAN_IP>:5555` followed by `adb shell "su -c id"`. Confirm it prints `uid=0(root)`.
* **Why Wi-Fi ADB doesn't survive a reboot by itself:** the V1's `/data` is encrypted (`ro.crypto.state=encrypted`), and `adbd` starts before it is unlocked. Early in each boot `adbd` therefore sees neither your saved keys (you may see the "Allow USB debugging?" prompt again) nor `persist.*` properties, so `setprop persist.adb.tcp.port 5555` has no effect. Restarting `adbd` once boot has completed fixes both; `scripts/patch-tonal-boot.py` and the Phase 3 installer's boot script (`00-swonal-adbd.sh`) handle this automatically.

# **Phase 2: Freeze Tonal OTA Updates & Verify Motor Firmware**

## **1\. Disable Tonal's Automatic OTA Updater**

To prevent Tonal from silently overwriting your patched `boot` partition or flashing an unverified motor-controller firmware over Wi-Fi, disable the updater packages via root shell:

```
adb shell "su -c 'pm list packages | grep -iE \"tonal|innocomm|riptlabs\"'"
```

There is no `com.tonal.ota` on a Tonal V1. What updates a V1, and what else runs as a system app:

| Package | What it does | Suggested |
|---|---|---|
| `com.innocomm.otaupdate` | **System OTA** ("AOSPUpdater"): downloads `/cache/update.zip` and installs it through recovery, which would replace your patched `boot` | disable |
| `com.tonal.apkupdater` | Updates Tonal's apps | disable |
| `com.tonal.fieldservice` | Remote support; holds `RECOVERY` and `INSTALL_PACKAGES`, so it can install updates too | disable |
| `com.tonal.mcb.client.firmwareclient` | Motor-board firmware updater | disable once you've read your board's firmware (step 2) |
| `com.tonal.apps.machineclient2.beta` | The stock Tonal app | keep for Stock Mode |
| `com.riptlabs.mcb.service` | Stock motor service (owns `/dev/ttyACM0`) | the daemon takes it over in Phase 3 |
| `com.tonal.tonallauncher` | Launcher and **Device Owner** with the `wipe-data` policy: it can factory-reset the Tonal, which erases `/data` (Magisk app, boot scripts, Swonal's database) | keep; back up Swonal data off the device |

```
adb shell "su -c 'pm disable com.innocomm.otaupdate; pm disable com.tonal.apkupdater; pm disable com.tonal.fieldservice'"
adb shell "su -c 'pm list packages -d'"          # confirm
# Undo any of them: pm enable <package>
```

The stock Tonal app still opens with these disabled.

(Optional Defense-in-Depth): Add a router/DNS block rule (or block outbound WAN traffic for the Tonal's MAC address while allowing LAN access to your home server and Spotify) so the Tonal can still talk to your local server and Spotify without ever reaching Tonal's OTA servers. If your router can't do per-device blocking, the same can be done on the Tonal itself: an `iptables`/`ip6tables` chain hooked into Android's (empty, OEM-reserved) `oem_out` chain that allows your LAN subnet and multicast and rejects everything else, applied from a Magisk `service.d` script. Use `iptables -w`: Magisk runs `service.d` while `netd` is still building its chains, and without `-w` rules can silently fail to apply. Note that blocking the internet also blocks Spotify, Swocial (Nostr) and the one-time voice-model download.

## **2\. Verify `/dev/ttyACM0` & Motor Firmware `5.2.18.0`**

Before installing the daemon, confirm the serial node exists and stop the stock Tonal app temporarily to inspect the motor controller announcement:

```
adb shell "su -c 'ls -l /dev/ttyACM0'"
```

* **Verification:** Confirm `/dev/ttyACM0` is present (`crw-rw---- 1 system system` or `root`).

You can read your motor board and firmware without touching the motor link:

```
adb shell "cat /sys/bus/usb/devices/*/product"      # e.g. 500-0104_004 = part 500-0104, revision 004
adb shell "su -c 'ls /data/data/com.riptlabs.mcb.service/app_tonal-clientlogs-stream-firehose-cache/KinesisRecorder/'"
```

The stock motor service logs `MCB Device: <part>_rev<rev>  FW: <version>` at every start into that cache (base64-encoded JSON lines). It also contains your Tonal username and device serial numbers, so don't paste it anywhere public. Listening on `/dev/ttyACM0` instead only shows the firmware while the board is *unpaired*: the version announcement stops once the stock service (or the daemon) has paired with it. Reported so far: boards `500-0104_rev004` and `500-0104_rev006` with firmware `5.2.18.0`.

# **Phase 3: Automated On-Device Swonal Installation (Recommended)**

Once Wi-Fi ADB (`:5555`) is active from Phase 1/2, you do **not** need a separate home server or manual Magisk scripts.

**On a fresh Tonal (Termux not yet installed/bootstrapped):** `scripts/install-device.sh` does not pause after Step 1 for Termux's first-run bootstrap extraction, and its Termux steps (`librespot` fallback / Python 3.8 dependencies) require `/data/data/com.termux/files` to exist first. Run these 3 commands from your `swonal-ui` checkout:

```bash
# 1. Install Swonal Kiosk + Termux APKs first (skipping Termux-dependent steps):
./scripts/install-device.sh \
  --target <TONAL_LAN_IP>:5555 \
  --kiosk-apk /path/to/swonal-kiosk-vX.Y.Z.apk \
  --skip-librespot --skip-daemon

# 2. Launch Termux once on the Tonal and wait ~10-15s for its initial bootstrap prompt to appear:
adb -s <TONAL_LAN_IP>:5555 shell am start -n com.termux/.app.TermuxActivity

# 3. Run the remaining steps (librespot, Python 3.8 deps, tonal-daemon, and Kiosk launch):
./scripts/install-device.sh \
  --target <TONAL_LAN_IP>:5555 \
  --kiosk-apk /path/to/swonal-kiosk-vX.Y.Z.apk \
  --skip-apks
```

*(If Termux is already installed and bootstrapped on your Tonal, run a single pass without `--skip-librespot --skip-daemon`: `./scripts/install-device.sh --target <TONAL_LAN_IP>:5555 --kiosk-apk /path/to/swonal-kiosk-vX.Y.Z.apk`. Alternatively, copy the downloaded APK to `packages/device-assets/swonal-kiosk.apk` for automatic discovery without `--kiosk-apk`.)*

This automatically installs **Termux** (Android 5/6 legacy build), **Swonal Native Kiosk APK** (Standalone-First mode with embedded SQLite, `:53013` LAN Companion Web UI, and 100% native Kiosk screens), **`librespot-aarch64`** (`99-swonal-librespot.sh`), and **`tonal-daemon`** (`98-swonal-daemon.sh`), and runs cleanly on macOS and Android 6.0 (handling `shasum`/`mktemp`/AppleDouble-free `tar`, preserving Termux's `3003` `inet` group during `su`, clearing expired Termux Android 5/6 `game.list`/`science.list` apt sources, propagating true remote exit codes, and detaching daemon/ADB restarts). Optionally pass `--server-url http://<SERVER_IP>:3000` only if pairing an external sync server.

The installer also grants the Swonal Kiosk **permanent root in Magisk** (no prompt). The kiosk uses it to hand the motor between Swonal and the stock app and for its in-app updater. On every boot the kiosk hands the motor to the daemon only if the daemon is installed and **Application Settings → Admin & System → Take over motor on boot** is on (the default); otherwise it leaves stock Tonal alone and shows a notice. To go back to stock later, follow *Going back to stock Tonal by hand* in [SECURITY.md](SECURITY.md) (setting off, daemon boot scripts removed, `pm enable com.riptlabs.mcb.service` and `pm enable com.tonal.apps.machineclient2.beta`, then reboot).

### Verify the Install Survives a Reboot (Required)

Don't go on to use the motor until this passes. The installer can finish without errors while the boot scripts never run (most often because Magisk's **"Requires Additional Setup"** step in Phase 1 was skipped), and then nothing starts the daemon after a reboot.

1. Reboot the Tonal (`adb reboot`), wait about 60 seconds, and reconnect ADB.
2. Confirm Magisk ran the daemon's boot script:
   ```bash
   adb shell "su -c 'grep -a service.d /cache/magisk.log'"
   # Expect a line ending in: service.d: exec [98-swonal-daemon.sh]
   ```
   No `exec [98-swonal-daemon.sh]` line means Magisk didn't run it: check `ls /data/adb/magisk` (Phase 1, step 5) and that `/data/adb/service.d/98-swonal-daemon.sh` exists and is executable. An `exec` line with no daemon running means the script ran and something inside it failed: read `/data/swonal/daemon.log`.
3. Confirm the daemon answers: `http://<TONAL_LAN_IP>:8765/health` returns `"status": "ok"` (on the first start of a new daemon it can also ask for one power cycle to verify the motor firmware: see the verification note at the end of Phase 4).

Don't work around a failure here by starting the daemon from another computer or a script of your own: fix the boot step, or the daemon won't be running the next time the Tonal starts on its own.

### Post-Install Hardening (Optional — Recommended Once Setup Is Complete)

* **ADB over Wi-Fi (`:5555`)** is convenient while installing or developing, and `scripts/patch-tonal-boot.py` keeps `ro.adb.secure=1` + SELinux `Enforcing` so only hosts matching `/data/misc/adb/adb_keys` can connect. Once your Tonal is up and running standalone (Swonal's in-app updater does not need ADB), you can turn off persistent Wi-Fi ADB and/or revoke ADB shell root:
  * **Disable Wi-Fi ADB (`:5555`)** (USB ADB still works via the routed cable): remove the `service.adb.tcp.port` / `persist.adb.tcp.port` lines from `/data/adb/service.d/00-swonal-adbd.sh` and `/data/adb/post-fs-data.d/00-swonal-adbd.sh` (keep the `/dev/ttyACM0` and `com.riptlabs.mcb.service` isolation lines), clear the stored property before rebooting, then reboot and verify port `5555` no longer accepts connections while USB ADB still works:
    ```bash
    adb shell "su -c 'setprop persist.adb.tcp.port \"\"'"
    ```
  * **Revoke ADB Shell (`uid 2000`) root:** open **Magisk → Superuser** on the Tonal and toggle **Shell** off (or revoke it). Because `patch-tonal-boot.py` records one-time initialization in `/data/adb/.tonal_shell_su_init`, both toggling off and revoking persist across reboots (or pass `--no-pregrant-shell-su` when patching).

---

# **Reference: Manual On-Device Installation (`swolectl` + `librespot` + `tonal-daemon`)**

*(Use the manual steps below only if debugging or customizing the Termux/Magisk setup without `install-device.sh`.)*

## **1\. Sideload Termux (Android 6 Environment)**

```
adb install packages/device-assets/termux-android5-v0.119.0-beta.3.apk
adb install path/to/swonal-kiosk.apk
```

## **2\. Install Python & `swolectl` Inside Termux on the Tonal**

Open an ADB root shell into the Termux environment (or via SSH into Termux) and set up `tonal-daemon`:

```
# Inside Termux on the Tonal:
pkg update && pkg install python rust git libffi openssl -y
pip install git+https://github.com/d4l3k/swolectl.git fastapi uvicorn websockets bleak pyyaml
```

## **3\. Run the Read-Only `swolectl` Hardware Verification Test**

First, stop the stock Tonal app so it releases `/dev/ttyACM0`, then run `swolectl` in **receive-only mode** for 5 seconds to verify your motor controller firmware is `5.2.18.0`:

```
su -c "am force-stop com.tonal.app"
su -c "/data/data/com.termux/files/usr/bin/swolectl --port /dev/ttyACM0 --seconds 5"
```

* **Verification:** Confirm you see incoming `0x1000` device announcement frames reporting board `501-0100_rev004` and firmware **`5.2.18.0`**.

## **4\. Sniff Your Smart Handle MAC Addresses (30-Second Setup)**

Run the handle scanner from `tonal-daemon` and click each Smart Handle button once:h  
su \-c "/data/data/com.termux/files/usr/bin/python3 /data/local/swonal-daemon/src/ble\_handles.py \--scan-handles"

````

Copy the reported MAC addresses and GATT characteristic UUID into `/data/local/swonal-daemon/config.yaml`.

### 5. Install `librespot` for Native Spotify Audio on Tonal Speakers (Optional)
Cross-compile or pull the static `armv7-unknown-linux-gnueabihf` (or `aarch64`) `librespot` binary, push it to `/data/local/bin/librespot`, and chmod `+x`:

```bash
adb push librespot /data/local/tmp/
adb shell "su -c 'mv /data/local/tmp/librespot /data/local/bin/librespot && chmod 755 /data/local/bin/librespot'"
````

# **Phase 4: Auto-Start Everything on Boot via Magisk `service.d`**

## **1\. Create the Magisk Boot Script**

Using `adb shell`, create `/data/adb/service.d/99-swonal.sh` using `vim`:

```
adb shell
su
vim /data/adb/service.d/99-swonal.sh
```

Paste the following script:h  
\#\!/system/bin/sh

# **Wait for Android boot completion**

while \[ "\$(getprop sys.boot\_completed)" \!= "1" \]; do  
sleep 2  
done

# **1\. Keep Wi-Fi ADB enabled on port 5555**

setprop service.adb.tcp.port 5555  
stop adbd && start adbd

# **2\. Set USB autosuspend for the motor controller when port is closed**

for dev in /sys/bus/usb/devices/\*; do  
if \[ \-f "\$dev/idVendor" \] && \[ "\$(cat \$dev/idVendor)" \= "1cbe" \]; then  
echo "auto" \> "\$dev/power/control"  
fi  
done

# **3\. Start librespot Spotify Connect receiver in background**

/data/local/bin/librespot \--name "Tonal Gym" \--bitrate 320 \--backend rodio \> /data/local/swonal-librespot.log 2\>&1 &

# **4\. Stop stock Tonal app by default so swonal-daemon can claim /dev/ttyACM0**

am force-stop com.tonal.app  
sleep 1

# **5\. Start swonal-ui hardware daemon on :8765**

export PATH="/data/data/com.termux/files/usr/bin:\$PATH"  
export LD\_LIBRARY\_PATH="/data/data/com.termux/files/usr/lib"  
cd /data/local/swonal-daemon  
python3 \-m uvicorn src.main:app \--host 0.0.0.0 \--port 8765 \> /data/local/swonal-daemon.log 2\>&1 &

````

### 2. Make the Script Executable
```bash
chmod 755 /data/adb/service.d/99-swonal.sh
````

* **Verification:** Reboot the Tonal (`adb reboot`), wait 60 seconds, and visit `http://<TONAL_LAN_IP>:8765/health` from your laptop. Confirm it returns `"status": "ok"`, `"state": "IDLE_WEIGHT_OFF"`, `"firmware_verified_by": "announcement"` and `"firmware_version": "5.2.18.0"` (the motor board announces its firmware when it starts cold; a daemon restart without a power cycle reports `"last_cold_start"`. If it reports `"firmware_verified_by": "none"` with a `firmware_problem` asking to power-cycle the Tonal, for example on the first start after updating the daemon, switch the Tonal off at its power switch and on again) and that `"Tonal Gym"` appears in your Spotify Connect device list.
* **Daemon logs:** with the current install (`98-swonal-daemon.sh` running the daemon under `supervise-daemon.sh`), the daemon writes `/data/swonal/daemon.log` and renames it to `daemon.log.1` (replacing the previous one) once it reaches 2.5 MiB (2621440 bytes, `SWONAL_LOG_ROTATE_BYTES`). It is checked every 30 s (`SWONAL_LOG_ROTATE_INTERVAL`), so it can pass 2.5 MiB by what the daemon writes in 30 s, and normally takes about 5 MiB with its `.1`. (`/data/local/swonal-librespot.log` is trimmed at boot once it passes 5 MiB, as before.) A rotation that keeps failing (a full disk, a filesystem without hard links, an SELinux denial; warned once in the log) leaves the log growing past that, beyond 5 MiB, until a rotation works again, and a `.1.prev` left by a failed or interrupted rotation can add one more file, a previous backup kept as it was (2.5 MiB or more), until the next rotation that completes removes it. Right after a rotation the recent history is in the `.1` file, so read both, older first: `adb shell "su -c 'cat /data/swonal/daemon.log.1 /data/swonal/daemon.log | tail -n 300'"`. If a rotation was interrupted, `daemon.log.1` can be a second name for `daemon.log` (`ls -li /data/swonal/daemon.log*` shows the same inode number for both) and the older lines are in `daemon.log.1.prev`: read that one instead of `daemon.log.1`. The kiosk's bug report includes the last 120 lines across `daemon.log.1` and `daemon.log` (older first), with lines from `daemon.log.1` only while `daemon.log` has fewer than 120 lines.

