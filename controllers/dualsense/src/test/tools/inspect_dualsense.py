#!/usr/bin/env python3
# SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
"""离线解读单帧标准 DualSense HID 或单条已分流的 PS5 遥玩载荷。永不访问设备。"""
import argparse
import json
import math
import struct
import sys
import zlib

if __package__:
    from .report_lengths import LENGTHS
else:
    from report_lengths import LENGTHS

BUTTONS = ("方", "叉", "圈", "三角", "L1", "R1", "L2", "R2", "Create", "Options",
           "L3", "R3", "PS", "触控板按下", "麦克风静音键")
DPAD = ("上", "右上", "右", "右下", "下", "左下", "左", "左上", "中立")
LEVELS = ("关", "强", "中", "弱")
FEATURES = {5: "传感器校准", 8: "蓝牙控制（社区标注）", 9: "配对资料", 10: "配对设置",
            32: "固件版本", 33: "音频控制", 34: "版本信息（定义不一致）",
            128: "测试类", 129: "测试结果", 130: "校准类", 131: "校准数据",
            132: "个体数据（社区标注）", 133: "个体数据结果（社区标注）",
            160: "固件升级模式（社区标注）", 224: "系统配置（社区标注）",
            240: "主机认证相关操作（抓包与旧表标注冲突）", 241: "私有响应（定义未定）",
            242: "主机认证状态（社区抓包）", 244: "更新操作（社区标注）", 245: "更新状态（社区标注）"}


def require(ok, msg="字段或帧长不符"):
    if not ok:
        raise ValueError(msg)


def touch(p):
    if p[0] & 128:
        return None
    return {"ID": p[0] & 127, "X": p[1] | ((p[2] & 15) << 8), "Y": p[2] >> 4 | p[3] << 4}


# Native input status is interpreted in the context of its effect family.
# The wire uses a single enumerated value per side. Never manufacture this from pressure.
TRIGGER_STATES = ("关闭", "阻力待命", "阻力已加载", "卡点待命", "卡点触发中", "卡点已触发",
                  "振动待命", "正在振动")


def state_name(value):
    return TRIGGER_STATES[value] if 0 <= value < 8 else "未知值" if value == 255 else "未定义"


def unpack_orientation(word):
    # v9/v12 compress_quat discards the component with the largest absolute value.
    # Two unused high bits, sign bit, two-bit index, three nine-bit coordinates.
    if word >> 30:
        return None
    skip = (word >> 1) & 3
    values = [(((word >> (3+9*i)) & 511) * 2 / 511 - 1) / math.sqrt(2) for i in range(3)]
    residual = 1 - sum(x*x for x in values)
    if residual < 0:
        return None
    largest = math.sqrt(residual)
    if any(abs(x) > largest + 0.012 for x in values):
        return None
    values.insert(skip, -largest if word & 1 else largest)
    return tuple(round(x, 6) for x in values)


