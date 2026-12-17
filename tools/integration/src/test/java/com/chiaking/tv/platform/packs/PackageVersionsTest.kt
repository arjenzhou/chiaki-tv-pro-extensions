// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.packs

import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest

class PackageVersionsTest {
    private val base = DeviceProfiles.defaults
    private val sample = ProfileFixture.installed
    private val host = PackKey(PackType.HOST, "tcl-mt9655")
    private val pad = PackKey(PackType.CONTROLLER, "dualsense")
    private val remote = PackKey(PackType.PERIPHERAL, "rc901a-b1")

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private fun sampleCatalog(key: PackKey, vararg versions: Pair<Int, Int>): Catalog {
        val entry = sample.catalog!!.entries.getValue(key)
        val rows = versions.map { (version, minimum) ->
            CatalogEntry(entry.info.copy(version = version), entry.length, "1".repeat(64),
                entry.contract.copy(minApp = minimum))
        }
        return Catalog(3, rows + entry, byteArrayOf())
    }

    @Test fun fetchNewestCompatibleVersionByNumberForEveryCategory() {
        for(key in listOf(pad, host, remote)) {
            val index = sampleCatalog(key, 100 to 1000, 10 to 90, 2 to 59)
            for((client, expected) in listOf(59 to 2, 89 to 2, 90 to 10, 1000 to 100)) {
                val library = ProfileLibrary(base.bundled, index, client = client)
                assertEquals(expected, library.offer(key)!!.info.version)
                assertTrue(library.canDownload(key))
                assertEquals(expected < 100, library.blockedUpdate(key) != null)
                val paths = mutableListOf<String>()
                val repo = ProfileRepository { url, _ ->
                    paths.add(url.path)
                    sample.installed.getValue(key).encoded
                }
                val before = library.encode()
                assertThrows(IllegalArgumentException::class.java) { repo.install(library, key) }
                assertEquals(1, paths.size)
                assertTrue(paths.single().endsWith("/" + key.path + "/" + expected + "/profile.ctp"))
                assertArrayEquals(before, library.encode())
            }
        }
    }

    @Test fun futureVersionDoesNotDisplaceWorkingPackageOrTriggerDownload() {
        val catalog = sampleCatalog(host, 3 to 200)
        val files = mapOf(host to sample.downloads.getValue(host))
        val library = ProfileLibrary(base.bundled, catalog, files, client = 59)
        assertFalse(library.canDownload(host))
        assertEquals(3, library.blockedUpdate(host)!!.info.version)
        assertEquals(1, library.installed.getValue(host).data.info.version)
        assertThrows(IllegalArgumentException::class.java) {
            ProfileRepository { _, _ -> throw AssertionError("attempted download") }.install(library, host)
        }
    }

    @Test fun historyCannotSilentlyDropComponentsOrRedefineVersions() {
        val entry = sample.catalog!!.entries.getValue(host)
        assertThrows(IllegalArgumentException::class.java) { Catalog(3, listOf(entry, entry), byteArrayOf()) }
        for(contract in listOf(entry.contract.copy(components="direct-listen"), entry.contract.copy(id="different"))) {
            val candidate = CatalogEntry(entry.info.copy(version=2), 1, "0".repeat(64), contract)
            assertThrows(IllegalArgumentException::class.java) {
                Catalog(3, listOf(entry, candidate), byteArrayOf())
            }
        }
    }

    @Test fun samePreinstallMechanismCanBundleAnyReviewedDevice() {
        val files = sample.installed.values.associate { it.data.info.path to it.encoded }
        val lock = files.entries.joinToString("") { (path, bytes) -> digest(bytes) + "  " + path + "\n" }
        fun read(list: String) = Preinstalled.read { path, _ ->
            if(path == "preinstalled.sha256") list.toByteArray() else files.getValue(path)
        }
        val offline = ProfileLibrary(read(lock))
        assertEquals(sample.known, offline.known)
        assertTrue(offline.downloads.isEmpty())
        assertNull(offline.catalog)
        for(bad in listOf("", lock + lock, lock.replaceFirst("  ", " "), lock.replaceFirst("  ", "  ../"),
            lock.replaceFirst(Regex("^[a-f0-9]{64}"), "0".repeat(64)))) {
            assertThrows(IllegalArgumentException::class.java) { read(bad) }
        }
    }

    @Test fun sameSignedDriverCanBeOptionalOrPreinstalled() {
        val empty = ProfileLibrary(emptyMap(), sample.catalog)
        assertTrue(empty.canDownload(remote))
        assertTrue(empty.canDownload(pad))
        val downloaded = empty.withDownload(pad, base.bundled.getValue(pad).encoded)
        assertEquals(base.active.single().devices(), downloaded.active.single().devices())
        assertTrue(downloaded.without(pad).active.isEmpty())
        assertFalse(sample.canDownload(pad))
    }

    @Test fun unregisteredDriverIdOrModelCannotGetNativeOutput() {
        val file = base.bundled.getValue(pad)
        val entry = sample.catalog!!.entries.getValue(pad)
        val unknown = CatalogEntry(entry.info, entry.length, digest(file.encoded),
            entry.contract.copy(id = "controller.unsupported"))
        val library = ProfileLibrary(emptyMap(), Catalog(4, listOf(unknown), byteArrayOf()))
        assertFalse(library.canDownload(pad))
        assertNotNull(library.blockedUpdate(pad))
        assertThrows(IllegalArgumentException::class.java) { library.withDownload(pad, file.encoded) }
        assertThrows(IllegalArgumentException::class.java) {
            DeviceProfile(entry.info, mapOf("id" to file.data.rule.id,
                "recipe" to "native-pad", "models" to "unregistered"))
        }
    }
}
