// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.extensions.controller.dualsense;

import com.chiaking.tv.platform.transport.PadDriver;

public final class DualSenseDriver implements PadDriver {
    private final DualSenseDevices.Model model;

    public static PadDriver[] drivers() {
        DualSenseDevices.Model[] models = DualSenseDevices.Model.values();
        PadDriver[] drivers = new PadDriver[models.length];
        for (int i = 0; i < models.length; i++) drivers[i] = new DualSenseDriver(models[i]);
        return drivers;
    }

    public DualSenseDriver(DualSenseDevices.Model model) {
        this.model = model;
    }

    @Override public boolean matchesIds(int vendor, int product) {
        return model.matchesIds(vendor, product);
    }

    @Override public boolean conflictsWithUsb(int vendor, int product) {
        return DualSenseDevices.matchesIds(vendor, product);
    }

    @Override public boolean compatibleName(String name) {
        return model.compatibleName(name);
    }

    @Override public Encoder newEncoder() { return new DualSenseReports(); }
}
