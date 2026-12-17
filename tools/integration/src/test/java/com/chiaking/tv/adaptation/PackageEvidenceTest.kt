// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.adaptation

import com.chiaking.tv.platform.compat.HostExtensions
import com.chiaking.tv.platform.compat.HardwareRule
import com.chiaking.tv.platform.input.ControllerInputExtensions
import com.chiaking.tv.platform.input.InputIdentity
import com.chiaking.tv.platform.packs.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class PackageEvidenceTest {
    private val bundled = DeviceProfiles.defaults
    private val library = ProfileFixture.installed

    @After fun clear() = DeviceProfiles.publish(bundled)

    private fun resolve(vendor: Int, product: Int, name: String): ExtensionFact {
        val match = ControllerInputExtensions.resolver.match(InputIdentity(vendor, product, name))
        return ExtensionFact.resolve(DeviceProfiles.current, match?.rule, match?.hintOnly == true, match?.packageRule)
    }

    @Test fun modelRulesShareTheirRealPreinstalledPackageAndReportHintsHonestly() {
        DeviceProfiles.publish(bundled)
        val standard = resolve(0x054c, 0x0ce6, "")
        val edge = resolve(0x054c, 0x0df2, "")
        assertEquals(Match.MATCHED, standard.match)
        assertEquals(Origin.BUNDLED, standard.origin)
        assertEquals("controllers/dualsense", standard.key?.path)
        assertEquals(bundled.installed.getValue(checkNotNull(standard.key)).data.info.version, standard.version)
        assertEquals(standard.key, edge.key)
        assertNotEquals(standard.rule?.id, edge.rule?.id)
        assertEquals(Match.NAME_HINT, resolve(0, 0, "DualSense").match)
        assertEquals(Match.NO_ACTIVE_MATCH, resolve(0x1234, 0x5678, "DualSense").match)
        DeviceProfiles.publish(bundled.withEnabled(checkNotNull(standard.key), false))
        assertEquals(Match.NO_ACTIVE_MATCH, resolve(0x054c, 0x0ce6, "DualSense").match)
        assertEquals(Match.NOT_CHECKED, ExtensionFact.resolve(DeviceProfiles.current, standard.rule).match)
    }

    @Test fun hostRuleReportsSelectedVersionWithoutTreatingTheBrandAsAMatch() {
        val host = ProfileFixture.hosts
        DeviceProfiles.publish(library)
        val installed = ExtensionFact.resolve(library, host.current.rule)
        assertEquals(Origin.DOWNLOAD, installed.origin)
        assertEquals(PackType.HOST, installed.key?.type)
        assertEquals(library.installed.getValue(checkNotNull(installed.key)).data.info.version, installed.version)
        val other = HostExtensions { ProfileFixture.tv.copy(firmware = "other") }
        assertNull(other.current.rule)
        assertEquals(Match.NO_ACTIVE_MATCH, ExtensionFact.resolve(library, other.current.rule).match)
        assertEquals(Match.NOT_CHECKED, ExtensionFact.resolve(library, HardwareRule("unknown", "Unknown")).match)
        DeviceProfiles.publish(ProfileLibrary(emptyMap()))
        assertNull(host.current.rule)
        assertEquals(Match.NO_ACTIVE_MATCH, resolve(0x054c, 0x0df2, "").match)
    }
}
