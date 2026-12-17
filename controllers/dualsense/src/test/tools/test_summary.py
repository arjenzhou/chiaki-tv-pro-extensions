# SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
import unittest

from summarize_feedback import explain, parse


# Synthetic output from production FeedbackWireStats and TriggerEvidence on the host JVM.
EXAMPLE = """wire data7_9_11=0,0,1 slots=1,0,0,0 bound=1,0,0,0 pcm_slots=0,0,0,0 short_long=1,0 reserved_nonzero=0 invalid=0 last_invalid=-1/-1/-1 pad4_7_12_17_25=0,0,0,0,0 motion_reset=0 tilt_correction=- gyro_deadband=- level_codes=-1/-1 unbound_pairs=0 empty_pairs=0 unusual_pcm=0/0
routes mode=TRIGGER_VIBRATION pairs=1 malformed_pair=0 L=[26=1] R=[05=1] off=1 resistance=0 detent=0 vibration=1 compound=0 empty=0 unknown=0 invalid=0 path_no_target=0 path_muted=0 path_native=0 path_motor=1 path_unavailable=0 travel_l=1 travel_r=0 cue_forwarded=1 cue_requested=1 cue_failed=0 native_queued=0 bound_writes=0 bound_drops=0
correlation pull_L=[26=1] pull_R=[-] without_program=0 pairs_300ms=0 motors_300ms=0 pcm_300ms=[0,-,-] pcm_released=[0,-,-]
effect_programs 26ff03499224090000b400/0500000000000000000000
"""


