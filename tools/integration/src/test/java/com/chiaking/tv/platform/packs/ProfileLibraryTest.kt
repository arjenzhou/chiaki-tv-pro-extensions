// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.packs

import android.view.InputDevice
import com.chiaking.tv.platform.controller.ControllerOutputExtensions
import com.chiaking.tv.platform.input.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

class ProfileLibraryTest {
    private val defaults = DeviceProfiles.defaults
    private val installed = ProfileFixture.installed
    private val dual = PackKey(PackType.CONTROLLER, "dualsense")
    private val host = PackKey(PackType.HOST, "tcl-mt9655")
    private val remote = PackKey(PackType.PERIPHERAL, "rc901a-b1")
    private val pad = InputIdentity(0x054c, 0x0ce6, "Wireless Controller")
    private val pointer = InputSnapshot(9, InputIdentity(0, 0, "gIrTouch_Mouse"), InputDevice.SOURCE_MOUSE)
    private val keys = InputCapabilities(0x0416, 0x0301, "BT_RC901A_B1",
        InputDevice.SOURCE_KEYBOARD or InputDevice.SOURCE_DPAD, listOf(32), 0)

    @After fun reset() { DeviceProfiles.publish(defaults) }

    @Test fun cleanOfflineInstallHasOnlyTheBundledController() {
        DeviceProfiles.publish(defaults)
        assertEquals(listOf(dual), defaults.known)
        assertNull(defaults.catalog)
        assertNotNull(ControllerInputExtensions.resolver.match(pad))
        assertNotNull(ControllerOutputExtensions.native.resolveWireless(0x054c, 0x0df2))
        assertNotNull(ControllerOutputExtensions.usb.resolve(0x054c, 0x0ce6))
        assertNull(ControllerOutputExtensions.native.resolveWireless(0x1234, 0x0ce6))
        assertNull(RemoteInputExtensions.classifier.classify(keys).adapter)
        assertTrue(ProfileFixture.hosts.current.pointers.blocksCapture(pointer, false, false))
        assertTrue(defaults.active.none { it.key.type == PackType.HOST })
    }

    @Test fun activationAndRemovalAreIndependentForEveryRole() {
        DeviceProfiles.publish(installed)
        assertFalse(ProfileFixture.hosts.current.pointers.blocksCapture(pointer, false, false))
        assertNotNull(RemoteInputExtensions.classifier.classify(keys).adapter)
        DeviceProfiles.publish(installed.withEnabled(dual, false))
        assertNull(ControllerInputExtensions.resolver.match(pad))
        assertNull(ControllerOutputExtensions.usb.resolve(0x054c, 0x0ce6))
        assertNull(ControllerOutputExtensions.native.resolveWireless(0x054c, 0x0df2))
        assertNotNull(RemoteInputExtensions.classifier.classify(keys).adapter)
        DeviceProfiles.publish(installed.without(remote))
        assertNull(RemoteInputExtensions.classifier.classify(keys).adapter)
        assertNotNull(ControllerInputExtensions.resolver.match(pad))
        assertFalse(ProfileFixture.hosts.current.pointers.blocksCapture(pointer, false, false))
        assertThrows(IllegalArgumentException::class.java) { installed.without(dual) }
    }

    @Test fun cacheWorksOfflineAndPreservesAnExplicitOptOut() {
        val choice = installed.withEnabled(dual, false).withEnabled(remote, false)
        val restored = ProfileLibrary.decode(defaults.bundled, choice.encode())
        assertEquals(choice.known, restored.known)
        assertEquals(choice.disabled, restored.disabled)
        assertEquals(1, restored.active.size)
        assertFalse(restored.canDownload(dual))
        assertTrue(restored.without(remote).canDownload(remote))
        val onlyLocal = defaults.withEnabled(dual, false)
        assertTrue(ProfileLibrary.decode(defaults.bundled, onlyLocal.encode()).active.isEmpty())
    }

