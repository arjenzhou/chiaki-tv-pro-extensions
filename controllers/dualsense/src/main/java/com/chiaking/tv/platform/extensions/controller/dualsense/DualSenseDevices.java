// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.extensions.controller.dualsense;

/** Shared by the input adapter and the private Bluetooth service. Names alone never authorize output. */
public final class DualSenseDevices {
    private DualSenseDevices() {}

    /** Each physical model has its own input, USB and wireless profile. Both use the same report format. */
    public enum Model {
        STANDARD(0x0ce6, "dualsense", "DualSense"),
        EDGE(0x0df2, "dualsense-edge", "DualSense Edge");

        public final int product;
        public final String key;
        public final String label;

        Model(int product, String key, String label) {
            this.product = product;
            this.key = key;
            this.label = label;
        }

        public boolean matchesIds(int vendor, int product) {
            return vendor == 0x054c && product == this.product;
        }

        private boolean specificName(String name) {
            if (name == null) return false;
            String clean = name.trim();
            return label.equalsIgnoreCase(clean) || ("Sony " + label).equalsIgnoreCase(clean)
                || (label + " Wireless Controller").equalsIgnoreCase(clean)
                || ("Sony " + label + " Wireless Controller").equalsIgnoreCase(clean);
        }

        /** Only used for input priority when Android omitted IDs. Never used to select an output. */
        public boolean inputHint(int vendor, int product, String name) {
            return (vendor == 0 || product == 0) && (vendor == 0 || vendor == 0x054c)
                && (product == 0 || product == this.product) && specificName(name);
        }

        /** Compare a label only after the host established a unique matching USB device. */
        public boolean compatibleAudioName(String name) {
            if (name == null) return false;
            String clean = name.trim();
            return specificName(clean) || "Wireless Controller".equalsIgnoreCase(clean);
        }

        /** An unambiguous, bonded peer must also have the expected device class and name. */
        public boolean compatibleName(String name) {
            if (name == null) return false;
            String clean = name.trim();
            return (label + " Wireless Controller").equalsIgnoreCase(clean)
                || "Wireless Controller".equalsIgnoreCase(clean);
        }
    }

    /** A second model in the same family can also expose the ambiguous Wireless Controller port. */
    public static boolean matchesIds(int vendor, int product) {
        return Model.STANDARD.matchesIds(vendor, product) || Model.EDGE.matchesIds(vendor, product);
    }
}
