package kr.dot.relay

import io.github.muntashirakon.adb.AdbStream
import kr.dot.relay.backup.*
import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicReference

/** Read-only view of a single trusted transport. All user paths are validated before use. */
internal class SharedConnection(
    val target: Device, private val transport: Transport, private val live: () -> Boolean
) {
    val sameDevice get() = target.endpoint.scope != AddressScope.MANUAL_LAN && MetadataScope.probeUid(target.user)?.let { android.os.UserHandle.getUserHandleForUid(it) == android.os.Process.myUserHandle() } == true
    val current get() = live()
    private val stream = AtomicReference<AdbStream?>(null)
    @Volatile var cancelled = false
    fun check() {
        if (cancelled) throw CancellationException()
        if (!live()) throw SourceChanged()
    }
    fun interrupt() { stream.getAndSet(null)?.let { runCatching { it.close() } } }
    private fun run(command: String): String {
        val result = readAdbQuery("ADB 정보 조회", ::check) { transport.run(command) }
        if (result.exit != 0 || result.truncated) throw SourceDenied()
        return result.stdout.trimEnd('\n','\r')
    }
    private fun user() {
        if (run("am get-current-user").trim().toIntOrNull() != target.user) throw SourceChanged()
    }
    private fun q(value: String) = "'" + value.replace("'","'\\''") + "'"
    private fun checkedPath(volume: SharedVolume, relative: String): String {
        if(volume.browseReason(relative)!=null) throw SourceDenied()
        val path = volume.absolute(relative)
        val quoted = q(path)
        if (run("realpath $quoted") != path) throw SourceDenied()
        return quoted
    }
    fun volumes(): List<SharedVolume> {
        user()
        val internal = SharedVolume("/storage/emulated/${target.user}","Internal",target.user)
        val extra = try { run("sm list-volumes public") } catch (_: SourceDenied) { "" }
        val sd = extra.lines().mapNotNull { line ->
            val id = Regex("""^public:\S+\s+mounted\s+([0-9A-Fa-f]{4}-[0-9A-Fa-f]{4})$""")
                .matchEntire(line.trim())?.groupValues?.get(1) ?: return@mapNotNull null
            val volume = SharedVolume("/storage/$id","SD-$id",target.user)
            try {
                val path = checkedPath(volume,"")
                run("test -d $path && test -r $path")
                volume
            } catch (_: SourceDenied) { null }
        }
        return listOf(internal) + sd.distinct()
    }
    private fun start(): AdbStream {
        check()
        val s = transport.openStream("sync:").apply { setIoTimeoutMillis(12000) }
        if (!stream.compareAndSet(null,s)) { s.close(); error("이미 사용 중인 ADB 스트림입니다.") }
        try { check(); return s } catch (e: Exception) { finish(s); throw e }
    }
    private fun finish(s: AdbStream) { if (stream.compareAndSet(s,null)) runCatching { s.close() } }
    fun access(volume: SharedVolume): AdbReadAccess = object : AdbReadAccess {
        override fun check() = this@SharedConnection.check()
        override fun list(relative: String): List<AdbNode> {
            user()
            val path = checkedPath(volume,relative)
            run("p=$path; test -d \"\$p\" && test -r \"\$p\" && test -x \"\$p\"")
            val items = readAdbQuery("폴더 목록", ::check) {
                // Discard incomplete DENT data. Every try owns a fresh Sync channel.
                val s = start()
                try {
                    AdbListProtocol.list(s.openInputStream(),s.openOutputStream(),volume.absolute(relative))
                } finally { finish(s) }
            }
            check()
            // LIST on older adbd can return DONE for an inaccessible directory.
            if (items.isEmpty()) run("ls -A $path >/dev/null")
            return items
        }
        override fun stamp(relative: String): FileStamp {
            val path = checkedPath(volume,relative)
            if(volume.exportReason(relative)!=null) throw SourceDenied()
            val parts = run("p=$path; test -f \"\$p\" && test -r \"\$p\" && stat -c '%s:%Y:%i' \"\$p\"").split(':')
            if (parts.size != 3) throw SourceDenied()
            return FileStamp(parts[0].toLong().also { require(it>=0) },Math.multiplyExact(parts[1].toLong(),1000L),parts[2])
        }
        override fun open(relative: String, expected: FileStamp): InputStream {
            user()
            if (stamp(relative)!=expected) throw SourceDenied()
            val s = start()
            val input = try {
                AdbSharedFileSync.openTreeFile(s.openInputStream(),s.openOutputStream(),volume,relative,expected.length) { finish(s) }
            } catch (e: Exception) { finish(s); throw e }
            return object : FilterInputStream(input) {
                private var done = false
                override fun read(): Int { check(); return super.read() }
                override fun read(buffer: ByteArray, off: Int, len: Int): Int { check(); return super.read(buffer,off,len) }
                override fun close() {
                    if (done) return
                    done = true
                    super.close()
                    if (stamp(relative) != expected) throw SourceDenied()
                }
            }
        }
    }
}
