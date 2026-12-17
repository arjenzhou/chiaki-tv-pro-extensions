// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.extensions.controller.dualsense

import com.chiaking.tv.platform.controller.ControllerUsbExtension
import com.chiaking.tv.platform.controller.WirelessFeedbackExtension

// The host input replay does not open transports. Output tests compile the real drivers.
internal class DualSenseUsbExtension(val model: DualSenseDevices.Model) : ControllerUsbExtension
internal class DualSenseWirelessExtension(val model: DualSenseDevices.Model) : WirelessFeedbackExtension
