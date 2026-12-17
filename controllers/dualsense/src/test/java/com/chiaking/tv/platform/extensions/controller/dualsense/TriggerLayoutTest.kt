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
}
