# Release and hotfix key custody

Starting at **0.2.0**, the release APK is non-debuggable and signed with the certificate pinned in `apk-signer-sha256.txt`. Version 0.1.0 was distributed with an ephemeral CI debug certificate; the corresponding key was not retained as a release key. Android will not upgrade that copy in place to 0.2.0. Do not promise preservation of 0.1.0 app data or ADB pairing credentials. This project does not attempt to bypass Android’s install checks. Avoid uninstalling the old copy until you have decided whether its data can be lost.

Future 0.2.x release builds must use the same APK signer and a strictly higher versionCode. The in-app installer checks both the installed signing certificate and the certified manifest, rechecks the file on staging, and requests Android's official approval UI.

- **APK production:** alias `relay`, PKCS#12, independent strong password. GitHub Actions expects `RELAY_APK_KEYSTORE_B64` and `RELAY_APK_KEYSTORE_PASSWORD` in repository Secrets. Publication refuses missing secrets or a mismatched public certificate. An unsigned CI artifact is explicitly not an installable distribution.
- **Update feed:** independent EC P-256 key. App pin: `app/src/main/assets/updates/public-key.der`. Proposed CI Secret: `RELAY_HOTFIX_KEY_B64`. Signing a feed and signing an APK are different privileges; do not reuse a key. Treat release key recovery/rotation as a controlled procedure. Do not put private keys or passwords in Git, public artifacts, chat, test fixtures, release notes, or command output.
- Store encrypted backups independently before treating this project as production. Configure deployment environment approval in GitHub repository settings if required. Current draft infrastructure does not imply secrets have already been provisioned.

If an old installation must be preserved, a local installable diagnostic build can be created with Gradle property `-PrelayParallel=true`; this uses the independent package `kr.dot.relay.parallel`. It can coexist with `kr.dot.relay` without modifying its data. The diagnostic build has separate settings and ADB keys and is not eligible for canonical app APK updates.
