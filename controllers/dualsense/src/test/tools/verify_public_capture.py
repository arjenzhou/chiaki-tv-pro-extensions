#!/usr/bin/env python3
# SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
"""Recheck Nielk1's public subpacket columns. No network or device I/O."""
import argparse
from collections import Counter
import ctypes as c
import ctypes.util
import hashlib
import json
from pathlib import Path

from inspect_dualsense import mux, require

# https://github.com/egormanga/SAxense/issues/1
SOURCE_SHA256 = "ee430ffac7a7b5e72c01246da1f0bba7a360bf5c21533efef2db2d83a9c52134"


def opus_checks(chunks):
    # Ask libopus to validate only framing/channel count/duration, never decode or play audio.
    library = c.util.find_library("opus") or "libopus.so.0"
    lib = c.CDLL(library)
    lib.opus_get_version_string.restype = c.c_char_p
    lib.opus_packet_get_nb_samples.argtypes = [c.c_char_p, c.c_int32, c.c_int32]
    lib.opus_packet_get_nb_channels.argtypes = [c.c_char_p]
    lib.opus_packet_parse.argtypes = [c.c_char_p, c.c_int32, c.POINTER(c.c_ubyte),
                                      c.POINTER(c.c_void_p), c.POINTER(c.c_int16), c.POINTER(c.c_int)]
    count = 0
    for chunk in chunks:
        require(len(chunk) == 200)
        frames = (c.c_void_p * 48)()
        sizes = (c.c_int16 * 48)()
        shape = lib.opus_packet_parse(chunk, len(chunk), None, frames, sizes, None)
        require(shape == 1 and sizes[0] == 199, "unexpected Opus framing")
        require(lib.opus_packet_get_nb_samples(chunk, len(chunk), 48000) == 480, "unexpected duration")
        require(lib.opus_packet_get_nb_channels(chunk) == 2, "unexpected channel count")
        count += 1
    return {"library": lib.opus_get_version_string().decode("ascii"), "stereo_10ms_packets": count}


def audit(path, check_opus=False):
    with path.open("rb") as f:
        raw = f.read(2097153)
    digest = hashlib.sha256(raw).hexdigest()
    require(digest == SOURCE_SHA256, "expected the exact public column dump, without edits")
    lines = raw.decode("utf-8-sig").splitlines()
    kinds, audio, short, truncated = Counter(), [], Counter(), []
    state = trigger = active = haptic = 0
    output_flags, config_frames = Counter(), []
    switch_candidates = switch_nonzero = 0
    starts, switch_forms = {}, set()
    for number, line in enumerate(lines, 1):
        config_counter = None
        audio_count = 0
        # Spaces are column boundaries, do not borrow bytes from another block.
        for col in line.split():
            packet = bytes.fromhex(col)
            try:
                records = mux(packet)
            except ValueError:
                truncated.append({"line": number, "tag": hex(packet[0]), "observed": len(packet)-2,
                                  "expected": packet[1] * (2 if packet[0] & 64 else 1)})
                continue
            require(len(records) == 1 and records[0]["字节数"] == len(packet)-2)
            item = records[0]
            kinds[item["标签"] + "/" + str(packet[1])] += 1
            if "控制区" in item:
                state += 1
                output_flags[" ".join(f"{v:02x}" for v in item["控制区"]["使能位"])] += 1
                trigger += int(any(side in item["控制区"] for side in ("左扳机", "右扳机")))
            if packet[0] == 0x97 or packet[0] == 0x91 and packet[1] in (1, 2, 6):
                key = f"0x{packet[0]:02x}/{packet[1]}"
                starts.setdefault(key, [number, number])[1] = number
            if packet[0] == 0x97:
                switch_forms.add(packet)
                switch_candidates += 1
                switch_nonzero += item["首字节非零"]
            if "帧计数候选" in item:
                config_counter = item["帧计数候选"]
            if packet[0] in (0x95, 0xd5):
                audio_count += item["块数"]
                audio.extend(packet[i:i+200] for i in range(2, len(packet), 200))
            elif "非零块数" in item:
                haptic += item["块数"]
                active += item["非零块数"]
            elif packet[0] == 0x91 and packet[1] < 3:
                short[packet[2:].hex()] += 1
        if config_counter is not None:
            config_frames.append((config_counter, audio_count))
    # This is an excerpt, so a discontinuity is not evidence of connection loss.
    pairs = len(config_frames) - 1
    continuous = sum((a + delta) % 256 == b for (a, delta), (b, _) in zip(config_frames, config_frames[1:]))
    # Include the alternative interpretation. Counting the current rather than the
    # preceding row assumes an end offset instead of an offset to the first sample.
    end_offset = sum((a + delta) % 256 == b for (a, _), (b, delta) in zip(config_frames, config_frames[1:]))
    result = {"first_last_rows": starts, "distinct_switch_forms": len(switch_forms),
              "end_offset_matches": end_offset, "sha256": digest, "rows": len(lines), "valid_blocks": sum(kinds.values()),
              "subpacket_tags_and_lengths": kinds, "short_config": short, "truncated": truncated,
              "control_enable_flags": output_flags,
              "config_counter": {"frames": len(config_frames), "continuous": continuous, "other": pairs - continuous},
              "switch_candidates": switch_candidates, "switch_first_nonzero": switch_nonzero,
              "state_blocks": state, "trigger_enabled": trigger, "haptic_blocks_64B": haptic,
              "haptic_nonzero_64B": active, "audio_blocks_200B": len(audio)}
    if check_opus:
        result["opus"] = opus_checks(audio)
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("sample", type=Path)
    parser.add_argument("--opus", action="store_true", help="also check packet structure via local libopus")
    args = parser.parse_args()
    print(json.dumps(audit(args.sample, args.opus), ensure_ascii=False, indent=2, sort_keys=True))
