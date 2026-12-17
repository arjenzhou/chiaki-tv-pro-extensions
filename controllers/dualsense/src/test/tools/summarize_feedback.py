#!/usr/bin/env python3
# SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
"""Read ONLY one ChiakiFeedback summary group. No device IO. Never infer a physical effect."""
import argparse
import json
import re
import sys

PAIR = re.compile(r"[0-9a-fA-F]{22}/[0-9a-fA-F]{22}")
NUMBER = re.compile(r"[0-9]{1,12}")
TYPE = re.compile(r"([0-9a-f]{2})=([0-9]{1,12})")
MODES = {"TRIGGER_VIBRATION", "TRIGGER_CUES", "WAVEFORM"}
PATHS = ("path_no_target", "path_muted", "path_native", "path_motor", "path_unavailable")


def check(ok):
    if not ok:
        raise ValueError("请输入单次诊断的完整 routes、correlation 和 effect_programs 三行。不要混合玩家或多次汇总。")


def fields(line):
    result = {}
    for item in line.split():
        key, sep, value = item.partition("=")
        check(sep and key not in result)
        result[key] = value
    return result


def count(data, key):
    value = data.get(key, "")
    check(NUMBER.fullmatch(value))
    return int(value)


def types(data, key):
    value = data.get(key, "")
    check(value.startswith("[") and value.endswith("]"))
    if value == "[-]":
        return {}
    result = {}
    for item in value[1:-1].split(","):
        if item == "more":
            result["截断"] = True
            continue
        match = TYPE.fullmatch(item)
        check(match)
        label = "0x" + match[1]
        check(label not in result)
        result[label] = int(match[2])
    return result


def pcm(c, key):
    value = c.get(key, "")
    check(value.startswith("[") and value.endswith("]"))
    row = value[1:-1].split(",")
    if row == ["0", "-", "-"]:
        return {"单元数": 0}
    check(len(row) == 3 and all(NUMBER.fullmatch(s) for s in row))
    n, avg, peak = map(int, row)
    check(n > 0 and avg <= peak)
    return {"单元数": n, "平均RMS": avg, "最高RMS": peak}


def numbers(row, key, size):
    items = row.get(key, "").split(",")
    check(len(items) == size and all(NUMBER.fullmatch(s) for s in items))
    return list(map(int, items))


def phases(row):
    names = ("静止", "松手后300毫秒", "只按左", "只按右", "双侧", "行程待确认")
    result = {"先左后右_先右后左_同时": numbers(row, "overlap", 3)}
    for key, side in (("l", "左"), ("r", "右")):
        depth = numbers(row, "depth_" + key, 10)
        late = numbers(row, "late_" + key, 3)
        check(sum(late) <= sum(depth))
        result[side] = {"程序到达时行程十段": depth, "迟到程序_振动区内_区外_其他": late,
                       "按住时波形_至300毫秒_至1秒_超过1秒": numbers(row, "hold_" + key, 3)}
    motors, pairs = numbers(row, "motors_by_phase", 6), numbers(row, "pairs_by_phase", 6)
    for i, key in enumerate(("rest", "tail", "left", "right", "both", "uncertain")):
        label = "stereo_" + key
        item = {"普通马达": motors[i], "扳机程序对": pairs[i]}
        if row.get(label) == "0":
            item["波形数"] = 0
        else:
            n, left, right, pl, pr = numbers(row, label, 5)
            check(n > 0 and left <= pl <= 32768 and right <= pr <= 32768)
            item.update({"波形数": n, "左右平均RMS": [left, right], "左右峰值": [pl, pr]})
        result[names[i]] = item
    return result


def native(row):
    path = row.get("transport")
    check(path in {"usb", "bluetooth", "none", "usb_pending", "wireless_pending"})
    item = {"通道": path}
    if "pcm_state" in row or "trigger_state" in row:
        states = {"OFF", "UNAVAILABLE", "READY", "ROUTED", "ROUTE_MISSING", "WRITE_FAILED",
                  "WRITE_ACCEPTED", "SHORT_WRITE", "NO_PERMISSION", "UNMATCHED", "INTERFACE_BUSY",
                  "FORMAT_MISSING", "ROUTE_CHECKING", "RESET", "WIRELESS_PERMISSION",
                  "SERVICE_MISSING", "SERVICE_BLOCKED", "AMBIGUOUS", "LINK_LOST"}
        for label, key in (("扳机", "trigger_state"), ("双声道触觉", "pcm_state")):
            check(row.get(key) in states)
            item[label] = row[key]
    for key in ("pending_total", "replayed", "refused", "discarded_pending", "cue_masked"):
        item[key] = count(row, key)
    check(row.get("pending") in ("true", "false"))
    item["等待绑定"] = row["pending"] == "true"
    if any(k.startswith("wave_") or k == "trigger_wait_ms" for k in row):
        modes = {"SINGLE": "单帧", "PAIRED": "双帧合并"}
        mode = row.get("wave_mode")
        check(path == "bluetooth" and mode in modes)
        singles, pairs = count(row, "wave_single"), count(row, "wave_pair")
        pad = count(row, "wave_pad")
        mean, peak = count(row, "wave_mean_us"), count(row, "wave_peak_us")
        check((mode == "PAIRED" or pairs == 0) and pad <= 31*(singles+pairs) and mean <= peak)
        check(singles+pairs > 0 or peak == 0)
        item["蓝牙发送"] = {
            "模式": modes[mode], "单帧报告": singles, "双帧报告": pairs,
            "接口接受的有效采样帧": (singles + 2*pairs)*32 - pad,
            "补零帧": pad, "过期块": count(row, "wave_expired"),
            "平均写入微秒": mean, "最长写入微秒": peak,
            "扳机最长等待毫秒": count(row, "trigger_wait_ms")
        }
    status = row.get("actuator_readback", "")
    if status in ("unknown", "unavailable"):
        item["回读"] = status
    else:
        codes = {"unknown", "resist_ready", "resist_active", "detent_ready",
                 "detent_pulling", "detent_passed", "vibration_ready", "vibration_active"}
        values = status.split("/")
        check(path == "usb" and len(values) == 2 and all(side in codes for side in values))
        item["左右机构状态"] = values
    return item


