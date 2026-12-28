# Requirement 70 integration status — development preview

Scope: current host Android user, explicit SAF file selections, selected readable non-system APK sets. No ADB key, passwords, cookies, tokens, private app data, other users, accounts, hardware IDs, or privileged directory scrape. No new permissions are granted. An arbitrary selected document may itself contain secrets; the owner must exclude it. Existing Wireless ADB, signing and update code remain unchanged.

- Backup Center: pick files and user apps, password-protected portable package, encrypted environment/index, SAF destination (Drive provider if present), read-back whole-package validation.
- Restore: private staging with size bound, manifest version check, source APK base metadata and signer inspection, target SDK/ABI/signer compatibility plan; explicit new folder copy and SHA-256 read-back for selected user files; individual compatible user APK install sessions require Android user approval, verify package/version/signers after success.
- Core modules and tests: portable backup, Drive REST transport, incremental index/atomic journal, native inventory, compatibility planner, read-only host companion.
- Direct OAuth/Picker and account registration, direct Drive UI/resumption and quota, integrated incremental jobs and process restart, compression, actual APK install testing, native snapshots, physical/emulator target restore, scheduled backup, full ADB/enterprise backends, system setting application and any app-data import are not complete. Do not interpret the core APIs as integrated functionality. SAF providers may not support writing/read-back and cloud availability varies.
- System APK and private app data remain excluded from this preview. No automatic writes to source device. Local restore requires staging space. Signed distribution and real-world validation are independent gates.
- Use a disposable test Android device and synthetic data. Never publish user backups or OAuth tokens in CI. 
