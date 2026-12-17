#!/usr/bin/env python3
# SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
"""Offline black-box check. Build independent DATA records and compare with the app's actual Kotlin decoder."""
from collections import Counter
import os
from pathlib import Path
import subprocess

ROOT = Path(os.environ.get("CHIAKI_APP_ROOT", Path.cwd())).resolve()

# Unique 11-byte fields only. No game binaries, private logs or full reports.
# https://github.com/ReynArts/ApexSenseBridge/issues/35#issuecomment-6077718358
# https://github.com/ReynArts/ApexSenseBridge/issues/35#issuecomment-6090732083
# https://github.com/ReynArts/ApexSenseBridge/issues/51
# https://github.com/ReynArts/ApexSenseBridge/issues/55
# https://github.com/ReynArts/ApexSenseBridge/issues/58
EXAMPLES = {
    "2201023900000000000000": "0x22 COMPOUND zones=0..9 Bow(strength=2, snap=8)",
    "2209003900000000000000": "0x22 COMPOUND zones=0..3 Bow(strength=2, snap=8)",
    "2180030000000000000000": "0x21 RESISTANCE levels=0000000111",
    "2100020000000000000000": "0x21 RESISTANCE levels=0000000001",
    "21c0030000000000000000": "0x21 RESISTANCE levels=0000001111",
    "26ff03499224090000b400": "0x26 VIBRATION levels=2222222222 freq=180",
    "0500000000000000000000": "0x05 OFF",
    "0000000000000000000000": "0x00 EMPTY",
}


def effects(slot, prefix, left, right):
    a, expect_a = left
    b, expect_b = right
    payload = (b"\xff" * prefix + bytes([slot, a[0], b[0], 0x12, 0x34]) + a[1:] + b[1:])
    meta = f"slot={slot} size={25+prefix} selector={slot} prefix={prefix}"
    return "DATA11 " + payload.hex(), f"{meta} L={expect_a} | R={expect_b}"


def zoned(mask, vibration, side):
    # Vary every 3-bit strength independently of the zone mask. Disabled zones must read zero.
    strengths = [(mask + 3 * i + 5 * side) % 8 for i in range(10)]
    packed = sum(x << (3 * i) for i, x in enumerate(strengths))
    levels = "".join(str(x + 1 if mask & (1 << i) else 0) for i, x in enumerate(strengths))
    speed = 1 + mask % 255 if vibration else 0
    kind = 0x26 if vibration else 0x21
    packet = bytes([kind]) + mask.to_bytes(2, "little") + packed.to_bytes(4, "little") + bytes([0, 0, speed, 0])
    name = f"0x26 VIBRATION levels={levels} freq={speed}" if vibration else f"0x21 RESISTANCE levels={levels}"
    return packet, name


def vectors():
    examples = [(bytes.fromhex(h), expected) for h, expected in EXAMPLES.items()]
    for slot in range(4):
        for prefix in (0, 8):
            for i, record in enumerate(examples):
                yield "example", *effects(slot, prefix, record, examples[(i+1) % len(examples)])
            for mask in range(1, 1024):
                left = zoned(mask, (slot + prefix // 8) % 2, 0)
                right = zoned(1024-mask, not ((slot + prefix // 8) % 2), 1)
                yield "zones", *effects(slot, prefix, left, right)
    for selector in range(256):
        left, right = selector ^ 90, 255 - selector
        data = bytes((selector, left, right)).hex()
        meta = f"slot={selector % 4} size=3 selector={selector} prefix=0"
        yield "rumble", "DATA7 " + data, f"{meta} Motors(left={left}, right={right})"
    names = ("OFF", "STRONG", "MEDIUM", "WEAK")
    for slot in range(4):
        for prefix in (0, 8):
            for l, hl in enumerate(names):
                for r, tr in enumerate(names):
                    body = bytes([slot, 1, 8, 0xA5, 1, 9, 8, 1, 0, 0, 0, 0, l, r, 0, 0, 0])
                    raw = (bytes([0xad]) * prefix + body).hex()
                    meta = f"slot={slot} size={prefix + 17} selector={slot} prefix={prefix}"
                    yield "pad", "DATA9 " + raw, f"{meta} rgb=0108a5 reset={str(slot == 0).lower()} haptics={hl} triggers={tr}"


def check():
    data = list(vectors())
    command = ["bash", str(ROOT / "scripts/replay-controller-feedback.sh")]
    proc = subprocess.run(command, cwd=ROOT, input="".join(line + "\n" for _, line, _ in data),
                          capture_output=True, text=True, env=dict(os.environ, LC_ALL="C"), timeout=360)
    if proc.returncode:
        raise SystemExit(proc.stderr[-1200:])
    output = proc.stdout.splitlines()
    if len(output) != len(data):
        raise SystemExit(f"{len(output)} responses to {len(data)} records")
    for index, (entry, actual) in enumerate(zip(data, output), 1):
        if actual != entry[2]:
            raise SystemExit(f"Mismatch {entry[0]} #{index}: {actual!r} vs {entry[2]!r}")
    print("PASS", len(data), dict(Counter(entry[0] for entry in data)))


if __name__ == "__main__":
    check()
