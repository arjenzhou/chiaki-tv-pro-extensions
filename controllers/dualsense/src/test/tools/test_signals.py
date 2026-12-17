# SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
"""Standard library only. The two neutral samples are from nondebug/dualsense README.md."""
import struct
import unittest
import zlib
from inspect_dualsense import hid, remote, LENGTHS

# Public README.md Git blob a827affed368eea9e2328e0545fbd4207da1cc99.
USB = bytes.fromhex('01 7e 81 84 84 00 00 4b 08 00 00 00 ac 0a af 14 f2 ff 0a 00 f2 ff b8 ff ff 1d 9e 08 da 8f e8 ae 1b fc 3e 00 26 f9 7f 87 0b bd 09 09 00 00 00 00 00 92 a0 e8 ae 29 08 00 b0 7e c8 76 f8 cc a2 2b')
BT = bytes.fromhex('01 7d 7e 83 82 08 00 00 00 00')


def framed(rid, length, chunk, seed=0xa2):
    p = (bytes([rid, 0]) + chunk).ljust(length - 4, b'\0')
    return p + struct.pack('<I', zlib.crc32(bytes([seed]) + p) & 0xffffffff)


class Signals(unittest.TestCase):
    def test_descriptor_total_and_all_shapes(self):
        self.assertEqual(sum(1 for k in LENGTHS if k[0]=='usb'), 22)
        self.assertEqual(sum(1 for k in LENGTHS if k[0]=='bt'), 23)
        for (bus, why, rid), n in LENGTHS.items():
            raw = bytes([rid])+bytes(n-1)
            if bus=='bt' and why != 'feature' and rid >= 49:
                raw = framed(rid, n, b'\x10' if rid==49 and why=='output' else b'',
                             0xa1 if why=='input' else 0xa2)
            if bus == 'bt' and why == 'feature' and rid in (5, 32):
                raw = raw[:-4] + struct.pack('<I', zlib.crc32(bytes([0xa3])+raw[:-4]))
            self.assertEqual(hid(bus, why, raw)["字节数"], n)
            with self.assertRaises(ValueError):
                hid(bus, why, raw[:-1])

    def test_neutral_public_usb(self):
        x = hid('usb','input', USB)['输入']
        self.assertEqual(x['L2/R2行程'], [0,0])
        self.assertEqual(x['摇杆XY'], [126,129,132,132])
        self.assertEqual(x['按下'], [])
        self.assertEqual(x['方向'], '中立')
        self.assertEqual(x['触点'], [])
        self.assertEqual(x['陀螺仪原始值'], (-14,10,-14))
        self.assertEqual(x['加速度原始值'], (-72,7679,2206))

    def test_neutral_public_bluetooth(self):
        x = hid('bt','input', BT)['输入']
        self.assertEqual(x['L2/R2行程'], [0,0])
        self.assertEqual(x['摇杆XY'], [125,126,131,130])
        self.assertEqual(x['方向'], '中立')
        self.assertEqual(x['按下'], [])
        self.assertNotIn('触点', x)
        self.assertNotIn('陀螺仪原始值', x)
        with self.assertRaises(ValueError):
            hid('usb','input',BT)

    def test_short_counter_not_button_and_independent_pressure(self):
        x = hid('bt','input', BT[:7] + b'\xfc\x58\xf1')['输入']
        self.assertEqual(x['L2/R2行程'], [88,241])
        self.assertEqual(x['按下'], [])
        m = bytearray(USB)
        m[5:7]=b'\xff\x01'
        m[9]=4
        m[10]=4
        x=hid('usb','input', m)['输入']
        self.assertEqual(x['L2/R2行程'], [255,1])
        self.assertEqual(x['按下'], ['L2', '麦克风静音键'])
        self.assertNotIn('普通震动左右',x)

    def test_enhanced_input_crc_and_contacts(self):
        p = bytearray(USB[1:])
        p[32:40] = b'\x03\x23\x61\x45\x07\x56\x34\x12'
        b = framed(49,78,p,0xa1)
        x=hid('bt','input', b)['输入']
        self.assertEqual(x['触点'], [{'ID':3, 'X':0x123, 'Y':0x456},{'ID':7,'X':0x456,'Y':0x123}])
        with self.assertRaises(ValueError):
            hid('bt','input', b[:18]+b'\x83'+b[19:])
        with self.assertRaises(ValueError):
            hid('bt','output', b)

    def test_equal_id_different_directions_and_features(self):
        self.assertEqual(hid('bt','feature', b'\x09'+b'\xc8'*19)['负载'], '省略')
        with self.assertRaises(ValueError):
            hid('bt','input', b'\x09'+b'\xc8'*19)
        with self.assertRaises(ValueError):
            hid('usb','feature', b'\x33'+bytes(8))

    def test_output_valid_bits_and_left_right_order(self):
        p=bytearray(47)
        p[2:4]=b'\x06\x1a'
        p[10:21]=bytes(range(1,12))
        p[21:32]=bytes(range(12,23))
        p[0]=12
        x=hid('usb','output', b'\x02'+p)['控制区']
        y=hid('bt','output', framed(49,78,b'\x10'+p))['控制区']
        self.assertEqual(x,y)
        self.assertEqual(hid('usb','output', b'\x02'+p+bytes(15))['控制区'], x)
        self.assertNotIn('兼容马达字段左右', x)
        r=remote('data11',bytes([0,12,1,0,0])+p[22:32]+p[11:21])
        self.assertEqual(r['左扳机'],x['左扳机'])
        self.assertEqual(r['右扳机'],x['右扳机'])
        p[0]=3
        y=hid('usb','output', b'\x02'+p)['控制区']
        self.assertNotIn('左扳机',y)
        self.assertEqual(y['兼容马达字段左右'],[26,6])
        with self.assertRaises(ValueError):
            hid('bt','output',framed(49,78,b'\x00'+p))

    def test_compound_sized_subpackets(self):
        p=b'\x91\x07'+bytes(7)+b'\x90\x3f'+bytes(63)+b'\x92\x40'+bytes(64)+b'\x93\xc8'+bytes(200)
        x=hid('bt','output',framed(54,398,p))
        self.assertEqual([k['社区格式'] for k in x['子包']], ['配置','状态','双声道触觉','扬声器音频'])
        with self.assertRaises(ValueError):
            hid('bt','output',framed(50,142,b'\x92\xff'))
        self.assertIn("未识别尾段长度",hid('bt','output',framed(50,142,b'\x01\x92\x40'))['子包'][0])

    def test_remote_status_and_levels(self):
        p=bytearray(17)
        p[0:5]=bytes([2,13,15,255,1])
        p[12:14]=bytes([0,3])
        x=remote('data9',p)
        self.assertEqual(x, remote('data9',bytes(8)+p))
        self.assertEqual(x['触觉强度'],'关')
        self.assertEqual(x['扳机强度'],'弱')
        self.assertFalse(x['体感重置'])
        p[0] = 0
        self.assertTrue(remote('data9', p)['体感重置'])
        self.assertNotIn('普通震动左右', x)
        self.assertEqual(remote('data7', b'\xff\x00\x00')['停止普通震动'], True)
        self.assertEqual(remote('data7', b'\x00\x33\x12')['普通震动左右'], [51,18])

    def test_remote_axes_and_slot(self):
        p=b'\xa2'+struct.pack('<6HI',1,2,3,4,5,6,7)+struct.pack('>4h',-1234,2000,-32768,32767)
        x=remote('state',p)
        status = remote('state', p + bytes([5,3,1]))
        self.assertEqual(status['扳机状态左右'], [5,3])
        self.assertTrue(status['扳机状态来自模拟'])
        self.assertEqual(x, {k: status[k] for k in x})
        self.assertEqual(x['摇杆XY'],(-1234,2000,-32768,32767))
        self.assertEqual(x['槽位'],2)
        self.assertEqual(x['陀螺仪编码值'],(1,2,3))

    def test_remote_button_press_release_and_contact(self):
        self.assertEqual(remote('history',bytes.fromhex("81 86 97")),{'槽位':1,'按钮':'L2','压力':151})
        self.assertEqual(remote('history',bytes.fromhex("80 87 00")),{'槽位':0,'按钮':'R2','压力':0})
        self.assertTrue(remote('history',bytes.fromhex("82 b1"))['按下'])
        self.assertFalse(remote('history',bytes.fromhex("82 91"))['按下'])
        self.assertEqual(remote('history',bytes.fromhex("d2 08 12 34 56")),
                         {'槽位':2,'动作':'触摸或移动','触点ID':8,'X':0x123,'Y':0x456})

    def test_pcm_offsets_and_malformed(self):
        constant=remote('pcm', struct.pack('<hh',2222,-438)*30)
        self.assertTrue(constant['含非零值'])
        self.assertEqual(constant['左']['去直流均方根'],0)
        self.assertEqual(constant['右']['去直流峰值'],0)
        l=remote('pcm', struct.pack('<4h',-1300,0,1300,0)*15)
        self.assertEqual(l['左']['去直流均方根'],1300)
        self.assertEqual(l['右']['去直流峰值'],0)
        for k,n in [('pcm',119),('pcm',121),('data7',2),('data9',18),('data11',24),('history',1),
                    ('history',6),('state',27),('state',28),('unknown',120)]:
            with self.assertRaises(ValueError):
                remote(k,bytes(n))


if __name__=='__main__':
    unittest.main()
