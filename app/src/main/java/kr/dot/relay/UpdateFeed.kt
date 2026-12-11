package kr.dot.relay

import java.net.URL
import java.util.Base64

/** A single atomic Git index object. Only its detached-signed manifest is trusted. */
internal object UpdateFeed {
    const val MAX_ENVELOPE = 24_576
    private const val ROOT = "/mok9900/relay-adb/update-index/feeds/"
    private val filePath = Regex("^/mok9900/relay-adb/update-index/feeds/update-(stable|beta|nightly|emergency)/relay(-parallel)?-[0-9]+-[0-9a-f]{40}\\.json$")
    private val shape = Regex("""\{"body":"([A-Za-z0-9+/=]+)","signature":"([A-Za-z0-9+/=]+)","sha256":"([0-9a-f]{64})"\}""")
    fun url(channel: UpdateChannel, buildId: String): URL =
        URL("https://raw.githubusercontent.com$ROOT${channel.tag}/$buildId.json").also { require(isAllowed(it)) }
    fun isAllowed(url: URL): Boolean = url.protocol == "https" && url.host == "raw.githubusercontent.com" &&
        (url.port == -1 || url.port == 443) && url.userInfo == null && url.query == null &&
        url.ref == null && filePath.matches(url.path)

    fun decode(bytes: ByteArray): SignedOffer {
        require(bytes.size in 1..MAX_ENVELOPE && bytes.all { it.toInt() in 9..126 }) { "Update index object is invalid." }
        val raw = bytes.toString(Charsets.US_ASCII).trimEnd('\n')
        val match = shape.matchEntire(raw) ?: error("Update index has an invalid envelope.")
        val body = Base64.getDecoder().decode(match.groupValues[1])
        require(body.size in 1..UpdateVerifier.MAX_MANIFEST && UpdateVerifier.digest(body) == match.groupValues[3]) {
            "업데이트 매니페스트 체크섬이 일치하지 않아요."
        }
        return SignedOffer(body, UpdateVerifier.decodeSignature(match.groupValues[2]))
    }
}
