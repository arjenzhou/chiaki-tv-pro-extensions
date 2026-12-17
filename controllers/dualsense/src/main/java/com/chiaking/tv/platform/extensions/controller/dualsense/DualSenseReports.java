// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.extensions.controller.dualsense;

import com.chiaking.tv.platform.transport.PadDriver;
import java.util.zip.CRC32;
import static com.chiaking.tv.platform.transport.RadioSpec.*;

/** DualSense Bluetooth reports for adaptive triggers and grip audio. */
final class DualSenseReports implements PadDriver.Encoder {
    private static final byte[] PLAYER_LEDS = { 0x04, 0x0a, 0x15, 0x1b, 0x1f };
    private int sequence;
    private int media;
    static byte[] neutral() {
        byte[] pair = new byte[PROGRAM_BYTES];
        pair[0] = pair[11] = 5;
        return pair;
    }

    private static boolean valid(byte[] b, int off) {
        int m = b[off] & 255;
        int a = b[off+1] & 255, c = b[off+2] & 255, d = b[off+3] & 255;
        int zones = a | (c << 8);
        switch (m) {
            case 5:
                for (int i = 1; i <= 10; i++) if (b[off+i] != 0) return false;
                return true;
            case 0x01: return c > 0;
            case 0x11: return c > 0 && c <= 10;
            case 0x02: return a <= c && d > 0;
            case 0x12: return a >= 16 && c >= a && c-a <= 100 && d > 0 && d <= 10;
            case 0x06: return a > 0 && c > 0;
            case 0x21:
            case 0x26:
                return zones > 0 && zones < 1024 && (b[off+6] & 0xc0) == 0 &&
                    (m != 0x26 || b[off+9] != 0);
            case 0x24:
                if (a > 8 || c <= a || c > 9 || d < 1 || d > 8) return false;
                int endStrength = b[off+4] & 255;
                if (endStrength < 1 || endStrength > 8) return false;
                for (int i = 5; i <= 10; i++) if (b[off+i] != 0) return false;
                return true;
            case 0x25:
                return zones < 512 && (zones & 3) == 0 && Integer.bitCount(zones) == 2 && d <= 7;
            case 0x22:
            case 0x23:
            case 0x27:
                if (zones >= 1024 || Integer.bitCount(zones) != 2 || d > 63) return false;
                if (m == 0x22) return b[off+4] == 0;
                return b[off+4] != 0 && (m != 0x23 || (d >>> 3) < (d & 7));
            default: return false;
        }
    }

    @Override public byte[] reset() { return effect(neutral(), 0); }

    @Override public byte[] effect(byte[] lr, int reduction) {
        if (lr == null || lr.length != PROGRAM_BYTES || !valid(lr, 0) || !valid(lr, 11) ||
                (reduction != 0 && reduction != 6 && reduction != 9)) return null;
        byte[] b = new byte[78];
        b[0] = 0x31;
        b[1] = (byte)((sequence++ & 15) << 4);
        b[2] = 0x10;
        b[3] = 0x0c;
        b[4] = 0x40;
        // The host sends left first. The common DualSense state block puts right first.
        System.arraycopy(lr, 11, b, 13, 11);
        System.arraycopy(lr, 0, b, 24, 11);
        b[39] = (byte)(reduction << 4);
        return seal(b);
    }

    @Override public byte[] padState(int motorLeft, int motorRight, int rgb, int playerSlot, int muteLed, int flags) {
        if (!validPadState(motorLeft, motorRight, playerSlot, muteLed, flags)) return null;
        byte[] b = new byte[78];
        b[0] = 0x31;
        b[1] = (byte)((sequence++ & 15) << 4);
        b[2] = 0x10;
        int f0 = 0, f1 = 0, f2 = 0;
        if ((flags & STATE_MOTORS) != 0) {
            f0 |= 0x03;
            f2 |= 0x04;
            b[5] = (byte)motorRight;
            b[6] = (byte)motorLeft;
        }
        if ((flags & STATE_MUTE_LED) != 0) {
            f1 |= 0x01;
            b[11] = (byte)muteLed;
        }
        if ((flags & STATE_PLAYER) != 0) {
            f1 |= 0x10;
            f2 |= 0x01;
            b[45] = 0;
            b[46] = (byte)(PLAYER_LEDS[playerSlot] | 0x20);
        }
        if ((flags & STATE_LIGHTBAR) != 0) {
            f1 |= 0x04;
            b[47] = (byte)((rgb >>> 16) & 255);
            b[48] = (byte)((rgb >>> 8) & 255);
            b[49] = (byte)(rgb & 255);
        }
        b[3] = (byte)f0;
        b[4] = (byte)f1;
        b[41] = (byte)f2;
        return seal(b);
    }

    @Override public byte[] releaseState() {
        byte[] b = new byte[78];
        b[0] = 0x31;
        b[1] = (byte)((sequence++ & 15) << 4);
        b[2] = 0x10;
        b[3] = 0x03;
        b[4] = 0x09;
        b[41] = 0x04;
        return seal(b);
    }

    byte[] wave(byte[] pcm) {
        return wave(pcm, false);
    }

    // A compact 0x32 report fits two 64-byte haptic blocks. Keep speaker and mic data disabled.
    private static final int BUFFER_HINT = 48;
    @Override public byte[] wave(byte[] pcm, boolean compact) {
        if (pcm == null || (pcm.length != WAVE_BYTES && !(compact && pcm.length == PAIRED_BYTES)))
            return null;
        byte[] b = new byte[142];
        b[0] = 0x32;
        b[1] = (byte)((sequence++ & 15) << 4);
        b[2] = (byte)0x91;
        if (compact) {
            b[3] = 4;
            b[4] = 0x66;
            b[5] = b[6] = BUFFER_HINT;
        } else {
            b[3] = 7;
            b[4] = (byte)0xfe;
            b[9] = (byte)0xff;
        }
        int pos = compact ? 7 : 10;
        int blocks = pcm.length / WAVE_BYTES;
        b[pos++] = (byte)media;
        media += blocks;
        b[pos++] = (byte)(blocks == 2 ? 0xd2 : 0x92);
        b[pos++] = WAVE_BYTES;
        System.arraycopy(pcm, 0, b, pos, pcm.length);
        return seal(b);
    }

    private static byte[] seal(byte[] b) {
        CRC32 crc = new CRC32();
        crc.update(0xa2);
        crc.update(b, 0, b.length - 4);
        long checksum = crc.getValue();
        for (int i = 0; i < 4; i++) b[b.length - 4 + i] = (byte)(checksum >>> (8*i));
        return b;
    }
}
