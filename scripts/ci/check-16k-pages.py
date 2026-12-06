#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
# SPDX-FileCopyrightText: 2026 Jareer Abdullah
"""Fails when any native library in an APK is not aligned for 16 KB pages.

A phone whose kernel uses 16 KB pages - Android 15 and later can, and
Google Play requires every app to support it - refuses to load a library
whose LOAD segments are aligned to less. v0.2.8 shipped
libconcat_android.so at 4 KB beside three 16 KB libraries.

    scripts/ci/check-16k-pages.py path/to/app.apk
"""
import io
import struct
import re
import stat
import sys
import zipfile

PAGE = 16384
# These exact Android wrapper resources are ZIP archives extracted at runtime,
# not dynamically loaded objects. Never globally exempt .zip.so: a future
# wrapper payload must be audited here, and every ELF in a known bundle is
# checked with the same criterion as every outer library.
PAYLOAD_NAMES = {"libpython.zip.so", "libffmpeg.zip.so"}


def load_alignment(elf: bytes) -> int:
    if len(elf) < 64 or elf[:4] != b"\x7fELF" or elf[4] != 2 or elf[5] != 1:
        raise ValueError("not a little-endian 64-bit ELF")
    phoff = struct.unpack_from("<Q", elf, 0x20)[0]
    phentsize, phnum = struct.unpack_from("<HH", elf, 0x36)
    if phentsize < 56 or phoff + phentsize * phnum > len(elf):
        raise ValueError("invalid ELF program-header table")
    aligns = []
    for i in range(phnum):
        offset = phoff + i * phentsize
        if struct.unpack_from("<I", elf, offset)[0] == 1:  # PT_LOAD
            p_offset, p_vaddr = struct.unpack_from("<QQ", elf, offset + 8)
            align = struct.unpack_from("<Q", elf, offset + 0x30)[0]
            if align and align & (align - 1):
                raise ValueError("ELF PT_LOAD p_align is not a power of two")
            if p_offset % PAGE != p_vaddr % PAGE:
                # The mapped page offsets must also be congruent.
                return min(align, PAGE - 1)
            aligns.append(align)
    return min(aligns) if aligns else 0


def check_elf(name: str, data: bytes, show_ok=True) -> int:
    try:
        align = load_alignment(data)
    except (ValueError, struct.error) as exc:
        print(f"BAD         {name}: {exc}")
        return 1
    ok = align >= PAGE
    if not ok or show_ok:
        print(f"{'ok ' if ok else 'BAD'} {align:>6}  {name}")
    return int(not ok)


def check_apk(path: str) -> int:
    bad = 0
    with zipfile.ZipFile(path) as apk:
        for name in apk.namelist():
            if not (name.startswith("lib/") and name.endswith(".so")):
                continue
            data = apk.read(name)
            if name.split("/")[-1] in PAYLOAD_NAMES and zipfile.is_zipfile(io.BytesIO(data)):
                # Python/FFmpeg distributions contain regular files, symlinks,
                # and native libraries/executables with and without .so suffix.
                count = 0
                with zipfile.ZipFile(io.BytesIO(data)) as payload:
                    for member in payload.infolist():
                        if member.is_dir():
                            continue
                        with payload.open(member) as entry:
                            magic = entry.read(4)
                            if magic == b"\x7fELF":
                                count += 1
                                bad += check_elf(f"{name}!{member.filename}", magic + entry.read(), show_ok=False)
                            elif re.search(r"\.so(?:\.|$)", member.filename.split("/")[-1]) and not stat.S_ISLNK(member.external_attr >> 16):
                                print(f"BAD         {name}!{member.filename}: native library is not an ELF or symbolic link")
                                bad += 1
                if not count:
                    print(f"BAD         {name}: archive contains no ELF binaries")
                    bad += 1
                print(f"checked {count} ELF binaries in {name}")
                continue
            # Unrecognized non-ELF .so or malformed known archive is a failure.
            bad += check_elf(name, data)
    if bad:
        print(f"{bad} librar{'y is' if bad == 1 else 'ies are'} not aligned for 16 KB pages, or malformed")
    return int(bool(bad))


if __name__ == "__main__":
    sys.exit(check_apk(sys.argv[1]))
