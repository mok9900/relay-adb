package kr.dot.relay.backup

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.Normalizer
import java.util.Locale

/** A lexical allowlist, not proof of a remote inode or harmless file contents. */
object SharedFilePathPolicy {
    private val folders = setOf("DCIM", "Pictures", "Movies", "Music", "Documents", "Download",
        "Recordings", "Podcasts", "Audiobooks", "Ringtones", "Notifications", "Alarms")
    private val extensions = setOf(
        "jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp", "tiff", "dng",
        "mp4", "m4v", "mov", "webm", "mkv", "avi", "3gp",
        "mp3", "wav", "m4a", "aac", "ogg", "opus", "flac", "amr",
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp", "txt"
    )
    private val sensitive = Regex("credential|password|passphrase|passwd|keystore|keychain|private.?key|token|cookie|session|auth|secret|recovery|login|backup|암호|비밀번호|인증|토큰|쿠키|보안키|복구키", RegexOption.IGNORE_CASE)
    private val unsafeChars = setOf('\\', ':', ';', '`', '$', '|', '&', '<', '>', '"', '\'', '*', '?', '%')

    /** Call only after the trusted current device resolves a user-selected regular file.
     * Reject aliases, hidden files and unsupported types. User must approve file contents.
     */
    fun requireAllowed(canonicalPath: String, userId: Int) {
        require(userId >= 0)
        require(canonicalPath.toByteArray(Charsets.UTF_8).size in 1..1024)
        require(canonicalPath.startsWith("/storage/emulated/$userId/"))
        require(canonicalPath.none { Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt() || it in unsafeChars })
        val parts = canonicalPath.removePrefix("/storage/emulated/$userId/").split('/')
        require(parts.size in 2..29 && parts.first() in folders)
        require(parts.all { part ->
            val normalized = Normalizer.normalize(part, Normalizer.Form.NFKC)
            normalized.isNotBlank() && normalized == normalized.trim() && !normalized.startsWith(".") &&
                !normalized.endsWith(".") && normalized.none { it == '/' || it in unsafeChars || Character.isISOControl(it) } &&
                !sensitive.containsMatchIn(normalized)
        }) { "Private, hidden or ambiguous path is excluded" }
        require(parts.last().substringAfterLast('.', "").lowercase(Locale.ROOT) in extensions) {
            "File type excluded from shared file transfer"
        }
    }
}

/** Legacy AOSP sync: RECV only, one explicitly approved remote regular file per stream. */
object AdbSharedFileSync {
    private const val MAX_DATA = 64 * 1024

    /**
     * Caller's trusted ADB session must resolve and stat the selected file immediately before
     * opening sync:. Do not use shell aliases or recursive discovery. Returned stream requires
     * exact expected byte count AND a complete DONE response before EOF. onClose should close
     * the actual ADB stream even on error; it runs once on close. On error discard partial output.
     */
    fun openReceive(
        input: InputStream, commands: OutputStream, canonicalPath: String, userId: Int,
        declaredBytes: Long, onClose: () -> Unit = { try { input.close() } finally { commands.close() } }
    ): InputStream {
        try {
            SharedFilePathPolicy.requireAllowed(canonicalPath, userId)
        } catch (e: Exception) { runCatching(onClose); throw e }
        return receiveChecked(input, commands, canonicalPath, declaredBytes, onClose)
    }

    internal fun openTreeFile(input: InputStream, commands: OutputStream, volume: SharedVolume,
                              relative: String, length: Long, close: () -> Unit): InputStream {
        val path = volume.absolute(relative)
        val node = AdbNode(relative.substringAfterLast('/'),0x8000,length,0)
        require(node.exclusion == null && volume.exportReason(relative)==null)
        return receiveChecked(input, commands, path, length, close)
    }

    private fun receiveChecked(input: InputStream, commands: OutputStream, canonicalPath: String,
                               declaredBytes: Long, onClose: () -> Unit): InputStream {
        try {
            require(declaredBytes >= 0)
            val path = canonicalPath.toByteArray(Charsets.UTF_8)
            commands.write("RECV".toByteArray(Charsets.US_ASCII))
            val length = path.size
            commands.write(byteArrayOf(length.toByte(), (length ushr 8).toByte(), (length ushr 16).toByte(), (length ushr 24).toByte()))
            commands.write(path)
            commands.flush()
            return ReceiveStream(DataInputStream(input), declaredBytes, onClose)
        } catch (e: Exception) {
            runCatching(onClose)
            throw e
        }
    }

    fun receive(
        input: InputStream, commands: OutputStream, sink: OutputStream,
        canonicalPath: String, userId: Int, declaredBytes: Long
    ): Long = openReceive(input, commands, canonicalPath, userId, declaredBytes).use {
        it.copyTo(sink, MAX_DATA).also { n -> check(n == declaredBytes) }
    }

    private class ReceiveStream(
        private val input: DataInputStream, private val expected: Long, private val closeAction: () -> Unit
    ) : InputStream() {
        private val header = ByteArray(8)
        private val one = ByteArray(1)
        private var remaining = expected
        private var packetRemaining = 0
        private var ended = false
        private var closed = false
        private var failed = false

        private fun nextPacket(): Boolean {
            if (ended) return false
            if (packetRemaining > 0) return true
            input.readFully(header)
            val tag = String(header, 0, 4, Charsets.US_ASCII)
            var size = 0L
            repeat(4) { i -> size = size or ((header[4 + i].toLong() and 255L) shl (i * 8)) }
            when (tag) {
                "DATA" -> {
                    if (size !in 1L..MAX_DATA.toLong() || size > remaining)
                        throw IOException("Invalid ADB sync DATA length")
                    packetRemaining = size.toInt()
                    return true
                }
                "DONE" -> {
                    if (remaining != 0L || size != 0L) throw IOException("Unexpected ADB sync DONE")
                    ended = true
                    return false
                }
                "FAIL" -> {
                    if (size > MAX_DATA) throw IOException("Invalid ADB sync FAIL length")
                    // Never copy or log the remote error text (it can contain private paths).
                    val discard = ByteArray(size.toInt())
                    try { input.readFully(discard) } finally { discard.fill(0) }
                    throw IOException("ADB sync rejected selected file")
                }
                else -> throw IOException("Unexpected ADB sync response")
            }
        }

        override fun read(): Int = if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 255
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            require(offset >= 0 && length >= 0 && offset <= buffer.size - length)
            if (closed || failed) throw IOException("ADB sync stream unavailable")
            if (length == 0) return 0
            return try {
                if (!nextPacket()) -1 else {
                    val n = minOf(length, packetRemaining)
                    input.readFully(buffer, offset, n)
                    packetRemaining -= n
                    remaining -= n
                    n
                }
            } catch (e: Exception) {
                failed = true
                throw e
            }
        }
        override fun close() {
            if (!closed) {
                closed = true
                one.fill(0)
                closeAction()
            }
        }
    }
}
