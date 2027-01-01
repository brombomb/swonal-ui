# **Tonal V2 Rooting & On-Device Setup Runbook**

Complete Guide to Backing Up a Tonal 2 (Qualcomm QCS605 / Android 10) Over EDL, Rooting an Inactive A/B Slot with Magisk + Pre-Authorized ADB, and Running `swonal-ui` 100% Offline via `com.swonal.mcbbridge`

> [!CAUTION]
> **Use at Your Own Risk:** Rooting, flashing partitions, and running community-maintained motor-control software carry real risks of **personal injury (up to 250 lb / 125 lb per cable motorized force)**, **permanently bricking your device**, and **voiding manufacturer warranty/support**. This software and guide are provided **AS IS** with no warranty ([LICENSE](LICENSE)) and are **not affiliated with or endorsed by Tonal Systems, Inc.** Read [DISCLAIMER.md](DISCLAIMER.md) before proceeding.

---

# **Hardware & High-Force Motor Safety Warnings**

1. **Unplug Power Before Opening:** Always switch off the Tonal's power switch and unplug the AC cord before removing the front panel screws (position the right arm first, see Phase 2).
2. **High Voltage Inside the Cabinet:** Only touch the Android Single Board Computer (SBC) mounted on the inside of the front door behind the display. The lower/right chassis compartment houses the motor drive and AC/DC power electronics — **high voltage, hands off**.
3. **EDL Mode on Tonal 2 Requires Main AC Power:** Unlike Tonal V1 (whose MediaTek board can sometimes run off USB power alone), the Tonal 2 Android SBC requires main AC power to stay alive in Qualcomm EDL mode. Keep arms folded in, hands/body clear of the cabinet, and your laptop outside the cabinet whenever AC power is switched on.
4. **Never Lose Your Original 29 GB Backup:** Do **not** write or flash any partition until your full eMMC backup (72 partition files, ~29 GB, zero 0-byte files) is verified and copied to a second drive.
5. **Keep Your Active Stock A/B Slot Untouched:** Tonal 2 uses Android Dynamic A/B partitions (`_a` and `_b`). This guide roots and modifies **only the inactive slot**, leaving your currently active Stock Tonal slot 100% untouched as an instant rollback.

---

# **How Tonal 2 Differs from Tonal 1**

| Component | Tonal 1 (`RUNBOOK-Tonal V1`) | Tonal 2 (This Guide) |
| --- | --- | --- |
| **SoC & Android OS** | MediaTek MT8173 / Android 6.0 (single slot) | Qualcomm **QCS605** / **Android 10** (Dynamic A/B `super` + `_a`/`_b`) |
| **Flashing Interface** | Micro-USB + MediaTek BROM (`mtkclient`) | **USB-C** + `Forced_USB_BOOT` button + Qualcomm **EDL 9008** (`bkerler/edl`) |
| **Motor Control Board** | `/dev/ttyACM0` USB CDC serial (200 lb / 100 lb per cable) | **Tahoe T3.0** (`500-0131`, 250 lb / 125 lb per cable) over internal **SPI** (`/dev/spidev1.0` + GPIO `m2t_data_ready`) |
| **Smart Handle BLE** | External / USB BLE | On-board Nordic **`nRF52833`** (`500-1206`) over internal **UART** (`/dev/ttyHS1` + GPIO `nrf52_reset`) |
| **Swonal Motor Bridge** | Termux + Python `tonal-daemon` (disables `com.riptlabs.mcb.service`) | Native Android service **[`com.swonal.mcbbridge`](packages/tonal2-mcb-bridge/README.md)** bound directly to `com.riptlabs.mcb.service` (`IRiptMcbService` Binder JSON IPC) — **zero Termux or Python required** |
| **Stock Rollback** | Restore `boot.bin` / re-enable stock packages | Switch active A/B slot back via `edl.py setactiveslot` (zero data loss) |

---

# **Prerequisites**

* **A Laptop running Windows (with WSL2 for boot patching), Linux, or macOS:**
  * **Windows** is verified end-to-end (Zadig WinUSB driver + Python `bkerler/edl` + WSL2 Ubuntu for Magisk boot patching).
  * **Linux** works natively for both `edl` and Magisk boot patching (no Zadig needed; uses a `udev` rule).
  * **macOS** works for `edl` via Homebrew `libusb`; because Magisk's `magiskboot` host binary is a Linux ELF executable, run Phase 4 (boot patching) inside a Linux VM/container (Docker, OrbStack, Colima, or UTM).