def read_pad(p, short):
    keys = p[4:7] if short else p[7:10]
    mask = int.from_bytes(keys, "little") >> 4
    hat = keys[0] & 15
    # 蓝牙简报最后六位是计数，不以此推断独立的静音按钮。
    flags = BUTTONS[:14] if short else BUTTONS
    result = {"摇杆XY": list(p[:4]), "L2/R2行程": list(p[7:9] if short else p[4:6]),
              "方向": DPAD[hat] if hat < 9 else "未知",
              "按下": [v for i, v in enumerate(flags) if mask >> i & 1]}
    if not short:
        def actuator(status, code):
            status_code = status >> 4
            states = {1: (1, 2), 2: (3, 4, 5), 3: (6, 7)}.get(code, ())
            mapped = states[status_code] if status_code < len(states) else None
            return {"停止位置码": status & 15, "状态码": status_code, "效果码": code,
                    "效果族": {0: "复位或其他", 1: "阻力", 2: "扳机卡点", 3: "扳机振动"}.get(code, "未确认"),
                    "回读阶段": state_name(mapped) if mapped is not None else "未确认",
                    "遥玩状态码候选": mapped}
        result.update({"扳机回读": {"左": actuator(p[42], p[47] >> 4), "右": actuator(p[41], p[47] & 15)},
                       "陀螺仪原始值": struct.unpack_from("<3h", p, 15),
                       "加速度原始值": struct.unpack_from("<3h", p, 21),
                       "传感器时钟": int.from_bytes(p[27:31], "little"),
                       "触点": [pt for pt in (touch(p[32:36]), touch(p[36:40])) if pt],
                       "触点时钟": p[40], "回显时钟": int.from_bytes(p[43:47], "little"),
                       "设备时钟": int.from_bytes(p[48:52], "little"),
                       "USB数据连接": bool(p[53] & 8), "USB供电": bool(p[53] & 16),
                       "外置麦克风活动": bool(p[54] & 1), "触觉低通滤波": bool(p[54] & 2),
                       "电量档": p[52] & 15, "充电状态码": p[52] >> 4,
                       "耳机检测": bool(p[53] & 1), "麦克风检测": bool(p[53] & 2),
                       "麦克风静音状态": bool(p[53] & 4)})
    return result


def trigger(kind, args):
    require(len(args) == 10)
    family = {1: "连续阻力", 2: "卡点", 5: "关闭", 6: "振动", 0x11: "受限阻力", 0x12: "受限卡点",
              0x21: "分区阻力", 0x22: "拉力与回弹", 0x23: "交替节奏", 0x24: "斜坡阻力",
              0x25: "分区卡点", 0x26: "分区振动", 0x27: "双振幅切换"}.get(kind, "未确认")
    if not kind and not any(args):
        family = "空块"
    # Only the app's Kotlin decoder validates arguments and decides eligibility.
    return {"类型": f"0x{kind:02x}", "类型标签": family, "参数": list(args)}


def read_control(p):
    require(len(p) >= 47)
    flags, aux, more = p[0], p[1], p[38]
    out = {"使能位": [flags, aux, more]}
    if flags & 1 or more & 4:
        out["兼容马达字段左右"] = [p[3], p[2]]
        out["选择兼容震动"] = bool(flags & 2)
        out["增强兼容震动"] = bool(more & 4)
    if flags & 4:
        out["右扳机"] = trigger(p[10], p[11:21])
    if flags & 8:
        out["左扳机"] = trigger(p[21], p[22:32])
    for bit, name, idx in ((16, "耳机音量", 4), (32, "喇叭音量", 5),
                           (64, "麦克风音量", 6), (128, "音频控制", 7)):
        if flags & bit:
            out[name] = p[idx]
    if flags & 128:
        out["输出路径码"] = (p[7] >> 4) & 3
        out["麦克风输入码"] = p[7] & 3
        out["输入路径码"] = p[7] >> 6
        out["回声消除请求"] = bool(p[7] & 4)
        out["降噪请求"] = bool(p[7] & 8)
    if aux & 1:
        out["麦克风灯"] = p[8]
    if aux & 2:
        out["电源控制"] = p[9]
        out["省电请求"] = [name for bit, name in enumerate(("触摸板", "体感", "触觉", "音频")) if p[9] & (1 << bit)]
        out["麦克风静音请求"] = bool(p[9] & 16)
        out["扬声器静音请求"] = bool(p[9] & 32)
        out["耳机静音请求"] = bool(p[9] & 64)
        out["触觉静音请求"] = bool(p[9] & 128)
    if aux & 4:
        out["灯条RGB"] = list(p[44:47])
    if aux & 8:
        out["释放灯光控制"] = True
    if aux & 16:
        out["玩家灯"] = p[43]
    if aux & 32:
        out["触觉低通请求"] = bool(p[39] & 1)
    if aux & 64:
        # chiaki-ng and dualsensectl agree. Some field tables reverse the nibbles.
        out["马达衰减原值"] = p[36]
        out["马达衰减码"] = {"触觉": p[36] & 15, "扳机": p[36] >> 4}
    if aux & 128:
        out["扬声器前置增益码"] = p[37] & 7
    if more & 1:
        out["玩家灯亮度码"] = p[42]
    if more & 2:
        out["灯条启动设置"] = p[41]
    return out


