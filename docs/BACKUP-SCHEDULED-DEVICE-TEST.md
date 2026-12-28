# Scheduled backup real Android test (debug builds only)

A debug-only DocumentsProvider exposes exactly one synthetic text file and an isolated output directory. It is registered under the application ID's qa.documents authority and protected by the system MANAGE_DOCUMENTS permission; release builds do not include it. The test starts the actual system SAF picker and selects only named fixture entries from the DocumentsUI package. It checks returned source and tree IDs and actually persists the granted permissions. No test manually grants storage access, reads user files, or bypasses SAF.

Run only on disposable English-language Android emulator with fresh app data:

```sh
adb -s emulator-5562 shell am instrument -w \
  -e class kr.dot.relay.backup.ScheduledBackupAndroidTest \
  -e relayScheduleFixture 1 kr.dot.relay.test/androidx.test.runner.AndroidJUnitRunner
```

Without the explicit fixture argument and QEMU emulator marker it is skipped. The test calls ScheduledBackup.enable for the fixture with daily cadence and charging/Wi-Fi restrictions disabled. For deterministic runtime only, the official shell jobscheduler run -f command forces the due-time of that single job on the disposable emulator. It does not acquire storage privileges or verify the timing/constraints of a naturally due job. The test waits for the real JobService to write, reopen, authenticate, rename and verify the final encrypted document, restores it through the granted tree, asserts the actual selected bytes and unchanged original, then disables the job and checks that the published file remains. It releases only the test-created URI grants.

The fixture provider's source is synthetic, locally generated, and read-only. No production manifests, CI workflows, user accounts, Drive or installed app data are changed. Actual scheduled execution requires running the instrumentation test; if system picker UI changes or cannot grant the exact source and destination, the test fails rather than faking success. Real Google Drive provider, boot persistence, natural periodic timing, battery/network constraint enforcement and process death behavior remain independent checks.

Build the fixture variant only with `-PrelayQaFixtures=true`; the preview and release APK exclude the fixture provider and picker. The Android test selects the real `files/` archive prefix.
