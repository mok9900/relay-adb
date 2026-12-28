package kr.dot.relay.backup

import java.io.File
import java.io.InputStream
import java.util.UUID

/** Never grant a URI to the caller's source document or to the restore staging area. */
internal class BackupShareStore(cache: File) {
    private val root = File(cache, "relay-share")
    companion object {
        const val TTL = 24 * 60 * 60 * 1000L
        private const val RESERVE = 32L * 1024 * 1024
        private val issued = Regex("""relay-[a-f0-9-]{36}\.(relayenv|relaybackup|part)""")
    }

    fun clean(now: Long = System.currentTimeMillis()) {
        root.listFiles()?.filter { issued.matches(it.name) && now - it.lastModified() >= TTL }
            ?.forEach { it.delete() }
    }

    /** Caller closes the stream. A provider may omit its size or replace a document mid-read.
     * Verify only our immutable copy, then publish it with an unguessable name. */
    fun prepare(source: InputStream, password: CharArray, checkActive: () -> Unit = {}): File {
        check(root.isDirectory || root.mkdirs())
        clean()
        val name = "relay-" + UUID.randomUUID()
        val tmp = File(root, "$name.part")
        var published: File? = null
        var complete = false
        try {
            val budget = root.usableSpace - RESERVE
            tmp.outputStream().buffered().use { out ->
                val buffer = ByteArray(128 * 1024)
                var written = 0L
                while (true) {
                    checkActive()
                    val n = source.read(buffer)
                    if (n < 0) break
                    require(n > 0 && n <= budget - written) { "Invalid stream or insufficient space" }
                    out.write(buffer, 0, n)
                    written += n
                }
            }
            checkActive()
            val entries = tmp.inputStream().use { PortableBackup.verify(it, password, Long.MAX_VALUE) }
            val full = entries.any { it.path == "manifest.json" }
            val delta = entries.any { it.path == "relay-incremental/index.bin" }
            require(full xor delta) { "Unrecognized Relay archive" }
            checkActive()
            val file = File(root, name + if (delta) ".relaybackup" else ".relayenv")
            published = file
            check(tmp.renameTo(file))
            checkActive()
            complete = true
            return file
        } finally {
            tmp.delete()
            if (!complete) published?.delete()
        }
    }
}
