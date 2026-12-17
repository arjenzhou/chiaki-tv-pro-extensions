// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.extensions.controller.dualsense;

import com.chiaking.tv.platform.transport.FrameHex;

import java.util.Arrays;
import static com.chiaking.tv.platform.transport.RadioSpec.*;

/** Generates deterministic samples for an independent decoder. No Android or device calls. */
public final class ReportsTest {
    public static byte[] encode(byte[] pair, int level) {
        return new DualSenseReports().effect(pair, level);
    }

    private static void check(boolean value) {
        if (!value) throw new AssertionError();
    }

    private static byte[] sample(int... values) {
        byte[] data = DualSenseReports.neutral();
        for (int i = 0; i < values.length; i++) data[i] = (byte) values[i];
        return data;
    }

    public static void main(String[] ignored) {
        DualSenseReports test = new DualSenseReports();
        check(test.effect(null,0) == null && test.wave(null) == null);
        for (int n=0; n<144; n++) {
            if (n!=PROGRAM_BYTES) check(test.effect(new byte[n],0)==null);
            if (n!=WAVE_BYTES) check(test.wave(new byte[n])==null);
            if (n!=WAVE_BYTES && n!=PAIRED_BYTES) check(test.wave(new byte[n],true)==null);
        }
        for (int n=-1; n<257; n++) {
            check((test.effect(DualSenseReports.neutral(),n)!=null)==(n==0 || n==6 || n==9));
        }
        for (int op=0; op<=255; op++)
            check((test.effect(sample(op),0)!=null)==(op==5));
        check(test.effect(sample(0x05,1),0)==null);
        for (int mask=0; mask<=2047; mask++) {
            for (int op : new int[]{0x21,0x26}) {
                byte[] pair = sample(op,mask,mask>>8,0x5a,0xac,0xfe,0x3f,0,0,54);
                check((test.effect(pair,0)!=null)==(mask>0 && mask<1024));
                pair[6] |= 0x40;
                check(test.effect(pair,0)==null);
            }
        }
        for (byte[] pair : new byte[][]{
            sample(1,0,255), sample(2,40,120,99), sample(5), sample(6,1,1),
            sample(0x11,99,10), sample(0x12,16,116,10), sample(0x21,1,0),
            sample(0x22,4,2,12), sample(0x23,4,2,11,55), sample(0x25,4,1,7),
            sample(0x26,1,0,1,0,0,0,0,0,55), sample(0x27,4,2,61,33,40)}) {
            check(test.effect(pair,0)!=null);
            System.arraycopy(pair,0,pair,11,11);
            check(test.effect(pair,0)!=null);
            pair[11]=(byte)255;
            check(test.effect(pair,0)==null);
        }
        for (byte[] pair : new byte[][]{
            sample(2,120,40,99), sample(6,1,0), sample(0x11,99,11), sample(0x12,15,115,10),
            sample(0x22,4,2,12,1), sample(0x23,4,2,25,1), sample(0x25,2,1,7),
            sample(0x26,1,0), sample(0x27,4,2,64,33,40)}) check(test.effect(pair,0)==null);

        DualSenseReports encoder = new DualSenseReports();
        byte[] pair = sample(0x26,0xe0,3,0,128,255,63,0,0,45,0,0x27,4,2,61,33,40);
        byte[] data = new byte[64];
        for (int i=0; i<260; i++) {
            int level = new int[]{0,6,9}[i%3];
            byte[] control = encoder.effect(pair,level);
            for (int j=0; j<64; j++) data[j]=(byte)(i+j*3);
            byte[] frame = encoder.wave(data);
            Arrays.fill(data,(byte)0);
            System.out.println(FrameHex.encode(control));
            System.out.println(FrameHex.encode(frame));
        }
        System.out.println(FrameHex.encode(encoder.effect(DualSenseReports.neutral(),0)));
        System.out.println(FrameHex.encode(encoder.wave(data)));
        // Continue both counters through compact pairs, short tails and a separate reset.
        for (int i=0; i<300; i++) {
            byte[] pcm = new byte[i%7==0 ? WAVE_BYTES : PAIRED_BYTES];
            for (int j=0; j<pcm.length; j++) pcm[j]=(byte)(19*i + j);
            System.out.println(FrameHex.encode(encoder.wave(pcm, true)));
            if (i%20==0) System.out.println(FrameHex.encode(encoder.effect(DualSenseReports.neutral(),0)));
        }
    }
}
