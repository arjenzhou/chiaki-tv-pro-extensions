// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.packs

import com.chiaking.tv.platform.compat.HostExtensions
import com.chiaking.tv.platform.compat.HostPlatform

/** Test fixtures come from the public repository. Only the controller is in main resources. */
internal object ProfileFixture {
    val tv: HostPlatform by lazy {
        val host = installed.active.single { it.key.type == PackType.HOST }
        requireNotNull((host.targets as com.chiaking.tv.platform.compat.HostBinding).target)
    }
    val hosts = HostExtensions { tv }
    fun read(name: String) = checkNotNull(javaClass.getResourceAsStream("/chiaki-device-packs/" + name))
        .use { it.readBytes() }
    val index by lazy { DeviceProfiles.defaults.withCatalog(read("catalog.v2")) }
    val installed by lazy {
        index.known.fold(index) { library, key ->
            if(library.canDownload(key)) library.withDownload(key, read(requireNotNull(library.offer(key)).info.path)) else library
        }
    }
}

abstract class WithInstalledProfiles {
    @org.junit.Before fun useInstalledProfiles() { DeviceProfiles.publish(ProfileFixture.installed) }
    @org.junit.After fun clearProfiles() { DeviceProfiles.publish(DeviceProfiles.defaults) }
}
