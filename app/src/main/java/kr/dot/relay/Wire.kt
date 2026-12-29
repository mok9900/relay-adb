package kr.dot.relay

import java.io.DataInputStream
import java.io.InputStream
import java.io.IOException

data class ShellResult(val stdout: String, val stderr: String, val exit: Int, val truncated: Boolean)

object ShellV2 {
    fun read(stream: InputStream, cap: Int = 512 * 1024): ShellResult {
        require(cap >= 0)
        val input = DataInputStream(stream)
        val outs = listOf(java.io.ByteArrayOutputStream(), java.io.ByteArrayOutputStream())
        val buf = ByteArray(8192)
        var truncated = false
        while (true) {
            val id = input.read()
            if (id < 0) throw java.io.EOFException("Missing shell exit status.")
            if (id !in 1..3) throw IOException("Invalid shell channel ($id).")
            val count = Integer.reverseBytes(input.readInt())
            if (count < 0 || count > 16 * 1024 * 1024) throw IOException("Invalid shell frame size.")
            if (id == 3) {
                if (count != 1) throw IOException("Invalid shell exit frame.")
                return ShellResult(outs[0].toString("UTF-8"), outs[1].toString("UTF-8"),
                    input.readUnsignedByte(), truncated)
            }
            var left = count
            val dest = outs[id - 1]
            while (left > 0) {
                val chunk = minOf(left, buf.size)
                input.readFully(buf, 0, chunk)
                val keep = minOf(chunk, cap - dest.size())
                dest.write(buf, 0, keep)
                truncated = truncated || keep != chunk
                left -= chunk
            }
        }
    }
}

data class PackageEntry(val name: String, val system: Boolean, val disabled: Boolean, val installed: Boolean = true)
object PackageOps {
    private val namePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*){0,32}")
    fun parse(result: String): Set<String> =
        result.lineSequence().map { it.trim() }.filter { it.startsWith("package:") }
            .map { it.substringAfter(':') }.filter { valid(it) }.toSet()
    fun valid(name: String) = name.length <= 255 && name.matches(namePattern)
    fun setEnabled(user: Int, name: String, enable: Boolean): String {
        require(user >= 0 && valid(name))
        return "pm ${if (enable) "enable" else "disable-user"} --user $user '$name'"
    }
}
