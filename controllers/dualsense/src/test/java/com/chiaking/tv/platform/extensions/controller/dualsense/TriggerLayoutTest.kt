// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.extensions.controller.dualsense

import org.junit.Assert.*
import org.junit.Test

class TriggerLayoutTest {
    @Test fun nativeTriggersRespectReversedHidLayoutAndNeverSetMotorFlags() {
        val l = ByteArray(11) { (10+it).toByte() }
        val r = ByteArray(11) { (40+it).toByte() }
        val report = dualSenseTriggerReport(l, r)
        assertEquals(48, report.size)
        assertEquals(0x02, report[0].toInt())
        assertEquals(0x0c, report[1].toInt())
        assertEquals(0, report[3].toInt() or report[4].toInt())
        assertArrayEquals(r, report.copyOfRange(11, 22))
        assertArrayEquals(l, report.copyOfRange(22, 33))
        assertArrayEquals(ByteArray(11).apply { this[0] = 5 }, neutralTrigger())
    }

    @Test fun releaseLightsNeverEnablesCompatibleVibrationMode() {
        val usbLightsOnly = dualSenseReleaseStateReport()
        assertEquals(48, usbLightsOnly.size)
        assertEquals(0x02, usbLightsOnly[0].toInt())
        assertEquals(0x00, usbLightsOnly[1].toInt())
        assertEquals(0x09, usbLightsOnly[2].toInt())
        assertEquals(0x00, usbLightsOnly[39].toInt())

        val usbWithMotors = dualSenseReleaseStateReport(stopMotors = true)
        assertEquals(0x03, usbWithMotors[1].toInt())
        assertEquals(0x09, usbWithMotors[2].toInt())
        assertEquals(0x04, usbWithMotors[39].toInt())

        val btRelease = DualSenseReports().releaseState()
        assertEquals(78, btRelease.size)
        assertEquals(0x31, btRelease[0].toInt())
        assertEquals(0x10, btRelease[2].toInt())
        assertEquals(0x00, btRelease[3].toInt())
        assertEquals(0x09, btRelease[4].toInt())
        assertEquals(0x00, btRelease[41].toInt())
    }
}
