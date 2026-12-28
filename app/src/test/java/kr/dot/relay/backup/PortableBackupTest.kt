package kr.dot.relay.backup

import org.junit.Test
import org.junit.Assert.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

class PortableBackupTest {
    private val password = "fixture-only-safe-password".toCharArray()
    private val contents = ByteArray(800_123) { (it * 19).toByte() }
    private fun packageBytes(): ByteArray = ByteArrayOutputStream().also {
        PortableBackup.write(it, password, listOf(
            PortableBackup.Source("manifest.json", 2) { "{}".byteInputStream() },
            PortableBackup.Source("files/a.bin", contents.size.toLong()) { contents.inputStream() },
            PortableBackup.Source("files/empty", 0) { ByteArrayInputStream(ByteArray(0)) }
        ))
    }.toByteArray()
    private fun staging(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("fixture-relay").toFile()
        try { block(dir) } finally { dir.deleteRecursively() }
    }
    @Test fun multiChunkRoundTrip() = staging { dir ->
        val output = PortableBackup.restore(packageBytes().inputStream(), password, dir, 900_000)
        assertEquals(3, output.size)
        assertArrayEquals(contents, File(dir, "files/a.bin").readBytes())
        assertEquals("{}", File(dir,"manifest.json").readText())
        assertEquals(0L, File(dir, "files/empty").length())
        assertEquals(64, output[1].sha256.length)
    }
    private fun failsCleanly(bytes: ByteArray, pass: CharArray = password, limit: Long = 900_000) = staging { dir ->
        try {
            PortableBackup.restore(bytes.inputStream(), pass, dir, limit)
            fail("Invalid archive accepted")
        } catch (_: Exception) {
            assertTrue(dir.list()!!.isEmpty())
        }
    }
    @Test fun verifyWithoutStaging() {
        val entries = PortableBackup.verify(packageBytes().inputStream(), password, 900_000)
        assertEquals(3, entries.size)
        assertEquals(contents.size.toLong(), entries[1].length)
    }
    @Test fun wrongPasswordClearsStaging() = failsCleanly(packageBytes(), "incorrect-recovery-password".toCharArray())
    @Test fun dataTamperAndTruncationRejected() {
        val bytes = packageBytes()
        failsCleanly(bytes.clone().apply { this[bytes.size/2] = (this[bytes.size/2].toInt() xor 1).toByte() })
        failsCleanly(bytes.copyOf(bytes.size - 1))
        failsCleanly(bytes + byteArrayOf(0))
    }
    @Test fun quotaAndUnsafePathsRejected() {
        failsCleanly(packageBytes(), limit = 10)
        listOf("../secret", "/absolute", "a/../b", "x\\\\y", "x:y").forEach { name ->
            try {
                PortableBackup.write(ByteArrayOutputStream(), password,
                    listOf(PortableBackup.Source(name, 0) { ByteArrayInputStream(ByteArray(0)) }))
                fail("Unsafe path accepted")
            } catch (_: IllegalArgumentException) { }
        }
    }
    @Test fun changedSourceRejected() {
        try {
            PortableBackup.write(ByteArrayOutputStream(), password, listOf(
                PortableBackup.Source("changed.txt", 1) { byteArrayOf(1,2).inputStream() }
            ))
            fail("Changed source accepted")
        } catch (_: IllegalArgumentException) { }
    }
}
