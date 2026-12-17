// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.extensions.host.profiles

import com.chiaking.tv.platform.compat.HostPlatform
import com.chiaking.tv.platform.packs.DeviceProfile
import com.chiaking.tv.R
import com.chiaking.tv.platform.compat.HostBinding
import com.chiaking.tv.platform.packs.DeviceProvider
import com.chiaking.tv.platform.packs.PackKey
import com.chiaking.tv.platform.packs.PackType
import com.chiaking.tv.platform.packs.packNumber

private const val POINTER = "internal-pointer"
private const val DIRECT = "direct-listen"
private val hostFields = setOf("components", "api", "brand", "model", "device", "board",
    "hardware", "soc", "firmware")

internal class HostProvider : DeviceProvider {
    override val type = PackType.HOST
    override val recipe = "host-platform"
    override val fields = hostFields
    override val components = mapOf(
        DIRECT to setOf("direct.mhz"),
        POINTER to setOf("pointer.name", "pointer.vid", "pointer.pid", "pointer.sources")
    )
    override fun accepts(key: PackKey, id: String) = id == "host." + key.slug
    override fun parse(profile: DeviceProfile) = HostProfile(profile)
    override fun help(component: String) = when (component) {
        POINTER -> R.string.pack_pointer_help
        DIRECT -> R.string.pack_network_help
        else -> null
    }
}

/** All components belong to a single validated rule and consult the same target. */
internal class HostProfile(private val profile: DeviceProfile) : HostBinding {
    override val identities: List<List<String>>
    private val band: IntRange

    init {
        for(field in hostFields - "components") {
            val fact = profile.value(field)
            require(fact.matches(Regex("[A-Za-z0-9][A-Za-z0-9 ._()+-]{0,63}")) &&
                !fact.equals("unknown", ignoreCase = true))
        }
        val api = profile.value("api").packNumber(99)
        require(api >= 24)
        if(POINTER in profile.contract.parts) {
            for(field in listOf("pointer.vid", "pointer.pid")) require(profile.value(field).matches(Regex("[0-9a-f]{4}")))
            require(profile.value("pointer.sources") == "mouse,relative,relative-touchpad")
        }
        band = if(DIRECT in profile.contract.parts) {
            require(api >= 34)
            val range = profile.value("direct.mhz").split('-')
            require(range.size == 2)
            val low = range[0].packNumber()
            val high = range[1].packNumber()
            require(low in 5150..5895 && high in low..5895)
            low..high
        } else IntRange.EMPTY
        identities = listOf(listOf("brand", "model", "device", "board", "hardware", "soc")
            .map { profile.value(it).lowercase() })
    }

    override val rule = profile.rule
    override val target = HostPlatform(profile.value("api").toInt(), brand = profile.value("brand"),
        model = profile.value("model"), device = profile.value("device"), board = profile.value("board"),
        hardware = profile.value("hardware"), socModel = profile.value("soc"), firmware = profile.value("firmware"))

    override fun matches(host: HostPlatform) =
        host.api == target.api && host.brand == target.brand && host.model == target.model &&
            host.device == target.device && host.board == target.board && host.hardware == target.hardware &&
            host.socModel == target.socModel && host.firmware == target.firmware

    override val pointer = if(POINTER in profile.contract.parts) InternalPointerProfile(profile) else null
    override val network = if(DIRECT in profile.contract.parts) DirectListenProfile(profile, band) else null
}
