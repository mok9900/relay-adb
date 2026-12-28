# 0.2.5 environment backup preview (versionCode 7)
- Native Backup & Migration Center, stable ADB identity preserved; selected files, user APK set, environment scan, approved shared-file streaming.
- Password-protected streaming package, content hash verification, file restore into a newly created folder, incremental selected-file archive chains.
- Official Google Picker and scoped Drive REST provider with encrypted upload-session state. Google Cloud registration and actual account consent are not yet verified.
- Compatibility plan and explicit Android PackageInstaller sessions for compatible non-system APKs; no private app data extraction.
- See [requirement matrix](docs/REQUIREMENT-70-MATRIX.md), [guide](docs/BACKUP-USER-GUIDE.md), and CI for verified scope. Not a full-device clone; test actual Samsung/VMOS independently.

# 변경 기록

## 0.2.4 (versionCode 6)
- Native local app metadata, scope-safe fallback, app workspace/inspector, adaptive product navigation, theme chooser and original adaptive launcher icon.

## 0.2.3 (versionCode 5)
- 앱 관리에서 Android 사용자별 제거·복원, 데이터 보존 요청, 필터 및 작업 결과 상세 보기를 추가했습니다.
- 확인 후 실제 ADB Shell로 작업하고, 결과와 사용자별 패키지 목록을 재검증합니다.
- 기존 페어링, TLS, ADB 키 저장 방식 및 업데이트 엔진은 변경하지 않았습니다.

## 0.2.2 (versionCode 4)
- AOSP GUID 응답 처리와 페어링/연결 상태 분리. [이전 릴리스](https://github.com/mok9900/relay-adb/releases/tag/v0.2.2).

