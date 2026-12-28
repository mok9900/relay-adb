# Requirement 70 traceability — preview candidate
| Requirement | Implemented entry point | Status / remaining limitation |
|---|---|---|
| 70.1–3 | Backup Center, native inventory, SAF, ADB unchanged | Partial; explicit shared-file ADB Sync added; Enterprise/Knox/Shizuku and native host exports not integrated |
| 70.4 | DeviceEnvironmentScanner | Current-user, public API metadata only |
| 70.5 | SAF file picker, explicit allowlist, sizes and content SHA | Selected local or trusted ADB media/documents only; directory recursion, mtimes/OBB/empty directories missing |
| 70.6 | ApplicationBackupEngine / native Android package inventory | Base + readable splits, localized labels, icons, version, public signer; other users and remote ADB unavailable |
| 70.7 | Explicit exclusions, restore guidance | Private app data/credentials excluded; official per-app export not integrated |
| 70.8–9 | DrivePickerConsent, DriveStorageProvider, DriveTransferCenter | Scoped consent + selected folder + upload/download + quota; live OAuth registration/test required. Flat opaque backup artifacts, not complete hierarchy |
| 70.10–12 | PortableBackup, authenticated read-back | AES-GCM bounded frames, PBKDF2, per-entry SHA and v2 bounded conditional compression; direct REST transfer stages encrypted file locally |
| 70.13 | IncrementalIndex | Explicit selected file set incremental archive/chain UI; encrypted deltas, chain verification; APK/settings delta and cross-process resume not integrated |
| 70.14–15 | RestorePlanner; PC companion scanner | API/ABI/signer/splits checks and capacity; no vendor guarantee |
| 70.16 | BackupCenter file restore, BackupPackageInstaller | Explicit user-approved new folder/file hash verification, compatible APK install requests; real install result not yet tested; settings/app data not restored |
| 70.17–18 | companion/relay_env.py | Read-only host scan, no full host restoration or snapshots |
| 70.19 | Verify whole package; file checksums and APK metadata | No app data or whole device replication score; installed app execution unverified |
| 70.20 | Backup Center/Drive panel | Usable preview; no complete product dashboard/history |
| 70.21 | Automatic backup disabled | Schedule/retention/WorkManager not implemented |
| 70.22–23 | BackupJobJournal/BackupFormatCompatibility | Persistent backup state + format gating; cross-process resumable data path not integrated |
| 70.24 | Explicit file, account, directory and install consent | Native private credential store untouched; no live user data in CI |
| 70.25 | JUnit, Python, API30 emulator instrumented fixture | CI evidence attached to PR; real Drive/Samsung/VMOS, large transfer, process recovery and other emulator testing still required |
| 70.26 | source, format docs, test fixture, PR #6 | Release gated by CI and existing certificate; not full completion |

### 0.2.6 candidate additions
SAF directory tree scan, encrypted directory index and new-folder path restoration; explicit scheduled selected-file backups through JobScheduler with Keystore-encrypted configuration; separate Python v1/v2 authentication/extraction and actual Android fixture cross-read step. Device-side scheduler, third-party document providers, real Google consent and private app data import remain independent gates. Empty directory preservation applies to full tree archives, not file-only incremental chain.
