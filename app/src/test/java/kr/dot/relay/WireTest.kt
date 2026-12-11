package kr.dot.relay

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WireTest {
    private fun frame(channel: Int, payload: ByteArray) =
        ByteBuffer.allocate(payload.size + 5).order(ByteOrder.LITTLE_ENDIAN)
            .put(channel.toByte()).putInt(payload.size).put(payload).array()

    @Test fun localAddressesAndPortBoundaries() {
        assertEquals("127.0.0.1:1", Endpoint.parse(" 127.0.0.1 ", "1").toString())
        assertEquals("192.168.1.42:65535", Endpoint.parse("192.168.1.42", "65535").toString())
        assertEquals("172.31.42.7", Endpoint.parse("172.31.42.7", "2000").host)
    }
    @Test fun externalAndAmbiguousHostsReject() {
        listOf("8.8.8.8", "172.32.1.1", "127.001.0.1", "127.0.0.1/path",
            "127.0.0.1:5555", "0.0.0.0", "localhost", "2001:db8::1").forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) { Endpoint.parse(bad, "55") }
        }
    }
    @Test fun invalidPortsReject() {
        listOf("", "0", "65536", "-5", "foo", "1\n2").forEach { p ->
            assertThrows(IllegalArgumentException::class.java) { Endpoint.parse("127.0.0.1", p) }
        }
    }
    @Test fun multiplexedUtf8AndExit() {
        val k = "한글".toByteArray()
        val bytes = frame(1, k.copyOfRange(0,2)) + frame(2, "경고".toByteArray()) +
            frame(1, k.copyOfRange(2,k.size)) + frame(3, byteArrayOf(255.toByte()))
        assertEquals(ShellResult("한글", "경고", 255, false), ShellV2.read(bytes.inputStream()))
    }
    @Test fun outputCapPreservesExit() {
        val bytes = frame(1, "abcdefghijkl".toByteArray()) + frame(2, "12".toByteArray()) + frame(3, byteArrayOf(22))
        assertEquals(ShellResult("abc", "12", 22, true), ShellV2.read(bytes.inputStream(), 3))
    }
    @Test fun malformedFrameCannotReportSuccess() {
        listOf(byteArrayOf(1, 2), frame(1, "no exit".toByteArray()), frame(3, byteArrayOf()),
            byteArrayOf(1,-1,-1,-1,-1), frame(9, byteArrayOf()), byteArrayOf(1,2,0,0,0,120)).forEach {
            assertThrows(IOException::class.java) { ShellV2.read(it.inputStream()) }
        }
    }
    @Test fun packageParserOnlyReturnsValidatedNames() {
        assertEquals(setOf("android", "com.example.ok"), PackageOps.parse(
            "package:android\r\npackage:com.example.ok\n package:com.example.ok\nerr\npackage:X;id"))
    }
    @Test fun packageChangesNeverInterpolateUserInputIntoShellSyntax() {
        assertEquals("pm disable-user --user 12 'com.example.app'", PackageOps.setEnabled(12, "com.example.app", false))
        assertEquals("pm enable --user 12 'android'", PackageOps.setEnabled(12, "android", true))
        listOf("com.x\nid", "x;id", "'x'", "-x", "x..y").forEach {
            assertThrows(IllegalArgumentException::class.java) { PackageOps.setEnabled(0, it, false) }
        }
        assertThrows(IllegalArgumentException::class.java) { PackageOps.setEnabled(-1, "android", true) }
    }
}
