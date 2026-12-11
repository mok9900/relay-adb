package kr.dot.relay

import java.io.DataInputStream
import java.io.InputStream
import java.io.IOException

data class Endpoint(val host: String, val port: Int) {
    override fun toString() = "$host:$port"
    companion object {
        fun parse(host: String, rawPort: String): Endpoint {
            val pieces = host.trim().split('.')
            require(pieces.size == 4 && pieces.all {
                it.matches(Regex("0|[1-9][0-9]{0,2}")) && (it.toIntOrNull() ?: 256) < 256
            }) { "IPv4 주소를 확인하세요 / Check the IPv4 address." }
            val (a,b) = pieces.map { it.toInt() }
            require(a == 127 || a == 10 || a == 172 && b in 16..31 || a == 192 && b == 168 ||
                a == 169 && b == 254) { "로컬 네트워크 주소만 지원합니다 / Local network only." }
            val port = rawPort.trim().toIntOrNull()
            require(port != null && port in 1..65535) { "포트는 1~65535 / Port must be 1–65535." }
            return Endpoint(pieces.joinToString("."), port)
        }
    }
}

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
            if (id !in 1..3) throw IOException("Missing shell exit status or invalid channel ($id).")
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

data class PackageEntry(val name: String, val system: Boolean, val disabled: Boolean)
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