def opaque(raw):
    if raw == "-":
        return {}
    result = {}
    for part in raw.split(","):
        if part == "more":
            result["截断"] = True
            continue
        match = re.fullmatch(r"([1-9a-f][0-9a-f]?)=([0-9]{1,12})", part)
        check(match)
        label = "0x" + match[1].zfill(2)
        check(label not in result)
        result[label] = int(match[2])
    return result


def ordered_rows(text, total):
    """V11 host-only samples. Do not guess a target flag or join to a user's input."""
    if text == "-":
        check(total == 0)
        return {"更早未保留条数": 0, "连续段": []}
    runs = text.split(",")
    check(1 <= len(runs) <= 12)
    result = []
    previous = None
    retained = 0
    empty = "00" * 11
    for run in runs:
        found = re.fullmatch(r"(0|8|16)\.([0-9a-f]{50})\.([1-9][0-9]{0,11})", run)
        check(found)
        prefix, row, repeat = int(found[1]), found[2], int(found[3])
        check((prefix, row) != previous)
        previous = prefix, row
        retained += repeat
        slot = int(row[:2], 16)
        check(slot < 4)
        left = row[2:4] + row[10:30]
        right = row[4:6] + row[30:50]
        result.append({"槽位": slot, "前缀长度": prefix, "连续条数": repeat,
                       "偏移3": "0x" + row[6:8], "偏移4": "0x" + row[8:10],
                       "左类型": "0x" + left[:2], "右类型": "0x" + right[:2],
                       "左全零": left == empty, "右全零": right == empty,
                       "规范化行": row})
    check(retained <= total and (retained == total or len(runs) == 12))
    return {"更早未保留条数": total - retained, "连续段": result}


def parse(text):
    """Accept app-only message bodies, optionally including the Android tag and slot prefix."""
    check(0 < len(text) <= 24576)
    group, slots = {}, set()
    for raw in text.splitlines():
        if not raw.strip():
            continue
        check(len(raw) <= 4096)
        line = re.sub(r"^.*?\bChiakiFeedback\s*:\s*", "", raw.strip(), count=1)
        if line.startswith("wire "):
            check("wire" not in group and not slots)
            group["wire"] = fields(line[5:])
            continue
        if line.startswith("native "):
            check("native" not in group and not slots)
            group["native"] = fields(line[7:])
            continue
        slot = 0
        if line.startswith("slot="):
            check(re.match(r"^slot=[123] ", line))
            slot, line = int(line[5]), line[7:]
        slots.add(slot)
        key, _, value = line.partition(" ")
        if key.startswith("mode=") and slot:
            key, value = "routes", line
        check(key not in group and key in ("routes", "correlation", "effect_programs"))
        if key == "effect_programs":
            samples = [] if value == "-" else value.split()
            check(value and len(samples) <= 8 and all(PAIR.fullmatch(s) for s in samples))
            group[key] = samples
        else:
            group[key] = fields(value)
    check(len(slots) == 1 and {"routes", "correlation", "effect_programs"} <= group.keys())
    check("native" not in group or slots == {0})
    return slots.pop(), group


