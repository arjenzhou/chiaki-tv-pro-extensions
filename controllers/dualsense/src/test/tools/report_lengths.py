# SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
"""DualSense CFI-ZCT1W HID report lengths in bytes, including the report ID.

Verify against https://github.com/nondebug/dualsense with verify_reports.py.
Report IDs are scoped to the transport and direction. None means absent.
"""

# Direction, report ID, USB bytes, Bluetooth bytes.
_REPORTS = (
    ("input", 0x01, 64, 10),
    ("input", 0x31, None, 78),
    ("output", 0x02, 48, None),
    ("output", 0x31, None, 78),
    ("output", 0x32, None, 142),
    ("output", 0x33, None, 206),
    ("output", 0x34, None, 270),
    ("output", 0x35, None, 334),
    ("output", 0x36, None, 398),
    ("output", 0x37, None, 462),
    ("output", 0x38, None, 526),
    ("output", 0x39, None, 547),
    ("feature", 0x05, 41, 41),
    ("feature", 0x08, 48, 48),
    ("feature", 0x09, 20, 20),
    ("feature", 0x0A, 27, None),
    ("feature", 0x20, 64, 64),
    ("feature", 0x21, 5, None),
    ("feature", 0x22, 64, 64),
    ("feature", 0x80, 64, 64),
    ("feature", 0x81, 64, 64),
    ("feature", 0x82, 10, 10),
    ("feature", 0x83, 64, 64),
    ("feature", 0x84, 64, None),
    ("feature", 0x85, 3, None),
    ("feature", 0xA0, 2, None),
    ("feature", 0xE0, 64, None),
    ("feature", 0xF0, 64, 64),
    ("feature", 0xF1, 64, 64),
    ("feature", 0xF2, 16, 16),
    ("feature", 0xF4, 64, None),
    ("feature", 0xF5, 4, None),
)


def _lengths():
    result = {}
    for kind, rid, usb, bt in _REPORTS:
        for bus, size in (("usb", usb), ("bt", bt)):
            if size is None:
                continue
            key = bus, kind, rid
            if key in result:
                raise ValueError(f"Duplicate HID report {key}")
            result[key] = size
    return result


LENGTHS = _lengths()
