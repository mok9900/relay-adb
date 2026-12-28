# Current-user native backup inventory (#70.4, #70.6)

This module reads public metadata through Android's PackageManager and system services. It
is always scoped to **the local device/profile running Relay-ADB**; it is not a scan of an
arbitrary connected ADB target. Package visibility and profile restrictions apply.
Do not upload inventory, which may reveal sensitive app usage, in plaintext.

* DeviceEnvironmentScanner.scan(context).toJson() reports model, Android/API/build patch,
  supported ABI list, RAM/storage, resource display metrics (not physical display size),
  locale, timezone, managed-profile status, home resolver and selected readable settings.
* ApplicationBackupEngine.scan() reports actual visible records, labels, current signing
  certificate SHA-256 fingerprints, versions, install state, system/updated-system status,
  installer and permissions observations. ApplicationBackupEngine.icon() retrieves an
  Android Drawable only for local visible packages.
* ApplicationBackupEngine.prepare(selected) prepares explicitly selected package sets only.
  It refuses a package if base or any declared split is unreadable, signing metadata is
  unavailable, or the source changed. Archive names are generated, and no native data path
  is serialized. APK native ABI observations are derived from lib/<abi>/*.so entries
  across selected splits; this is not proof of target compatibility. Unknown/excluded items
  are listed. Current signatures are public certificate hashes, not signing keys.
* ApkExportSource provides a sized input stream on demand; callers must hash and encrypt
  the stream, close it, and cancel/clean incomplete backups. ApplicationExport.indexJson()
  ties selected APK paths to metadata. Inventory and index must be inside encrypted package.
* No root, run-as, private app data, ADB identity, tokens, cookies, passwords, hardware
  identifiers, account data or device impersonation are collected. APKs are install files;
  exported app data and account recovery must be separate official flows. System APKs
  must not be automatically installed or applied to incompatible target firmware.

Automatic tests cover archive name/path isolation and public-certificate hashing.
Native PackageManager API behavior, inaccessible split behavior, system APK reads, local
profile visibility and actual restore must be tested on a disposable Android device;
tests do not claim actual installed package export or restoration. No user data is used.

References: https://developer.android.com/reference/android/content/pm/PackageInfo
https://developer.android.com/reference/android/content/pm/ApplicationInfo
https://developer.android.com/training/package-visibility
