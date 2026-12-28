# Relay host package reader (70.17)

Python 3.10+ and [cryptography AESGCM](https://cryptography.io/en/stable/hazmat/primitives/aead/) required. Install dependencies in a virtual environment:

Windows PowerShell:
```powershell
py -m venv .venv
.venv\Scripts\python -m pip install -r companion/requirements.txt
.venv\Scripts\python companion/relay_package.py verify example.relaybackup --max-bytes 1073741824
```

Linux/macOS:
```sh
python3 -m venv .venv
.venv/bin/python -m pip install -r companion/requirements.txt
.venv/bin/python companion/relay_package.py verify example.relaybackup --max-bytes 1073741824
```

To extract, explicitly choose an existing private local staging parent controlled by your account, not a synchronized/shared folder. Linux/macOS new staging directory uses restrictive permissions; Windows must ensure the parent has a private ACL (Python versions before 3.13 do not provide equivalent ACL guarantees for mode 0700). Use an encrypted local volume if residual plaintext is a concern.

```sh
python companion/relay_package.py extract example.relaybackup --max-bytes 1073741824 --staging-parent /your/private/folder --confirm-private-plaintext-staging
```

Recovery password is prompted via getpass, never provided on command line. The tool does not persist the password and does not claim secure memory erasure in Python. It supports RLYBKP v1 and v2, exact Java modified UTF-8, PBKDF2-HMAC-SHA256 600000 rounds, AES-256-GCM with header/sequence/length AAD, authenticated terminator, bounded raw DEFLATE in v2, per-entry SHA-256, explicit size budget and strict path/count limits. V2 compression never expands beyond the declared authenticated frame length. No XML/ZIP/DEX interpretation or execution.

Verification emits only count, size and format version. Extraction creates a unique host-local stage and returns its path only after the entire archive and staged-file readback verify. It refuses traversal/unsafe Windows names, duplicate/case/Unicode-normalization collisions, does not overwrite other files and removes its own incomplete staging directory on error. Process crash or power loss can leave plaintext stage data, so use private encrypted storage and clean abandoned stages manually. This is a package-level tool; it does not apply incremental deltas, install apps, restore device settings, export private data, or upload/download to Drive. The Android full-chain resolver remains separate.

Tests: `python -m unittest discover -s companion -p 'test_*.py'`; independent Java JDK source-file fixture (JDK 17 required when Java is present) plus Python synthetic malformed/tampered packages. JDK fixture checks UTF-8 password encoding and modified UTF path including supplementary characters. Actual Android-produced archive cross-read and platform-specific runtime execution need verification.
