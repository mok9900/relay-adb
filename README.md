# Relay ADB

Android 11 이상 기기용 네이티브 무선 ADB 관리 도구. 현재 버전: **0.2.0 Preview**. 기본 연결은 기기에 할당된 IPv4·IPv6 주소 또는 루프백과 Android가 발급한 6자리 코드를 사용합니다. 다른 기기는 소유자 또는 관리자가 사용을 허용한 기기만 대상입니다. 인터넷에 ADB 포트를 공개하지 마세요.

## 시작하기

1. Android 개발자 옵션 → 무선 디버깅을 켭니다. 같은 기기에서 연결한다면 분할 화면으로 Relay ADB와 설정을 동시에 띄웁니다.
2. ‘페어링 코드로 기기 페어링’의 **페어링 포트와 6자리 코드**로 페어링합니다. 코드는 Relay ADB에만 입력하고 다른 사람에게 공유하지 않습니다.
3. 팝업을 닫고 무선 디버깅 메인 화면에 표시된 **연결 포트**를 입력합니다. 같은 기기에서 127.0.0.1이 안 되면 화면에 나온 기기 IP를 사용합니다. 포트는 바뀔 수 있습니다.
4. 연결 후 표시된 기기와 Android 사용자 번호를 확인합니다. 먼저 패키지 읽기나 Logcat 같은 조회 기능으로 테스트하세요.
5. 완료 후 연결을 해제하고 Android 무선 디버깅을 끕니다. 필요하면 Android 설정에서 이 앱과의 페어링을 삭제합니다.

## Preview scope

| 기능 | 상태 |
|---|---|
| Kotlin / Jetpack Compose / Material 3 | 네이티브 UI. 휴대폰 하단 탐색과 넓은 화면용 레일 |
| Android 정식 무선 인증 | LibADB 엔진을 통한 수동 입력 페어링 및 연결, mDNS 기반 수동 선택. 실제 제조사별 호환성 검증 별도 |
| ADB 키 | 앱별 RSA 정체성, Android Keystore의 AES-GCM 키로 암호화해 저장. 페어링 코드는 저장하지 않음 |
| 세션 | 인증 후 비루트 shell UID와 기기 속성, 현재 사용자 확인. 한 기기씩 연결 |
| 패키지 | 전체/시스템/비활성 목록, 검색, Expert에서 한 항목씩 상태 변경 및 재조회 |
| 대화형 셸 | Expert에서 사용자가 여는 로컬 PTY 텍스트 세션, 줄 입력, Ctrl+C. ANSI/전체화면 TUI, 멀티탭 및 명령 이력 미지원 |
| Logcat | 사용자 요청 시 최근 로그 스냅샷. 앱에서 서버로 전송하거나 장기 보관하지 않음 |
| 권한 | 일반 모드는 조회, Expert는 Android Shell 범위. OS 인증과 시스템 정책을 그대로 적용 |
| 미구현 | 파일 전송/관리, 설치·제거/복구 UI, APK 및 Split 관리, AppOps/UI·설정 도구, 프로세스 모니터, 녹화·미러링, 일괄 작업·예약, 사용자 전환, 다중 기기, IPv6, 기업 MDM/Knox 및 접근성 연동, 영문 전체 현지화 |

IP 제한은 앱이 인터넷의 ADB 서버에 직접 연결하지 않도록 하기 위한 것입니다. 사설 주소라고 해서 안전한 장치임을 보증하지 않습니다. **이번 프리뷰는 같은 기기(루프백) 테스트를 권장합니다.** Lint는 의존 라이브러리의 TLS 피어 인증서 검증이 비어 있음을 경고합니다. 네트워크에서 상대 기기의 신원을 암호학적으로 고정해 검증하지 않으므로 학교·공용 Wi‑Fi에서는 LAN 연결을 쓰지 마세요. 장치 화면에 표시된 IP와 포트를 직접 확인하세요. 의존하는 LibADB는 자체 문서상 외부 보안 감사를 받지 않았습니다. 이 앱은 상용 배포 인증을 받지 않았습니다. 표의 기능 상태는 소스 구현을 나타내며 테스트 증거와 별개입니다.

