package kr.dot.relay.backup

import org.junit.Test
import org.junit.Assert.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import java.util.zip.Deflater

class PortableBackupTest {
    private val password = "fixture-only-safe-password".toCharArray()
    private val contents = ByteArray(800_123) { (it * 19).toByte() }
    private fun packageBytes(formatVersion: Int = 2): ByteArray = ByteArrayOutputStream().also {
        PortableBackup.write(it, password, listOf(
            PortableBackup.Source("manifest.json", 2) { "{}".byteInputStream() },
            PortableBackup.Source("files/a.bin", contents.size.toLong()) { contents.inputStream() },
            PortableBackup.Source("files/empty", 0) { ByteArrayInputStream(ByteArray(0)) }
        ), formatVersion)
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
    // Independent reference fixture writer reproduces the original v1 format
    // byte-for-byte rules, not the new production writer.
    private fun authenticatedFixture(version: Int, frame: ByteArray, declared: Int): ByteArray {
        val header = ByteBuffer.allocate(40).put(byteArrayOf(82,76,89,66,75,80,version.toByte(),0))
            .putInt(600_000).putInt(262144).put(ByteArray(16) { it.toByte() })
            .put(ByteArray(8) { (it + 16).toByte() }).array()
        val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(password, header.copyOfRange(16,32), 600_000, 256)).encoded
        val result = ByteArrayOutputStream()
        val out = DataOutputStream(result)
        out.write(header)
        listOf(frame, ByteArray(0)).forEachIndexed { seq, data ->
            val len = if (seq == 0) declared else 0
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key,"AES"),
                GCMParameterSpec(128,ByteBuffer.allocate(12).put(header,32,8).putInt(seq).array()))
            cipher.updateAAD(header)
            val aad = ByteBuffer.allocate(if (version == 1) 8 else 12).putInt(seq).putInt(len)
            if (version == 2) aad.putInt(data.size)
            cipher.updateAAD(aad.array())
            out.writeInt(len)
            if (version == 2) out.writeInt(data.size)
            out.write(cipher.doFinal(data))
        }
        key.fill(0)
        return result.toByteArray()
    }
    @Test fun referenceV1AndLegacyWriterInteroperate() {
        val fixtureData = byteArrayOf(10,20,30)
        val raw = ByteArrayOutputStream()
        DataOutputStream(raw).apply {
            writeInt(1); writeUTF("files/test.bin"); writeLong(3); write(fixtureData)
            write(MessageDigest.getInstance("SHA-256").digest(fixtureData))
        }
        staging { dir ->
            val entries = PortableBackup.restore(authenticatedFixture(1,raw.toByteArray(),raw.size()).inputStream(), password,dir,3)
            assertEquals(1,entries.size)
            assertArrayEquals(fixtureData, File(dir,"files/test.bin").readBytes())
        }
        val legacy = packageBytes(1)
        assertEquals(1,legacy[6].toInt())
        assertEquals(3,PortableBackup.verify(legacy.inputStream(),password,900_000).size)
    }
    @Test fun v2MixedRawAndCompressedFrames() {
        val zeros = ByteArray(600_000)
        val randomData = ByteArray(700_000).also { java.util.Random(4143).nextBytes(it) }
        val sources = listOf(
            PortableBackup.Source("zero.bin",zeros.size.toLong()) { zeros.inputStream() },
            PortableBackup.Source("random.bin",randomData.size.toLong()) { randomData.inputStream() }
        )
        val bytes = ByteArrayOutputStream().also { PortableBackup.write(it,password,sources) }.toByteArray()
        assertEquals(2,bytes[6].toInt())
        assertTrue(bytes.size < 1_000_000)
        val header = ByteBuffer.wrap(bytes)
        header.position(40)
        var rawFrame = 0
        var compressedFrame = 0
        while (header.remaining() > 0) {
            val n = header.int
            val stored = header.int
            if (n > 0) {
                if (stored == n) rawFrame++ else compressedFrame++
            }
            header.position(header.position() + stored + 16)
        }
        assertTrue(rawFrame > 0 && compressedFrame > 0)
        staging { dir ->
            val entries = PortableBackup.restore(bytes.inputStream(),password,dir,1_300_000)
            assertEquals(2,entries.size)
            assertArrayEquals(zeros,File(dir,"zero.bin").readBytes())
            assertArrayEquals(randomData,File(dir,"random.bin").readBytes())
        }
    }
    @Test fun malformedAndBombFramesRejected() {
        val bytes = packageBytes()
        failsCleanly(bytes.clone().apply { ByteBuffer.wrap(this).putInt(44,Int.MAX_VALUE) })
        failsCleanly(bytes.clone().apply { this[6] = 3 })
        // Valid GCM authentication cannot make an invalid DEFLATE stream safe:
        // compressed data expands past the declared plaintext length.
        val codec = Deflater(Deflater.BEST_SPEED,true)
        val buf = ByteArray(2048)
        val length = try {
            codec.setInput(ByteArray(100_000)); codec.finish(); codec.deflate(buf)
        } finally { codec.end() }
        assertTrue(length in 1..2047)
        failsCleanly(authenticatedFixture(2,buf.copyOf(length),2048))
    }
}
