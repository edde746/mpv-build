#!/usr/bin/env python3
"""Tests for licenses.py's rules on the pinned sources they read.

testdata/ holds byte-exact copies of those sources (see testdata/PROVENANCE).

Run: python3 scripts/test_licenses.py
"""

import hashlib
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
TESTDATA = HERE / "testdata"
sys.path.insert(0, str(HERE))

import licenses  # noqa: E402


class FixtureTest(unittest.TestCase):
    def test_fixtures_are_the_recorded_bytes(self):
        recorded = {}
        for line in (TESTDATA / "PROVENANCE").read_text(encoding="utf-8").splitlines():
            fields = line.strip().lstrip("#").split()
            if len(fields) == 2 and len(fields[0]) == 64:
                recorded[fields[1]] = fields[0]
        self.assertTrue(recorded)
        for name, digest in recorded.items():
            with self.subTest(fixture=name):
                self.assertEqual(hashlib.sha256((TESTDATA / name).read_bytes()).hexdigest(), digest)


class WindowsVulkanTest(unittest.TestCase):
    """The windows group's Vulkan loader: its root licence and its two licence comments, whole."""

    def test_the_loaders_texts_are_collected_whole(self):
        source = TESTDATA / "vulkan-loader"
        with tempfile.TemporaryDirectory() as out:
            licenses.collect("vulkan", source, Path(out), "windows")
            texts = Path(out) / "vulkan"
            self.assertEqual((texts / "LICENSE.txt").read_bytes(), (source / "LICENSE.txt").read_bytes())
            # cJSON's MIT text wraps "DEALINGS IN" / "THE SOFTWARE." over two lines; the excerpt ends with the second.
            cjson = (source / "loader" / "cJSON.c").read_bytes().splitlines(keepends=True)
            self.assertEqual((texts / "loader" / "cJSON.c.txt").read_bytes(), b"".join(cjson[1:20]))
            self.assertTrue(cjson[19].endswith(b"  THE SOFTWARE.\n"), cjson[19])
            dirent = (texts / "loader" / "dirent_on_windows.c.txt").read_bytes()
            self.assertTrue(dirent.lstrip().startswith(b"Copyright Kevlin Henney"), dirent[:80])
            self.assertTrue(dirent.rstrip().endswith(b"please get in touch."), dirent[-80:])


if __name__ == "__main__":
    unittest.main()
