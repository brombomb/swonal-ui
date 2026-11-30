#!/usr/bin/env python3
"""Inject persistent ADB authorization, kiosk unlock, and shell su policy into a Magisk-patched Tonal V1 boot image.

Requires only the Python 3.8+ standard library (no Linux host or magiskboot binary needed),
so users on macOS/Windows/Linux can patch a stock boot.bin with Magisk v27.0 on any Android
device first and then run this script on the resulting magisk_patched-*.img before flashing
with mtkclient.
"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import os
import shlex
import struct
import subprocess
import sys
from pathlib import Path
from typing import List, Tuple

ANDROID_BOOT_MAGIC = b"ANDROID!"
MTK_ROOTFS_MAGIC = b"\x88\x16\x88\x58"
CPIO_NEWC_MAGIC = b"070701"
PAGE_SIZE = 2048
MTK_HEADER_SIZE = 512


def align_up(value: int, alignment: int) -> int:
    return ((value + alignment - 1) // alignment) * alignment


def build_init_tonal_adb_rc(remove_device_owner: bool, pregrant_shell_su: bool) -> bytes:
    """Return the Magisk overlay.d init script that brings up key-authorized ADB."""
    device_owner_lines = ""
    if remove_device_owner:
        device_owner_lines = (
            "    rm /data/system/device_policies.xml\n"
            "    rm /data/system/device_owner.xml\n"
            "    rm /data/system/device_owner_2.xml\n"
            "    rm /data/system/profile_owner.xml\n"
        )

    shell_su_line = ""
    if pregrant_shell_su:
        # Guard with a one-time marker file because Magisk v27's "Revoke" deletes the
        # policy row rather than storing a deny entry; confirm the row exists before
        # touching the marker since `magisk --sqlite` exits 0 even on SQL errors.
        shell_su_line = (
            '    exec u:r:magisk:s0 root root -- /system/bin/sh -c '
            '"if [ ! -f /data/adb/.tonal_shell_su_init ] && [ -f /data/adb/magisk.db ]; then '
            "/sbin/magisk --sqlite 'INSERT OR IGNORE INTO policies "
            "(uid, policy, until, logging, notification) VALUES (2000, 2, 0, 1, 0);'; "
            "/sbin/magisk --sqlite 'SELECT uid FROM policies WHERE uid=2000;' "
            "| grep -q '^uid=2000$' && touch /data/adb/.tonal_shell_su_init; fi\"\n"
        )

    # Tonal's FDE mounts /data after early-init, so adbd starts before
    # /data/misc/adb/adb_keys is readable. Keep ro.adb.secure=1, ro.secure=1, and
    # SELinux Enforcing so ADB always requires the embedded host RSA key, while
    # re-copying + restorecon'ing /data/misc/adb/adb_keys and restarting adbd on
    # boot_completed makes key-based auth work on boot 1.
    script = (
        "on early-init\n"
        "    setprop ro.debuggable 1\n"
        "    setprop ro.secure 1\n"
        "    setprop ro.adb.secure 1\n"
        "    setprop persist.sys.usb.config mtp,adb\n"
        "    setprop sys.usb.config mtp,adb\n"
        "\n"
        "on post-fs-data\n"
        f"{device_owner_lines}"
        "    mkdir /data/misc/adb 02750 system shell\n"
        "    copy /adb_keys /data/misc/adb/adb_keys\n"
        "    chmod 0644 /data/misc/adb/adb_keys\n"
        "    chown system shell /data/misc/adb/adb_keys\n"
        "    restorecon /data/misc/adb/adb_keys\n"
        "    setprop persist.sys.usb.config mtp,adb\n"
        "\n"
        "on property:sys.boot_completed=1\n"
        "    mkdir /data/misc/adb 02750 system shell\n"
        "    copy /adb_keys /data/misc/adb/adb_keys\n"
        "    chmod 0644 /data/misc/adb/adb_keys\n"
        "    chown system shell /data/misc/adb/adb_keys\n"
        "    restorecon /data/misc/adb/adb_keys\n"
        "    setprop persist.sys.usb.config mtp,adb\n"
        "    setprop sys.usb.config mtp,adb\n"
        f"{shell_su_line}"
        "    restart adbd\n"
    )
    return script.encode("utf-8")


def patch_default_prop(prop_bytes: bytes) -> bytes:
    """Enable USB ADB in ramdisk default.prop while keeping ro.adb.secure=1 and ro.secure=1."""
    text = prop_bytes.decode("utf-8")
    lines = text.splitlines()
    desired = {
        "ro.adb.secure": "1",
        "ro.secure": "1",
        "ro.debuggable": "1",
        "persist.sys.usb.config": "mtp,adb",
    }
    seen = set()
    updated_lines: List[str] = []
    for line in lines:
        key, sep, _val = line.partition("=")
        if sep and key in desired:
            updated_lines.append(f"{key}={desired[key]}")
            seen.add(key)
        else:
            updated_lines.append(line)
    for key, val in desired.items():
        if key not in seen:
            updated_lines.append(f"{key}={val}")
    return ("\n".join(updated_lines) + "\n").encode("utf-8")


def make_cpio_header(
    ino: int, mode: int, filesize: int, namesize: int, nlink: int = 1
) -> bytearray:
    """Build a 110-byte SVR4 newc CPIO header."""
    header_str = (
        f"070701"
        f"{ino:08x}"
        f"{mode:08x}"
        f"{0:08x}"
        f"{0:08x}"
        f"{nlink:08x}"
        f"{0:08x}"
        f"{filesize:08x}"
        f"{0:08x}"
        f"{0:08x}"
        f"{0:08x}"
        f"{0:08x}"
        f"{namesize:08x}"
        f"{0:08x}"
    )
    hdr = bytearray(header_str.encode("ascii"))
    assert len(hdr) == 110
    return hdr


def parse_cpio(cpio_bytes: bytes) -> Tuple[List[Tuple[bytearray, bytes, str, bytes]], int]:
    """Parse an unpacked CPIO archive into (header, name_raw, name, data) tuples."""
    entries: List[Tuple[bytearray, bytes, str, bytes]] = []
    pos = 0
    max_ino = 0
    while pos < len(cpio_bytes):
        if cpio_bytes[pos : pos + 6] != CPIO_NEWC_MAGIC:
            raise ValueError(f"Invalid CPIO magic at offset {pos}")
        hdr = bytearray(cpio_bytes[pos : pos + 110])
        ino = int(hdr[6:14], 16)
        if ino > max_ino:
            max_ino = ino
        filesize = int(hdr[54:62], 16)
        namesize = int(hdr[94:102], 16)
        name_raw = cpio_bytes[pos + 110 : pos + 110 + namesize]
        name = name_raw[:-1].decode("utf-8", errors="ignore")
        data_start = align_up(pos + 110 + namesize, 4)
        file_bytes = cpio_bytes[data_start : data_start + filesize]
        entries.append((hdr, name_raw, name, file_bytes))
        pos = align_up(data_start + filesize, 4)
        if name == "TRAILER!!!":
            break
    if not entries or entries[-1][2] != "TRAILER!!!":
        raise ValueError("Missing CPIO TRAILER!!! entry")
    return entries, max_ino


def append_cpio_entry(
    out: bytearray, hdr: bytearray, name_raw: bytes, data_bytes: bytes
) -> None:
    """Append one CPIO entry with 4-byte alignment."""
    out.extend(hdr)
    out.extend(name_raw)
    while len(out) % 4 != 0:
        out.append(0)
    out.extend(data_bytes)
    while len(out) % 4 != 0:
        out.append(0)


def compute_boot_sha1(
    kernel: bytes, ramdisk: bytes, second: bytes = b""
) -> bytes:
    """Compute the standard AOSP mkbootimg SHA-1 digest stored at header offset 576."""
    digest = hashlib.sha1()
    digest.update(kernel)
    digest.update(struct.pack("<I", len(kernel)))
    digest.update(ramdisk)
    digest.update(struct.pack("<I", len(ramdisk)))
    digest.update(second)
    digest.update(struct.pack("<I", len(second)))
    return digest.digest()


def verify_output_image(
    output_path: Path,
    expected_size: int,
    key_bytes: bytes,
    remove_device_owner: bool,
    pregrant_shell_su: bool,
) -> None:
    """Re-open the generated boot image and verify headers, SHA-1, and ramdisk entries."""
    vdata = output_path.read_bytes()
    if len(vdata) != expected_size:
        raise RuntimeError(f"Output size mismatch: {len(vdata)} != {expected_size}")

    magic, ksize, _kaddr, rsize, _raddr, ssize, _saddr, _taddr, psize = struct.unpack(
        "<8sIIIIIIII", vdata[:40]
    )
    if magic != ANDROID_BOOT_MAGIC or psize != PAGE_SIZE or ssize != 0:
        raise RuntimeError("Invalid output Android boot header")

    k_off = psize
    r_off = psize + align_up(ksize, psize)
    kernel = vdata[k_off : k_off + ksize]
    ramdisk = vdata[r_off : r_off + rsize]
    if vdata[576:596] != compute_boot_sha1(kernel, ramdisk):
        raise RuntimeError("Output boot SHA-1 checksum mismatch")

    mtk_hdr = ramdisk[:MTK_HEADER_SIZE]
    if mtk_hdr[:4] != MTK_ROOTFS_MAGIC or struct.unpack("<I", mtk_hdr[4:8])[0] != rsize - MTK_HEADER_SIZE:
        raise RuntimeError("Invalid output MediaTek ROOTFS header")

    entries, _ = parse_cpio(gzip.decompress(ramdisk[MTK_HEADER_SIZE:]))
    by_name = {name: data for _hdr, _nr, name, data in entries}

    for required in ("init", "adb_keys", "overlay.d/adb_keys", "overlay.d/init.tonal_adb.rc", "default.prop"):
        if required not in by_name:
            raise RuntimeError(f"Missing expected ramdisk entry: {required}")

    if by_name["adb_keys"] != key_bytes or not by_name["adb_keys"].endswith(b"\n"):
        raise RuntimeError("adb_keys payload verification failed")
    if by_name["overlay.d/adb_keys"] != key_bytes:
        raise RuntimeError("overlay.d/adb_keys payload verification failed")

    dp_text = by_name["default.prop"].decode("utf-8")
    for prop in ("ro.adb.secure=1", "ro.secure=1", "ro.debuggable=1", "persist.sys.usb.config=mtp,adb"):
        if prop not in dp_text:
            raise RuntimeError(f"default.prop missing expected property: {prop}")

    rc_text = by_name["overlay.d/init.tonal_adb.rc"].decode("utf-8")
    if "selinux/enforce" in rc_text or "service.adb.root" in rc_text:
        raise RuntimeError("init.tonal_adb.rc must keep SELinux enforcing and avoid adb root")
    if pregrant_shell_su and (
        "INSERT OR IGNORE INTO policies" not in rc_text
        or ".tonal_shell_su_init" not in rc_text
    ):
        raise RuntimeError("init.tonal_adb.rc missing one-time Magisk su policy grant")
    if not pregrant_shell_su and "magisk --sqlite" in rc_text:
        raise RuntimeError("init.tonal_adb.rc unexpectedly includes Magisk su grant")
    if remove_device_owner and "rm /data/system/device_owner.xml" not in rc_text:
        raise RuntimeError("init.tonal_adb.rc missing device_owner removal")


def patch_boot_image(
    input_path: Path,
    output_path: Path,
    adb_key_path: Path,
    remove_device_owner: bool = True,
    pregrant_shell_su: bool = True,
) -> str:
    """Patch a Magisk-patched Tonal V1 boot image in-place into output_path; return SHA-256 hex."""
    data = input_path.read_bytes()
    if len(data) < PAGE_SIZE * 2:
        raise ValueError(f"Input image too small ({len(data)} bytes): {input_path}")

    magic, ksize, _kaddr, rsize, _raddr, ssize, _saddr, _taddr, psize = struct.unpack(
        "<8sIIIIIIII", data[:40]
    )
    if magic != ANDROID_BOOT_MAGIC:
        raise ValueError(f"Not an Android boot image (magic={magic!r})")
    if psize != PAGE_SIZE:
        raise ValueError(f"Unsupported page size {psize} (expected {PAGE_SIZE})")
    if ssize != 0:
        raise ValueError(f"Unsupported second bootloader section (second_size={ssize})")

    k_off = psize
    r_off = psize + align_up(ksize, psize)
    kernel = data[k_off : k_off + ksize]
    mtk_hdr = bytearray(data[r_off : r_off + MTK_HEADER_SIZE])
    if mtk_hdr[:4] != MTK_ROOTFS_MAGIC or mtk_hdr[8:14] != b"ROOTFS":
        raise ValueError("Missing MediaTek 512-byte ROOTFS ramdisk header")

    old_cpio = gzip.decompress(data[r_off + MTK_HEADER_SIZE : r_off + rsize])
    entries, max_ino = parse_cpio(old_cpio)
    existing_names = {name for _h, _nr, name, _d in entries}

    if not any(n.startswith("overlay.d/") or n == ".backup/init.xz" for n in existing_names):
        raise ValueError(
            "Input image does not appear to be Magisk-patched yet. "
            "Patch stock boot.bin with Magisk v27.0 first, then pass magisk_patched-*.img here."
        )
    if "default.prop" not in existing_names:
        raise ValueError("Input ramdisk is missing default.prop")

    key_bytes = adb_key_path.read_bytes().rstrip(b"\r\n") + b"\n"
    if not key_bytes.strip():
        raise ValueError(f"ADB public key is empty: {adb_key_path}")
    rc_bytes = build_init_tonal_adb_rc(
        remove_device_owner=remove_device_owner,
        pregrant_shell_su=pregrant_shell_su,
    )

    replacements = {
        "adb_keys": (key_bytes, 0o100644),
        "overlay.d/adb_keys": (key_bytes, 0o100644),
        "overlay.d/init.tonal_adb.rc": (rc_bytes, 0o100750),
    }

    out = bytearray()
    seen_targets = set()
    next_ino = max_ino + 1

    for hdr, name_raw, name, file_bytes in entries:
        if name == "TRAILER!!!":
            if "overlay.d" not in existing_names:
                dir_name = b"overlay.d\x00"
                dir_hdr = make_cpio_header(next_ino, 0o040755, 0, len(dir_name), nlink=2)
                next_ino += 1
                append_cpio_entry(out, dir_hdr, dir_name, b"")

            for target_name, (payload, mode) in replacements.items():
                if target_name not in seen_targets:
                    raw_name = target_name.encode("utf-8") + b"\x00"
                    new_hdr = make_cpio_header(next_ino, mode, len(payload), len(raw_name))
                    next_ino += 1
                    append_cpio_entry(out, new_hdr, raw_name, payload)

            append_cpio_entry(out, hdr, name_raw, file_bytes)
            break

        if name == "default.prop":
            file_bytes = patch_default_prop(file_bytes)
            hdr[54:62] = f"{len(file_bytes):08x}".encode("ascii")
        elif name in replacements:
            file_bytes, mode = replacements[name]
            hdr[14:22] = f"{mode:08x}".encode("ascii")
            hdr[54:62] = f"{len(file_bytes):08x}".encode("ascii")
            seen_targets.add(name)

        append_cpio_entry(out, hdr, name_raw, file_bytes)

    while len(out) % MTK_HEADER_SIZE != 0:
        out.append(0)

    new_gz = gzip.compress(bytes(out), compresslevel=9, mtime=0)
    mtk_hdr[4:8] = struct.pack("<I", len(new_gz))
    new_ramdisk = bytes(mtk_hdr) + new_gz
    new_rsize = len(new_ramdisk)

    new_hdr = bytearray(data[:psize])
    new_hdr[16:20] = struct.pack("<I", new_rsize)
    new_hdr[576:596] = compute_boot_sha1(kernel, new_ramdisk)
    new_hdr[596:608] = b"\x00" * 12

    assembled = bytearray()
    assembled.extend(new_hdr)
    assembled.extend(kernel)
    assembled.extend(b"\x00" * (align_up(ksize, psize) - ksize))
    assembled.extend(new_ramdisk)
    assembled.extend(b"\x00" * (align_up(new_rsize, psize) - new_rsize))

    target_size = len(data)
    if len(assembled) > target_size:
        raise RuntimeError(
            f"Repacked image ({len(assembled)} bytes) exceeds partition size ({target_size} bytes)"
        )
    assembled.extend(b"\x00" * (target_size - len(assembled)))

    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_bytes(bytes(assembled))
    verify_output_image(
        output_path,
        expected_size=target_size,
        key_bytes=key_bytes,
        remove_device_owner=remove_device_owner,
        pregrant_shell_su=pregrant_shell_su,
    )
    return hashlib.sha256(assembled).hexdigest()


def parse_args(argv: List[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description=(
            "Inject RSA key-authorized ADB, kiosk unlock, and optional Magisk "
            "shell policy into a Magisk-patched Tonal V1 boot image (keeping "
            "ro.adb.secure=1, ro.secure=1, and SELinux enforcing)."
        )
    )
    parser.add_argument(
        "--input",
        required=True,
        type=Path,
        help="Path to magisk_patched-*.img created by Magisk v27.0",
    )
    parser.add_argument(
        "--output",
        required=True,
        type=Path,
        help="Output path for the flashable boot image (e.g. magisk_patched_adb.img)",
    )
    parser.add_argument(
        "--adb-key",
        type=Path,
        default=Path(os.path.expanduser("~/.android/adbkey.pub")),
        help="Path to ADB public key (default: ~/.android/adbkey.pub)",
    )
    parser.add_argument(
        "--no-remove-device-owner",
        action="store_true",
        help="Keep /data/system/device_owner*.xml intact instead of clearing kiosk LockTask",
    )
    parser.add_argument(
        "--no-pregrant-shell-su",
        action="store_true",
        help="Do not pre-grant Magisk root to ADB shell (uid 2000); approve manually on-screen instead",
    )
    return parser.parse_args(argv)


def format_shell_path(path: Path) -> str:
    """Quote a filesystem path for copy-paste into the host shell."""
    text = str(path)
    if os.name == "nt":
        return subprocess.list2cmdline([text])
    return shlex.quote(text)


def main(argv: List[str]) -> int:
    args = parse_args(argv)
    if not args.input.is_file():
        print(f"Error: input image not found: {args.input}", file=sys.stderr)
        return 1
    if not args.adb_key.is_file():
        print(
            f"Error: ADB public key not found: {args.adb_key}\n"
            "Run 'adb start-server' once on this computer to generate ~/.android/adbkey.pub.",
            file=sys.stderr,
        )
        return 1

    sha256_hex = patch_boot_image(
        input_path=args.input,
        output_path=args.output,
        adb_key_path=args.adb_key,
        remove_device_owner=not args.no_remove_device_owner,
        pregrant_shell_su=not args.no_pregrant_shell_su,
    )
    print(f"OK: wrote {args.output} ({args.output.stat().st_size} bytes)")
    print(f"SHA-256: {sha256_hex}")
    print(f"Authorized ADB key: {args.adb_key}")
    print("Flash with mtkclient, e.g.:")
    print(f"  python3 mtk.py w boot {format_shell_path(args.output.resolve())}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
