package kr.dot.relay

import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/** A one-use credential handoff. Neither this class nor the session formats any secret as a diagnostic. */
internal class AdbQrTarget internal constructor(
    val host: String,
    val port: Int,
    private var password: CharArray?,
    private val deadlineMs: Long,
    private val nowMs: () -> Long
) {
    @Synchronized fun usePassword(pair: (String) -> Boolean): Boolean {
        val current = password ?: return false
        password = null
        return try {
            if (nowMs() >= deadlineMs) false else pair(current.concatToString())
        } finally { current.fill('\u0000') }
    }

    @Synchronized fun cancel() { password?.fill('\u0000'); password = null }
    override fun toString() = "AdbQrTarget(redacted)"
}

/**
 * Host side of AOSP Wireless debugging QR pairing. The intended Android device must use Settings'
 * official QR pairing scanner and display the code on another trusted screen. No port scanning:
 * consume only a fresh, exact service instance discovered at a currently owned interface address.
 */
internal class AdbQrSession private constructor(
    val instance: String,
    private var password: CharArray?,
    private val deadlineMs: Long,
    private val nowMs: () -> Long
) {
    @Synchronized fun active(): Boolean {
        if (nowMs() >= deadlineMs) cancel()
        return password != null
    }
    @Synchronized fun payload(): String? {
        if (!active()) return null
        return "WIFI:T:ADB;S:$instance;P:${password!!.concatToString()};;"
    }
    @Synchronized fun matches(serviceType: String, actualInstance: String, isSameDevice: Boolean): Boolean =
        active() && isSameDevice && actualInstance == instance &&
            serviceType in setOf("_adb-tls-pairing._tcp", "_adb-tls-pairing._tcp.",
                "_adb-tls-pairing._tcp.local", "_adb-tls-pairing._tcp.local.")

    @Synchronized fun consume(
        serviceType: String, actualInstance: String, isSameDevice: Boolean, host: String, port: Int
    ): AdbQrTarget? {
        if (!matches(serviceType, actualInstance, isSameDevice) || host.isBlank() || host.length > 128 ||
            host.any { it.isWhitespace() || it.isISOControl() } || port !in 1..65535) return null
        val use = password ?: return null
        password = null
        return AdbQrTarget(host, port, use, deadlineMs, nowMs)
    }

    @Synchronized fun cancel() { password?.fill('\u0000'); password = null }
    override fun toString() = "AdbQrSession(redacted)"

    companion object {
        const val DEFAULT_TTL_MS = 120_000L
        private const val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        private val rng = SecureRandom()
        fun create(
            ttlMs: Long = DEFAULT_TTL_MS,
            nowMs: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) }
        ): AdbQrSession {
            require(ttlMs in 1_000..240_000)
            // Name resembles Studio's official convention; safe ASCII avoids WIFI field escapes.
            val id = CharArray(10) { alphabet[rng.nextInt(alphabet.length)] }.concatToString()
            val password = CharArray(20) { alphabet[rng.nextInt(alphabet.length)] }
            return AdbQrSession("studio-$id", password, Math.addExact(nowMs(), ttlMs), nowMs)
        }
    }
}
