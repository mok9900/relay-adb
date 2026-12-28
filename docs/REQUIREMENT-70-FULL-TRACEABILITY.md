# Relay-ADB requirement #70 — implementation and validation matrix

Status key: **verified** = actual test evidence for named scope only; **partial** = functional implementation but not the entire requirement; **pending** = runtime or external prerequisite; **excluded** = intentionally not backed up due privacy/platform boundary. None of the statuses implies a bitwise device replica.

| ID | Implementation/status | Evidence and open boundary |
|---|---|---|
| 70.1 | Partial: BackupCenter.kt, PortableBackup.kt, DriveTransferCenter.kt, companion | Logical accessible-data transfer; no device identity impersonation or raw phone image. |
| 70.2 | Partial: Quick/Application/Custom/Migration; file-only incremental; selected-file scheduled backup | Explicit approved-scope full mode with current-user eligible APK count and actual tablet selection UI verified in 0.2.10; all-user backup and vendor native instance export not integrated; distinct host AVD snapshot path. |
| 70.3 | Partial: Native PackageManager, SAF, existing approved ADB Sync single public file, PC official ADB file restore | Enterprise/Knox/Shizuku/MediaStore direct collection and vendor backend not wired for generalized backup; app sandbox restrictions respected. |
| 70.4 | Partial: BackupInventory.kt DeviceEnvironmentScanner, companion/relay_env.py | Actual local public properties, RAM/storage/display/locale/timezone, current profile, launcher, limited settings. Full users/roles/OEM details unknown; no sensitive IDs, accounts, or credentials. |
| 70.5 | Partial: explicitly selected files and SAF tree scan, relative path/size/type/SHA and observed mtime, empty directories metadata | Exact new-folder document read-back; unsupported type/protected directories excluded; mtime write-back and OBB not verified. |
| 70.6 | Partial: ApplicationBackupEngine readable complete base/split inventory, package/version/signers/ABI/SDK/permissions, actual selected resource icon PNG verified in Android-produced 0.2.9 and 0.2.10 fixtures | Current visible user only; not all AppOps/users; vendor system APKs excluded from install. Split extraction paths checked; real multi-split app fixture remains required. |
| 70.7 | Partial: explicit private-data exclusion and observed allowBackup/debuggable flags (not a portability guarantee) | App-specific official exports/manual account login, no generalized private data, token, cookie, key, session or biometric collection. |
| 70.8 | Partial: DrivePickerConsent, DriveConsent, DriveStorageProvider, Keystore upload/download vaults | drive.file publisher token and selected folder; REST chunk/resume logic; encrypted upload/download metadata and download-state process restart validated with synthetic Android fixture; real Google console registration/OAuth, Picker and live uploads/downloads blocked/unverified. |
| 70.9 | Partial: selected folder and opaque backup ID object; user-created subfolder | Full automatic device/backup hierarchy not implemented; sensitive manifests encrypted inside archive. |
| 70.10 | Verified scoped: PortableBackup v1/v2, manifest version policy, Python independent reader | Android encrypted fixtures successfully read by independent PC reader; both formats documented. No native emulator snapshot equivalence. |
| 70.11 | Partial: bounded data frames, compression, per-file streaming hash, REST chunks, cancellation and finite storage check | Actual fixture and 128 MiB synthetic test; tens/hundreds GB throughput, battery/thermal awareness, complete byte-resume and minimal local staging not verified. |
| 70.12 | Verified scoped: AES-256-GCM frames, PBKDF2, independent password, authenticated header/trailer, SHA read-back | Wrong password/tampered archive tests; user must safely retain recovery password. No plaintext keys on Drive. |
| 70.13 | Partial: IncrementalArchive/Index chain, full selected logical set and deletions as tombstones, authenticated restore | Selected files only; APK/settings and directory-only incremental not included; dependency chain must be available. |
| 70.14 | Partial: RestorePlanner, relay_env.py, vendor official-route matrix | Actual API30 emulator; no real VMOS/LDPlayer/BlueStacks/MuMu/Samsung validation or assumed translation. |
| 70.15 | Verified scoped: current target SDK/ABI/signer/installed version/splits/capacity plan | JUnit planner tests and isolated APK fixture; unknown metadata kept as review-required; app data not inferred. |
| 70.16 | Partial: authenticated staging and explicit new-directory SAF restore, official installer approval, safe native settings controls, host file transfer | Actual synthetic app installed and launched, actual host ADB file SHA 1/1, system permission + rotation setting write/readback and restore prior value on API30; font scale write unverified; no mass app-data/permission restore, physical-device migration unverified. |
| 70.17 | Partial: Python host scan, v1/v2 verify/extract, explicit serial shared-file restore, local snapshot control | Real ADB file transfer verified on Linux runner; no host APK install, AVD creation, direct Drive download or Windows/macOS real run. |
| 70.18 | Pending: relay_snapshot.py official console read/list/save with strict identity and approval, local-only | AVD snapshot runtime attempts failed; no claim that a snapshot was saved or loaded. Actual emulator returned exact empty listing 'There is no snapshot available.'; parser corrected. 0.2.10 actual named 194 MiB snapshot save and listing verified. Load/readback report pending artifact inspection. |
| 70.19 | Partial: distinct reported file count and SHA, APK signer/version and actual execution fixture, observed settings only | Whole-device/app-data replication percentage not meaningful; verified items/total only. |
| 70.20 | Partial: integrated Compose Backup Center, actual live app labels/icons, explicit transfer and restore UI | Phone/tablet API30 screenshots; no complete dashboard/history or production accessibility/performance test. |
| 70.21 | Partial: ScheduledBackup/JobService, explicit opt-in, persisted SAF grants, Wi-Fi+charging options, encrypted local config | Default off; actual schedule test must pass; retention deletion, scheduled incremental and real cloud provider execution not implemented. |
| 70.22 | Partial: BackupJobJournal and scheduler state, cancellation, vaults | Real disk state and encrypted download checkpoint reloaded in a new Android process after force-stop; full general work queue process restart not implemented. |
| 70.23 | Partial: BackupFormatCompatibility, independent envelope/manifest versions, Python formats, migration gates | v1/v2 reading tested; no unknown schema or remote hotfix permission relaxation; future schema migration beyond implemented versions untested. |
| 70.24 | Verified design and synthetic scope: explicit source/destination/account/file confirmation, no deployment of user credentials or user backups to GitHub | Real owner device untouched; only synthetic fixtures in CI. User must exclude sensitive user-created documents. |
| 70.25 | Partial: JVM, Python, Android fixture and official UI evidence | See test report; separate live OAuth, physical-device, multiple ABI, vendor, long-haul tests remain pending. |
| 70.26 | Partial: existing repository, merged 0.2.5, ongoing PR #10; independent signed preview artifacts | Existing signer missing from repository Secrets; canonical APK update and same-signature device regression blocked. Do not uninstall or substitute keys. |

