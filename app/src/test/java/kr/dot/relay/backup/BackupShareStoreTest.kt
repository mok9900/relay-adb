package kr.dot.relay.backup

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CancellationException

class BackupShareStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val pass = "test fixture only".toCharArray()
    private val src = PortableBackup.Source("manifest.json", 2) { "{}".byteInputStream() }
    private val store get() = BackupShareStore(temp.root)
    private fun bytes(source: PortableBackup.Source = src) = ByteArrayOutputStream().also {
        PortableBackup.write(it, pass, listOf(source))
    }.toByteArray()
    private fun noFiles() = assertTrue(File(temp.root, "relay-share").listFiles().orEmpty().isEmpty())

    @Test fun onlyVerifiedCiphertextIsStagedAndExpiryPreservesOriginal() {
        val original = temp.newFile("original").apply { writeBytes(bytes()) }
        val f = original.inputStream().use { store.prepare(it, pass) }
        assertEquals("relayenv", f.extension)
        assertArrayEquals(original.readBytes(), f.readBytes())
        store.clean(f.lastModified() + BackupShareStore.TTL - 1)
        assertTrue(f.exists())
        store.clean(f.lastModified() + BackupShareStore.TTL)
        assertFalse(f.exists())
        assertTrue(original.exists())
    }
    @Test fun alteredWrongPasswordAndNonRelayLeaveNothing() {
        val archive = bytes()
        assertThrows(Exception::class.java) { store.prepare(archive.inputStream(), "bad test phrase".toCharArray()) }
        noFiles()
        archive[archive.lastIndex] = (archive.last().toInt() xor 1).toByte()
        assertThrows(Exception::class.java) { store.prepare(archive.inputStream(), pass) }
        assertThrows(Exception::class.java) { store.prepare("plain".byteInputStream(), pass) }
        val other = bytes(PortableBackup.Source("files/data", 2) { "{}".byteInputStream() })
        assertThrows(Exception::class.java) { store.prepare(other.inputStream(), pass) }
        noFiles()
    }
    @Test fun cancelledCopyClearsPartial() {
        var count = 0
        assertThrows(CancellationException::class.java) {
            store.prepare(bytes().inputStream(), pass) { if (++count == 2) throw CancellationException() }
        }
        noFiles()
    }
    @Test fun incrementalKeepsItsFormat() {
        val archive = ByteArrayOutputStream()
        IncrementalArchive.write(archive, pass, UUID.randomUUID(),
            listOf(IncrementalArchive.ApprovedSource(src, 100)), true, null)
        val f = store.prepare(archive.toByteArray().inputStream(), pass)
        assertEquals("relaybackup", f.extension)
        assertArrayEquals(archive.toByteArray(), f.readBytes())
    }
}
