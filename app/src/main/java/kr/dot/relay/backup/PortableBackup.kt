package kr.dot.relay.backup

import java.io.*
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Portable backup format v1. Caller owns streams and must supply an exclusively
 * owned private staging directory. Never exposes restored files to the target
 * environment before the complete archive has been authenticated.
 */
object PortableBackup {
    data class Source(val path: String, val length: Long, val open: () -> InputStream)
    data class Entry(val path: String, val length: Long, val sha256: String)
    private val magic = byteArrayOf(82, 76, 89, 66, 75, 80, 1, 0)
    private const val CHUNK = 256 * 1024
    private const val TAG = 16
    private const val MAX_ENTRIES = 100_000
    private const val MAX_PATH_CHARACTERS = 8_000_000
    private const val ITERATIONS = 600_000
    private val random = SecureRandom()

    private fun header(): ByteArray = ByteBuffer.allocate(40)
        .put(magic).putInt(ITERATIONS).putInt(CHUNK)
        .put(ByteArray(16).also(random::nextBytes))
        .put(ByteArray(8).also(random::nextBytes)).array()

    private fun key(password: CharArray, h: ByteArray): ByteArray {
        require(password.size >= 12) { "Recovery password must have at least 12 characters" }
        val spec = PBEKeySpec(password, h.copyOfRange(16, 32), ITERATIONS, 256)
        return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
        finally { spec.clearPassword() }
    }
    private fun frameCipher(mode: Int, key: ByteArray, header: ByteArray, seq: Int, len: Int): Cipher {
        require(seq >= 0 && seq < Int.MAX_VALUE) { "Too many frames" }
        val nonce = ByteBuffer.allocate(12).put(header, 32, 8).putInt(seq).array()
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            updateAAD(header)
            updateAAD(ByteBuffer.allocate(8).putInt(seq).putInt(len).array())
        }
    }
    private class FramesOut(val raw: DataOutputStream, val h: ByteArray, val key: ByteArray) : OutputStream() {
        private val buf = ByteArray(CHUNK)
        private var offset = 0
        private var seq = 0
        override fun write(b: Int) {
            buf[offset++] = b.toByte()
            if (offset == CHUNK) emit(offset)
        }
        override fun write(b: ByteArray, off: Int, len: Int) {
            require(off >= 0 && len >= 0 && off <= b.size - len)
            var p = off
            var left = len
            while (left > 0) {
                val n = minOf(left, CHUNK - offset)
                b.copyInto(buf, offset, p, p + n)
                offset += n; p += n; left -= n
                if (offset == CHUNK) emit(offset)
            }
        }
        private fun emit(n: Int) {
            val encrypted = frameCipher(Cipher.ENCRYPT_MODE, key, h, seq++, n).doFinal(buf, 0, n)
            raw.writeInt(n)
            raw.write(encrypted)
            offset = 0
        }
        fun finish() {
            if (offset > 0) emit(offset)
            emit(0)
            raw.flush()
            buf.fill(0)
        }
    }
    private class FramesIn(val raw: DataInputStream, val h: ByteArray, val key: ByteArray) : InputStream() {
        private var frame = ByteArray(0)
        private var offset = 0
        private var seq = 0
        private var ended = false
        private fun availableFrame(): Boolean {
            if (offset < frame.size) return true
            if (ended) return false
            frame.fill(0)
            val n = raw.readInt()
            require(n in 0..CHUNK) { "Invalid frame length" }
            val cipherText = ByteArray(n + TAG)
            raw.readFully(cipherText)
            frame = frameCipher(Cipher.DECRYPT_MODE, key, h, seq++, n).doFinal(cipherText)
            offset = 0
            if (n == 0) {
                require(raw.read() == -1) { "Trailing archive data" }
                ended = true
                return false
            }
            return true
        }
        override fun read(): Int = if (availableFrame()) frame[offset++].toInt() and 255 else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            require(off >= 0 && len >= 0 && off <= b.size - len)
            if (len == 0) return 0
            if (!availableFrame()) return -1
            val n = minOf(len, frame.size - offset)
            frame.copyInto(b, off, offset, offset+n)
            offset += n
            return n
        }
    }

    private fun validatePath(path: String): String {
        require(path.length in 1..1024 && path.none { it.code < 32 || it == '\\' || it == ':' || it == '\u007f' })
        val components = path.split('/')
        require(components.size <= 32 && components.all { it.isNotEmpty() && it != "." && it != ".." })
        return path
    }
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun transferExactly(input: InputStream, output: OutputStream, bytes: Long): ByteArray {
        require(bytes >= 0)
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var remaining = bytes
        try {
            while (remaining > 0) {
                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (n <= 0) throw EOFException("Truncated entry")
                output.write(buffer, 0, n)
                digest.update(buffer, 0, n)
                remaining -= n
            }
            return digest.digest()
        } finally { buffer.fill(0) }
    }
    fun write(out: OutputStream, password: CharArray, sources: List<Source>): List<Entry> {
        require(sources.size <= MAX_ENTRIES)
        val names = HashSet<String>()
        var pathCharacters = 0L
        sources.forEach {
            require(names.add(validatePath(it.path)) && it.length >= 0)
            pathCharacters += it.path.length
            require(pathCharacters <= MAX_PATH_CHARACTERS) { "Metadata size limit" }
        }
        require(names.none { name -> generateSequence(name.substringBeforeLast('/', "")) {
            it.substringBeforeLast('/', "").takeIf(String::isNotEmpty)
        }.any { it.isNotEmpty() && it in names } }) { "File/directory conflict" }
        val h = header()
        val k = key(password, h)
        try {
            val raw = DataOutputStream(out)
            raw.write(h)
            val frames = FramesOut(raw, h, k)
            val payload = DataOutputStream(frames)
            payload.writeInt(sources.size)
            val result = sources.map { source ->
                payload.writeUTF(source.path)
                payload.writeLong(source.length)
                val hash = source.open().use {
                    val digest = transferExactly(it, payload, source.length)
                    require(it.read() == -1) { "Source changed during backup" }
                    digest
                }
                payload.write(hash)
                Entry(source.path, source.length, hex(hash))
            }
            frames.finish()
            return result
        } finally { k.fill(0) }
    }

    fun verify(input: InputStream, password: CharArray, maxTotalBytes: Long): List<Entry> =
        parse(input, password, maxTotalBytes) { _, payload, length ->
            transferExactly(payload, object : OutputStream() {
                override fun write(b: Int) {}
                override fun write(b: ByteArray, off: Int, len: Int) {}
            }, length)
        }

    fun restore(input: InputStream, password: CharArray, emptyStagingDir: File, maxTotalBytes: Long): List<Entry> {
        require(emptyStagingDir.isDirectory && !Files.isSymbolicLink(emptyStagingDir.toPath()) &&
            emptyStagingDir.list()?.isEmpty() == true) { "Private staging directory must be empty" }
        val root = emptyStagingDir.canonicalFile
        return try {
            parse(input, password, maxTotalBytes) { name, payload, length ->
                val target = File(root, name).canonicalFile
                require(target.path.startsWith(root.path + File.separator)) { "Path escapes staging" }
                require(target.parentFile.isDirectory || target.parentFile.mkdirs()) { "Cannot create directory" }
                require(target.createNewFile()) { "Entry collision" }
                FileOutputStream(target).use { transferExactly(payload, it, length) }
            }
        } catch (e: Exception) {
            // Only delete files within this exclusively owned, initially empty staging directory.
            root.listFiles()?.forEach { it.deleteRecursively() }
            throw e
        }
    }

    private fun parse(
        input: InputStream, password: CharArray, maxTotalBytes: Long,
        consume: (String, InputStream, Long) -> ByteArray
    ): List<Entry> {
        require(maxTotalBytes >= 0)
        val raw = DataInputStream(input)
        val h = ByteArray(40).also(raw::readFully)
        val fields = ByteBuffer.wrap(h)
        require(h.copyOfRange(0, 8).contentEquals(magic) && fields.getInt(8) == ITERATIONS &&
            fields.getInt(12) == CHUNK) { "Unsupported package format" }
        val k = key(password, h)
        try {
            val payload = DataInputStream(FramesIn(raw, h, k))
            val count = payload.readInt()
            require(count in 0..MAX_ENTRIES)
            val names = HashSet<String>()
            val directories = HashSet<String>()
            var used = 0L
            var pathCharacters = 0L
            val result = ArrayList<Entry>()
            repeat(count) {
                val name = validatePath(payload.readUTF())
                pathCharacters += name.length
                require(pathCharacters <= MAX_PATH_CHARACTERS) { "Metadata size limit" }
                require(names.add(name) && name !in directories) { "Entry collision" }
                var parent = name.substringBeforeLast('/', "")
                while (parent.isNotEmpty()) {
                    require(parent !in names) { "File/directory conflict" }
                    directories.add(parent)
                    parent = parent.substringBeforeLast('/', "")
                }
                val length = payload.readLong()
                require(length >= 0 && length <= maxTotalBytes - used) { "Restore size exceeds approved limit" }
                used += length
                val hash = consume(name, payload, length)
                val expected = ByteArray(32).also(payload::readFully)
                require(MessageDigest.isEqual(hash, expected)) { "Entry checksum mismatch" }
                result += Entry(name, length, hex(hash))
            }
            require(payload.read() == -1) { "Unexpected payload data" }
            return result
        } finally { k.fill(0) }
    }
}