일반 모드에서는 패키지 상태를 바꾸거나 셸을 열 수 없습니다. 전문가 모드는 Android에서 실행 가능한 작업만 요청할 수 있고, 특정 기기나 프로필 보호를 자동 해제하지 않습니다. 시스템 앱 변경으로 설정 화면이나 입력이 사라질 수 있으며, 복구가 항상 가능한 것은 아닙니다. 신뢰하지 않는 셸 명령을 붙여넣지 마세요.

## Build and verify

- JDK 17 또는 21, Android SDK Platform 35/Build Tools 35.0.0, Gradle Wrapper 8.11.1.
- 저장소 루트에서 `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`.
- CI: main 및 PR에서 테스트·Lint·빌드. `relay-preview-apk` Artifact에는 디버그 서명 APK, SHA-256, 서명 검증 결과가 담깁니다. 실제 생산용 서명 키가 없으므로 이 빌드는 테스트 전용입니다. 매 CI 실행의 디버그 키는 장치에서 기존 APK 업데이트에 재사용되지 않을 수 있습니다.
- GitHub Releases: 정확히 `v0.1.0-preview` 태그가 지정된 경우에만 CI 성공 후 테스트 프리릴리스로 게시합니다. 실제 게시 여부는 Releases에서 확인하세요.
- 실기기 시험 절차는 [TESTING.md](TESTING.md)를 참고하세요. 물리 기기 결과가 없으면 발표 시 ‘미검증’으로 표기합니다.

## License and dependencies

Relay ADB source: Apache License 2.0, see [LICENSE](LICENSE). Third-party projects retain their own licenses: [LibADB Android 3.1.1](https://github.com/MuntashirAkon/libadb-android/tree/3.1.1) (upstream dual-license terms), [SPAKE2 for Android 2.2.1](https://github.com/MuntashirAkon/spake2-java/tree/2.2.1) (see upstream license/source and native component obligations), [Bouncy Castle](https://www.bouncycastle.org/licence.html), [AndroidX](https://github.com/androidx/androidx). License texts and upstream source links are in the APK assets. Production release still requires an independent dependency and distribution review.

## 0.2.0 변경 사항

- [연결 정책과 진단](distribution/CONNECTIVITY.md): 실제 인터페이스 주소, IPv6, 독립 포트 및 페어링 후 같은 기기 mDNS 후보.
- [릴리스 서명과 0.1.0 마이그레이션](distribution/SIGNING.md): 구버전 임시 디버그 서명과 호환되지 않습니다. 0.2.0이 지속 서명 기준입니다.
- Update Center는 서명된 데이터 전용 핫픽스, 이전 설정 복원, APK 검증과 Android 설치 승인을 제공합니다. 기기 권한, 인증, APK 코드 자체는 핫픽스로 바뀌지 않습니다.

## Backup & Migration preview (0.2.5)
- [사용 안내](docs/BACKUP-USER-GUIDE.md)
- [요구사항 70 추적](docs/REQUIREMENT-70-MATRIX.md)
- [암호화 파일 형식](docs/PORTABLE-BACKUP-V1.md) / [증분 아카이브](docs/BACKUP-INCREMENTAL-ARCHIVES.md)
- [Drive 연동](docs/backup/DRIVE.md) / [복원 호환성](docs/RESTORE-COMPATIBILITY.md)
- [검증 범위 및 한계](docs/BACKUP-MIGRATION-STATUS.md)

## 0.2.6 continuation
- [세부 폴더 백업](docs/backup-saf-tree.md)
- [자동 백업](docs/BACKUP-SCHEDULED.md)
- [PC 암호화 패키지 검증](docs/backup/HOST-PACKAGE.md)
