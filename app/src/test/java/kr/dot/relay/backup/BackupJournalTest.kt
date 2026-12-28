package kr.dot.relay.backup

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class BackupJournalTest {
    @get:Rule val folder = TemporaryFolder()
    private val scope = UUID.randomUUID()
    private fun item(path: String, hash: String = "a", time: Long = 1) =
        BackupIndexEntry(path,20,time,hash.repeat(64))
    private fun index(vararg e: BackupIndexEntry) = BackupIndex(UUID.randomUUID(),scope,e.toList())

    @Test fun deltaUsesDigestEvenWhenSizeAndTimeEqual() {
        val first = index(item("a"),item("b"))
        val second = index(item("a","b"),item("c"))
        val base = IncrementalIndex.delta(null,first,true)
        val changed = IncrementalIndex.delta(first,second,true)
        assertEquals(setOf("b"),changed.removed)
        assertEquals(setOf("a","c"),changed.upserts.map { it.path }.toSet())
        val map = mapOf(base.id to base, changed.id to changed)
        assertEquals(second.digest(),IncrementalIndex.resolve(second.id,map).digest())
        assertFalse(IncrementalIndex.canRemove(base.id,map.values))
        assertTrue(IncrementalIndex.canRemove(changed.id,map.values))
    }

    @Test fun orderIndependentAndModificationTracked() {
        val first = index(item("a"),item("b"))
        assertEquals(first.digest(),first.copy(entries=first.entries.reversed()).digest())
        val second = index(item("a",time=2),item("b"))
        assertEquals(listOf("a"),IncrementalIndex.delta(first,second,true).upserts.map { it.path })
    }

    @Test fun failClosedOnMissingOrWrongBaseAndIncompleteScan() {
        val base = index(item("a"))
        val next = index(item("b"))
        val full = IncrementalIndex.delta(null,base,true)
        val delta = IncrementalIndex.delta(base,next,true)
        assertThrows(IllegalArgumentException::class.java) { IncrementalIndex.delta(base,next,false) }
        assertThrows(IllegalStateException::class.java) { IncrementalIndex.resolve(next.id,mapOf(next.id to delta)) }
        assertThrows(IllegalArgumentException::class.java) {
            IncrementalIndex.resolve(next.id,mapOf(next.id to delta.copy(parentDigest="b".repeat(64)),base.id to full))
        }
        assertThrows(IllegalArgumentException::class.java) {
            IncrementalIndex.resolve(next.id,mapOf(next.id to delta.copy(resultDigest="b".repeat(64)),base.id to full))
        }
    }
    @Test fun cycleAndUnsafePathsRejected() {
        val a = index(item("a"))
        val b = index(item("b"))
        val x = IncrementalIndex.delta(b,a,true)
        val y = IncrementalIndex.delta(a,b,true)
        assertThrows(IllegalArgumentException::class.java) { IncrementalIndex.resolve(a.id,mapOf(x.id to x,y.id to y)) }
        assertThrows(IllegalArgumentException::class.java) { item("../secret") }
        assertThrows(IllegalArgumentException::class.java) { index(item("a"),item("a-"),item("a/b")) }
    }
    @Test fun journalPersistsPauseAndRejectsIllegalTransition() {
        val file = java.io.File(folder.root,"job")
        val journal = BackupJobJournal(file)
        val job = UUID.randomUUID()
        journal.create(job,BackupJobKind.BACKUP)
        assertThrows(IllegalArgumentException::class.java) { journal.update(job,BackupJobState.UPLOADING,1) }
        journal.update(job,BackupJobState.SCANNING,0)
        journal.update(job,BackupJobState.PAUSED,4)
        val reopened = BackupJobJournal(file)
        assertEquals(BackupJobState.SCANNING,reopened.read()?.resumeState)
        assertThrows(IllegalArgumentException::class.java) { reopened.update(job,BackupJobState.EXPORTING,4) }
        reopened.update(job,BackupJobState.SCANNING,4)
        assertThrows(IllegalArgumentException::class.java) { reopened.update(job,BackupJobState.SCANNING,3) }
        reopened.update(job,BackupJobState.CANCELLED,4)
        assertThrows(IllegalArgumentException::class.java) { reopened.create(job,BackupJobKind.BACKUP) }
        assertEquals(BackupJobState.IDLE,reopened.create(UUID.randomUUID(),BackupJobKind.RESTORE).state)
    }
    @Test fun unsupportedFormatsAndCorruptJournalRejected() {
        assertTrue(BackupFormatCompatibility.supports(BackupFormatCompatibility.current))
        assertFalse(BackupFormatCompatibility.supports(BackupFormatIdentity(2,1,1,0)))
        val file = java.io.File(folder.root,"job")
        file.writeText("bad")
        assertThrows(java.io.IOException::class.java) { BackupJobJournal(file).read() }
    }
}
