# SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
"""Validate the actual Java extension on a host JDK, never a Bluetooth adapter."""
import subprocess
import tempfile
import unittest
import os
from pathlib import Path

from inspect_dualsense import hid


class WirelessReports(unittest.TestCase):
    def test_driver_selection_and_lease_isolation(self):
        root = Path(os.environ.get("CHIAKI_APP_ROOT", Path.cwd())).resolve()
        provider = Path(__file__).resolve().parents[2] / "main/java/com/chiaking/tv/platform/extensions/controller/dualsense"
        platform = root / "app/src/main/java/com/chiaking/tv/platform"
        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run(["javac", "--release", "8", "-d", tmp,
                            platform/"transport/RadioSpec.java",
                            provider/"DualSenseDevices.java",
                            platform/"transport/PadDriver.java", platform/"compat/PadDrivers.java",
                            platform/"transport/WirelessInputs.java",
                            provider/"DualSenseDriver.java", provider/"DualSenseReports.java",
                            Path(__file__).parent/"fixtures/PadDriversTest.java"], check=True)
            subprocess.run(["java", "-ea", "-cp", tmp,
                            "com.chiaking.tv.platform.transport.PadDriversTest"], check=True)

    def test_typed_programs_sequence_crc_and_channel_order(self):
        root = Path(os.environ.get("CHIAKI_APP_ROOT", Path.cwd())).resolve()
        provider = Path(__file__).resolve().parents[2] / "main/java/com/chiaking/tv/platform/extensions/controller/dualsense"
        platform = root / "app/src/main/java/com/chiaking/tv/platform"
        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run(["javac", "--release", "8", "-d", tmp,
                            root/"app/src/main/java/com/chiaking/tv/platform/transport/RadioSpec.java",
                            platform/"transport/PadDriver.java",
                            provider/"DualSenseReports.java",
                            platform/"transport/FrameHex.java", Path(__file__).parent/"fixtures/ReportsTest.java"], check=True)
            frames = subprocess.check_output(["java", "-cp", tmp, "com.chiaking.tv.platform.extensions.controller.dualsense.ReportsTest"],
                                             text=True).strip().splitlines()
        self.assertEqual(len(frames), 522+300+15)
        for i, line in enumerate(frames[:522]):
            raw = bytes.fromhex(line)
            item = hid("bt", "output", raw)
            self.assertEqual(item["CRC32"], "通过")
            self.assertEqual(raw[1], (i & 15) << 4)
            index = i // 2
            if i % 2 == 0:
                control = item["控制区"]
                self.assertEqual(control["使能位"], [12,64,0])
                self.assertNotIn("兼容马达字段左右", control)
                self.assertEqual(control["马达衰减码"]["扳机"], [0,6,9][index%3] if index < 260 else 0)
                left = "26e0030080ff3f00002d00" if index < 260 else "05"+"00"*10
                right = "2704023d2128"+"00"*5 if index < 260 else "05"+"00"*10
                self.assertEqual(raw[13:35].hex(), right + left)
                self.assertEqual(control["左扳机"]["类型"], "0x"+left[:2])
                self.assertEqual(control["右扳机"]["类型"], "0x"+right[:2])
            else:
                config, body = item["子包"]
                self.assertEqual(config["配置类型"], "触觉")
                self.assertEqual(config["帧计数候选"], index%256)
                self.assertEqual(body["社区格式"], "双声道触觉")
                expected = bytes((index+3*j)%256 for j in range(64)) if index < 260 else bytes(64)
                self.assertEqual(raw[13:77], expected)
                self.assertFalse(any(raw[77:-4]))

        serial, media = 522, 261
        for i in range(300):
            raw = bytes.fromhex(frames[serial])
            blocks = 1 if i % 7 == 0 else 2
            tag = 0x92 if blocks == 1 else 0xd2
            item = hid("bt", "output", raw)
            self.assertEqual(item["CRC32"], "通过")
            self.assertEqual(len(raw), 142)
            self.assertEqual(raw[:10],bytes([0x32,(serial & 15)<<4,0x91,4,0x66,48,48,media & 255,tag,64]))
            config, body = item["子包"]
            self.assertEqual(config["配置类型"], "紧凑触觉")
            self.assertEqual(config["帧计数候选"], media & 255)
            self.assertEqual(body["块数"], blocks)
            self.assertEqual(body["非零块数"], blocks)
            self.assertEqual(raw[10:10+64*blocks], bytes((19*i+j)%256 for j in range(blocks*64)))
            self.assertFalse(any(raw[10+64*blocks:-4]))
            media += blocks
            serial += 1
            if i % 20 == 0:
                control = bytes.fromhex(frames[serial])
                self.assertEqual(control[:2],bytes([0x31,(serial & 15)<<4]))
                self.assertEqual(hid("bt", "output", control)["CRC32"], "通过")
                self.assertEqual(control[13:35], (b"\x05" + bytes(10))*2)
                serial += 1
        self.assertEqual(serial, len(frames))
