# Update coordinator and recovery (build-bound configuration)

Relay stores updater state separately from the ADB identity, permissions, app profiles and data. No updater operation modifies those records. The update mutex allows one metadata check, APK download, configuration write, or installation request at a time; metadata and APK downloads may be done while ADB is active because they do not change the running engine. The app does not mutate an applied configuration, start its own install, or initiate another ADB action while a pending Android installer request exists. Disconnect before approving either configuration changes or installation. There is no silent install. Settings and installer state are committed according to the result of actual validation steps; a progress row is not proof of successful installation.

## Atomic setting logic

1. Verify the detached ECDSA signature, the exact running APK identity, compatibility, expiration, allowlisted values, channel sequence, and build-scoped generation/revision floors.
2. Save the new candidate, known-good previous package, replay floors, and provisional lifecycle in a single Android AtomicFile write.
3. A newer provisional candidate does not displace the last known-good fallback. A previous package that is now incompatible or whose ID is explicitly superseded is not eligible for restoration.
4. On startup, a revoked-by-build/expired/invalid active package falls back to an independently verified previous package or compiled defaults. A provisional package is restored/quarantined before its third startup attempt if neither prior attempt reached its 7.5-second process-liveness checkpoint. This catches repeated interruption but is **not** proof of ADB success or proof that an unexpected process stop was a crash. The checkpoint only confirms that the same signed candidate remained valid and startup processing did not stop.
5. The channel sequence floor is preserved through fallback, explicit reset, version upgrades and RLY1/RLY2-to-RLY3 store migration; build-scoped generation/revision floors restart only for a different exact APK SHA-256. Clearing app data/uninstalling removes this app-private state and the ADB identity; the app never does so automatically.

## APK staging

A completed APK resides in the application cache and has a signed metadata record in no-backup app storage. After process restart it must be revalidated (running-build bound manifest, channel, SHA-256, installed signer, target archived signer/package, strictly newer version) before the install button can be offered again. Incomplete downloads are not installable, and old interrupted partial APK files are cleared at startup. Cancellation returns cleanly and retry downloads from the beginning. The updater persists an Android PackageInstaller session ID and expected version, validates receiver ownership, and allows an explicit cancel of its own pending request. After restart it checks whether the version actually changed or the Android session ended; historical staged metadata does not authorize actions on a different installed APK.

## Test boundaries

JVM tests exercise the signed manifest and strict compatibility/replay checks; CI verifies source/artifact consistency. Actual Android installer confirmation, Galaxy Tab ADB pairing, Android app update preserving prior runtime state, and long-term crash-loop behavior require an Android device or a booted emulator. They cannot be inferred from Gradle or GitHub Releases passing. There is no generic app-data migration program, partial HTTP Range resume, automatic remote configuration application, full transactional incident telemetry, or arbitrary permission/feature switch. Only explicitly implemented bounded data is remotely configurable.
