# 호환성

- 최소 Android 11/API 30, target 35. Samsung Galaxy S26의 이전 앱 Wireless ADB 연결은 사용자 확인. 새 버전의 해당 기기 연결·제거는 미확인.
- `pm uninstall --user`는 사용자 범위 작업입니다. 시스템 파티션의 원본 APK를 지우지 않습니다. `install-existing`은 기기에 패키지 코드가 남아 있고 해당 사용자의 정책이 허용해야 작동합니다. 일반 앱은 새로 설치해야 할 수 있습니다. `-k`는 Android에 데이터 보존 요청이며 복구 보장이 아닙니다.
- [AOSP PackageManagerShellCommand](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/services/core/java/com/android/server/pm/PackageManagerShellCommand.java), [Android 관리 기기](https://developer.android.com/work/dpc/build-dpc), [Samsung Knox SDK](https://docs.samsungknox.com/dev/knox-sdk/).
- 이 앱은 관리자 등록, OEM 라이선스, 다른 사용자의 제한, Android 설치 승인을 우회하지 않습니다. 구현하지 않은 항목을 운영체제 불가능으로 간주하지 않습니다.

