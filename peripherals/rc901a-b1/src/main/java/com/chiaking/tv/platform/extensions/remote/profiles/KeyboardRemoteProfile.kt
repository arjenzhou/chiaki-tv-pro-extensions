// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.extensions.remote.profiles

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.chiaking.tv.platform.packs.DeviceProfile
import com.chiaking.tv.platform.packs.DeviceTargets
import com.chiaking.tv.R
import com.chiaking.tv.platform.packs.DeviceProvider
import com.chiaking.tv.platform.packs.PackKey
import com.chiaking.tv.platform.packs.PackType
import com.chiaking.tv.platform.packs.packNumber
import com.chiaking.tv.platform.input.InputCapabilities
import com.chiaking.tv.platform.input.LocalRemoteKey
import com.chiaking.tv.platform.input.RemoteKey
import com.chiaking.tv.platform.input.RemoteAdapter
import java.util.Locale

internal class RemoteProvider : DeviceProvider {
    override val type = PackType.PERIPHERAL
    override val recipe = "peripheral"
    override val fields = setOf("components", "name", "vid", "pid")
    override val components = mapOf("keyboard-dpad" to setOf("axis", "keys"))
    override fun accepts(key: PackKey, id: String) = id == "remote." + key.slug
    override fun parse(profile: DeviceProfile) = KeyboardRemoteProfile(profile)
    override fun help(component: String) = R.string.pack_rc901a_b1_help
}

internal class KeyboardRemoteProfile(profile: DeviceProfile) : DeviceTargets, RemoteAdapter {
    override val identities: List<List<String>>
    private val keys: Map<Int, LocalRemoteKey>
    private val baseName: String

    init {
        for(field in listOf("vid", "pid")) {
            require(profile.value(field).matches(Regex("[0-9a-f]{4}")) && profile.number(field) != 0)
        }
        require("keyboard-dpad" in profile.contract.parts)
        require(profile.value("axis") == MotionEvent.AXIS_GENERIC_1.toString())
        val entries = profile.value("keys").split(',')
        require(entries.size in 1..12)
        keys = entries.associate { pair ->
            val split = pair.split(':')
            require(split.size == 2)
            split[0].packNumber(767) to LocalRemoteKey.valueOf(split[1])
        }.also { require(it.size == entries.size) }
        val rawName = profile.value("name").trim()
        baseName = if(rawName.lowercase(Locale.ROOT).endsWith(" keyboard"))
            rawName.dropLast(" keyboard".length) else rawName
        identities = listOf(listOf(profile.value("vid"), profile.value("pid"),
            baseName.lowercase(Locale.ROOT)))
    }

    override val rule = profile.rule
    private val vendor = profile.number("vid")
    private val product = profile.number("pid")

    override fun matches(device: InputCapabilities): Boolean {
        if(device.virtual || device.vendorId != vendor || device.productId != product) return false
        val name = device.name.trim()
        if(!name.equals(baseName + " Keyboard", true) && !name.equals(baseName, true)) return false
        return device.supports(InputDevice.SOURCE_KEYBOARD) && device.supports(InputDevice.SOURCE_DPAD) &&
            !device.supports(InputDevice.SOURCE_GAMEPAD) && device.gameButtonCount == 0 &&
            device.joystickAxes.all { it == MotionEvent.AXIS_GENERIC_1 }
    }

    override fun localKey(key: RemoteKey): LocalRemoteKey? {
        if(key.action != KeyEvent.ACTION_DOWN && key.action != KeyEvent.ACTION_UP) return null
        return keys[key.scanCode]
    }
}