class SummaryTests(unittest.TestCase):
    def test_real_format_and_readback_boundary(self):
        line = "\n".join("I ChiakiFeedback: "+s for s in EXAMPLE.splitlines())
        result = explain(line)
        self.assertEqual(result["按下时的程序类型"]["L"], {"0x26": 1})
        self.assertEqual(result["全会话接收"]["DATA7_9_11"], [0, 0, 1])
        self.assertEqual(result["输出"]["cue_requested"], 1)
        self.assertIn("没有", result["执行回读"])
        self.assertNotIn("ff0349", str(result))

    def test_force_is_not_a_motor_request(self):
        row = (EXAMPLE.replace("26", "21").replace("resistance=0", "resistance=1")
               .replace("vibration=1", "vibration=0").replace("cue_forwarded=1", "cue_forwarded=0")
               .replace("cue_requested=1", "cue_requested=0"))
        self.assertIn("阻力", " ".join(explain(row)["判读"]))

    def test_secondary_and_old_summary_do_not_inherit_primary_wire(self):
        old = EXAMPLE.partition("\n")[2].replace(" empty=0", "")
        self.assertNotIn("全会话接收", explain(old))
        secondary = "\n".join("slot=3 "+s.removeprefix("routes ") for s in old.splitlines())
        self.assertEqual(explain(secondary)["玩家槽"], 3)
        with self.assertRaises(ValueError):
            explain(secondary.replace("slot=3", "slot=2", 1))

    def test_wave_stats_never_prove_motor_output(self):
        row = EXAMPLE.replace("[0,-,-]", "[32,17,204]")
        result = explain(row)
        self.assertEqual(result["触觉波形松开时"]["最高RMS"], 204)
        self.assertIn("时间", " ".join(result["判读"]))
        with self.assertRaises(ValueError):
            explain(row.replace("17,204", "205,204"))

    def test_reject_ambiguous_or_incomplete_logs(self):
        for text in (EXAMPLE*2, EXAMPLE.split("effect_programs")[0],
                     EXAMPLE.replace("path_motor=1", "path_motor=0"),
                     EXAMPLE.replace("26ff", "xxxx"), EXAMPLE+"other log line"):
            with self.assertRaises(ValueError):
                explain(text)
        self.assertEqual(len(parse(EXAMPLE)[1]["effect_programs"]), 1)

    @staticmethod
    def recent():
        return EXAMPLE.replace(" invalid=0 last_invalid", " ext3=3=2 ext4=- invalid=0 last_invalid").replace(
            "\nroutes ", "\nnative transport=usb pcm_state=OFF trigger_state=WRITE_ACCEPTED pending_total=1 replayed=1 refused=0 "
            "discarded_pending=0 pending=false cue_masked=1 actuator_readback=vibration_active/unknown\nroutes "
        ).replace("\neffect_programs ",
            " overlap=1,2,3 depth_l=0,0,0,0,0,1,0,0,0,0 depth_r=0,0,0,0,0,0,0,0,0,0 "
            "late_l=1,0,0 late_r=0,0,0 hold_l=0,1,0 hold_r=0,0,0 motors_by_phase=0,0,0,0,0,0 "
            "pairs_by_phase=0,0,1,0,0,0 stereo_rest=0 stereo_tail=0 stereo_left=1,9,0,10,0 "
            "stereo_right=0 stereo_both=0 stereo_uncertain=0\neffect_programs ")

    def test_wireless_cadence_is_optional_and_never_implies_execution(self):
        base = self.recent().replace("transport=usb pcm_state=OFF", "transport=bluetooth pcm_state=WRITE_ACCEPTED").replace(
            "vibration_active/unknown", "unknown")
        self.assertNotIn("蓝牙发送", explain(base)["原生输出"])
        text = base.replace("actuator_readback=unknown",
            "actuator_readback=unknown wave_mode=PAIRED wave_single=3 wave_pair=8 wave_expired=3 "
            "wave_pad=4 wave_mean_us=11444 wave_peak_us=17123 trigger_wait_ms=7")
        result = explain(text)["原生输出"]
        self.assertEqual(result["回读"], "unknown")
        self.assertEqual(result["蓝牙发送"]["接口接受的有效采样帧"], 3*32+8*64-4)
        self.assertEqual(result["蓝牙发送"]["过期块"], 3)
        single = text.replace("PAIRED", "SINGLE").replace("wave_pair=8", "wave_pair=0")
        self.assertEqual(explain(single)["原生输出"]["蓝牙发送"]["模式"], "单帧")
        for invalid in (text.replace("bluetooth", "usb"), text.replace("PAIRED","SINGLE"),
                        text.replace("PAIRED","???"), text.replace("wave_pad=4", "wave_pad=400"),
                        text.replace("17123","3"), text.replace("wave_single=3 ", "")):
            with self.assertRaises(ValueError):
                explain(invalid)

    def test_new_diagnostics_keep_sides_and_stages(self):
        result = explain(self.recent())
        self.assertEqual(result["按压与反馈分段"]["只按左"]["左右平均RMS"], [9, 0])
        self.assertEqual(result["未定含义的非零字节"]["ext3"], {"0x03": 2})
        self.assertEqual(result["原生输出"]["扳机"],"WRITE_ACCEPTED")
        self.assertEqual(result["原生输出"]["左右机构状态"], ["vibration_active","unknown"])
        self.assertIn("不能证明", result["执行回读"])
        self.assertTrue(any("抑制" in s for s in result["判读"]))

    def test_host_only_rows_reproduce_the_actual_joint_distribution(self):
        from inspect_dualsense import remote
        left = "0221000100" + "01" + "00" * 19
        right = "0200210002" + "00" * 10 + "01" + "00" * 9
        text = EXAMPLE.replace("0,0,1 slots=", "0,0,3 slots=").replace(
            " unusual_pcm=", f" data11_runs=8.{left}.2,0.{right}.1 unusual_pcm=")
        parsed = explain(text)["扳机报文顺序样本"]
        self.assertEqual(0, parsed["更早未保留条数"])
        first, second = parsed["连续段"]
        self.assertEqual((2, 8, 2), (first["槽位"], first["前缀长度"], first["连续条数"]))
        self.assertTrue(first["右全零"] and second["左全零"])
        self.assertFalse(first["左全零"] or second["右全零"])
        for run in (first, second):
            actual = remote("data11", bytes.fromhex(run["规范化行"]))
            for key in ("槽位", "偏移3", "偏移4"):
                self.assertEqual(run[key], actual[key])
            for side in ("左", "右"):
                self.assertEqual(run[side + "类型"], actual[side + "扳机"]["类型"])

    def test_malformed_inconsistent_or_truncated_rows_are_rejected(self):
        from summarize_feedback import ordered_rows
        row = "00" * 25
        self.assertEqual(ordered_rows("-", 0)["连续段"], [])
        for sample in ("-", f"0.{row}.2", f"0.{row}.0", f"1.{row}.1",
                       f"0.04{row[2:]}.1", f"0.{row[2:]}.1", f"8.{row}.1,8.{row}.1"):
            with self.assertRaises(ValueError):
                ordered_rows(sample, 1)
        last = ",".join(f"0.000000{i:04x}" + "00" * 20 + ".1" for i in range(12))
        self.assertEqual(ordered_rows(last, 40)["更早未保留条数"], 28)
        with self.assertRaises(ValueError):
            ordered_rows(last + f",0.{row}.1", 40)

    def test_wireless_has_no_readback_and_invalid_inputs_are_rejected(self):
        row = self.recent().replace("transport=usb","transport=bluetooth")
        self.assertEqual(explain(row.replace("vibration_active/unknown","unknown"))["原生输出"]["回读"],"unknown")
        for invalid in (row, self.recent().replace("1,9,0,10,0", "1,11,0,10,0"),
                        self.recent().replace("ext3=3=2", "ext3=hello"), self.recent().replace("pending=false","pending=yes"),
                        self.recent().replace("late_l=1,0,0","late_l=1,1,1"),
                        self.recent().replace("overlap=1,2,3","overlap=1,2")):
            with self.assertRaises(ValueError):
                explain(invalid)
