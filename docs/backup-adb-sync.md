# Selected shared file read-only ADB Sync transport

AdbSharedFileSync.openReceive(input, commands, canonicalPath, userId, declaredBytes, onClose)
implements only the legacy AOSP sync RECV request for one user-selected regular file.
It returns an InputStream appropriate for PortableBackup.Source; the package writer must read
through EOF (which requires correct byte count and DONE) before marking the entry valid.
No SEND, LIST, deletion, recursive scans, permissions changes or app/private-data requests.
A strict 64 KiB data packet bound and 1024-byte path bound match AOSP's protocol. Each stream
must be closed on cancellation/error and incomplete output discarded. Never log payloads
or remote error text.

Caller requirements:
- Verify the target device, Android user, active authorized transport, user's selection
  and file scope before opening any stream.
- Use a trusted read-only target canonicalization/stat operation immediately before
  RECV; require a regular file and exact canonical /storage/emulated/<user>/ folder
  and actual length. Do not accept aliases, other profiles or programmatically inferred files.
- Lexical path checking alone cannot secure a changing remote filesystem or guarantee
  harmless file contents. Recheck source before/after, treat changes as failure, do not
  promise protection against every race. Use Android SAF for local/user-picked files
  when suitable. No unrestricted exploration or credential data.
- User must explicitly choose and review documents/data because extensions and filename
  denylist cannot determine whether a particular file contains secret material.
- onClose must close the specific ADB stream, not the underlying authenticated connection.
  Caller must provide cancellation and safe operation timeout policies.

Synthetic protocol fixtures only; actual same-session Android RECV remains unverified until
tested using a disposable Android device. Source: https://android.googlesource.com/platform/system/adb/+/master/SYNC.TXT
