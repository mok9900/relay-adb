# Requirement 70 — Drive storage provider

Implemented REST transport with `drive.file` scope contract, explicitly authorized folder ID, folder creation, paginated backup listing, quota, resumable uploads, 1 MiB chunks, upload session status recovery, download Range resumption, strict byte-range validation, and file SHA-256. No third-party servers or user data used. Only locally authenticated encrypted packages may enter beginUpload; caller must supply the actual cryptographic verifier, not an extension-only check. Verify returned size and SHA-256 with verifyUpload before recording completion. Downloads are private stages; caller must authenticate/decrypt before restore.

## Authentication registration still needed

1. In an authorized Google Cloud project enable Drive API and configure OAuth consent/Android OAuth client for `kr.dot.relay` and the published signing certificate. For Android use Google's official AuthorizationClient with scope `https://www.googleapis.com/auth/drive.file`. Use Picker's AuthorizationRequest resource parameter when supported; select folders or use app-created folders, and verify their metadata and writable capability. Do not enter Google passwords in Relay.
2. Inject fresh access token and account subject binding through provider constructor. Store any resumable session URL in encrypted app-private state bound to the selected account and folder, never logs. Reauthorize officially when token expires. On account switch invalidate prior sessions. No OAuth secret belongs in source.
3. OAuth client configuration, job journal, Wi-Fi constraints and automatic scheduling remain external or unimplemented. The DrivePickerConsent composable now implements the official consent and folder selection flow, accepts exactly drive.file, verifies account and writable folder via Drive API after selection, then asks for separate destination approval. It returns an in-memory DriveDestination to the caller; it never uploads automatically. No genuine Drive account testing was performed. Requires com.google.android.gms:play-services-auth:22.0.0 in the integrated app. Revoke client consent via official Google account controls. Use retry/re-query after recoverable networking errors; expired upload session must be reconciled to avoid duplicate uploads, not blindly recreated. For very large jobs use bounded package parts; current provider needs a seekable authenticated encrypted part on disk, not full backup simultaneously.

Official references:
- https://developers.google.com/workspace/drive/api/guides/manage-uploads
- https://developers.google.com/workspace/drive/api/guides/manage-downloads
- https://developers.google.com/workspace/drive/api/guides/api-specific-auth
- https://developers.google.com/workspace/drive/picker/guides/desktop-mobile-picker

Tests use synthetic byte fixtures and fake HTTP, not real OAuth, quota or Drive uploads. The provider is not a finished UI or background job engine.

## Cross-process download recovery

A private Android Keystore AES-GCM AtomicFile stores only authenticated account binding, explicitly selected folder ID, selected file ID, expected size and Drive SHA-256, and an opaque private stage basename. Neither password, OAuth token, display name, nor source path is serialized. The encrypted stage is retained in app cache across process stops and disconnect. On restart it is never automatically transferred: reselect the same account, folder and listed file and enter the recovery password. Every attempt validates fresh Drive metadata (account, exact parent, app marker, size and checksum), resumes at the staged byte count, checks full hash, and authenticates the package with recovery password before exposing export. A hash mismatch deletes only the invalid local download; inability to authenticate the saved state requires explicit discard. New/different selections cannot overwrite the saved partial; choose the download-only discard button first. Cache eviction can prevent resume; no cloud files are deleted. No live account was used for tests.
