# 구현 매트릭스 (장 단위)

기준: v0.2.2 연결 엔진 및 v0.2.3의 사용자별 패키지 변경. 아래 ‘부분’은 전체 장 완료가 아님을 뜻합니다. S26에서 v0.2.2 Wireless ADB 연결 성공은 사용자 보고이며 신규 빌드 검증이 아닙니다.

| ID | 기존 요구 기능 | 상태 | 코드·UI·근거 |
|---|---|---|---|
| R01 | 프로젝트 최종 목표 | 부분 | 전체 제품군 |
| R02 | 절대적인 개발 원칙 | 부분 | 자동화 검증·실기기 범위 |
| R03 | 일반 모드 및 전문가 모드 | 부분 | MainActivity, RelayModel |
| R04 | 기술 스택 및 개발 환경 | 구현·자동화 대상 | app/build.gradle.kts |
| R05 | ADB 프로토콜 및 핵심 연결 엔진 | 사용자 실기기 연결 보고 | Transport, vendor/libadb-android |
| R06 | 무선 ADB 페어링 | 부분 | RelayModel, AdbQrSession, PairingRecords |
| R07 | 동일 기기 ADB 연결 및 자동 탐색 | 부분 | LocalNetworks, Endpoints, RelayModel |
| R08 | 연결 상태 및 세션 관리자 | 부분 | RelayModel · 한 연결 |
| R09 | 메인 대시보드 | 부분 | MainActivity · 상태 요약 |
| R10 | 전문 애플리케이션 관리자 | 부분 | PackagesScreen, PackageLifecycle |
| R11 | 전문가용 ADB 터미널 | 부분 | TerminalScreen, Transport.openPty |
| R12 | 고급 ADB 명령어 라이브러리 | 미구현 | 전용 UI/백엔드 확인되지 않음 |
| R13 | 고급 파일 관리자 | 미구현 | 전용 UI/백엔드 확인되지 않음 |
| R14 | 실시간 시스템 모니터링 | 미구현 | 실시간 수집기/그래프 없음 |
| R15 | 프로세스 및 시스템 서비스 관리자 | 미구현 | 전용 UI/백엔드 확인되지 않음 |
| R16 | 전문 Logcat 분석기 | 부분 | RelayModel.logs · 스냅샷만 |
| R17 | 권한 및 AppOps 관리자 | 미구현 | 전용 UI/백엔드 확인되지 않음 |
| R18 | Android 사용자 및 프로필 관리자 | 부분 | PackageLifecycle.users · 목록/앱 대상 선택만 |
| R19 | 시스템 설정 편집기 | 미구현 | 전용 UI/백엔드 확인되지 않음 |
| R20 | 디스플레이 및 UI 관리 도구 | 미구현 | 전용 UI/백엔드 확인되지 않음 |
| R21 | 화면 캡처, 녹화 및 미러링 | 미구현 | 전용 UI/백엔드 확인되지 않음 |
| R22 | 네트워크 및 연결 진단 | 부분 | ConnectionDiagnosis, LocalNetworks |
| R23 | APK 및 설치 패키지 관리자 | 미구현 | 전용 UI/백엔드 확인되지 않음 |
| R24 | 작업 자동화 및 스크립트 실행기 | 미구현 | 전용 UI/백엔드 확인되지 않음 |
| R25 | 작업 기록 및 복구 센터 | 부분 | 패키지 작업 결과와 기존 시스템 패키지 복원만 |
| R26 | UI/UX 및 상업용 디자인 요구사항 | 부분 | MainActivity · Compose/화면 폭별 탐색 · 영문·테마 미완 |
| R27 | 보안 및 개인정보 보호 | 부분 | Transport.Credentials, UpdateManifest · TLS 피어 검토 미완 |
| R28 | 성능 최적화 | 부분 | ShellV2 출력 제한, LazyColumn · 성능 실측 없음 |
| R29 | 오류 처리 및 진단 센터 | 부분 | ConnectionDiagnosis, UpdateCenter, PackagesScreen |
| R30 | Android 버전 및 제조사 호환성 | 부분 | minSdk 30; S26 연결 사용자 보고; One UI 전체 미검증 |
| R31 | 프로젝트 아키텍처 | 부분 | app 모듈 내부 분리; 명세 모듈 전체 없음 |
| R32 | 테스트 및 독립적인 품질 검증 | 부분 | app/src/test · 물리기기 미검증 |
| R33 | GitHub Actions 및 자동 빌드 | 부분 | .github/workflows · CI, 서명 비밀 의존 |
| R34 | 개발 진행 단계 | 부분 | ROADMAP.md |
| R35 | 실제 개발 수행 방식 | 부분 | 실제 소스 및 빌드/검증 자료 |
| R36 | 최종 산출물 | 부분 | GitHub Releases/CI 자료 · 범위 미완 |
| R37 | 최종 품질 평가 | 미검증 | 95점 판정 미실시 |
| R38 | 최우선 확장 지침 — 다중 권한 통합 관리 아키텍처 | 부분 | ADB 및 Android 설치 승인 외 통합 미구현 |
| R39 | 통합 권한 관리 센터 | 미구현 | 통합 권한 UI 없음 |
| R40 | Android Device Administrator 구현 | 미구현 | 전용 UI/백엔드 확인되지 않음 |
| R41 | Android Enterprise 고급 관리 엔진 | 미구현·별도 승인 필요 | 정식 Device/Profile Owner 프로비저닝 필요 |
| R42 | Samsung Knox 통합 엔진 | 미구현·라이선스 필요 | Knox SDK·권한·라이선스 미연동 |
| R43 | Android 접근성 서비스 통합 | 미구현 | 전용 UI/백엔드 확인되지 않음 |
| R44 | Android 기본 앱 역할 통합 | 미구현 | 전용 UI/백엔드 확인되지 않음 |
| R45 | 일반 권한 및 특수 앱 접근 권한 관리자 | 미구현 | 전용 UI/백엔드 확인되지 않음 |
| R46 | Shizuku 선택적 연동 | 미구현 | 전용 UI/백엔드 확인되지 않음 |
| R47 | 통합 권한 실행 엔진 | 부분 | Transport · ADB만 연결 |
| R48 | 권한별 기능 매트릭스 | 부분 | COMPATIBILITY.md |
| R49 | 전문가 모드 정책에 대한 최우선 수정 | 부분 | 전문가 모드의 패키지 작업에 앱 자체 차단 목록 없음 |
| R50 | 권한 확장에 따른 제한 원인 분석 | 부분 | COMPATIBILITY.md |
| R51 | 권한 상태 실시간 감시 | 미구현 | 전용 UI/백엔드 확인되지 않음 |
| R52 | 관리 권한 해제 및 정리 센터 | 미구현 | 전용 UI/백엔드 확인되지 않음 |
| R53 | 제조사별 확장 모듈 | 미구현 | 전용 UI/백엔드 확인되지 않음 |
| R54 | 확장된 프로젝트 아키텍처 | 부분 | app 단일 모듈/업데이트 코드 분리 |
| R55 | 추가 권한 시스템 독립 검증 | 미검증 | 추가 백엔드 테스트 없음 |
| R56 | 배포 유형 및 제품 구성 | 부분 | canonical/parallel 빌드 옵션 |
| R57 | 최종 품질 평가 기준 개정 | 미검증 | 종합 점수 없음 |
| R58 | 추가 최종 산출물 | 부분 | 추적·검증 문서 및 릴리스 자료 |
| R59 | 전체 지침의 충돌 해결 및 우선순위 | 부분 | 상위 정책·핫픽스 경계 적용, 전체 명세 미해소 |
| R60 | 최종 개발 수행 명령 | 부분 | 연결 및 일부 기능만 |
| R61 | 장기 개발 프로젝트 수행 및 독립 검증 지침 | 부분 | ROADMAP.md/TESTING.md, 지속 요구 미완 |
| R62 | GitHub 저장소 자율 생성 및 개발 인프라 구축 | 부분 | 기존 저장소·CI·APK 배포, 전체 요구 미완 |
| R63 | 긴급 버그 수정 — Wireless ADB IP 주소 검증 및 동일 기기 연결 엔진 개선 | 부분 | Endpoints, LocalNetworks, PairingRecords 및 회귀 테스트 |
| R64 | 실시간 핫픽스 및 통합 자동 업데이트 시스템 구축 | 부분 | UpdateCenter, UpdateAutomation, HotfixStore, RelayUpdateInstaller |
| R65 | APK 및 Hotfix 통합 버전 관리, 충돌 방지, 무결성 보장 시스템 | 부분 | UpdateManifest, UpdateCoordinator, .github/workflows · 엔드투엔드 복구 및 모든 채널 미입증 |
| R66 | 최우선 긴급 수정 — Wireless ADB 페어링 및 TLS 인증 엔진 전면 검수 | 사용자 실기기 연결 보고 / 일부 검증 대기 | Transport, AdbIdentityProof, AdbRecovery |
| R67 | 최우선 긴급 수정 — 페어링 등록 이후 연결 실패 해결 및 다중 연결 경로 구축 | 부분 | AOSP GUID/QR·별도 페어링 상태 구현; 가상 카메라·Shizuku 없음 |
| R68 | 전체 요구사항 구현 감사 및 미구현·부분 구현 기능 전면 완성 지침 | 부분 | PackageLifecycle, PackagesScreen, 이 문서 |

