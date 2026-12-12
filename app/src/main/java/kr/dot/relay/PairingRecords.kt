package kr.dot.relay

internal enum class PairPhase(val label: String) {
    UNOBSERVED("미시도"), PREVIOUSLY_PAIRED("이전에 앱에서 확인"), IN_PROGRESS("페어링 진행 중"),
    PROTOCOL_COMPLETE("페어링 인증 완료"), PERSISTED("인증 정보 기록 완료"),
    FAILED("페어링 시도 실패")
}

internal enum class LinkPhase(val label: String) {
    UNOBSERVED("미시도"), CONNECTING("연결 시도 중"), TCP("TCP 응답"), TLS_NEGOTIATING("TLS 협상"),
    TLS_AUTHENTICATED("TLS 인증 성공"), ADB_NEGOTIATING("ADB 협상"), ADB_CONNECTED("ADB 연결 성공"),
    SHELL_OPENING("Shell 열기"), SHELL_READY("Shell 검증 성공"), AUTH_REJECTED("인증 거절"),
    CONNECTION_FAILED("연결 실패"), CONNECTION_LOST("연결 해제")
}

internal data class PairRecord(val id: String, val host: String, val port: Int, val fullKey: String,
    val systemFingerprint: String, val tls: String, val recordedAt: Long)

internal object PostPairRetry {
    // No OTP retries. One bounded reconnect only when this process saw a recent matching local pair.
    fun allowed(failure: AuthFailure, recentMs: Long?, sameLocalDevice: Boolean, alreadyRetried: Boolean): Boolean =
        !alreadyRetried && sameLocalDevice && recentMs != null && recentMs in 0..15_000 &&
            failure == AuthFailure.PAIRING_REQUIRED
}
