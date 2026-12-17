# Device extensions

- This repository owns all device-specific code, tests, rules and support notes, including preinstalled providers. Never publish personal identifiers, addresses, local network configuration or captured device data. Keep documentation general and place required non-unique matching facts only in the signed rule or driver. Never write process notes, non-platform features, or ad-hoc explanatory fluff into README files.

- Use hosts for TVs, projectors and boxes, controllers for gamepads, and peripherals for remotes and other accessories. Protocols and transports never become installable categories.
- The installable identity is exactly one immediate child of a device category. Every current and future category must use the same contract. Keep repository categories and the application settings groups aligned.
- One device package owns one ID, version, signed file, download, installation state and lifecycle. All component data lives inside that file. Commands operate on a package key only. Never publish per-component paths, indexes or independent versions. Reject a second package claiming the same device.
- Keep hardware matching, permissions and user opt-ins independent of installation. Test incomplete data, duplicate ownership, wrong types and immutable history before publishing. Run `python3 -B tools/catalog.py` and `python3 -B -m unittest discover -s tools`.
- Keep every published numeric revision immutable. Include its component set and minimum application versionCode in the signed history. The app selects the latest compatible whole device package. A bundled package is an ordinary profile pinned in the main app, with the same upgrade rules.
- Keep signing keys outside this repository. Do not publish code or executable assets in device profiles.
