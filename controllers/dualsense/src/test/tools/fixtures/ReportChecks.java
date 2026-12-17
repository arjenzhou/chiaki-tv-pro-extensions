// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.extensions.controller.dualsense;

import com.chiaking.tv.session.EffectLevel;
import com.chiaking.tv.session.HostFeedback;

public final class ReportChecks {
    public static void verify(HostFeedback.Triggers pair, int mask, byte[] data, int prefix) {
        byte[] report = DualSenseFeedbackFormatKt.dualSenseTriggerReport(
            pair.getLeft().payloadOrNull(), pair.getRight().payloadOrNull(), null);
        var levels = new EffectLevel[]{EffectLevel.STRONG, EffectLevel.MEDIUM, EffectLevel.WEAK};
        var level = levels[mask%3];
        int reduction = DualSenseNativeKt.triggerReduction(level);
        byte[] ordered = DualSenseNativeKt.nativePair(pair, level);
        byte[] wired = DualSenseFeedbackFormatKt.dualSenseTriggerReport(
            java.util.Arrays.copyOfRange(ordered,0,11), java.util.Arrays.copyOfRange(ordered,11,22), reduction);
        byte[] radio = ReportsTest.encode(ordered, reduction);
        assert radio.length == 78 && radio[0] == 0x31 && radio[2] == 0x10;
        assert wired[2] == 0x40 && (wired[37] & 255) == (new int[]{0,96,144})[mask%3];
        for (int j=1; j<48; j++) {
            assert wired[j] == radio[j+2];
            if (j!=2 && j!=37) assert wired[j] == report[j];
        }
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(0xa2);
        crc.update(radio,0,74);
        for (int j=0; j<4; j++) assert radio[74+j] == (byte)(crc.getValue() >>> (8*j));
        assert report.length == 48 && report[0] == 2 && report[1] == 12;
        assert report[22] == data[prefix+1] && report[11] == data[prefix+2];
        for (int j = 0; j < 10; j++) {
            assert report[23+j] == data[prefix+5+j];
            assert report[12+j] == data[prefix+15+j];
        }
        for (int j = 2; j < 48; j++) if (j < 11 || j >= 33) assert report[j] == 0;
    }
}
