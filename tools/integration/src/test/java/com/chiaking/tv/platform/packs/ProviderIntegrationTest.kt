// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.packs

import com.chiaking.tv.platform.compat.ControllerPackages
import com.chiaking.tv.platform.compat.ExtensionProfiles
import com.chiaking.tv.platform.extensions.controller.dualsense.DualSenseProvider
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProviderIntegrationTest {
    @get:Rule val temporary = TemporaryFolder()
    private val key = DualSenseProvider.KEY
    private val entry get() = ProfileFixture.installed.catalog!!.entries.getValue(key)

    @Test fun providersAreExclusiveAndCannotPartlyHandleAnInstallation() {
        val provider = DualSenseProvider()
        assertNotNull(ExtensionProfiles.resolve(key, entry.contract))
        assertNull(ExtensionProfiles.resolve(key, entry.contract, emptyList()))
        assertNull(ExtensionProfiles.resolve(key, entry.contract, listOf(provider, provider)))
        assertNull(ExtensionProfiles.resolve(key, entry.contract.copy(components = "native-pad,unknown")))
        assertNull(ExtensionProfiles.resolve(PackKey(PackType.HOST, key.slug), entry.contract))
        for (file in ProfileFixture.installed.installed.values) {
            val profile = file.data
            assertEquals(profile.contract.parts.size, ExtensionProfiles.details(profile.key, profile.contract).size)
        }
    }

    @Test fun privateProcessReadsFreshStateAndNeverActivatesAnUncertainDriver() {
        val cache = File(temporary.root, "state")
        val base = DeviceProfiles.defaults
        fun resolve() = AndroidProfileStore.driversFrom(cache).resolve(0x054c, 0x0ce6)
        assertNotNull(resolve())
        cache.writeBytes(base.withEnabled(key, false).encode())
        assertNull(resolve())
        cache.writeBytes(ProfileFixture.installed.encode())
        assertNotNull(resolve())
        cache.writeBytes(byteArrayOf(1))
        assertNull(resolve())
        for (suffix in listOf(".bak", ".new")) {
            val interrupted = File(temporary.newFolder(), "state")
            File(interrupted.path + suffix).writeBytes(base.withEnabled(key, false).encode())
            assertNull(AndroidProfileStore.driversFrom(interrupted).resolve(0x054c, 0x0ce6))
        }
    }

    @Test fun identicalSignedFileHasIdenticalInputAndOutputWhenDownloadedOrBundled() {
        val offline = DeviceProfiles.defaults
        val empty = ProfileLibrary(emptyMap(), ProfileFixture.installed.catalog)
        val installed = empty.withDownload(key, ProfileFixture.read(entry.info.path))
        fun drivers(library: ProfileLibrary) = ControllerPackages.drivers(library.active)
        fun output(library: ProfileLibrary) = drivers(library).resolve(0x054c, 0x0ce6)
        assertNull(output(empty))
        assertNotNull(output(installed))
        assertArrayEquals(output(offline)!!.newEncoder().reset(), output(installed)!!.newEncoder().reset())
        assertEquals(ControllerPackages.bindings(offline.active).map { it.input.packageRule },
            ControllerPackages.bindings(installed.active).map { it.input.packageRule })
        assertNull(output(installed.withEnabled(key, false)))
        assertNull(output(installed.without(key)))
        assertNull(output(offline.withEnabled(key, false)))
    }
}
