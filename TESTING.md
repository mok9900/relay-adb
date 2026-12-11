# Preview verification checklist

## Automated
- Run all JUnit tests, Android Lint and assembleDebug.
- Run apksigner and record SHA-256 for the exact distributed APK. Check app ID and min SDK with aapt.
- Automated unit tests cover local IPv4 inputs, port bounds, shell-v2 channel routing, framing/EOF, output limits and escaped package operation construction. They do not validate end-to-end pairing.

## Dedicated owned test device
1. Install on Android API 30 or newer. Observe layout in portrait, landscape and split screen. On a large screen check rail navigation and IME interaction.
2. On the same device in split screen, first pair using the code dialog and then connect using the distinct active connection port. Try loopback then the shown local IPv4 if necessary. Check both a successful pairing and safe rejection for an intentionally expired code. Do not brute-force or repeatedly guess.
3. Verify device/user heading, package list and Logcat. Disconnect and reconnect without pairing while still authorized; test port change after deactivating and reactivating wireless debugging.
4. Confirm normal mode cannot open shell or alter a package. In Expert, type only benign `id` and `echo relay-test` on the test device. Use a disposable sample app, not a core or managed app, for disable → refresh → enable → refresh. Do not disable or uninstall system packages just to prove the UI works.
5. Turn off wireless debugging and verify a lost session is surfaced; check that no command is silently retried. Confirm that revoking the Android pairing requires pairing again.
6. Repeat important cases on Samsung One UI and AOSP. Capture Android version and error type, but omit IP, pairing codes, user data, and logs from public issues.

Unverified by APK inspection alone: device permissions, mDNS reachability, authentication on the same phone, manufacturer differences and practical recovery.
