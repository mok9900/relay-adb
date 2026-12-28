package kr.dot.relay.backup

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Paths and file hashes are sensitive metadata: store this index only in an authenticated encrypted package. */
data class BackupIndexEntry(val path: String, val size: Long, val modifiedMillis: Long, val sha256: String) {
    init {
        require(path.isNotEmpty() && path.length <= 4096 && !path.contains('\\') && !path.contains(':'))
        require(path.none { it.code < 32 || it.code == 127 })
        require(path.split('/').all { it.isNotEmpty() && it != "." && it != ".." })
        require(size >= 0 && modifiedMillis >= 0 && sha256.matches(Regex("[0-9a-f]{64}")))
    }
}
data class BackupIndex(val id: UUID, val scopeId: UUID, val entries: List<BackupIndexEntry>) {
    init {
        require(entries.distinctBy { it.path }.size == entries.size)
        val paths = entries.map { it.path }.toSet()
        require(paths.none { path -> path.indices.any { path[it] == '/' && path.substring(0,it) in paths } }) { "Conflicting file paths" }
    }
    /** Canonical ID-independent digest of scope and all entries, not a signature. */
    fun digest(): String {
        val hash = MessageDigest.getInstance("SHA-256")
        DataOutputStream(DigestOutputStream(object : java.io.OutputStream() {
            override fun write(b: Int) = Unit
            override fun write(b: ByteArray, off: Int, len: Int) = Unit
        }, hash)).use { out ->
            out.writeUTF("relay-index-v1")
            out.writeUTF(scopeId.toString())
            out.writeInt(entries.size)
            entries.sortedBy { it.path }.forEach {
                out.writeUTF(it.path); out.writeLong(it.size); out.writeLong(it.modifiedMillis); out.writeUTF(it.sha256)
            }
        }
        return hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}

data class BackupDelta(
    val id: UUID, val scopeId: UUID, val parentId: UUID?, val parentDigest: String?,
    val upserts: List<BackupIndexEntry>, val removed: Set<String>, val resultDigest: String
) {
    init {
        require((parentId == null) == (parentDigest == null) && parentId != id)
        require(parentDigest == null || parentDigest.matches(Regex("[0-9a-f]{64}")))
        require(resultDigest.matches(Regex("[0-9a-f]{64}")))
        require(upserts.distinctBy { it.path }.size == upserts.size)
        require(upserts.none { it.path in removed })
        require(parentId != null || removed.isEmpty())
    }
}

object IncrementalIndex {
    /** No timestamp-only deduplication. An incomplete scan must never produce tombstones. */
    fun delta(previous: BackupIndex?, current: BackupIndex, completeScan: Boolean): BackupDelta {
        require(completeScan) { "Incomplete scan cannot create a restoration point" }
        require(previous == null || (previous.scopeId == current.scopeId && previous.id != current.id))
        val old = previous?.entries?.associateBy { it.path }.orEmpty()
        val now = current.entries.associateBy { it.path }
        return BackupDelta(current.id, current.scopeId, previous?.id, previous?.digest(),
            current.entries.filter { old[it.path] != it }, old.keys - now.keys, current.digest())
    }

    /** Input deltas MUST come from independent authenticated package reads, not a cloud listing.
     * A tombstone modifies the virtual index only; this function never deletes physical files. */
    fun resolve(leafId: UUID, snapshots: Map<UUID, BackupDelta>): BackupIndex {
        val seen = mutableSetOf<UUID>()
        val chain = mutableListOf<BackupDelta>()
        var id: UUID? = leafId
        while (id != null) {
            val requested = id
            require(seen.add(requested)) { "Cyclic dependency" }
            val snapshot = snapshots[requested] ?: error("Missing backup dependency")
            require(snapshot.id == requested) { "Mismatched snapshot identity" }
            chain.add(snapshot)
            id = snapshot.parentId
        }
        var index: BackupIndex? = null
        val entries = linkedMapOf<String, BackupIndexEntry>()
        for (d in chain.asReversed()) {
            val parent = index
            require(d.parentId == parent?.id && d.parentDigest == parent?.digest())
            require(parent == null || parent.scopeId == d.scopeId)
            d.removed.forEach { require(entries.remove(it) != null) { "Unknown tombstone" } }
            d.upserts.forEach { entries[it.path] = it }
            index = BackupIndex(d.id, d.scopeId, entries.values.toList())
            require(index.digest() == d.resultDigest) { "Index integrity mismatch" }
        }
        return requireNotNull(index)
    }

