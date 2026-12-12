# Wireless ADB 0.2.1

Trace: the two UI endpoint fields are independent. A transient pairing request passes its distinct port and six digits to the pairing engine; no OTP is stored. The engine reloads and validates the existing encrypted RSA/leaf certificate, runs TLS and exporter-bound SPAKE2, then publishes the exact paired identity fingerprint to the current session. A later connection loads an independent instance of the same persisted credential; previously paired app data is not rewritten. Per-handshake TLS context binds only that operation's key. After TLS and client-certificate confirmation, only a valid ADB CNXN and a successful read-only shell-v2 response (including id, model and SDK) count as connected.

Confirmed source issues in 0.2.0: global TLS context cached the first key, session close could destroy a key the app retained, pairing depended on reflection into Android's hidden TLS exporter, and connect diagnostics only read an endpoint assigned on successful pairing. Thus a failed or never-attempted pairing could show no pairing port and an imprecise TLS status. The observed certificate alert specifically indicates a TLS certificate-authentication failure consistent with adbd not recognizing the identity. It does not establish which source issue occurred on that specific Samsung device. SSLV3 in the alert name does not imply SSLv3 was negotiated.

APK signing, hotfix signing and ADB identity are separate. The 0.2.0 encrypted ADB identity file and Android Keystore alias are unchanged. Old exact-build hotfixes cannot activate on 0.2.1. The new APK requests ordinary Android user-approved installation. There is no management/permission bypass.

Validation scope: JVM identity, classification and endpoint regressions plus CI builds and published checksum verification. First-device pairing, expired/wrong-code responses, Samsung One UI reconnection, app upgrade with real ADB credentials, physical split screen, and the complete TLS/SPAKE2/shell exchange still need an owned Android test device. No physical connection is claimed. Try the current system pairing popup (the two ports may change); if it fails share only the displayed stage/exception and abbreviated public key fingerprint, never the six digits.

### 0.2.2: pairing can register on Android while the app displays failure

The AOSP server sends an encrypted Device GUID record with wire type 1, and the
client sends a wire type 0 RSA public key. The upstream Java constants were
both 0. Relay 0.2.1's stricter server response check exposed that difference:
the server could consume and register the RSA key while the app independently
rejected the authenticated reply. 0.2.2 checks the correct server type and
keeps pairing and connection attempts separate, including independent errors.
The cause of the subsequent connection failure on actual Samsung hardware is
not established by this fix alone. Use the current connection endpoint with
the installed app's existing identity; Android's read-only Shell response is
required before reporting success.

Android's Settings fingerprint is the uppercase colon-separated digest of the
decoded ADB wire public key (MD5 for display only); TLS and signing must never
use it as a trust primitive. The QR route uses a fresh expiring secret and a
matching same-device pairing service. QR image sharing is explicit; the
destination can retain a copy so only share with a screen you trust. A virtual
camera for the system Settings scanner and optional Shizuku are not implemented.
Live One UI mDNS/QR and connectivity remain device tests.