## Non-negotiable security and release boundaries
The earlier working ADB authentication and transport source were not rewritten. No app private data or user authentication transferred. No source file deletion. New restore paths, explicit per-action approvals, read-back, current target checks, and source exclusions are intentionally conservative. A standard APK is not a device image. Actual app data and account state must be restored by the original app or vendor's official supported workflows. No deployment to the user's own device or VMOS occurred.

## Evidence links
- Main integration [PR 6](https://github.com/mok9900/relay-adb/pull/6), continuing [PR 10](https://github.com/mok9900/relay-adb/pull/10).
- [0.2.5 JVM/lint/build](https://github.com/mok9900/relay-adb/actions/runs/52226844198), [Android real fixture](https://github.com/mok9900/relay-adb/actions/runs/52226844228).
- [0.2.6 111 unit tests / parallel APK](https://github.com/mok9900/relay-adb/actions/runs/52228421989), [UI host cross-read](https://github.com/mok9900/relay-adb/actions/runs/52228421979).
- [0.2.7 120 unit tests](https://github.com/mok9900/relay-adb/actions/runs/52229179420), [host restore / missing test runner](https://github.com/mok9900/relay-adb/actions/runs/52229179384).
- [0.2.8 123 unit tests](https://github.com/mok9900/relay-adb/actions/runs/52229916909), [runtime host restore, Keystore fixture; scheduled/settings UI assertions failed before authorization](https://github.com/mok9900/relay-adb/actions/runs/52229916923).
- [Canonical signing gate failure](https://github.com/mok9900/relay-adb/actions/runs/52227450262), [issue 11](https://github.com/mok9900/relay-adb/issues/11), [OAuth issue 7](https://github.com/mok9900/relay-adb/issues/7), [additional backends issue 8](https://github.com/mok9900/relay-adb/issues/8), [durable automation issue 9](https://github.com/mok9900/relay-adb/issues/9).

- [0.2.9 123 JVM + 22 Python](https://github.com/mok9900/relay-adb/actions/runs/52230958075), [real Android UI/host/rotation/process evidence](https://github.com/mok9900/relay-adb/actions/runs/52230958079): eight instrumented tests, four passed and four intentionally skipped, then explicit rotation permission test 1/1, download persistence across two processes 1/1 each, APK installation/launch 1/1, host file readback 1/1. Archive verified by Python with 6 entries including actual icon. Scheduled test still failed before obtaining file grant because DocumentsUI title and row were not accessibility-clickable; exact visible file was present. Snapshot listing engine responded but parser rejected known empty wording. Both are addressed in next candidate, not marked as passed.

## 70.25 individual test gates
| Test | Status / actual evidence |
|---|---|
| Real Google OAuth / Picker / folder create | BLOCKED: missing OAuth enrollment and live account consent. Scoped mock protocol tests only. |
| User file backup and APK base / metadata | PASS on API30 synthetic source and actual fixture app; source unchanged. |
| Actual split extraction | Implementation checks complete set; real split fixture pending. |
| Source environment settings | Verified Android public metadata capture; native rotation actual apply/read-back/revert; other settings pending/manual. |
| Large files / resumed upload | 128 MiB synthetic streaming and fake Drive chunk interruption/resume; live Drive and multi-GB throughput pending. |
| Encrypted download resume | Native Keystore checkpoint recovered across actual separate app processes; live Drive response path pending. |
| Encryption / wrong password / tamper | JVM and Python tests; independently decrypted actual Android v2 package. |
| Incremental file backup / chain | Synthetic Android file chain and unit verification; APK/settings delta unsupported. |
| Backup format compatibility | v1/v2 reader fixture tests; future-version migration pending. |
| Restore to same Android environment | Actual synthetic file and APK fixture; file SHA and APK signature/version verified, app launched. |
| AVD host transfer | Actual PC→ADB→new Download folder SHA/size 1/1. |
| Samsung physical/device-to-device/VMOS/other guest | Not tested, no authorized disposable target or user-approved test session. |
| ABI/vendor/policy mismatch | Verified planner synthetic tests; actual alternative ABI/vendor install pending. |
| Partial failure/exclusions | Explicit partial/fail-closed rules, directory and hash tests; real multiple-provider restoration pending. |
| Existing ADB engine | Transport/auth unchanged; actual existing S26 pairing/data preservation not retested because same-certificate update is blocked. |
| Scheduled backup | Genuine SAF picker navigation explored; exact test failures recorded. No claim of automatic run until JobService and readback pass. |
| Native snapshots | Official local console actual response verified; snapshot save/load proof pending next runtime. |

- [0.2.10 build and parallel APK](https://github.com/mok9900/relay-adb/actions/runs/52231929133): 123 JVM, 22 Python, lint/build/signature verification. [Actual tablet full-scope app selection, Android fixture, PC extraction, host file copy, rotation settings, download state process restart and installer](https://github.com/mok9900/relay-adb/actions/runs/52231929126) verified. 194 MiB real native snapshot saved and listed by official console. Scheduled system picker exact verified title touch did not return an approved URI; no automatic backup success claimed. Native snapshot load verification output present/absent still to be authenticated independently.
- [0.2.10 parallel APK artifact](https://github.com/mok9900/relay-adb/actions/runs/52231929133/artifacts/18023534046): package kr.dot.relay.parallel, versionCode 12, SHA-256 c7117d715976e8f4cf8c99963cfe885fe11949562cef3a76e47582700c8d7711. Temporary diagnostic signing certificate, not a supported update to any earlier installation or canonical signer. [Synthetic evidence artifact](https://github.com/mok9900/relay-adb/actions/runs/52231929126/artifacts/18024856462). Never delete user's existing app just to install the preview.
