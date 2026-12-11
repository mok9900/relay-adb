# Preview acceptance matrix

“JVM” refers to the host-side unit tests, not Samsung or installation certification. The full CI run and release APK hash are linked in GitHub Releases. Cases that need a supported Android test device are not counted as passed.

| Area / scenario | Expected | Evidence / status |
|---|---|---|
| Same-device non-RFC 1918 IPv4, stale assignment, neighboring arbitrary IP | Accept exact live assignment only; stale and arbitrary inputs reject | JVM synthetic interface fixture; Android enumeration is device-dependent |
| IPv4 and IPv6 localhost | Both parse; TCP requires listener bound to the relevant address | JVM literal tests and real loopback test; IPv6 can skip if unsupported by runner |
| IPv6 spelling/scope, invalid text, public remote, multicast and DNS | Binary equality; link-local requires unique/matching scope; unsafe targets reject | JVM endpoint tests |
| Separate pairing/connection ports | Never use pairing port for connect; manual fallback if no unique candidate | JVM port policy, Android mDNS runtime pending |
| TCP/TLS/SPAKE2/key/ADB initialization, expired code, timeout | Report observed stages, do not claim upstream-hidden TLS phases, never retry OTP | JVM shell-v2 tests and source review; real-device handshake and Samsung Android 12 pending |
| Split screen | Must preserve the OS pairing screen while code entered | Device test pending |
| Startup without hotfix / offline | APK defaults; no network prerequisite for ADB | Defaults path and code review; Android startup pending |
| Signed initial hotfix; changed bytes; wrong key; outdated/unsupported schema; unsupported target | Accept valid full snapshot only | Signed-manifest JVM tests; live Android apply pending |
| Duplicate hotfix, older sequence, skipped intermediate snapshot | Reject replay/older; new full snapshot does not require intermediates | JVM sequence, compatibility and parser tests |
| Different build with same Version Name | Reject if exact build ID, source SHA or APK SHA differs | Signed-manifest binding regressions |
| Upgrade after hotfix / compatible signed jump / integrated fixes | Only current compatible build loads it. Stale hotfix stays inactive; track included fix IDs | Binding unit tests; physical install and migration pending |
| Force close/reboot during apply | Atomically select complete old or new state, not partial settings | AtomicFile implementation; forced termination/reboot test pending |
| Download interrupted and GitHub errors | No installation of partial or unsigned data; explicit error | Stream validation/cancellation implementation; Android network-fault tests pending |
| APK signing mismatch, install decline or failure | Do not change existing app or apply stale configuration | Android signer/session checks; on-device cancel/failure pending |
| Cached settings recovery, last known good, damaged storage | Never apply unverified old bytes; preserve ADB credentials | Signed settings and replay floor separate from Keystore; Android storage recovery tests pending |
| Crash loop / migration error | Quarantine pending misbehaving state; do not wipe user data | Test requirement; see implementation notes and limitations in release |
| Channel change and simultaneous APK plus hotfix | One operation at a time; no unauthorized channel or stale build | Manifest channel guard and coordinator review; Android race tests pending |
| Stale commit, lower code, duplicate release | CI refuses publication without exact current commit and a higher Version Code | Workflow gates; actual race injection not run |
| Same-key update data/ADB credentials retention | Android package and compatible signer unchanged; user state not overwritten by hotfix | Future same-key install needs device test. 0.1.0 debug signer migration is explicitly unsupported |
| Knox / Device Admin / other management privileges | Do not grant or change privileges through hotfix | Such integrations are not implemented and do not have retention tests |
