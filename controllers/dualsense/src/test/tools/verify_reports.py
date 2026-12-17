#!/usr/bin/env python3
# SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
"""Compare public HID report descriptors with the transport map. No device I/O."""
import argparse
import re
from collections import Counter
from pathlib import Path

if __package__:
    from .report_lengths import LENGTHS
else:
    from report_lengths import LENGTHS

KINDS = {0x80: "Input", 0x90: "Output", 0xB0: "Feature"}


def reports(raw):
    """Count all fields including padding. Support HID short items and global push/pop."""
    bits = Counter()
    report = size = count = offset = 0
    stack = []
    while offset < len(raw):
        tag = raw[offset]
        offset += 1
        length = (0, 1, 2, 4)[tag & 3]
        if tag == 0xFE or offset + length > len(raw):
            raise ValueError("unsupported long item or truncated descriptor")
        value = int.from_bytes(raw[offset:offset + length], "little")
        offset += length
        kind = tag & 0xFC
        if kind == 0x84:
            if not 1 <= value <= 255:
                raise ValueError("invalid report ID")
            report = value
        elif kind == 0x74:
            size = value
        elif kind == 0x94:
            count = value
        elif kind == 0xA4:
            stack.append((report, size, count))
        elif kind == 0xB4:
            if not stack:
                raise ValueError("global pop without push")
            report, size, count = stack.pop()
        elif kind in KINDS:
            if not (report and count and size):
                raise ValueError("expected nonempty numbered report")
            bits[KINDS[kind], report] += size * count
    if stack or not bits:
        raise ValueError("incomplete descriptor")
    return {key: 1 + (value + 7) // 8 for key, value in bits.items()}


def read_descriptor(path):
    if path.suffix != ".txt":
        return path.read_bytes()
    # Nondebug's annotated text. Exclude comment examples and identifiers.
    return bytes(int(x, 16) for line in path.read_text().splitlines()
                 for x in re.findall(r"0x([0-9a-fA-F]{2})\b", line.partition("//")[0]))


def compare(usb, bluetooth):
    for bus, name, path in (("usb", "USB", usb), ("bt", "Bluetooth", bluetooth)):
        expected = {(kind.title(), rid): length for (link, kind, rid), length in LENGTHS.items() if link == bus}
        raw = read_descriptor(path)
        actual = reports(raw)
        if expected != actual:
            for key in sorted(set(actual) | set(expected)):
                if actual.get(key) != expected.get(key):
                    print(name, key[0], hex(key[1]), "map", expected.get(key), "descriptor", actual.get(key))
            raise SystemExit(1)
        print(name, len(raw), "bytes", len(actual), "reports matched")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("usb", type=Path)
    parser.add_argument("bluetooth", type=Path)
    args = parser.parse_args()
    compare(args.usb, args.bluetooth)
