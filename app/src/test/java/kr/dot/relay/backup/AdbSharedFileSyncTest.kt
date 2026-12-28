package kr.dot.relay.backup

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

class AdbSharedFileSyncTest {
    private val path = "/storage/emulated/0/DCIM/Camera/선택 사진.jpg"
    private fun frame(tag: String, size: Long, payload: ByteArray = byteArrayOf()): ByteArray =
        tag.toByteArray(Charsets.US_ASCII) + ByteArray(4) { i -> (size ushr (i * 8)).toByte() } + payload
    private val done = frame("DONE", 0)

    @Test fun onlySelectedPublicFilePaths() {
        SharedFilePathPolicy.requireAllowed(path, 0)
        SharedFilePathPolicy.requireAllowed("/storage/emulated/10/Documents/report.PDF", 10)
        listOf("/sdcard/DCIM/a.jpg", "/storage/emulated/1/DCIM/a.jpg",
            "/storage/emulated/0/Android/data/example/a.jpg", "/data/user/0/app/a.jpg",
            "/storage/emulated/0/Documents/../DCIM/a.jpg", "/storage/emulated/0/DCIM/.hidden/a.jpg",
            "/storage/emulated/0/Documents/password.txt", "/storage/emulated/0/Documents/인증 토큰.pdf",
            "/storage/emulated/0/Download/a.zip", "/storage/emulated/0/Download/a.pem",
            "/storage/emulated/0/Download/a.apk", "/storage/emulated/0/Documents/a;echo.txt",
            "/storage/emulated/0/Documents/．．/a.pdf", "/storage/emulated/0/Documents//a.pdf",
            "/storage/emulated/0/Documents/" + "a".repeat(1024) + ".pdf").forEach {
            assertThrows("must exclude " + it.take(80), IllegalArgumentException::class.java) {
                SharedFilePathPolicy.requireAllowed(it, 0)
            }
        }
    }

    @Test fun requestAndFragmentedReadAreExact() {
        val commands = ByteArrayOutputStream()
        val source = byteArrayOf(1, 2, 3, 4, 5)
        var closes = 0
        val remote = frame("DATA", 3, source.copyOfRange(0,3)) + frame("DATA",2,source.copyOfRange(3,5)) + done
        val stream = AdbSharedFileSync.openReceive(ByteArrayInputStream(remote), commands, path, 0, 5) { closes++ }
        val target = ByteArray(8)
        assertEquals(2, stream.read(target, 1, 2))
        assertEquals(1, stream.read(target, 3, 4))
        assertEquals(2, stream.read(target, 4, 4))
        assertEquals(-1, stream.read())
        assertArrayEquals(source, target.copyOfRange(1,6))
        val bytes = path.toByteArray(Charsets.UTF_8)
        assertArrayEquals(frame("RECV", bytes.size.toLong(), bytes), commands.toByteArray())
        stream.close(); stream.close()
        assertEquals(1, closes)
    }

    @Test fun emptyFileRequiresDone() {
        val sink = ByteArrayOutputStream()
        assertEquals(0L, AdbSharedFileSync.receive(ByteArrayInputStream(done), ByteArrayOutputStream(), sink, path, 0, 0))
        assertEquals(0, sink.size())
        assertThrows(IOException::class.java) {
            AdbSharedFileSync.receive(ByteArrayInputStream(byteArrayOf()), ByteArrayOutputStream(), sink, path, 0, 0)
        }
    }

    @Test fun rejectsMalformedLengthAndShortOrLongFiles() {
        listOf(frame("DATA", 65537), frame("DATA", 4294967295L),
            frame("DATA", 0), frame("DATA", 4, byteArrayOf(1,2,3,4)) + done,
            frame("DATA", 3, byteArrayOf(1,2)), frame("DATA", 2, byteArrayOf(1,2)) + done,
            frame("DONE",1), frame("OKAY",0)).forEach { remote ->
            assertThrows(IOException::class.java) {
                AdbSharedFileSync.receive(ByteArrayInputStream(remote), ByteArrayOutputStream(),
                    ByteArrayOutputStream(), path, 0, 3)
            }
        }
    }

    @Test fun failDoesNotDiscloseRemoteText() {
        val hidden = "/private/credential/key".toByteArray()
        val remote = frame("FAIL", hidden.size.toLong(), hidden)
        val e = assertThrows(IOException::class.java) {
            AdbSharedFileSync.receive(ByteArrayInputStream(remote), ByteArrayOutputStream(),
                ByteArrayOutputStream(), path, 0, 0)
        }
        assertFalse(e.message!!.contains("private"))
    }

    @Test fun rejectedPathSendsNothingAndClosesOnlyProvidedStream() {
        val commands = ByteArrayOutputStream()
        var closes = 0
        assertThrows(IllegalArgumentException::class.java) {
            AdbSharedFileSync.openReceive(ByteArrayInputStream(done), commands,
                "/data/user/0/app/file.pdf", 0, 0) { closes++ }
        }
        assertEquals(0, commands.size())
        assertEquals(1, closes)
    }
}
