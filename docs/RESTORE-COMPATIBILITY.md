# Restore compatibility (70)
The native Kotlin planner is a dry run; it never modifies a target. Feed it verified APK signer fingerprints (certificate SHA-256), complete split set metadata, actual minimum SDK & native libraries, target supported ABIs, free storage and installed package signer/version data. If metadata is unavailable, treat as review required, do not guess. Empty source ABI set means verified no native libraries, not unknown. Unknown installed state must be checked before treating candidate as new install. Capacity estimates cover staged APK and file bytes, not OS installer expansion; check headroom and re-evaluate before install.

| Target | Supported route | Snapshot/import |
|---|---|---|
| Android Studio AVD | Official adb on running selected emulator; match API/ABI | Official AVD snapshot only in compatible AVD; not a device partition |
| AOSP emulator | Official adb if enabled; inspect API/ABI | Host-specific documented export only |
| VMOS | Existing authorized official adb bridge, where exposed | Vendor-specific export not validated |
| LDPlayer, BlueStacks, MuMu | Vendor-documented adb connection only; verify actual guest API/ABI and translation | Vendor-supported backup/snapshot only, not interchangeable |
| Real Android | User-approved ADB or SAF, official installer permission/approval | Logical restoration, not raw system image |

Kotlin statuses are candidate, already installed (not data), manufacturer-required, signer mismatch, downgrade blocked, API/ABI incompatible, incomplete splits, review required. APK signer rotation compatibility is conservatively not assumed. User data, account sign-in, app-private directories, tokens, keys, device identifiers, biometrics are not inferred or copied by planner. Import app-specific exports with the app's official UI only. Vendor system apps are not installed by this planner.

The optional Python host scanner uses the official adb client already installed on Windows/Linux/macOS. Run `python companion/relay_env.py --serial emulator-5554 --confirm-read-only` for your selected authorized device. No writes to device, serial omitted from emitted JSON, no secrets. No automatic installation or Drive access yet. Use disposable test targets for eventual restoration. Do not run on an unrelated device.

Verification helper checks relative paths, prevents links/traversal, streams SHA-256 from immutable staged regular files. Verify complete authenticated archive first; this helper does not authenticate a manifest. It is suitable for private staging; a concurrently writable directory is not safe to trust. Any missing, invalid or mismatched file fails verification. Record numerator/denominator from verified entries, not a guessed overall environment percentage.

Tests: JVM planner/verification JUnit and Python mock scanner, synthetic metadata only. Actual signed Android builds and real restored AVD/device remain separate verification tasks.

## Local Android Studio snapshot companion
Official command syntax: [Android Emulator console](https://developer.android.com/studio/run/emulator-console#avd).
```sh
python companion/relay_snapshot.py snapshot-list --serial emulator-5554 --confirm-read-only
python companion/relay_snapshot.py snapshot-save --serial emulator-5554 --label after-restore --confirm-local-snapshot
```
The save operation checks the selected emulator serial and kernel property, validates the name, adds a random suffix, checks existing names twice and verifies the new listing. Never run simultaneous snapshot management on this AVD. It fails closed if console list format is unfamiliar; no automatic retry after a possibly completed save. The snapshot remains only on the local emulator host and may contain sensitive existing emulator state. Never upload as a general-purpose logical backup. API/ABI/build and installed host emulator version are compatibility hints, not proof of equivalent hardware or successful boot. No load/delete action implemented: loading overwrites current emulator state, and must be separately approved. Unit tests emulate the official console; physical AVD execution remains unverified.
