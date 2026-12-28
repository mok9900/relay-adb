# Google OAuth enrollment for signed Relay-ADB

The app's direct Drive flow uses official GIS AuthorizationClient and the Android Google Picker. The scope is exactly https://www.googleapis.com/auth/drive.file. No password or refresh token is captured by Relay-ADB; only current access grant stays in memory. The app stores the encrypted upload session URI with a device-local key so a verified package can resume after reauthorization. The Recovery password remains user-held.

Before the direct API feature can work, the developer must enable Google Drive API in an authorized Google Cloud project, configure consent branding/test users, and register an Android OAuth client using application ID kr.dot.relay and the SHA-1 certificate fingerprint from the **signed release** signature report (not a debug build). Google account users must perform their own explicit consent and folder selection. Never embed passwords, OAuth secrets or broad drive scopes. The current cloud console returned HTTP 403; registration and live OAuth roundtrip could not be verified. Android Storage Access Framework remains a separate storage path when the Drive document provider is installed and supports the requested operation.

Official references:
- https://developers.google.com/workspace/drive/picker/guides/desktop-mobile-picker
- https://developers.google.com/workspace/drive/api/guides/api-specific-auth
- https://developers.google.com/workspace/drive/api/guides/manage-uploads
