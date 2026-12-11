package kr.dot.relay
import org.junit.Assert.*
import org.junit.Test
import java.net.URL
import java.util.Base64

class UpdateFeedTest {
    @Test fun fixedOriginAndTargetBuildPathsOnly() {
        val build = "relay-2-" + "a".repeat(40)
        assertEquals("https://raw.githubusercontent.com/mok9900/relay-adb/update-index/feeds/update-stable/$build.json",
            UpdateFeed.url(UpdateChannel.STABLE, build).toString())
        assertFalse(UpdateFeed.isAllowed(URL("https://raw.githubusercontent.com/third/relay-adb/update-index/feeds/update-stable/$build.json")))
        assertFalse(UpdateFeed.isAllowed(URL("https://raw.githubusercontent.com/mok9900/relay-adb/update-index/feeds/update-stable/$build.json?a=1")))
        assertThrows(IllegalArgumentException::class.java) { UpdateFeed.url(UpdateChannel.STABLE, "../$build") }
    }
    @Test fun validatesDigestAndRejectsTruncatedOrDuplicateEnvelope() {
        val bytes = """{"test":"signed by verifier, not envelope"}""".toByteArray()
        val enc = Base64.getEncoder()
        val signature = enc.encodeToString(ByteArray(70))
        val envelope = """{"body":"${enc.encodeToString(bytes)}","signature":"$signature","sha256":"${UpdateVerifier.digest(bytes)}"}"""
        assertArrayEquals(bytes,UpdateFeed.decode(envelope.toByteArray()).body)
        listOf(envelope.dropLast(1), envelope.replace("\"signature\"", "\"body\""),
            envelope.replace(UpdateVerifier.digest(bytes), "0".repeat(64))).forEach {
            assertThrows(RuntimeException::class.java) { UpdateFeed.decode(it.toByteArray()) }
        }
    }
}
