# Scheduled backup real Android test (QA fixtures only)

The actual instrumentation test uses Android's built-in ExternalStorageProvider (`com.android.externalstorage.documents`), not the custom QA provider. On a disposable QEMU emulator only, it creates a new random `/sdcard/Download/RelayScheduleFixture-<uuid>/QA Source/relay-fixture.txt` with fixed synthetic text and a separate empty `QA Destination` subfolder. Existing paths are never reused. Shell is used only to create new synthetic bytes, ordinary UI input and force the scheduled job's due-time. No shell grant, app-op or storage permission bypass is used.

The test launches genuine `ACTION_OPEN_DOCUMENT` and `ACTION_OPEN_DOCUMENT_TREE` with the exact initial folder URI. It selects only the known fixture and destination through DocumentsUI, validates exact external-storage document/tree IDs and persists the real returned grants while the receiving Activity is alive. List-view taps are label-bound; keyboard fallback activates only a verified focused fixture row. The Download root itself is never selected as a writable tree. If Android/provider refuses the actual selection, the test fails with screen evidence.

Run only on disposable English-language Android emulator with fresh app data and QA build:

```sh
adb -s emulator-5562 shell am instrument -w \
  -e class kr.dot.relay.backup.ScheduledBackupAndroidTest \
  -e relayScheduleFixture 1 kr.dot.relay.test/androidx.test.runner.AndroidJUnitRunner
```

Without explicit flag and QEMU marker the test is skipped. It enables daily backup with charging and Wi-Fi policies disabled, forces only the due-time of that job using Android JobScheduler, waits VERIFIED, validates the exact output folder and decrypts the actual selected file, checks original bytes unchanged, disables schedule and verifies output retained. Only temporary private restore data and actual test-created URI grants are cleaned up; the synthetic fixture stays until disposable emulator teardown. No production manifest or release behavior changes.

Prior runs verified actual visibility of the custom synthetic provider file but did not obtain a picker result in grid or list modes. This alternate real storage provider attempts to remove that fixture-specific blocker. Success is not established until actual instrumentation passes. Real Google Drive provider, natural periodic timing, network/charging conditions, reboot and process-death behavior remain independent tests.

Final actual Android test success was run 52234986013. The runner provisions a fresh synthetic Download fixture through official adb before the instrumented DocumentsUI sequence; the explicit `relayScheduleFixtureName` is passed to the test. The real system picker grants both file read and destination tree access; JobScheduler executes the actual job, verifies encrypted data, preserves the synthetic source and retains the completed output after disabling the schedule. No production device or live cloud account was used.
