// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.transport;

import com.chiaking.tv.platform.compat.PadDrivers;
import com.chiaking.tv.platform.extensions.controller.dualsense.DualSenseDriver;

import java.util.Arrays;

/** No Android dependency. Controller drivers cannot select a TV or change host permissions. */
public final class PadDriversTest {
    public static void main(String[] args) {
        WirelessInputs inputs = new WirelessInputs(15);
        assert !inputs.unique();
        inputs.observe(6, false, false, true);   // built-in keyboard also declares GAMEPAD
        inputs.observe(14, false, true, false);  // external remote
        inputs.observe(20, true, true, true);    // virtual input
        assert !inputs.unique();
        inputs.observe(15, false, true, true);
        assert inputs.unique();
        inputs.observe(16, false, true, true);
        assert !inputs.unique();
        WirelessInputs wrongTarget = new WirelessInputs(6);
        wrongTarget.observe(6, false, false, true);
        wrongTarget.observe(15, false, true, true);
        assert !wrongTarget.unique();

        PadDrivers active = new PadDrivers(DualSenseDriver.drivers());
        PadDriver normal = active.resolve(0x054c, 0x0ce6);
        assert normal != null;
        PadDriver edge = active.resolve(0x054c, 0x0df2);
        assert edge != null && normal != edge;
        assert !edge.matchesIds(0x054c, 0x0ce6) && !normal.matchesIds(0x054c, 0x0df2);
        assert edge.conflictsWithUsb(0x054c, 0x0ce6) && normal.conflictsWithUsb(0x054c, 0x0df2);
        assert !normal.conflictsWithUsb(0x045e, 0x0ce6);
        assert active.resolve(0x054c, 0x09cc) == null;
        assert active.resolve(0x045e, 0x0ce6) == null;
        assert active.resolve(0x0416, 0x0301) == null;
        assert normal.compatibleName("DualSense Wireless Controller") && edge.compatibleName("DualSense Edge Wireless Controller");
        assert !normal.compatibleName("DualSense Edge Wireless Controller") && !edge.compatibleName("DualSense Wireless Controller");
        assert normal.compatibleName("Wireless Controller") && edge.compatibleName("Wireless Controller");
        assert !normal.compatibleName("DualSense Wireless Controller clone") && !edge.compatibleName("DualSense");
        assert !normal.compatibleName(null) && !normal.compatibleName("Test Pad");
        assert new PadDrivers().resolve(0x054c, 0x0ce6) == null;
        assert new PadDrivers(normal, normal).resolve(0x054c, 0x0ce6) == null;

        PadDriver alternate = new PadDriver() {
            public boolean matchesIds(int vendor, int product) { return vendor == 12 && product == 34; }
            public boolean compatibleName(String name) { return "Test Pad".equals(name); }
            public Encoder newEncoder() { throw new AssertionError("matching must not activate a device"); }
        };
        PadDrivers combined = new PadDrivers(normal, alternate);
        assert combined.resolve(12, 34) == alternate;
        assert combined.resolve(0x054c, 0x0ce6) == normal;
        assert combined.resolve(12, 35) == null;

        PadDriver.Encoder first = normal.newEncoder();
        PadDriver.Encoder second = normal.newEncoder();
        byte[] reset = first.reset();
        assert Arrays.equals(reset, second.reset());
        assert !Arrays.equals(reset, first.reset());
        assert Arrays.equals(reset, normal.newEncoder().reset());

        byte[] release = first.releaseState();
        assert release != null && release.length == 78 && release[0] == 0x31 && release[2] == 0x10;
        assert release[3] == 0 && release[4] == 0x09 && release[41] == 0;
        byte[] stopMotors = first.padState(0, 0, 0, 0, 0, RadioSpec.STATE_MOTORS);
        assert stopMotors != null && stopMotors[3] == 0x03 && stopMotors[41] == 0x04;
    }
}
