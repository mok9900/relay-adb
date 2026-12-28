package kr.dot.relay.backup

import java.io.*
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID

/**
 * Incremental archives contain encrypted manifest + changed data, not an unencrypted hash catalog.
 * All files must come from the caller's explicitly approved complete scan. This module never
 * opens arbitrary source paths or deletes anything from the source/target environment.
 */
object IncrementalArchive {
    data class ApprovedSource(val source: PortableBackup.Source, val modifiedMillis: Long)
    class RestorePoint internal constructor(val index: BackupIndex)
    private const val MANIFEST = "relay-incremental/index.bin"
    private const val PREFIX = "files/"
    private const val MAX_RECORDS = 99_999
    private const val MAX_MANIFEST_BYTES = 32 * 1024 * 1024
    private const val MAX_PATH_CHARS = 7_500_000

    private fun path(value: String): String {
        require(value.length in 1..(1024-PREFIX.length) && value.split('/').size <= 31)
        // Reuse index path validation.
        BackupIndexEntry(value,0,0,"0".repeat(64))
        return value
    }
    private fun sumBounded(left: Long, right: Long, maximum: Long): Long {
        require(right >= 0 && right <= maximum-left) { "Approved data budget exceeded" }
        return left+right
    }
    private fun hash(input: InputStream, expected: Long, output: OutputStream? = null): String {
        require(expected >= 0)
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64*1024)
        var remaining = expected
        try {
            while (remaining > 0) {
                val n = input.read(buf,0,minOf(remaining,buf.size.toLong()).toInt())
                if (n <= 0) throw EOFException("Source size changed")
                output?.write(buf,0,n); md.update(buf,0,n); remaining -= n
            }
            require(input.read() == -1) { "Source size changed" }
            return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        } finally { buf.fill(0) }
    }

    /** Caller must discard the destination if this function throws. Use an unpublished temp file/document.
     * Files are hashed even when timestamp/size match the previous index. For a coherent filesystem snapshot,
     * use a stable source (provider export or snapshot); this is not an OS-wide atomic snapshot. */
    fun write(out: OutputStream, password: CharArray, scopeId: UUID,
        approvedSources: List<ApprovedSource>, completeScan: Boolean,
        base: RestorePoint? = null): BackupIndex {
        require(completeScan) { "Incomplete scan cannot become an incremental restoration point" }
        require(base == null || base.index.scopeId == scopeId)
        require(approvedSources.size <= MAX_RECORDS)
        var pathChars = 0
        val sourceMap = LinkedHashMap<String,ApprovedSource>()
        approvedSources.forEach {
            val name = path(it.source.path)
            pathChars += name.length
            require(pathChars <= MAX_PATH_CHARS && it.modifiedMillis >= 0 && it.source.length >= 0)
            require(sourceMap.put(name,it) == null) { "Duplicate source path" }
        }
        val entries = sourceMap.values.map { item ->
            val s = item.source
            BackupIndexEntry(s.path,s.length,item.modifiedMillis,s.open().use { hash(it,s.length) })
        }
        val current = BackupIndex(UUID.randomUUID(),scopeId,entries)
        val delta = IncrementalIndex.delta(base?.index,current,completeScan)
        val manifest = encode(delta)
        val payload = mutableListOf(PortableBackup.Source(MANIFEST,manifest.size.toLong()) { manifest.inputStream() })
        delta.upserts.forEach { e ->
            val s = sourceMap.getValue(e.path).source
            payload += PortableBackup.Source(PREFIX+e.path,s.length,s.open)
        }
        val written = PortableBackup.write(out,password,payload).associateBy { it.path }
        delta.upserts.forEach { e ->
            val entry = written[PREFIX+e.path]
            require(entry != null && entry.sha256 == e.sha256 && entry.length == e.size) { "Source changed during archive creation" }
        }
        // Unchanged sources are not in this archive. Verify once more before committing the new restore point.
        val changed = delta.upserts.map { it.path }.toSet()
        current.entries.filter { it.path !in changed }.forEach { e ->
            val s = sourceMap.getValue(e.path).source
            require(s.open().use { hash(it,s.length) } == e.sha256) { "Unchanged source modified during backup" }
        }
        return current
    }

    /**
     * Authenticate a complete chain in base->leaf order, then copy exact resolved files to an empty,
     * private staging directory. The scratch and output directories must be separate, exclusively owned,
     * and empty. maxTotalBytes bounds sum of all decrypted archive bytes plus final materialization.
     * No partial restore is published. Caller must separately approve export/install to real target.
     */
    fun restoreChain(archives: List<() -> InputStream>, password: CharArray, scratchDir: File,
        outputDir: File, maxTotalBytes: Long): RestorePoint {
        require(archives.isNotEmpty() && maxTotalBytes >= 0)
        require(emptyOwned(scratchDir) && emptyOwned(outputDir))
        val scratch = scratchDir.canonicalFile
        val output = outputDir.canonicalFile
        require(scratch != output && !scratch.path.startsWith(output.path+File.separator) &&
            !output.path.startsWith(scratch.path+File.separator))
        val deltas = linkedMapOf<UUID,BackupDelta>()
        val locations = linkedMapOf<String,File>()
        var budgetUsed = 0L
        try {
            var parent: BackupDelta? = null
            archives.forEachIndexed { idx, opener ->
                val part = File(scratch,"part-"+idx)
                require(part.mkdir())
                val records = opener().use { PortableBackup.restore(it,password,part,maxTotalBytes-budgetUsed) }
                records.forEach { budgetUsed = sumBounded(budgetUsed,it.length,maxTotalBytes) }
                val manifestRecord = records.singleOrNull { it.path == MANIFEST } ?: error("Missing incremental index")
                require(manifestRecord.length in 1L..MAX_MANIFEST_BYTES.toLong()) { "Manifest size limit" }
                val delta = File(part,MANIFEST).inputStream().use { decode(it) }
                require(delta.parentId == parent?.id && delta.parentDigest == parent?.resultDigest) { "Invalid archive sequence" }
                require(deltas.put(delta.id,delta) == null) { "Duplicate restoration point" }
                val payload = records.filter { it.path != MANIFEST }.associateBy { it.path }
                require(payload.size == delta.upserts.size) { "Unexpected or missing payload" }
                delta.upserts.forEach { e ->
                    val record = payload[PREFIX+e.path]
                    require(record != null && record.sha256 == e.sha256 && record.length == e.size) { "Payload does not match encrypted index" }
                    locations[e.path] = File(part,PREFIX+e.path)
                }
                delta.removed.forEach { locations.remove(it) } // virtual tombstones only
                parent = delta
            }
            val index = IncrementalIndex.resolve(requireNotNull(parent).id,deltas)
            require(locations.keys == index.entries.map { it.path }.toSet()) { "Resolved location mismatch" }
            index.entries.forEach { budgetUsed = sumBounded(budgetUsed,it.size,maxTotalBytes) }
            index.entries.forEach { e ->
                val target = File(output,path(e.path)).canonicalFile
                require(target.path.startsWith(output.path+File.separator))
                require(target.parentFile.isDirectory || target.parentFile.mkdirs())
                require(target.createNewFile())
                val digest = locations.getValue(e.path).inputStream().use { stream ->
                    target.outputStream().use { dest -> hash(stream,e.size,dest) }
                }
                require(digest == e.sha256) { "Restored file hash mismatch" }
                require(target.setLastModified(e.modifiedMillis)) { "Cannot restore timestamp" }
                require(target.inputStream().use { hash(it,e.size) } == e.sha256) { "Staged file verification failed" }
            }
            return RestorePoint(index)
        } catch (e: Exception) {
            clearOwned(output)
            throw e
        } finally { clearOwned(scratch) }
    }

    private fun emptyOwned(dir: File): Boolean =
        dir.isDirectory && !Files.isSymbolicLink(dir.toPath()) && dir.list()?.isEmpty() == true
    private fun clearOwned(dir: File) {
        // Only caller-owned initially empty dirs may ever be passed here.
        dir.listFiles()?.forEach { it.deleteRecursively() }
    }

    private fun encode(delta: BackupDelta): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeUTF("relay-incremental-manifest-v1")
            out.writeUTF(delta.id.toString()); out.writeUTF(delta.scopeId.toString())
            out.writeUTF(delta.parentId?.toString().orEmpty()); out.writeUTF(delta.parentDigest.orEmpty())
            out.writeUTF(delta.resultDigest)
            out.writeInt(delta.upserts.size); delta.upserts.sortedBy { it.path }.forEach {
                out.writeUTF(path(it.path)); out.writeLong(it.size); out.writeLong(it.modifiedMillis); out.writeUTF(it.sha256)
            }
            out.writeInt(delta.removed.size); delta.removed.sorted().forEach { out.writeUTF(path(it)) }
        }
        require(bytes.size() <= MAX_MANIFEST_BYTES) { "Manifest size limit" }
        return bytes.toByteArray()
    }

    private fun decode(input: InputStream): BackupDelta = DataInputStream(input).use { reader ->
        require(reader.readUTF() == "relay-incremental-manifest-v1")
        val id = UUID.fromString(reader.readUTF()); val scope = UUID.fromString(reader.readUTF())
        val parent = reader.readUTF().takeIf { it.isNotEmpty() }?.let(UUID::fromString)
        val parentHash = reader.readUTF().takeIf { it.isNotEmpty() }
        val digest = reader.readUTF()
        var pathChars = 0
        fun count() = reader.readInt().also { require(it in 0..MAX_RECORDS) }
        fun name() = path(reader.readUTF()).also { pathChars += it.length; require(pathChars <= MAX_PATH_CHARS) }
        val upserts = List(count()) { BackupIndexEntry(name(),reader.readLong(),reader.readLong(),reader.readUTF()) }
        val removed = linkedSetOf<String>()
        repeat(count()) { require(removed.add(name())) }
        require(reader.read() == -1)
        BackupDelta(id,scope,parent,parentHash,upserts,removed,digest)
    }
}
