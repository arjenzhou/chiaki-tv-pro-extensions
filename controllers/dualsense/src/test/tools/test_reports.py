# SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
"""Exercise descriptor verification independently of any Markdown checkout."""
import contextlib
import io
import tempfile
import unittest
from pathlib import Path

from report_lengths import LENGTHS
from verify_reports import compare, reports


class ReportLengthsTest(unittest.TestCase):
    def test_ids_are_scoped_to_direction_and_transport(self):
        self.assertEqual((64, 10), tuple(LENGTHS[bus, "input", 1] for bus in ("usb", "bt")))
        self.assertEqual(78, LENGTHS["bt", "input", 0x31])
        self.assertEqual(78, LENGTHS["bt", "output", 0x31])
        self.assertNotIn(("usb", "output", 0x31), LENGTHS)
        self.assertEqual({("Input", 1): 2, ("Output", 1): 3},
                         reports(bytes.fromhex("85 01 75 04 95 01 81 03 a4 95 04 91 02 b4 81 03")))

    def test_both_descriptors_are_required_to_match(self):
        with tempfile.TemporaryDirectory() as tmp, contextlib.redirect_stdout(io.StringIO()):
            usb, bt = Path(tmp) / "usb.bin", Path(tmp) / "bt.bin"
            for bus, path in (("usb", usb), ("bt", bt)):
                raw = bytearray()
                for (link, kind, report_id), size in LENGTHS.items():
                    if link == bus:
                        raw.extend([0x85, report_id, 0x75, 8, 0x96])
                        raw.extend((size - 1).to_bytes(2, "little"))
                        raw.extend([{"input": 0x81, "output": 0x91, "feature": 0xb1}[kind], 2])
                path.write_bytes(raw)
            compare(usb, bt)
            bt.write_bytes(bt.read_bytes()[:-9])
            with self.assertRaises(SystemExit):
                compare(usb, bt)