def explain(text):
    slot, group = parse(text)
    r, c = group["routes"], group["correlation"]
    mode = r.get("mode")
    check(mode in MODES)
    pairs = count(r, "pairs")
    path = {k[5:]: count(r, k) for k in PATHS}
    check(sum(path.values()) == pairs)
    seen = {k: types(r, k) for k in ("L", "R")}
    at_press = {k: types(c, "pull_" + k) for k in ("L", "R")}
    for distribution in seen.values():
        check("截断" in distribution or sum(distribution.values()) == pairs)
    count_keys = ("vibration", "resistance", "detent", "compound", "off", "invalid", "unknown")
    kinds = {k: count(r, k) for k in count_keys}
    if "empty" in r:
        kinds["empty"] = count(r, "empty")
    check(sum(kinds.values()) == 2*pairs)
    result = {"玩家槽": slot, "模式": mode, "接收程序对": pairs, "各侧类型": seen,
              "各类型单侧合计": kinds, "按下时的程序类型": at_press, "路由次数": path,
              "按下次数": [count(r, "travel_l"), count(r, "travel_r")],
              "按下时没有程序": count(c, "without_program"),
              "触觉波形按下后300毫秒": pcm(c, "pcm_300ms"),
              "触觉波形松开时": pcm(c, "pcm_released"),
              "按下后300毫秒内的程序更新": count(c, "pairs_300ms"),
              "按下后300毫秒内的非零普通马达包": count(c, "motors_300ms"),
              "最近不同程序对样本数": len(group["effect_programs"]),
              "执行回读": "摘要没有硬件执行回执"}
    if "wire" in group:
        wire = group["wire"]
        counts = wire.get("data7_9_11", "").split(",")
        check(len(counts) == 3 and all(NUMBER.fullmatch(n) for n in counts))
        result["全会话接收"] = {"DATA7_9_11": list(map(int, counts)),
                                "异常消息": count(wire, "invalid"),
                                "未绑定效果对": count(wire, "unbound_pairs"),
                                "双侧全零对": count(wire, "empty_pairs")}
        if "data11_runs" in wire:
            result["扳机报文顺序样本"] = ordered_rows(wire["data11_runs"], int(counts[2]))
        if "ext3" in wire or "ext4" in wire:
            result["未定含义的非零字节"] = {k: opaque(wire.get(k, "")) for k in ("ext3", "ext4")}
    if "overlap" in c or "stereo_rest" in c:
        result["按压与反馈分段"] = phases(c)
    if "native" in group:
        result["原生输出"] = status = native(group["native"])
        if "左右机构状态" in status:
            result["执行回读"] = "USB 单次机构状态，不能证明某条程序已执行或手感一致"
    result["输出"] = out = {k: count(r, k) for k in
                        ("cue_forwarded", "cue_requested", "cue_failed", "native_queued",
                         "bound_writes", "bound_drops")}
    notes = []
    if result.get("原生输出", {}).get("cue_masked"):
        notes.append("普通震动占用期间有模拟提示被抑制。")
    if result.get("原生输出", {}).get("等待绑定"):
        notes.append("最近一次扳机程序尚未进入输出队列。")
    if "按压与反馈分段" in result:
        notes.append("分段按接收时的行程统计，不推断游戏动作和触觉原因。")
    if result["触觉波形按下后300毫秒"]["单元数"] and result["触觉波形松开时"]["单元数"]:
        notes.append("两段都有触觉波形。波形与按压在时间上重叠，不能单凭能量认定为扳机指令。")
    if not pairs:
        notes.append("该槽统计没有已解析的扳机程序，需核对会话接收、解析和玩家绑定。")
    if kinds["unknown"] or kinds["invalid"] or count(r, "malformed_pair"):
        notes.append("存在未知或不合规程序，需用原始效果对回放。")
    if mode == "TRIGGER_VIBRATION" and pairs and not kinds["vibration"]:
        notes.append("没有识别到可供默认模拟的振动程序。阻力或回弹不会自动转成普通短震。")
    if path["no_target"] or path["unavailable"] or path["muted"]:
        notes.append("部分效果缺少绑定、没有可用路径或被静音，详见路由次数。")
    if out["cue_failed"]:
        notes.append("至少一次模拟请求报告不可用或错误。")
    if out["cue_requested"]:
        notes.append("有模拟短震交给 Android，实际感受未知。")
    elif out["cue_forwarded"]:
        notes.append("模拟提示已转发，摘要中没有成功请求。需核对输出队列和当前绑定。")
    elif path["motor"] and kinds["vibration"]:
        notes.append("有振动程序及模拟路径记录，未见短震转发。需分别核对左右、有效区和时序，汇总不能将两次记录配对。")
    if out["bound_writes"] or out["native_queued"]:
        notes.append("原生排队和写入分开统计，写入可能包括复位。")
    if result.get("全会话接收", {}).get("异常消息"):
        notes.append("本次会话有未通过校验的消息，不能仅凭已解码计数推断主机没发。")
    result["判读"] = notes
    return result


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--programs", action="store_true", help="仅输出规范化扳机程序，供 Kotlin 回放")
    args = cli.parse_args()
    try:
        text = sys.stdin.read(24577)
        result = explain(text)
        if args.programs:
            print("effect_programs", " ".join(parse(text)[1]["effect_programs"]) or "-")
        else:
            print(json.dumps(result, ensure_ascii=False, indent=2))
    except ValueError as exc:
        cli.error(str(exc))