### R10/R68 세부 검증

| ID | 요구 | UI | 백엔드/권한 | 검증 및 남은 작업 |
|---|---|---|---|---|
| R68-PKG-01 | 대상 사용자와 패키지 조회 | 사용자 메뉴·필터 | PackageLifecycle · 승인된 ADB Shell | JVM 파서·오류 테스트. 프로필별 기기 확인 필요 |
| R68-PKG-02 | 사용자별 일반·시스템 앱 제거 | 별도 제거 확인 | pm uninstall --user · 전문가 모드 | 명령 결과와 설치 목록 비교. One UI 실기기 확인 필요 |
| R68-PKG-03 | 데이터 보존 요청 | 확인창 선택 | -k · 전문가 모드 | 명령 생성 검증. 데이터 복원 보장 없음 |
| R68-PKG-04 | 사용자에서 제거된 시스템 패키지 복원 | 제거됨 필터 → 복원 | install-existing · 전문가 모드 | 설치 결과 재조회. 초기 활성 상태·데이터 복원과 별개 |
| R68-PKG-05 | 전체 사용자 및 일괄 제거 | 없음 | 없음 | 미구현. 현재 사용자 범위 강제 |
| R68-PKG-06 | 활성·비활성화 | 독립 작업 | PackageOps · 전문가 모드 | 설치/활성 상태 비교. 기기 검증 필요 |
| R68-PKG-07 | APK·Split, AppOps·런타임 권한 및 상세 정보 | 없음 | 없음 | 미구현 |
| R68-PKG-08 | 실제 명령 응답과 상태 재조회 | 작업 결과 | Shell v2 stdout/stderr/exit 및 PackageSnapshot | 회귀 테스트, 연결이 끊긴 경우 성공으로 표시하지 않음 |

