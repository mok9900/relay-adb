# LibADB Android 3.1.1, Relay wireless-only adaptation

Upstream: https://github.com/MuntashirAkon/libadb-android/tree/3.1.1
Upstream license files are kept. Changes: initialize a fresh TLS context and key manager for each pairing or connection; use the public Conscrypt API for TLS 1.3/exporter-bound SPAKE2; close partially initialized pairing sockets without masking primary errors; require TLS before accepting a wireless ADB connection, then match the session-reported local RSA certificate to the operation key. Preserve original exceptions; classify explicit certificate rejection separately. No Android pairing code, peer authorizations, or cryptographic verification are bypassed. Initial pairing continues to authenticate the peer using exporter-bound SPAKE2, not Web PKI; this does not add a separately pinned server certificate to reconnect.

Relay revision 3 handles early OKAY and CLSE events using a shared monitor for each stream. Received payloads are drained before EOF. Sync users can opt into an idle timeout. Unused streams are removed when locally closed, and fragmented writes wait for each acknowledgement. Pairing, trust, certificates and TLS are unchanged.
