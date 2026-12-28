# Historical development notes — #70

For the current complete section-by-section status and actual validation, see [REQUIREMENT-70-FULL-TRACEABILITY.md](REQUIREMENT-70-FULL-TRACEABILITY.md) and [BACKUP-MIGRATION-STATUS.md](BACKUP-MIGRATION-STATUS.md). The historical entries below describe earlier candidates, not the final test result.

# Requirement 70 traceability — preview candidate
| Requirement | Implemented entry point | Status / remaining limitation |
|---|---|---|
| 70.1–3 | Backup Center, native inventory, SAF, ADB unchanged | Partial; explicit shared-file ADB Sync added; Enterprise/Knox/Shizuku and native host exports not integrated |
| 70.4 | DeviceEnvironmentScanner | Current-user, public API metadata only |
| 70.5 | SAF file picker, explicit allowlist, sizes and content SHA | Selected local or trusted ADB media/documents only; SAF scoped tree recursion and empty directories added; OBB and mtime application unavailable |
| 70.6 | ApplicationBackupEngine / native Android package inventory | Base + readable splits, localized labels, icons, version, public signer; other users and remote ADB unavailable |
| 70.7 | Explicit exclusions, restore guidance | Private app data/credentials excluded; official per-app export not integrated |
| 70.8–9 | DrivePickerConsent, DriveStorageProvider, DriveTransferCenter | Scoped consent + selected folder + upload/download + quota; live OAuth registration/test required. Flat opaque backup artifacts, not complete hierarchy |
| 70.10–12 | PortableBackup, authenticated read-back | AES-GCM bounded frames, PBKDF2, per-entry SHA and v2 bounded conditional compression; direct REST transfer stages encrypted file locally |
| 70.13 | IncrementalIndex | Explicit selected file set incremental archive/chain UI; encrypted deltas, chain verification; APK/settings delta and cross-process resume not integrated |
| 70.14–15 | RestorePlanner; PC companion scanner | API/ABI/signer/splits checks and capacity; no vendor guarantee |
| 70.16 | BackupCenter file restore, BackupPackageInstaller | Explicit user-approved new folder/file hash verification, compatible APK install requests; API30 synthetic APK real install/launch verified in 0.2.5; 0.2.7 adds two allowlisted current-user settings, pending runtime verification; app data not restored |
| 70.17–18 | companion/relay_env.py | Host package verify and scoped new-folder ADB file restore (runtime test pending); snapshot API investigated, runtime unverified |
| 70.19 | Verify whole package; file checksums and APK metadata | No app data or whole device replication score; Android synthetic APK installation/actual launch verified earlier |
| 70.20 | Backup Center/Drive panel | Usable preview; no complete product dashboard/history |
| 70.21 | Automatic backup disabled | Opt-in selected-file daily/weekly JobScheduler implemented; real provider test pending; retention deletion and scheduled incremental not implemented |
| 70.22–23 | BackupJobJournal/BackupFormatCompatibility | Persistent backup state + format gating; cross-process resumable data path not integrated |
| 70.24 | Explicit file, account, directory and install consent | Native private credential store untouched; no live user data in CI |
| 70.25 | JUnit, Python, API30 emulator instrumented fixture | CI evidence attached to PR; real Drive/Samsung/VMOS, large transfer, process recovery and other emulator testing still required |
| 70.26 | source, format docs, test fixture, PR #6 | Release gated by CI and existing certificate; not full completion |

### 0.2.6 candidate additions
SAF directory tree scan, encrypted directory index and new-folder path restoration; explicit scheduled selected-file backups through JobScheduler with Keystore-encrypted configuration; separate Python v1/v2 authentication/extraction and actual Android fixture cross-read step. Device-side scheduler, third-party document providers, real Google consent and private app data import remain independent gates. Empty directory preservation applies to full tree archives, not file-only incremental chain.

### 0.2.7 candidate (not yet verified)
Stricter authenticated SAF tree path/index validation, stale selection and cancellation fixes; exact provider creation/readback; host ADB scoped file restore, and per-setting user-approved native fontScale/rotation restoration. Actual disposable emulator SAF picker, JobScheduler, host ADB transfer and system settings permission/readback tests are separate gates. No private app data, credentials, hardware identifiers or production-device changes. Canonical signed release failed because the pinned signing secret is absent (run 52227450262); same-signed upgrade remains blocked. The independently signed 0.2.6 parallel preview is not an upgrade and has separate app data and identity.

### 0.2.7 verified / 0.2.8 candidate
Build 52229179420: 120 JUnit passed, Android lint/build and separately signed parallel APK verified. UI 52229179384: actual API30 encrypted fixture PC extraction and real ADB shared-file restore (1/1 SHA+size readback), Android installer approval+launch verified. Explicit scheduled and settings tests were NOT executed: Gradle uninstalled the instrumentation APK, so both failed with INSTRUMENTATION_FAILED (missing runner). 0.2.8 re-installs runner, checks instrumentation registration, and reruns; adds Keystore-encrypted account/folder/file-bound download continuation and live disposable-device vault test. Native snapshot test still unverified: retry with official cold boot options and Vulkan disabled, record raw console on synthetic instance. No direct Google OAuth or physical device verified. Canonical release still blocked by existing signer custody (#11).

### 0.2.8 verified / 0.2.9 candidate
Run 52229916909 passed 123 JVM tests, lint/build, parallel signature. Run 52229916923 verified 4 instrumented tests (3 opt-in tests skipped), actual PC v2 authentication and real host ADB file restoration, APK approval/install/launch. Scheduled fixture system picker actually started but failed `Synthetic source folder missing` before schedule, settings fixture failed `Android special permission switch not found` before permission. Corrected verified UI navigation, initial document path, explicit official Settings screen launch and on-failure evidence. Added representative actual icon resource PNG to selected APK package, observed allowBackup/debuggable flags (not a guarantee of data portability), truthful partial counts and canonical Relay install exclusion. Explicit local authenticated emulator console fallback, no auth disabling or arbitrary console command; read-only list first, one save only when verified. Added actual two-process download-vault test. Live OAuth/same-signer and physical devices remain blocked.