    /** Parent snapshots cannot be removed while any directly or indirectly dependent restore point remains. */
    fun canRemove(id: UUID, retained: Collection<BackupDelta>): Boolean =
        retained.none { it.id != id && it.parentId == id }
}

/** Separate from APK/hotfix identity. Unknown future formats fail closed. */
data class BackupFormatIdentity(val format: Int, val schema: Int, val restoreEngine: Int, val migration: Int)
object BackupFormatCompatibility {
    val current = BackupFormatIdentity(1, 1, 1, 0)
    fun supports(identity: BackupFormatIdentity): Boolean = identity == current
}

enum class BackupJobKind { BACKUP, RESTORE }
enum class BackupJobState {
    IDLE, SCANNING, ESTIMATING, AWAITING_CONFIRMATION, EXPORTING, PACKAGING, ENCRYPTING,
    UPLOADING, DOWNLOADING, VERIFYING, RESTORING, FINAL_VERIFYING, COMPLETED, PARTIALLY_COMPLETED, PAUSED, CANCELLED, FAILED
}

/** Private local journal. Only opaque IDs and byte accounting. No source paths, session URLs, credentials,
 * recovery passwords, tokens, or arbitrary messages. Re-authenticate and reverify actual bytes on resume. */
data class JobCheckpoint(val jobId: UUID, val kind: BackupJobKind, val state: BackupJobState,
    val verifiedBytes: Long = 0, val resumeState: BackupJobState? = null) {
    init {
        require(verifiedBytes >= 0 && (state == BackupJobState.PAUSED) == (resumeState != null))
        require(resumeState == null || resumeState in resumable)
    }
    companion object {
        internal val resumable = setOf(BackupJobState.SCANNING, BackupJobState.ESTIMATING, BackupJobState.EXPORTING,
            BackupJobState.PACKAGING, BackupJobState.ENCRYPTING, BackupJobState.UPLOADING,
            BackupJobState.DOWNLOADING, BackupJobState.VERIFYING, BackupJobState.RESTORING, BackupJobState.FINAL_VERIFYING)
    }
}

/** Single writer per file in one app process. Atomic replace; never silently truncate on read failure. */
class BackupJobJournal(private val file: File) {
    companion object {
        private val lock = Any()
        private val terminal = setOf(BackupJobState.COMPLETED, BackupJobState.PARTIALLY_COMPLETED,
            BackupJobState.CANCELLED, BackupJobState.FAILED)
    }

    fun read(): JobCheckpoint? = synchronized(lock) {
        if (!file.exists()) return@synchronized null
        DataInputStream(BufferedInputStream(file.inputStream())).use { input ->
            require(input.readUTF() == "relay-job-journal-v1") { "Unknown job journal" }
            val id = UUID.fromString(input.readUTF())
            val kind = BackupJobKind.valueOf(input.readUTF())
            val state = BackupJobState.valueOf(input.readUTF())
            val count = input.readLong()
            val resume = input.readUTF().takeIf { it.isNotEmpty() }?.let { BackupJobState.valueOf(it) }
            require(input.read() == -1) { "Invalid trailing journal bytes" }
            JobCheckpoint(id,kind,state,count,resume)
        }
    }

    fun create(id: UUID, kind: BackupJobKind): JobCheckpoint = synchronized(lock) {
        val prior = read()
        require(prior == null || (prior.state in terminal && prior.jobId != id)) { "Active or duplicate job" }
        JobCheckpoint(id,kind,BackupJobState.IDLE).also(::write)
    }

    fun update(id: UUID, state: BackupJobState, verifiedBytes: Long): JobCheckpoint = synchronized(lock) {
        val prior = requireNotNull(read()) { "No checkpoint" }
        require(prior.jobId == id && prior.state !in terminal && verifiedBytes >= prior.verifiedBytes)
        require(valid(prior, state)) { "Invalid job transition" }
        JobCheckpoint(id,prior.kind,state,verifiedBytes,
            if (state == BackupJobState.PAUSED) prior.state else null).also(::write)
    }

    private fun valid(prior: JobCheckpoint, next: BackupJobState): Boolean {
        val s = prior.state
        if (next == BackupJobState.FAILED || next == BackupJobState.CANCELLED) return true
        if (next == BackupJobState.PAUSED) return s in JobCheckpoint.resumable
        if (s == BackupJobState.PAUSED) return next == prior.resumeState
        if (s == next) return s in JobCheckpoint.resumable
        val phases = when (prior.kind) {
            BackupJobKind.BACKUP -> listOf(BackupJobState.IDLE, BackupJobState.SCANNING, BackupJobState.ESTIMATING,
                BackupJobState.AWAITING_CONFIRMATION, BackupJobState.EXPORTING, BackupJobState.PACKAGING,
                BackupJobState.ENCRYPTING, BackupJobState.UPLOADING, BackupJobState.VERIFYING, BackupJobState.COMPLETED)
            BackupJobKind.RESTORE -> listOf(BackupJobState.IDLE,BackupJobState.SCANNING,BackupJobState.ESTIMATING,
                BackupJobState.AWAITING_CONFIRMATION,BackupJobState.DOWNLOADING,BackupJobState.VERIFYING,
                BackupJobState.RESTORING,BackupJobState.FINAL_VERIFYING,BackupJobState.COMPLETED)
        }
        if (next == BackupJobState.PARTIALLY_COMPLETED) return s ==
            if (prior.kind == BackupJobKind.BACKUP) BackupJobState.VERIFYING else BackupJobState.FINAL_VERIFYING
        return phases.indexOf(s) >= 0 && phases.getOrNull(phases.indexOf(s) + 1) == next ||
            (prior.kind == BackupJobKind.BACKUP && s == BackupJobState.ENCRYPTING && next == BackupJobState.VERIFYING)
    }

    private fun write(checkpoint: JobCheckpoint) {
        val parent = file.absoluteFile.parentFile
        if (!parent.isDirectory && !parent.mkdirs()) throw IOException("Cannot create journal directory")
        val pending = File.createTempFile(".relay-job-", ".pending", parent)
        try {
            FileOutputStream(pending).use { stream ->
                val out = DataOutputStream(stream)
                out.writeUTF("relay-job-journal-v1")
                out.writeUTF(checkpoint.jobId.toString()); out.writeUTF(checkpoint.kind.name); out.writeUTF(checkpoint.state.name)
                out.writeLong(checkpoint.verifiedBytes); out.writeUTF(checkpoint.resumeState?.name.orEmpty())
                out.flush(); stream.fd.sync()
            }
            Files.move(pending.toPath(),file.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        } finally { pending.delete() }
    }
}