def mux(p):
    """Walk records without searching for tag bytes inside compressed data."""
    sub = []
    while p and any(p):
        tag = p[0]
        if not tag & 128:
            sub.append({"未识别尾段长度": len(p)})
            break
        require(len(p) >= 2, "子包缺少长度")
        ident, n = tag & 63, p[1]
        count = 2 if tag & 64 else 1
        total = count * n
        require(total > 0 and len(p) >= total + 2, "子包越界或空载荷")
        data = p[2:2+total]
        record = {"标识": f"0x{ident:02x}", "标签": f"0x{tag:02x}", "块数": count,
                  "每块字节": n, "字节数": total}
        kind = {(0x11, 7): "配置", (0x11, 6): "配置", (0x11, 2): "短配置",
                (0x11, 1): "短配置", (0x10, 63): "状态", (0x12, 64): "双声道触觉",
                (0x13, 200): "扬声器音频", (0x15, 200): "扬声器及耳机共用音频",
                (0x16, 200): "耳机音频", (0x17, 11): "连接切换相关候选",
                (0x17, 1): "连接切换相关候选"}.get((ident, n))
        if count == 2 and ident not in (0x12, 0x13, 0x15, 0x16):
            kind = None
        record["社区格式"] = kind or "未确认"
        if tag == 0x90 and n == 63:
            record["控制区"] = read_control(data)
        elif tag == 0x91:
            if n == 1:
                # DualSense Edge observation. Do not apply microphone flag meanings to larger blocks.
                record["Edge短配置"] = {"麦克风回传位": bool(data[0] & 1), "手柄输入位": bool(data[0] & 2),
                                         "未解释位": data[0] & 0xfc}
            elif n == 6 and data[:5] == bytes.fromhex("7f511f6228"):
                record["配置类型"] = "音频及触觉"
                record["帧计数候选"] = data[5]
            elif n == 7 and data[:6] == bytes.fromhex("fe00000000ff"):
                record["配置类型"] = "触觉"
                record["帧计数候选"] = data[6]
            elif n == 4 and data[0] == 0x66:
                record["社区格式"] = "配置"
                record["配置类型"] = "紧凑触觉"
                record["缓冲参数候选"] = list(data[1:3])
                record["帧计数候选"] = data[3]
        elif tag == 0x97 and n in (1, 11):
            record["首字节非零"] = bool(data[0])
            record["其余未解释字节数"] = n - 1
        elif ident == 0x12 and n == 64:
            record["非零块数"] = sum(any(data[i:i+n]) for i in range(0, total, n))
        elif ident in (0x13, 0x15, 0x16) and n == 200:
            # No audio content or compressed bytes are printed.
            record["Opus首字节匹配常见格式"] = all(data[i] == 0xf4 for i in range(0, total, n))
        sub.append(record)
        p = p[2+total:]
    return sub


def feature(transport, raw):
    rid = raw[0]
    info = {"类别": FEATURES[rid], "负载": "省略"}
    if rid not in (5, 0x20):
        return info
    if transport == "bt":
        crc = zlib.crc32(bytes([0xa3]) + raw[:-4]) & 0xffffffff
        require(crc == int.from_bytes(raw[-4:], "little"), "蓝牙特征报告 CRC32 不匹配")
        info["CRC32"] = "通过"
    if rid == 5:
        nums = struct.unpack_from("<17h", raw, 1)
        info.update({"陀螺仪三轴偏置": nums[:3], "陀螺仪三轴正负参考值": nums[3:9],
                     "陀螺仪转速正负参考值": nums[9:11], "加速度三轴正负参考值": nums[11:17]})
    else:
        hw, fw = struct.unpack_from("<II", raw, 24)
        info.update({"硬件版本": f"0x{hw:08x}", "固件版本": f"0x{fw:08x}",
                     "更新版本": f"0x{int.from_bytes(raw[44:46], 'little'):04x}"})
    return info


