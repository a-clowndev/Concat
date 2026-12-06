#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Regression checks for the strict outer library and known nested ELF gate."""
import contextlib
import importlib.util
import io
import pathlib
import struct
import stat
import tempfile
import unittest
import zipfile

spec = importlib.util.spec_from_file_location("pagecheck", pathlib.Path(__file__).with_name("check-16k-pages.py"))
check = importlib.util.module_from_spec(spec)
spec.loader.exec_module(check)


def elf(alignment=16384):
    data = bytearray(64 + 56)
    data[:6] = b"\x7fELF\x02\x01"
    struct.pack_into("<Q", data, 0x20, 64)
    struct.pack_into("<HH", data, 0x36, 56, 1)
    struct.pack_into("<I", data, 64, 1)
    struct.pack_into("<Q", data, 64 + 0x30, alignment)
    return bytes(data)


def bundle(native):
    result = io.BytesIO()
    with zipfile.ZipFile(result, "w") as archive:
        archive.writestr("usr/bin/tool", native)
        link = zipfile.ZipInfo("usr/lib/link.so")
        link.create_system = 3
        link.external_attr = (stat.S_IFLNK | 0o777) << 16
        archive.writestr(link, b"libexample.so")  # legitimate non-ELF symlink entry
        archive.writestr("usr/readme.txt", b"not executable")
    return result.getvalue()


class NestedElfTests(unittest.TestCase):
    def run_gate(self, entries):
        with tempfile.TemporaryDirectory() as temp:
            path = pathlib.Path(temp, "test.apk")
            with zipfile.ZipFile(path, "w") as archive:
                for name, data in entries.items():
                    archive.writestr("lib/arm64-v8a/" + name, data)
            output = io.StringIO()
            with contextlib.redirect_stdout(output):
                result = check.check_apk(path)
            return result, output.getvalue()

    def test_known_archive_passes_only_when_inner_elf_aligned(self):
        self.assertEqual(self.run_gate({"libnative.so": elf(), "libpython.zip.so": bundle(elf())})[0], 0)
        result, out = self.run_gate({"libffmpeg.zip.so": bundle(elf(4096))})
        self.assertEqual(result, 1)
        self.assertIn("libffmpeg.zip.so!usr/bin/tool", out)

    def test_outer_elf_not_waived(self):
        self.assertEqual(self.run_gate({"libordinary.so": elf(4096), "libpython.zip.so": bundle(elf())})[0], 1)

    def test_unknown_zip_and_malformed_archive_rejected(self):
        for name, data in [("surprise.zip.so", bundle(elf())), ("libpython.zip.so", b"not a ZIP"),
                           ("libffmpeg.zip.so", bundle(b"not ELF"))]:
            self.assertEqual(self.run_gate({name: data})[0], 1)

    def test_malformed_nested_library_rejected(self):
        result = io.BytesIO()
        with zipfile.ZipFile(result, "w") as archive:
            archive.writestr("usr/bin/tool", elf())
            archive.writestr("usr/lib/damaged.so.1", b"not ELF")
        self.assertEqual(self.run_gate({"libpython.zip.so": result.getvalue()})[0], 1)

    def test_page_offset_congruence(self):
        malformed = bytearray(elf())
        struct.pack_into("<Q", malformed, 64 + 8, 4096)
        self.assertEqual(self.run_gate({"liboffset.so": malformed})[0], 1)


if __name__ == "__main__":
    unittest.main()
