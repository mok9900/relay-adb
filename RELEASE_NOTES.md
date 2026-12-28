# 0.2.5 environment backup preview (versionCode 7)
- Native Backup & Migration Center, stable ADB identity preserved; selected files, user APK set, environment scan, approved shared-file streaming.
- Password-protected streaming package, content hash verification, file restore into a newly created folder, incremental selected-file archive chains.
- Official Google Picker and scoped Drive REST provider with encrypted upload-session state. Google Cloud registration and actual account consent are not yet verified.
- Compatibility plan and explicit Android PackageInstaller sessions for compatible non-system APKs; no private app data extraction.
- See [requirement matrix](docs/REQUIREMENT-70-MATRIX.md), [guide](docs/BACKUP-USER-GUIDE.md), and CI for verified scope. Not a full-device clone; test actual Samsung/VMOS independently.

# Relay-ADB 0.2.3 preview

앱 관리자 → 목록 갱신 → 대상 Android 사용자 선택 → (전문가 모드) 패키지 아래 **제거**. 복원은 **사용자에서 제거됨** 필터에서 진행합니다. 명령과 실제 재조회 상태는 작업 결과에 표시됩니다.

버전 코드 5. 동일 정식 Application ID와 핀 고정 APK 인증서. 정식 패키지에 호환 서명으로 설치하는 경우 삭제 후 재설치를 요구하지 않습니다. 실제 S26 인플레이스 시험은 대기 중입니다. 패키지 복원은 사용자 데이터 백업과 다릅니다. [전체 범위](IMPLEMENTATION_MATRIX.md) · [테스트](TEST_REPORT.md).