    @Test fun indexOnlyDoesNotEnableAnythingAndEachInstallHasOneFixedPath() {
        val paths = mutableListOf<String>()
        val repo = ProfileRepository { url, limit ->
            paths.add(url.path)
            assertEquals("https", url.protocol)
            assertEquals("raw.githubusercontent.com", url.host)
            assertNull(url.query)
            assertNull(url.userInfo)
            val name = if(paths.size == 1) "catalog.v2" else "peripherals/rc901a-b1/1/profile.ctp"
            ProfileFixture.read(name).also { assertTrue(it.size <= limit) }
        }
        val available = repo.refresh(defaults)
        assertEquals(3, available.known.size)
        assertEquals(defaults.active, available.active)
        val next = repo.install(available, remote)
        assertEquals(setOf(remote), next.downloads.keys)
        assertThrows(IllegalArgumentException::class.java) { repo.install(next, remote) }
        assertThrows(IllegalArgumentException::class.java) { repo.install(next, dual) }
        assertEquals(listOf("/arjenzhou/chiaki-tv-pro-extensions/main/catalog.v2",
            "/arjenzhou/chiaki-tv-pro-extensions/main/peripherals/rc901a-b1/1/profile.ctp"), paths)
    }

    @Test fun hostHasOneDownloadAndOneLifecycleAcrossRestarts() {
        val path = "hosts/tcl-mt9655/1/profile.ctp"
        val paths = mutableListOf<String>()
        val repo = ProfileRepository { url, _ ->
            paths.add(url.path)
            ProfileFixture.read(path)
        }
        val base = installed.without(host)
        fun check(library: ProfileLibrary, enabled: Boolean) {
            DeviceProfiles.publish(ProfileLibrary.decode(defaults.bundled, library.encode()))
            val active = ProfileFixture.hosts.current
            assertEquals(enabled, active.network != null)
            assertEquals(enabled, active.pointers.match(pointer, false, false) != null)
            assertNotNull(RemoteInputExtensions.classifier.classify(keys).adapter)
            assertNotNull(ControllerInputExtensions.resolver.match(pad))
        }
        check(base, false)
        val added = repo.install(base, host)
        assertEquals(listOf("/arjenzhou/chiaki-tv-pro-extensions/main/" + path), paths)
        check(added, true)
        val disabled = added.withEnabled(host, false)
        check(disabled, false)
        check(disabled.withEnabled(host, true), true)
        check(added.without(host), false)
        assertThrows(IllegalArgumentException::class.java) {
            base.withDownload(host, ProfileFixture.read(path).dropLast(1).toByteArray())
        }
        check(base, false)
    }