* **USB-C Data Cable** (verify it supports data, not charge-only) + **T15 Security (tamper-resistant) Torx hand driver** for the 4 front-panel screws (do not use a power drill).
* **Android Platform Tools (`adb`)** installed on your host computer.
* **Second Backup Storage Drive** with at least 35 GB free space for an off-host copy of your stock eMMC dump.
* **APKs:**
  * Latest official **`swonal-kiosk` APK** from [GitHub Releases](https://github.com/brombomb/swonal-ui/releases)
  * **`com.swonal.mcbbridge` APK** built from [`packages/tonal2-mcb-bridge`](packages/tonal2-mcb-bridge) (`./gradlew :app:assembleRelease`)
  * Latest **Magisk APK** (`https://github.com/topjohnwu/Magisk/releases/latest`) — used offline to extract `magiskboot` + ARM64 `magiskinit`/`magisk`/`init-ld` (you do not need to install Magisk Manager on the Tonal)

---

# **Phase 1: Host Tools & Qualcomm EDL Driver Setup**

## **1. Install `bkerler/edl` on Your Laptop**

### Windows (PowerShell + WSL2)

1. Install Python 3.11+ and Git on Windows, plus **WSL2 (Ubuntu 22.04+)** for Phase 4 boot patching.
2. Clone `bkerler/edl` **with submodules** (the `Loaders` submodule contains the Firehose programmer binary):

```powershell
git clone --recurse-submodules https://github.com/bkerler/edl.git C:\Projects\edl
cd C:\Projects\edl
python -m venv venv
.\venv\Scripts\pip.exe install -r requirements.txt
mkdir logs
```

3. **Download Zadig** (`https://zadig.akeo.ie/` — verify the Authenticode signature before running). You will use Zadig in Phase 2 once the Tonal 2 is connected in EDL mode to bind the **WinUSB** driver to the Qualcomm 9008 USB device (`VID_05C6&PID_9008`).
4. **Windows Console UTF-8 Tip:** Always set `$env:PYTHONIOENCODING = "utf-8"` in PowerShell before running `edl.py` so its Unicode progress bar does not crash on the legacy Windows codepage.

### Linux (Ubuntu / Debian)

1. Install prerequisites and `adb`:

```bash
sudo apt update
sudo apt install -y git python3 python3-venv python3-pip libusb-1.0-0 android-tools-adb
```

2. Add a `udev` rule so `edl.py` can access Qualcomm EDL mode (`05c6:9008`) without `sudo`:

```bash
echo 'SUBSYSTEM=="usb", ATTR{idVendor}=="05c6", ATTR{idProduct}=="9008", MODE="0666", GROUP="plugdev"' \
  | sudo tee /etc/udev/rules.d/51-qualcomm-edl.rules
sudo udevadm control --reload-rules
sudo udevadm trigger
```

> [!TIP]
> On some Linux kernels, the `qcserial` or `option` USB-serial driver automatically claims `05c6:9008` and blocks `libusb` access. If `edl.py` reports a busy interface or fails to open USB, unload those modules for the session:
> ```bash
> sudo modprobe -r qcserial option usb_wwan
> ```

3. Clone and install `bkerler/edl`:

```bash
git clone --recurse-submodules https://github.com/bkerler/edl.git ~/edl
cd ~/edl
python3 -m venv venv
./venv/bin/pip install -r requirements.txt
mkdir -p logs
```

### macOS (Apple Silicon / Intel)

1. Install Python 3.12, `libusb`, and `adb` via Homebrew:

```bash
brew install python@3.12 libusb android-platform-tools
```

2. Clone and install `bkerler/edl`:

```bash
git clone --recurse-submodules https://github.com/bkerler/edl.git ~/edl
cd ~/edl
python3.12 -m venv venv
./venv/bin/pip install -r requirements.txt
mkdir -p logs
```

3. Export `DYLD_LIBRARY_PATH` whenever running `edl.py` so PyUSB locates Homebrew's `libusb`:

```bash
export DYLD_LIBRARY_PATH="$(brew --prefix libusb)/lib:${DYLD_LIBRARY_PATH:-}"
```

4. Quit virtualization apps (Parallels, VMware Fusion, VirtualBox) before connecting the Tonal 2 so their USB arbiters don't hijack `05c6:9008`.

---

## **2. Known `bkerler/edl` Compatibility Fixes (Check If Still Needed)**

Depending on the `bkerler/edl` commit you cloned, you may hit three known bugs on Windows/Python 3.12+ and QCS605 eMMC:

1. **`NameError: name 'ModuleType' is not defined` in `edlclient/Library/Connection/seriallib.py`:**
   Add `from types import ModuleType` right after `import sys` at the top of `seriallib.py`.
2. **`TypeError: a bytes-like object is required, not 'str'` in `edlclient/Library/firehose.py` (`cmd_read_buffer`):**
   Before `if "value" in rsp.data and rsp.data["value"] == "NAK":`, guard raw `bytes` responses:
   ```python
   if isinstance(rsp.data, (bytes, bytearray)):
       if b"NAK" in rsp.data:
           return rsp
   elif "value" in rsp.data and rsp.data["value"] == "NAK":
       return rsp
   ```
3. **`setactiveslot` fails with `Failed to open the device:3 slot:0 partition:0` in `edlclient/Library/firehose_client.py` (`connect`):**
   Because `setactiveslot` does not pass `--memory`, `edl` auto-detects storage type by checking `"ufs" in self.firehose.supported_functions`. The SDM710 Firehose loader lists **both** `"emmc"` and `"ufs"` in its supported functions, causing `edl` to misconfigure the QCS605 eMMC as UFS (4096-byte sectors instead of 512). Prefer `"emmc"` before `"ufs"` when `self.cfg.MemoryName == ""`:
   ```python
   if self.cfg.MemoryName == "":
       raw_supported = self.firehose.supported_functions
       if isinstance(raw_supported, str):
           raw_supported = raw_supported.split(",")
       supported = [str(f).strip().lower() for f in raw_supported]
       if "emmc" in supported:
           self.cfg.MemoryName = "eMMC"
       elif "ufs" in supported:
           self.cfg.MemoryName = "UFS"
   ```

---

# **Phase 2: Access the Android SBC & Enter EDL (9008) Mode**

## **1. Open the Front Panel & Locate the USB-C Port and `Forced_USB_BOOT` Button**

1. **Before powering off:** Rotate the **right arm** inward and lift it clear of the right display bezel (arms lock when powered off).
2. **Forget Wi-Fi on the Tonal** (recommended now while still in Stock Tonal) so that when you later boot your inactive slot, Tonal's updater cannot automatically download an OTA before you finish setup.
3. **Power off** the Tonal via the chassis power switch and **unplug the AC power cord** from the wall.
4. Remove the **4 recessed T15 security Torx screws** inside the right black bezel lip using a hand driver (do not unscrew the larger silver rail bolts).
5. Gently swing the front panel open from right to left like a cabinet door.
6. Locate the **Android SBC** mounted behind the display. Along its top edge (left to right), the silkscreened headers/ports are:
   * `Debug` (unpopulated 1.8V UART header)
   * **`Type-C`** (USB-C service port)
   * `Volume_UP` / `Volume_DOWN` (unpopulated SMD footprints)
   * **`Forced_USB_BOOT`** (populated tactile pushbutton)
   * `Power_ON` (wired to chassis power switch)
7. Plug a **USB-C data cable** into the SBC's `Type-C` port and route it neatly out to your laptop without pinching it or touching the high-voltage lower/right motor compartment.

## **2. Boot Into Qualcomm EDL (9008) Mode**

1. Plug the AC cord back in (keep the chassis power switch **OFF**).
2. Press and **hold** the **`Forced_USB_BOOT`** tactile button on the Android SBC.
3. While holding `Forced_USB_BOOT`, flip the chassis **Power** switch **ON** and keep holding the button for ~3–5 seconds, then release.
   * **Expected behavior:** The display stays completely blank. EDL/Sahara mode halts inside the Qualcomm Boot ROM before Android or the display driver starts.
4. Connect the USB-C cable to your laptop.

### Bind the WinUSB Driver (Windows Only — First Time Only)

1. Open **Zadig**.
2. Click **Options → List All Devices** if needed and select **`QUSB_BULK_CID:0400_SN:<your-serial>`** (USB ID **`05C6 9008`**).
3. Ensure the target driver on the right is set to **`WinUSB`**, then click **Install Driver** (or **Replace Driver**).
4. Verify in PowerShell that the device is ready:

```powershell
Get-PnpDevice -PresentOnly | Where-Object { $_.InstanceId -match 'VID_05C6&PID_9008' } | Format-Table FriendlyName, InstanceId, Status -AutoSize
```

*(On Linux/macOS, confirm `05c6:9008` appears in `lsusb` or `system_profiler SPUSBDataType`.)*

## **3. Verify Sahara & Firehose Access With the SDM710 eMMC Loader**

> [!IMPORTANT]
> **Do NOT let `edl.py` auto-select the Firehose loader.** By default, `edl.py` matches Tonal 2's PK_HASH against an `sdm845` UFS loader that hangs on `storage_device_open`. You **must** pass `--memory=eMMC` and the **SDM710 eMMC Firehose loader**:
> `Loaders/qualcomm/factory/sdm710/6004000000010000_f8ab20526358c4fa_fhprg.bin`

Test read-only storage detection first:

```bash
# Windows PowerShell: prepend $env:PYTHONIOENCODING='utf-8' and use .\venv\Scripts\python.exe
./venv/bin/python edl.py getstorageinfo \
  --memory=eMMC \
  --loader="Loaders/qualcomm/factory/sdm710/6004000000010000_f8ab20526358c4fa_fhprg.bin"
```

Expected output confirms QCS605 eMMC storage (~29.1 GiB, `block_size: 512`, `num_physical: 4`, `Supported functions: program, read, ..., emmc, ufs, fixgpt`).

---

# **Phase 3: Full eMMC Backup & A/B Slot Check (Mandatory)**

> [!WARNING]
> **Always pre-create the destination folder** before running `edl.py rl` or `edl.py r` — `edl.py` can print a false success message if the target directory does not exist. Do **not** pass `--debugmode` on a full dump (it logs every USB packet and creates a ~29 GB log file).

1. Create your backup folder and dump all partitions (~25 minutes, ~29 GB):

```bash
mkdir -p backup
./venv/bin/python edl.py rl backup \
  --memory=eMMC \
  --loader="Loaders/qualcomm/factory/sdm710/6004000000010000_f8ab20526358c4fa_fhprg.bin"
```

2. Verify the dump:
   * Expect ~72 partition files totaling ~29 GB (`userdata.bin` ~20.9 GB, `super.bin` ~8.6 GB, `boot_a.bin` / `boot_b.bin` exactly `67,108,864` bytes each) with **zero 0-byte files**.
   * **Copy the entire `backup/` directory to a second external drive or safe backup location** before flashing anything.

3. Check which A/B slot is currently active (your **Stock slot**):

```bash
./venv/bin/python edl.py getactiveslot \
  --memory=eMMC \
  --loader="Loaders/qualcomm/factory/sdm710/6004000000010000_f8ab20526358c4fa_fhprg.bin"
```

* Note which slot is active (for example, `b`):
  * **Stock fallback slot (`<stock>`):** the slot returned by `getactiveslot` (e.g. `b`). **Never write to this slot.**
  * **Custom Swonal slot (`<custom>`):** the *other* slot (e.g. `a`). Tonal 2's `super` partition contains complete paired dynamic partitions for both slots (`system_a`/`vendor_a`/`product_a` paired with `boot_a`/`dtbo_a`/`vbmeta_a`, and likewise for `_b`). Patching `<custom>`'s own `boot_<custom>.bin` keeps `<custom>` internally consistent while leaving `<stock>` untouched.

4. *(Optional sanity check)* Confirm bootloader unlock state offline from `backup/devinfo.bin`:
   The first 15 bytes should begin with `ANDROID-BOOT!\x01\x01` (`is_unlocked=1`, `is_unlock_critical=1`).

---

# **Phase 4: Patch the Inactive Slot's `boot` Image (ARM64 Magisk + Pre-Authorized ADB)**

Run this phase on **Linux** or **Windows WSL2 (Ubuntu)** (macOS users: run inside a Linux container/VM).

> [!CAUTION]
> **Critical Architecture Trap — Do NOT Copy All Binaries From `x86_64`!**
> * `magiskboot` executes **on your x86_64 PC/WSL host**, so it comes from `extracted/lib/x86_64/`.
> * `magiskinit`, `magisk`, and `init-ld` are **packed into the ramdisk to execute on the Tonal 2 (ARM64 QCS605)**, so they **must** come from **`extracted/lib/arm64-v8a/`**.
> Copying `x86_64` `libmagiskinit.so` into the boot image causes an immediate hard bootloop before any screen output.

## **1. Ensure Your Host Has an ADB RSA Key**

On your host machine (Windows/Linux/macOS), run `adb start-server` once if you haven't already. This creates `~/.android/adbkey.pub` (on Windows: `%USERPROFILE%\.android\adbkey.pub`, accessible in WSL2 at `/mnt/c/Users/<YourUser>/.android/adbkey.pub`).

## **2. Patch `boot_<custom>.bin` and Inject the Non-Destructive ADB Overlay**

Replace `CUSTOM_SLOT=a` (if your inactive slot is `b`, use `b`), `BACKUP_BOOT`, and `HOST_ADB_PUBKEY` with your paths:

```bash
#!/usr/bin/env bash
set -euo pipefail

CUSTOM_SLOT="a"                              # Set to your INACTIVE slot ("a" or "b")
BACKUP_BOOT="/path/to/backup/boot_${CUSTOM_SLOT}.bin"
HOST_ADB_PUBKEY="/path/to/.android/adbkey.pub"
OUT_DIR="/path/to/patched"

mkdir -p ~/magisk_patch/work "$OUT_DIR"
cd ~/magisk_patch

# 1. Download latest official Magisk APK and extract it
MAGISK_URL="$(curl -fsSL https://api.github.com/repos/topjohnwu/Magisk/releases/latest \
  | grep -oE 'https://[^"]+Magisk-v[^"]+\.apk' | head -n 1)"
curl -fsSL -o magisk.apk "$MAGISK_URL"
unzip -o -q magisk.apk -d extracted

cd work
rm -rf ./*

# 2. Host binary = x86_64 (or host arch); target ramdisk binaries = arm64-v8a!
HOST_ARCH="$(uname -m)"
case "$HOST_ARCH" in
  x86_64)  HOST_ABI="x86_64" ;;
  aarch64) HOST_ABI="arm64-v8a" ;;
  *) echo "Unsupported host arch: $HOST_ARCH"; exit 1 ;;
esac

cp "../extracted/lib/${HOST_ABI}/libmagiskboot.so" magiskboot
cp ../extracted/lib/arm64-v8a/libmagiskinit.so magiskinit
cp ../extracted/lib/arm64-v8a/libmagisk.so magisk
cp ../extracted/lib/arm64-v8a/libinit-ld.so init-ld
chmod +x magiskboot magiskinit magisk init-ld

cp ../extracted/assets/boot_patch.sh .
cp ../extracted/assets/util_functions.sh .
# Magisk v31+ requires stub.apk in the working directory during boot_patch.sh
cp ../extracted/assets/stub.apk .
cp "$BACKUP_BOOT" "boot_${CUSTOM_SLOT}.bin"

# 3. Patch with Magisk (KEEPVERITY=true & KEEPFORCEENCRYPT=true preserve Android 10 dynamic mount integrity)
KEEPVERITY=true KEEPFORCEENCRYPT=true OUTFD=1 bash boot_patch.sh "boot_${CUSTOM_SLOT}.bin"
cp new-boot.img "${OUT_DIR}/boot_${CUSTOM_SLOT}_magisk_arm64.img"

# 4. Prepare non-destructive overlay.d files (keeps SELinux Enforcing & ro.adb.secure=1)
tr -d '\r' < "$HOST_ADB_PUBKEY" > adb_keys
printf '\n' >> adb_keys

cat <<'EOF' > tonal_adb_init.sh
#!/system/bin/sh
MAGISKTMP="$1"
TAG="tonal_adb_init"

log -p i -t "$TAG" "Starting tonal_adb_init (MAGISKTMP=$MAGISKTMP)"

# 1. Install pre-authorized host RSA key (keeps ro.adb.secure=1 & SELinux Enforcing)
mkdir -p /data/misc/adb
chmod 02750 /data/misc/adb
chown system:shell /data/misc/adb
if [ -f "$MAGISKTMP/adb_keys" ]; then
    KEY_LINE="$(head -n 1 "$MAGISKTMP/adb_keys")"
    if [ -n "$KEY_LINE" ]; then
        if [ ! -f /data/misc/adb/adb_keys ] || ! grep -Fqx "$KEY_LINE" /data/misc/adb/adb_keys 2>/dev/null; then
            printf '%s\n' "$KEY_LINE" >> /data/misc/adb/adb_keys
        fi
        chmod 0640 /data/misc/adb/adb_keys
        chown system:shell /data/misc/adb/adb_keys
        restorecon /data/misc/adb/adb_keys 2>/dev/null || true
    fi
fi

# 2. Enable USB debugging once settings service is ready
i=0
while [ "$i" -lt 20 ]; do
    if settings put global development_settings_enabled 1 2>/dev/null && \
       settings put global adb_enabled 1 2>/dev/null; then
        break
    fi
    i=$((i + 1))
    sleep 1
done

# 3. Expose ADB over USB and restart adbd so it loads /data/misc/adb/adb_keys
setprop persist.vendor.usb.config mtp,adb
setprop persist.sys.usb.config mtp,adb
sleep 1
CUR_USB="$(getprop sys.usb.config)"
case "$CUR_USB" in
    *adb*) setprop ctl.restart adbd ;;
    *)
        setprop sys.usb.config none
        sleep 1
        setprop sys.usb.config mtp,adb
        ;;
esac

# 4. Pre-grant Magisk su to adb shell (UID 2000) once so `adb shell su` works without an on-screen prompt
if [ ! -f /data/adb/.tonal_shell_su_init ] && [ -x "$MAGISKTMP/magisk" ]; then
    "$MAGISKTMP/magisk" --sqlite "INSERT OR IGNORE INTO policies (uid, policy, until, logging, notification) VALUES (2000, 2, 0, 1, 0);" 2>/dev/null || true
    if "$MAGISKTMP/magisk" --sqlite "SELECT uid FROM policies WHERE uid=2000;" 2>/dev/null | grep -q '^uid=2000$'; then
        touch /data/adb/.tonal_shell_su_init
    fi
fi
EOF
sh -n tonal_adb_init.sh

cat <<'EOF' > init.tonal_adb.rc
on post-fs-data
    mkdir /data/misc/adb 02750 system shell
    copy ${MAGISKTMP}/adb_keys /data/misc/adb/adb_keys
    chmod 0640 /data/misc/adb/adb_keys
    chown system shell /data/misc/adb/adb_keys
    restorecon /data/misc/adb/adb_keys

service tonal_adb_init /system/bin/sh ${MAGISKTMP}/tonal_adb_init.sh ${MAGISKTMP}
    user root
    group root
    seclabel u:r:magisk:s0
    oneshot
    disabled

on property:sys.boot_completed=1
    start tonal_adb_init
EOF

# 5. Inject overlay.d entries into the Magisk-patched ramdisk and repack
./magiskboot cpio ramdisk.cpio \
    "add 0644 overlay.d/init.tonal_adb.rc init.tonal_adb.rc" \
    "add 0644 overlay.d/sbin/adb_keys adb_keys" \
    "add 0755 overlay.d/sbin/tonal_adb_init.sh tonal_adb_init.sh"

./magiskboot repack "boot_${CUSTOM_SLOT}.bin" "${OUT_DIR}/boot_${CUSTOM_SLOT}_magisk_arm64_adb.img"
ls -la "${OUT_DIR}/boot_${CUSTOM_SLOT}_magisk_arm64_adb.img"
```

## **3. Verify the Patched Image Offline Before Flashing**

Verify all three checks before touching the hardware:
1. File size matches `backup/boot_<custom>.bin` **exactly** (`67,108,864` bytes).
2. Unpacking `ramdisk.cpio` confirms `/init` is **ELF 64-bit LSB executable, ARM aarch64** (NOT x86-64).
3. `overlay.d/init.tonal_adb.rc`, `overlay.d/sbin/adb_keys`, and `overlay.d/sbin/tonal_adb_init.sh` have Unix LF (`\n`) line endings with no `\r`.

---

# **Phase 5: Flash the Inactive Slot, Verify Read-Back, and Boot Rooted**

1. Put the Tonal 2 into **EDL mode** (Phase 2) and confirm `getactiveslot` still points to your **Stock** slot (e.g. `b`).
2. Flash **only** the inactive slot's boot partition (example assumes custom slot `a`, stock slot `b`):

```bash
LOADER="Loaders/qualcomm/factory/sdm710/6004000000010000_f8ab20526358c4fa_fhprg.bin"

./venv/bin/python edl.py w boot_a patched/boot_a_magisk_arm64_adb.img \
  --memory=eMMC --loader="$LOADER"
```

3. **Verify byte-for-byte read-back:**

```bash
mkdir -p verify
./venv/bin/python edl.py r boot_a verify/boot_a_readback.bin \
  --memory=eMMC --loader="$LOADER"
cmp patched/boot_a_magisk_arm64_adb.img verify/boot_a_readback.bin && echo "BYTE-FOR-BYTE MATCH"
```

4. **Switch the active slot to your custom slot (`a`) and confirm:**

```bash
./venv/bin/python edl.py setactiveslot a --loader="$LOADER"
./venv/bin/python edl.py getactiveslot --memory=eMMC --loader="$LOADER"
```

5. **Boot normally with USB-C still connected:**
   * Flip the chassis power switch **OFF**, wait 5 seconds, then flip it **ON** normally (**do not** hold `Forced_USB_BOOT`).
   * Keep Wi-Fi **OFF** on the custom slot so an older inactive slot cannot download an OTA.
   * After ~45–60 seconds, verify ADB and Magisk root from your laptop:

```bash
adb devices -l
adb shell "su -c 'id; getenforce; magisk -v; getprop ro.boot.slot_suffix'"
```

Expected output:
* `adb devices` shows an **authorized `device`** (serial prefix `0806...`).
* `uid=0(root)`, `Enforcing`, `31.x:MAGISK:...`, and `_a` (or `_b`).

---

# **Phase 6: Install `com.swonal.mcbbridge` and `swonal-kiosk` (100% Offline)**

## **1. Build the Tonal 2 MCB Bridge APK & Download Swonal Kiosk**

1. Build [`packages/tonal2-mcb-bridge`](packages/tonal2-mcb-bridge) (runs unit tests + produces a ~29 KB R8-minified APK):

```bash
cd packages/tonal2-mcb-bridge
./gradlew :app:testDebugUnitTest :app:assembleRelease --console=plain
# Output: packages/tonal2-mcb-bridge/app/build/outputs/apk/release/app-release.apk
```

2. Download the latest official **`swonal-kiosk`** release APK from [GitHub Releases](https://github.com/brombomb/swonal-ui/releases).

## **2. Sideload Both APKs and Grant One-Time Permissions**

```bash
# 1. Install the loopback Tonal 2 MCB Binder bridge and Swonal Kiosk
adb install -r packages/tonal2-mcb-bridge/app/build/outputs/apk/release/app-release.apk
adb install -r swonal-kiosk.apk

# 2. Allow the bridge to launch Swonal Kiosk from boot on Android 10, enable native fan-off sleep,
#    exempt both from Doze, and disable Swonal Kiosk's non-slot-aware Tonal 1 BootReceiver so ONLY
#    com.swonal.mcbbridge's slot-aware BootReceiver runs at boot (keeps Stock slot rollback clean).
#    Note: disabling com.swonal.kiosk/.receiver.BootReceiver also disables Kiosk's
#    "Keep Wi-Fi ADB enabled on boot" setting; re-enable wireless ADB manually via USB if needed.
adb shell "su -c 'appops set com.swonal.mcbbridge SYSTEM_ALERT_WINDOW allow'"
adb shell "su -c 'dpm set-active-admin com.swonal.mcbbridge/.SleepAdminReceiver'"
adb shell "su -c 'dumpsys deviceidle whitelist +com.swonal.mcbbridge'"
adb shell "su -c 'dumpsys deviceidle whitelist +com.swonal.kiosk'"
adb shell "su -c 'pm disable com.swonal.kiosk/.receiver.BootReceiver'"

# 3. REQUIRED on BOTH _a and _b installs: explicitly configure your custom rooted slot
#    (replace _a with _b if your custom rooted slot is _b). Running this explicitly prevents
#    a saved slot from a previous bridge install from surviving `adb install -r` and launching
#    Swonal over Stock on rollback. Verify the saved value in logcat right after:
adb shell "su -c 'am start-foreground-service -n com.swonal.mcbbridge/.McbBridgeService --es configure_swonal_slot _a'"
adb shell "logcat -d -s SwonalMcbBridge:I | grep 'Saved configured Swonal boot slot'"

# 4. Start the bridge and launch Swonal Kiosk
adb shell "su -c 'am start-foreground-service --ez launch_kiosk true -n com.swonal.mcbbridge/.McbBridgeService'"
```

## **3. Verify Loopback Bridge Health & Kiosk Settings**

1. Check `/health` on loopback (`127.0.0.1:8765`):

```bash
adb shell "curl -s http://127.0.0.1:8765/health"
```

Confirm `"status":"ok"`, `"machine_model":"tonal2"`, `"maximum_resistance_lb":125`, and `"mcb_bound":true`.

2. On the Tonal 2 touchscreen inside **Swonal Kiosk**:
   * Confirm the status indicator is **green**, the weight dial range shows **`5–125 LB`** per cable, and moving the arms updates live `H / R / A` arm indicators.
   * Open **Settings → Admin & System** and turn **"Take over motor on boot" OFF**.
     *(On Tonal 1 that setting disables `com.riptlabs.mcb.service` to claim `/dev/ttyACM0`; on Tonal 2 `com.swonal.mcbbridge` relies on `com.riptlabs.mcb.service` staying enabled. You may dismiss the Tonal 1 boot-check banner if shown.)*
3. **Verify Cold-Reboot Persistence:**
   * Power off the Tonal 2, wait 5 seconds, and power it back on normally (USB-C disconnected).
   * Within ~45–60 seconds, `com.swonal.mcbbridge`'s slot-aware `BootReceiver` should start the bridge and launch Swonal Kiosk automatically with live arm sensors and resistance ready.
4. Close the front panel carefully and reinstall the 4 T15 security Torx screws with a hand driver.

---

# **Phase 7: Switching Back to Stock Tonal (Instant Rollback)**

Because your Stock slot was never modified and no Stock Tonal packages or Device Owner policies were removed, returning to Stock Tonal takes ~30 seconds with zero data loss:

1. Enter EDL mode (`Forced_USB_BOOT` + chassis Power ON, USB-C connected).
2. Switch the active slot back to your original Stock slot (e.g. `b`):

```bash
./venv/bin/python edl.py setactiveslot b \
  --loader="Loaders/qualcomm/factory/sdm710/6004000000010000_f8ab20526358c4fa_fhprg.bin"
```

3. Power off, disconnect USB-C, and power on normally.
   * Stock Tonal's A/B partitions (`boot`, `system`, `vendor`) were never modified and boot Stock Tonal normally.
   * `com.swonal.mcbbridge`'s `BootReceiver` checks `ro.boot.slot_suffix`, sees the Stock slot, and exits immediately as a complete no-op *(provided Phase 6 Step 3 configured and verified your custom slot; if you are unsure before switching back, run `adb shell "su -c 'pm disable com.swonal.mcbbridge/.BootReceiver'"` from the custom slot first, and remember to `pm enable` it before booting the custom slot again)*.
   * Because Phase 6 disabled `com.swonal.kiosk/.receiver.BootReceiver` (leaving boot orchestration solely to our slot-aware bridge), Swonal Kiosk will **not** launch over Stock Tonal on the Stock slot. *(If you skipped that command in Phase 6, run `adb shell "su -c 'pm disable com.swonal.kiosk/.receiver.BootReceiver'"` before switching back — do **not** run `adb uninstall com.swonal.kiosk` unless you have first exported and verified a backup of your Swonal workout database, because uninstalling deletes the app's private database.)*
   * **Note on shared `userdata`:** Because Android's `userdata` partition is shared across A/B slots (not slotted), the sideloaded APKs (`com.swonal.mcbbridge`, `com.swonal.kiosk`), `SleepAdminReceiver` device admin, Doze whitelist entries, and pre-authorized ADB key (`/data/misc/adb/adb_keys`) remain on `userdata` in an inactive state until removed. If you want to revert `userdata` back to a clean pre-Swonal state before switching slots (after backing up any Swonal workout history you want to keep), run from the rooted slot:
     ```bash
     adb shell "su -c 'dpm remove-active-admin com.swonal.mcbbridge/.SleepAdminReceiver'"
     adb shell "su -c 'pm uninstall com.swonal.mcbbridge'"
     adb shell "su -c 'pm uninstall com.swonal.kiosk'"
     adb shell "su -c 'rm -f /data/misc/adb/adb_keys'"
     ```

---

# **Technical Appendix: Tonal 2 `IRiptMcbService` Protocol Reference**

For contributors maintaining [`packages/tonal2-mcb-bridge`](packages/tonal2-mcb-bridge), Tonal 2's preinstalled `com.riptlabs.mcb.service/com.riptlabs.common.mcb.RiptMcbService` (`MCBServiceElite`) exposes a plain-JSON Binder interface (`com.riptlabs.common.mcb.IRiptMcbService` / `IRiptMcbServiceListener`) that operates 100% offline:

| Binder Transaction | Interface | Method |
| --- | --- | --- |
| `2` | `IRiptMcbService` | `int getState()` |
| `3` | `IRiptMcbService` | `boolean messageSend(String json)` |
| `4` | `IRiptMcbService` | `addServiceListener(IRiptMcbServiceListener)` |
| `5` | `IRiptMcbService` | `removeServiceListener(IRiptMcbServiceListener)` |
| `7` | `IRiptMcbService` | `addServiceListenerWithName(IRiptMcbServiceListener, String name)` |
| `1` | `IRiptMcbServiceListener` | `onStatusChanged(int status)` |
| `2` | `IRiptMcbServiceListener` | `onMessageRecv(String json)` |

| `msgtype` (Dec / Hex) | Direction | Meaning & Key Fields |
| --- | --- | --- |
| `18` / `0x0012` | Downstream | `END_SET` (`location: 0`) |
| `19` / `0x0013` | Downstream | `MASS_PROFILE_SET` (`location: 0`, `control_mode: 10`, `base_weight_lbs`, `rom_weight_mode` `0`=Chains/`4`=SmartFlex, `rom_weight_lbs`, `ecc_weight_lbs`, `spotter_mode` `0`=Off/`1`=Burnout/`2`=Spotter) |
| `4136` / `0x1028` | Downstream | `RACK` (`location: 0`, `rack_en`: `1` = WEIGHT OFF, `0` = WEIGHT ON — integer, not boolean) |
| `4132` / `0x1024` | Upstream (50 Hz) | `MOTOR_SAMPLE_EVT` (`is_racked`, `total_weight_applied_lbs`, `base_weight_applied_lbs`, `spotted_weight_applied_lbs`, `position_cable_{left,right}_in`, `speed_cable_{left,right}_ips`, `rep_count`) |
| `4131` / `0x1023` | Upstream | `MASS_PROFILE_EVT` echo confirmation (`base_weight_lbs`, `control_mode`) |
| `4128` / `0x1020` | Upstream | `CART_POSITION` (`left_cart_position`, `right_cart_position`, `1..14`) |
| `4129` / `0x1021` | Upstream | `COLUMN_ROTATION` (`left_position`, `right_position` `1..5`, `left_unlocked`, `right_unlocked`) |
| `4133` / `0x1025` | Upstream | `ARM_POSITION_EVT` (`side`: `0`=left/`1`=right, `position`) |
| `8195` / `0x2003` | Upstream | `BLE_BUTTON_V2` (`button_event`: `1`=press down, `3`=release) |