def hid(transport, direction, raw):
    require(0 < len(raw) <= 547)
    rid = raw[0]
    key = transport, direction, rid
    expected = LENGTHS.get(key)
    require(expected is not None, "该传输和方向无此标准报告")
    padded = key == ("usb", "output", 2) and len(raw) == 63
    require(len(raw) == expected or padded, f"长度应为 {expected}，实际 {len(raw)}")
    res = {"传输": transport, "方向": direction, "报告": f"0x{rid:02x}", "字节数": len(raw)}
    if direction == "feature":
        res.update(feature(transport, raw))
        return res
    if transport == "bt" and rid >= 0x31:
        seed = 0xA1 if direction == "input" else 0xA2
        check = zlib.crc32(bytes((seed,)) + raw[:-4]) & 0xffffffff
        require(check == int.from_bytes(raw[-4:], "little"), "蓝牙 CRC32 不匹配")
        res["CRC32"] = "通过"
    if direction == "input":
        if rid == 0x31 and raw[1] & 15 not in (0, 1):
            res["非手柄状态"] = ("麦克风分片候选，内容省略" if raw[1] & 15 == 2 and raw[3] == 0xd4
                               else "未知输入子类型，内容省略")
            return res
        res["输入"] = read_pad(raw[2 if rid == 0x31 else 1:], transport == "bt" and rid == 1)
    elif transport == "usb":
        res["控制区"] = read_control(raw[1:48])
    elif rid == 0x31 and raw[1] == 0x02:
        # Explicit alternative found in Dualwave. The first flag byte can itself look like a tag.
        res["封装"] = "31 02 社区短头"
        res["控制区"] = read_control(raw[2:49])
    elif rid == 0x31 and raw[1] & 15 == 0 and raw[2] == 0x10:
        res["封装"] = "31 x0 10 标准驱动"
        res["控制区"] = read_control(raw[3:50])
    else:
        require(rid != 0x31 or (raw[1] & 15 == 0 and raw[2] & 128), "未识别的蓝牙 0x31 输出标签")
        res["子包"] = mux(raw[2:-4])
    return res


def channel(samples):
    mean = sum(samples) / len(samples)
    return {"去直流均方根": int(math.sqrt(sum((x-mean)**2 for x in samples)/len(samples))),
            "去直流峰值": min(32768, int(max(abs(x-mean) for x in samples)))}


def history(p):
    require(2 <= len(p) <= 5)
    tag, slot = p[0] & 0xf0, p[0] & 15
    require(slot < 7)
    out = {"槽位": slot}
    if tag in (0xc0, 0xd0):
        require(len(p) == 5)
        out.update({"动作": "抬起" if tag == 0xc0 else "触摸或移动", "触点ID": p[1] & 127,
                    "X": p[2] << 4 | p[3] >> 4, "Y": (p[3] & 15) << 8 | p[4]})
    elif tag == 0x80 and 0x80 <= p[1] <= 0x8b:
        require(len(p) == 3)
        out["按钮"] = ("上","下","左","右","L1","R1","L2","R2","叉","圈","方","三角")[p[1]-128]
        out["压力"] = p[2]
    else:
        require(tag == 0x80 and len(p) == 2 and 0x8c <= (p[1] & ~32) <= 0x91)
        out["按钮"] = ("Options","Create","PS","L3","R3","触控板按下")[(p[1] & ~32) - 0x8c]
        out["按下"] = bool(p[1] & 32)
    return out