    @Test fun hostComponentManifestAndAllRequiredFieldsMustAgree() {
        val entry = installed.catalog!!.entries.getValue(host)
        val bytes = ProfileFixture.read(entry.info.path)
        val fields = bytes.toString(Charsets.US_ASCII).trimEnd().lines().drop(2).associate {
            it.substringBefore('=') to it.substringAfter('=')
        }
        for(missing in fields.keys) assertThrows(Exception::class.java) {
            DeviceProfile(entry.info, fields - missing)
        }
        for(parts in listOf("direct-listen", "internal-pointer", "internal-pointer,direct-listen",
            "internal-pointer,internal-pointer", "other", "")) {
            assertThrows(Exception::class.java) { DeviceProfile(entry.info, fields + ("components" to parts)) }
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        val lie = CatalogEntry(entry.info, bytes.size, digest, entry.contract.copy(components = "direct-listen"))
        assertThrows(IllegalArgumentException::class.java) { SignedProfiles.profile(bytes, lie) }
    }

    @Test fun twoPackagesCannotOwnOneDeviceEvenWhenDisabledOrRenamed() {
        for((key, file) in installed.installed) {
            val other = PackKey(key.type, "other")
            val fields = file.encoded.toString(Charsets.US_ASCII).trimEnd().lines().drop(2).associate {
                it.substringBefore('=') to it.substringAfter('=')
            } + ("id" to file.data.rule.id.substringBefore('.') + ".other")
            if(key.type == PackType.CONTROLLER) {
                assertThrows(IllegalArgumentException::class.java) {
                    DeviceProfile(file.data.info.copy(key = other), fields)
                }
                continue
            }
            val clone = DeviceProfile(file.data.info.copy(key = other), fields)
            val bundled = mapOf(key to file, other to SignedProfile(clone, byteArrayOf()))
            assertThrows(IllegalArgumentException::class.java) { ProfileLibrary(bundled, disabled = setOf(key)) }
        }
    }

    @Test fun interruptedAndMisdirectedDownloadsDoNotAlterInstalledState() {
        val indexed = ProfileFixture.index
        val before = indexed.encode()
        assertThrows(IOException::class.java) {
            ProfileRepository { _, _ -> throw IOException() }.install(indexed, remote)
        }
        assertThrows(IllegalArgumentException::class.java) {
            indexed.withDownload(remote, ProfileFixture.read("hosts/tcl-mt9655/1/profile.ctp"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            indexed.withDownload(remote, ProfileFixture.read("peripherals/rc901a-b1/1/profile.ctp").dropLast(2).toByteArray())
        }
        assertArrayEquals(before, indexed.encode())
    }

    @Test fun badSignaturesOversizeAndTrailingDataAreRejected() {
        val signed = ProfileFixture.read("peripherals/rc901a-b1/1/profile.ctp")
        val altered = signed.clone().apply { this[lastIndex - 1] = 65 }
        assertThrows(Exception::class.java) { SignedProfiles.profile(altered) }
        val tampered = ProfileFixture.read("catalog.v2").apply { this[lastIndex - 1] = 88 }
        assertThrows(Exception::class.java) { defaults.withCatalog(tampered) }
        assertThrows(IllegalArgumentException::class.java) {
            ByteArrayInputStream(signed).limitedBytes(signed.size - 1)
        }
        assertArrayEquals(signed, ByteArrayInputStream(signed).limitedBytes(signed.size))
        val encoded = installed.encode()
        for(bad in listOf(encoded + 1.toByte(), encoded.copyOf(20), ByteArray(ProfileLibrary.CACHE_LIMIT + 1))) {
            assertThrows(Exception::class.java) { ProfileLibrary.decode(defaults.bundled, bad) }
        }
    }

    @Test fun catalogCannotChangeOldVersionsOrRollBack() {
        val verified = requireNotNull(installed.catalog)
        val fakeNewer = Catalog(verified.serial + 1, verified.entries.values, verified.encoded)
        assertThrows(IllegalArgumentException::class.java) {
            ProfileLibrary(defaults.bundled, fakeNewer).withCatalog(verified.encoded)
        }
        val same = installed.withCatalog(verified.encoded)
        assertArrayEquals(same.encode(), installed.encode())
        val old = verified.entries.getValue(remote)
        val conflicting = CatalogEntry(old.info, old.length, "0".repeat(64), old.contract)
        val previous = Catalog(verified.serial - 1, (verified.entries + (remote to conflicting)).values, byteArrayOf())
        assertThrows(IllegalArgumentException::class.java) {
            ProfileLibrary(defaults.bundled, previous).withCatalog(verified.encoded)
        }
    }

    @Test fun pathsAndRecipesCannotDescribeCodeOrImpreciseMatches() {
        for(bad in listOf("", "Test", ".hidden", "a/b", "../data", "https://host", "x?name", "x\ny", "a".repeat(41)))
            assertThrows(IllegalArgumentException::class.java) { PackKey(PackType.HOST, bad) }
        val info = installed.installed.getValue(remote).data.info
        val fields = mapOf("recipe" to "peripheral", "components" to "keyboard-dpad", "id" to installed.installed.getValue(remote).data.rule.id, "keys" to "158:BACK",
            "vid" to "1234", "pid" to "abcd", "axis" to "32", "name" to "Remote")
        for(bad in listOf("vid" to "0000", "keys" to "158:HOME", "keys" to "5:UP,5:DOWN",
            "recipe" to "shell", "url" to "https://host", "script" to "disabled"))
            assertThrows(IllegalArgumentException::class.java) { DeviceProfile(info, fields + bad) }
    }
}
