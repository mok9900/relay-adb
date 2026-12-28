package kr.dot.relay.backup

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IncrementalArchiveTest {
    @get:Rule val folder = TemporaryFolder()
    private val password = "fixture secret 1234".toCharArray()
    private val scope = UUID.randomUUID()
    private fun source(path: String, value: String, time:Long=10000): IncrementalArchive.ApprovedSource {
        val data = value.toByteArray()
        return IncrementalArchive.ApprovedSource(PortableBackup.Source(path,data.size.toLong()){ data.inputStream() },time)
    }
    private fun write(vararg sources: IncrementalArchive.ApprovedSource, base: IncrementalArchive.RestorePoint? = null): ByteArray {
        val bytes = ByteArrayOutputStream()
        IncrementalArchive.write(bytes,password,scope,sources.toList(),true,base)
        return bytes.toByteArray()
    }
    private fun restore(vararg archives: ByteArray, target: File,
        secret: CharArray = password, limit: Long = 1000000): IncrementalArchive.RestorePoint =
        IncrementalArchive.restoreChain(archives.map { data -> { data.inputStream() } },
            secret,folder.newFolder(),target,limit)

    @Test fun changedPayloadAndVirtualDeletionRoundtrip() {
        val first = write(source("stable","same"),source("change","old"),source("removed","bye"))
        val previous = restore(first,target=folder.newFolder())
        val next = write(source("stable","same"),source("change","new"),source("folder/new","fresh"),base=previous)
        val paths = PortableBackup.verify(next.inputStream(),password,1000000).map { it.path }.toSet()
        assertEquals(setOf("relay-incremental/index.bin","files/change","files/folder/new"),paths)
        val restored = folder.newFolder()
        val point = restore(first,next,target=restored)
        assertEquals("same",File(restored,"stable").readText())
        assertEquals("new",File(restored,"change").readText())
        assertEquals("fresh",File(restored,"folder/new").readText())
        assertFalse(File(restored,"removed").exists())
        assertEquals(setOf("stable","change","folder/new"),point.index.entries.map {it.path}.toSet())
    }

    @Test fun wrongOrderMissingParentAndTamperingDoNotPublishFiles() {
        val base = write(source("a","abc"))
        val prior = restore(base,target=folder.newFolder())
        val delta = write(source("a","xyz"),base=prior)
        val result = folder.newFolder()
        assertThrows(Exception::class.java) { restore(delta,target=result) }
        assertTrue(result.listFiles()!!.isEmpty())
        val corrupt = delta.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        assertThrows(Exception::class.java) { restore(base,corrupt,target=result) }
        assertTrue(result.listFiles()!!.isEmpty())
        assertThrows(Exception::class.java) { restore(base,target=result,secret="another password".toCharArray()) }
        assertTrue(result.listFiles()!!.isEmpty())
        assertThrows(Exception::class.java) { restore(base,target=result,limit=5) }
        assertTrue(result.listFiles()!!.isEmpty())
    }

    @Test fun incompleteOrMutatingSourceFailsClosed() {
        assertThrows(IllegalArgumentException::class.java) {
            IncrementalArchive.write(ByteArrayOutputStream(),password,scope,listOf(source("a","ab")),false)
        }
        var opens = 0
        val mutating = IncrementalArchive.ApprovedSource(PortableBackup.Source("a",2){
            (if (opens++==0) "ab" else "xy").byteInputStream()
        },10000)
        assertThrows(IllegalArgumentException::class.java) { write(mutating) }
    }
}