def remote(kind, p, version=12):
    require(9 <= version <= 20, "不支持的协议版本")
    if version == 20 and kind in ("data7", "data9", "data11", "data13"):
        require(len(p) > 8, "缺少新版固定消息前缀或正文")
        p = p[8:]

    def seat(selector):
        slot = selector & 15 if version >= 16 else selector
        require(slot < 4, "未知玩家选择码")
        return slot

    if kind == "data13":
        require(version >= 17 and len(p) == 5, "仅识别 v17 起的 5 字节控制器消息")
        return {"选择码": p[0], "未解释负载字节数": 4}

    if kind == "data7":
        require(len(p) == 3, "此离线工具仅支持已核对的 3 字节普通震动")
        return {"槽位": p[0] & 3, "普通震动左右": [p[1], p[2]], "停止普通震动": not (p[1] or p[2])}
    if kind == "data9":
        if len(p) == 4:
            return {"确认包": True}
        require(len(p) in (7, 12, 17, 25))
        a = p[8:] if len(p) in (12, 25) else p
        out = {"玩家号": seat(a[0]), "灯色RGB": list(a[1:4])}
        if len(a) == 17:
            def level(n):
                return LEVELS[n] if n < 4 else "未知"
            out.update({"体感重置": seat(a[0]) == 0 and bool(a[4]), "触觉强度": level(a[12]),
                        "扳机强度": level(a[13]), "用户有效位": bool(a[7])})
            if seat(a[0]) == 0:
                out["体感设置原始值"] = list(a[5:7])
                out["重力纠偏"] = bool(a[5])
                out["每秒一度角速度死区"] = bool(a[6])
        return out
    if kind == "data11":
        require(len(p) in (25, 33))
        a = p[-25:]
        return {"槽位": seat(a[0]), "前缀长度": len(p) - 25 + (8 if version == 20 else 0), "保留区含非零": any(a[3:5]),
                "偏移3": f"0x{a[3]:02x}", "偏移4": f"0x{a[4]:02x}",
                "左扳机": trigger(a[1], a[5:15]), "右扳机": trigger(a[2], a[15:25])}
    if kind == "pcm":
        require(len(p) == 120)
        values = struct.unpack("<60h", p)
        return {"含非零值": any(values), "左": channel(values[::2]), "右": channel(values[1::2])}
    if kind == "history":
        return history(p)
    require(kind == "state" and len(p) in (25, 28) and (p[0] & 0xf8) == 0xa0 and (p[0] & 7) < 7)
    out = {"槽位": p[0] & 7, "陀螺仪编码值": struct.unpack_from("<3H", p, 1),
            "加速度编码值": struct.unpack_from("<3H", p, 7), "四元数压缩值": int.from_bytes(p[13:17], "little"),
           "摇杆XY": struct.unpack_from(">4h", p, 17)}
    out.update({"角速度rad/s": [round(x*60/65535-30, 6) for x in out["陀螺仪编码值"]],
                "加速度g": [round(x*10/65535-5, 6) for x in out["加速度编码值"]],
                "近似四元数XYZW": unpack_orientation(out["四元数压缩值"])})
    if len(p) == 28:
        simulated = bool(p[27] & 1)
        out.update({"扳机状态左右": list(p[25:27]), "扳机状态来自模拟": simulated,
                    "扳机状态释义": ["由主机推算"] * 2 if simulated else [state_name(v) for v in p[25:27]],
                    "未解释标志": p[27] & (252 if version >= 16 else 254)})
        if version >= 16:
            out["第二体感标志"] = bool(p[27] & 2)
    return out


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("format", choices=("usb-input", "usb-output", "usb-feature", "bt-input",
                        "bt-output", "bt-feature", "data7", "data9", "data11", "data13", "history", "state", "pcm"))
    parser.add_argument("--version", type=int, default=12, help="遥玩协议版本，默认 12")
    args = parser.parse_args()
    try:
        line = sys.stdin.read(8193)
        require(len(line) <= 8192, "只接收一条十六进制帧")
        data = bytes.fromhex(line)
        parts = args.format.split("-")
        res = hid(*parts, data) if len(parts) == 2 else remote(args.format, data, args.version)
        print(json.dumps(res, ensure_ascii=False, indent=2))
    except ValueError as error:
        parser.error(str(error))


if __name__ == "__main__":
    main()
