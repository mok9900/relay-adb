package kr.dot.relay

import java.util.Locale
import javax.net.ssl.SSLException

internal enum class AuthFailure { PAIRING_REQUIRED, TLS_FAILURE, TRANSPORT_FAILURE }
internal object AdbRecovery {
    fun classify(error: Throwable): AuthFailure {
        val chain = generateSequence(error) { it.cause?.takeIf { c -> c !== it } }.take(12).toList()
        if (chain.any { it is SSLException && it.message.orEmpty().uppercase(Locale.ROOT).let { m ->
                "CERTIFICATE_UNKNOWN" in m || "CERTIFICATE_REQUIRED" in m
            } }) return AuthFailure.PAIRING_REQUIRED
        // Do not blindly treat the upstream wrapper as proof; old builds miscategorized TLS errors.
        return if (chain.any { it is SSLException }) AuthFailure.TLS_FAILURE else AuthFailure.TRANSPORT_FAILURE
    }
}

internal class PairingRequest(val endpoint: Endpoint, val code: String) {
    init { require(code.length == 6 && code.all { it in '0'..'9' }) { "6자리 페어링 코드를 입력하세요." } }
    override fun toString() = "PairingRequest(endpoint=$endpoint, code=[redacted])"
}
