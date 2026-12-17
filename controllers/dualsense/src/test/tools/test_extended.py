# SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
"""Offline format tests; no Bluetooth sockets, controller handles or microphone input."""
import struct
import unittest
import zlib

from inspect_dualsense import hid, LENGTHS, mux, remote


def seal(body, seed):
    crc = zlib.crc32(bytes((seed,)) + body) & 0xffffffff
    return bytes(body) + crc.to_bytes(4, "little")


def report(rid, data, tag=0):
    body = bytes([rid, tag]) + data
    return seal(body.ljust(LENGTHS["bt", "output", rid]-4, b"\0"), 0xa2)


class ReportTests(unittest.TestCase):
    def test_mux_does_not_assume_one_function_per_carrier(self):
        for rid in range(0x31, 0x3a):
            single = b"\x92\x40" + bytes(64)
            decoded = hid("bt", "output", report(rid, single))
            self.assertEqual(decoded["子包"][0]["非零块数"], 0)
            self.assertEqual(decoded["子包"][0]["块数"], 1)
            rec = hid("bt", "output", report(rid, b"\x91\x01\x02"))["子包"][0]
            self.assertEqual(rec["Edge短配置"], {"麦克风回传位": False, "手柄输入位": True, "未解释位": 0})
            self.assertNotIn("控制区", decoded)

    def test_double_media_and_padding(self):
        payload = (bytes.fromhex("91 06 7f 51 1f 62 28 ff d5 c8") +
                   (b"\xf4\x90\x3f" + bytes(197))*2 + b"\xd2\x40" + bytes(127) + b"\x01")
        frame = report(0x39, payload)
        cfg, audio, tactile = hid("bt", "output", frame)["子包"]
        self.assertEqual(cfg["帧计数候选"], 255)
        self.assertEqual(audio["块数"], 2)
        self.assertEqual(audio["字节数"], 400)
        self.assertTrue(audio["Opus首字节匹配常见格式"])
        self.assertEqual(tactile["非零块数"], 1)
        self.assertEqual(tactile["字节数"], 128)
        for tag in (0xd2, 0xd3, 0xd5, 0xd6):
            count = 64 if tag == 0xd2 else 200
            with self.assertRaises(ValueError):
                mux(bytes([tag, count]) + bytes(count))
            self.assertEqual(mux(bytes([tag, count]) + bytes(2*count))[0]["块数"], 2)
        with self.assertRaises(ValueError):
            mux(b"\x91\x00")
        with self.assertRaises(ValueError):
            mux(b"\x90")
        self.assertEqual(mux(b"\x94\x04\x90\x3f\x92\x40")[0]["社区格式"], "未确认")
        self.assertEqual(mux(b"\x91\x07\xfe\0\0\0\0\xff\x10")[0]["帧计数候选"], 16)
        self.assertNotIn("Edge短配置", mux(b"\x91\x02\x0b\x1f")[0])

    def test_switch_hint_does_not_expose_payload(self):
        for n in (1, 11):
            sample = b"\x97" + bytes([n]) + bytes([1]) + bytes([0x77])*(n-1)
            result = mux(sample)[0]
            self.assertTrue(result["首字节非零"])
            self.assertEqual(result["其余未解释字节数"], n-1)
            self.assertNotIn("7777", repr(result))
        self.assertEqual(mux(b"\x97\x03\x01\x02\x03")[0]["社区格式"], "未确认")

    def test_input_subtype_before_buttons_even_with_valid_crc(self):
        b = bytearray(74)
        b[:4] = bytes([0x31, 0x12, 0, 0xd4])
        result = hid("bt", "input", seal(b, 0xa1))
        self.assertIn("麦克风", result["非手柄状态"])
        self.assertNotIn("输入", result)
        b[1] = 0x13
        self.assertNotIn("输入", hid("bt", "input", seal(b, 0xa1)))
        b[1] = 0x21
        self.assertIn("输入", hid("bt", "input", seal(b, 0xa1)))
        with self.assertRaises(ValueError):
            hid("bt", "input", seal(b, 0xa2))

    def test_actuator_readback_is_not_pressure_and_nibble_order_is_asymmetric(self):
        p = bytearray(63)
        p[4:6] = bytes([17, 66])
        p[41:43] = bytes([0x21, 0x19])
        p[47] = 0x32
        p[53:55] = b"\x1f\x03"
        usb = hid("usb", "input", b"\x01"+p)["输入"]
        bt = hid("bt", "input", seal(b"\x31\x01"+p+bytes(9), 0xa1))["输入"]
        self.assertEqual(usb, bt)
        self.assertEqual(bt["L2/R2行程"], [17, 66])
        self.assertEqual(bt["扳机回读"]["右"]["回读阶段"], "卡点已触发")
        self.assertEqual(bt["扳机回读"]["左"]["回读阶段"], "正在振动")
        self.assertEqual(bt["扳机回读"]["左"]["停止位置码"], 9)
        self.assertTrue(bt["USB供电"] and bt["外置麦克风活动"])
        p[47] = 0xf0
        self.assertEqual(hid("usb", "input", b"\x01"+p)["输入"]["扳机回读"]["左"]["回读阶段"], "未确认")

    def test_control_offsets_follow_transport_and_enable_bits(self):
        p = bytearray(47)
        p[:2] = b"\xff\xff"
        p[4:10] = b"\x30\x40\x50\x31\x02\x10"
        p[10] = 5
        p[21] = 0x26
        p[36:39] = b"\x43\x06\x07"
        p[41:47] = b"\x02\x01\x04\xDE\xAD\xFE"
        frames = (report(0x31, b"\x10"+p, tag=0x20), report(0x31, p, tag=2),
                  report(0x31, b"\x90\x3f"+p+bytes(16)))
        info = hid("usb", "output", b"\x02"+p)["控制区"]
        for i, f in enumerate(frames):
            result = hid("bt", "output", f)
            self.assertEqual((result["子包"][0] if i==2 else result)["控制区"], info)
        self.assertEqual(info["马达衰减码"], {"触觉": 3, "扳机": 4})
        self.assertEqual(info["扬声器前置增益码"], 6)
        self.assertEqual(info["输出路径码"], 3)
        self.assertEqual(info["麦克风输入码"], 1)
        self.assertTrue(info["麦克风静音请求"] and info["增强兼容震动"])
        self.assertEqual(info["灯条RGB"], [222, 173, 254])
        p[0] = p[1] = p[38] = 0
        self.assertEqual(hid("usb", "output", b"\x02"+p)["控制区"], {"使能位": [0, 0, 0]})

    def test_control_audio_routing_and_attenuation_require_matching_enable_bits(self):
        p = bytearray(47)
        p[7], p[9], p[36], p[39] = 0xee, 0xa5, 0x92, 1
        def send(a, b):
            p[0], p[1] = a, b
            return hid("usb", "output", b"\x02"+p)["控制区"]
        self.assertEqual(send(0, 0), {"使能位": [0, 0, 0]})
        routing = send(0x80, 0)
        self.assertEqual((routing["麦克风输入码"], routing["输出路径码"], routing["输入路径码"]), (2, 2, 3))
        self.assertTrue(routing["回声消除请求"] and routing["降噪请求"])
        self.assertNotIn("触觉静音请求", routing)
        mute = send(0, 2)
        self.assertEqual(mute["省电请求"], ["触摸板", "触觉"])
        self.assertTrue(mute["触觉静音请求"] and mute["扬声器静音请求"])
        self.assertFalse(mute["耳机静音请求"] or mute["麦克风静音请求"])
        self.assertNotIn("马达衰减码", mute)
        levels = send(0, 0x60)
        self.assertEqual(levels["马达衰减原值"], 0x92)
        self.assertEqual(levels["马达衰减码"], {"触觉": 2, "扳机": 9})
        self.assertTrue(levels["触觉低通请求"])
        self.assertNotIn("省电请求", levels)

    def test_feature_crc_lengths_and_privacy(self):
        for rid in (5, 0x20):
            p = bytearray(LENGTHS["usb", "feature", rid])
            p[0] = rid
            if rid == 5:
                struct.pack_into("<17h", p, 1, *range(-8, 9))
            else:
                struct.pack_into("<II", p, 24, 0x12345678, 0xdeadbeef)
                struct.pack_into("<H", p, 44, 0x1234)
            bt = hid("bt", "feature", seal(p[:-4], 0xa3))
            usb = hid("usb", "feature", p)
            self.assertEqual(bt["CRC32"], "通过")
            if rid == 5:
                self.assertEqual(bt["陀螺仪三轴偏置"], (-8, -7, -6))
                self.assertEqual(usb["加速度三轴正负参考值"], (3, 4, 5, 6, 7, 8))
            else:
                self.assertEqual(usb["硬件版本"], "0x12345678")
                self.assertEqual(bt["固件版本"], "0xdeadbeef")
                self.assertEqual(bt["更新版本"], "0x1234")
            with self.assertRaises(ValueError):
                hid("bt", "feature", seal(p[:-4], 0xa1))
        for (transport, direction, rid), size in LENGTHS.items():
            if direction != "feature" or rid in (5, 0x20):
                continue
            result = hid(transport, direction, bytes([rid])+bytes([0xbb])*(size-1))
            self.assertEqual(result["负载"], "省略")
            self.assertNotIn("bbbb", repr(result))

    def test_feedback_state_codes_never_treat_emulation_as_a_physical_reading(self):
        names = ("关闭", "阻力待命", "阻力已加载", "卡点待命", "卡点触发中", "卡点已触发",
                 "振动待命", "正在振动", "未知值")
        for left, name in enumerate(names):
            code = left if left < 8 else 255
            for flag in (0, 1):
                p = bytes([0xa0])+bytes(24)+bytes([code, 7, flag])
                expected = ["由主机推算"] * 2 if flag else [name, "正在振动"]
                self.assertEqual(remote("state", p)["扳机状态释义"], expected)
        self.assertEqual(remote("state", b"\xa0"+bytes(24)+bytes([8, 42, 0]))["扳机状态释义"], ["未定义"] * 2)
        self.assertTrue(remote("state", b"\xa0"+bytes(26)+b"\x02", 16)["第二体感标志"])
        self.assertIn("未解释标志", remote("state", b"\xa0"+bytes(26)+b"\x02", 12))

    def test_state_units_and_orientation_largest_axis(self):
        for axis in range(4):
            for sign in range(2):
                word = (axis << 1) | sign | sum(255 << (3 + 9 * i) for i in range(3))
                p = b"\xa1" + struct.pack("<6HI", 0, 32768, 65535, 32767, 39321, 0, word) + bytes(8)
                state = remote("state", p)
                self.assertEqual(state["角速度rad/s"][::2], [-30, 30])
                self.assertEqual(state["加速度g"][1:], [1, -5])
                self.assertAlmostEqual(state["近似四元数XYZW"][axis], -1 if sign else 1, places=4)
        self.assertIsNone(remote("state", b"\xa0"+bytes(24))["近似四元数XYZW"])

    def test_protocol_gates_for_unassigned_status_and_sideband(self):
        for version in (12, 16):
            with self.assertRaises(ValueError):
                remote("data13", bytes(5), version)
        for version in (17, 18, 19, 20):
            prefix = bytes(8 if version == 20 else 0)
            self.assertEqual(remote("data13", prefix + bytes([154, 1, 2, 3, 4]), version),
                             {"选择码": 154, "未解释负载字节数": 4})
            for n in (4, 6):
                with self.assertRaises(ValueError):
                    remote("data13", prefix + bytes(n), version)
            self.assertEqual(remote("data11", prefix + bytes([0x72]) + bytes(24), version)["槽位"], 2)
        with self.assertRaises(ValueError):
            remote("data11", bytes([0x72]) + bytes(24), 12)

    def test_entry_layout_and_state_tail(self):
        for prefix in (0, 8):
            out = remote("data11", bytes([0xff])*prefix + bytes([2, 5, 6, 1])+bytes(21))
            self.assertEqual(out["槽位"], 2)
            self.assertEqual(out["前缀长度"], prefix)
            self.assertTrue(out["保留区含非零"])
        self.assertEqual(remote("data7", bytes([0xab, 7, 8]))["槽位"], 3)
        for bit in (0, 1, 128, 255):
            data = remote("state", b"\xa0"+bytes(24)+bytes([42, 96, bit]))
            self.assertEqual(data["扳机状态左右"], [42, 96])
            self.assertEqual(data["扳机状态来自模拟"], bool(bit & 1))
            self.assertEqual(data["未解释标志"], bit & 254)
        for n in (0, 1, 24, 26, 30, 32, 34):
            with self.assertRaises(ValueError):
                remote("data11", bytes(n))
