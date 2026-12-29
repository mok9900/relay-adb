package kr.dot.relay.backup

import java.io.DataInputStream
import java.io.InputStream
import java.net.Socket
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Integration test is restricted to the disposable Android emulator created by the UI job. */
class EmulatorAdbSyncTest {
    private val serial="emulator-5562"
    private fun shell(script:String):String {
        val proc=ProcessBuilder("adb","-s",serial,"shell","-T",script).redirectErrorStream(true).start()
        try {
            check(proc.waitFor(15,TimeUnit.SECONDS))
            check(proc.exitValue()==0) { "Emulator command failed ($script)" }
            return proc.inputStream.bufferedReader().readText().trimEnd()
        } finally { proc.destroy() }
    }
    private fun connect():Socket {
        val socket=Socket()
        try {
            socket.connect(InetSocketAddress("127.0.0.1",5037),5000)
            socket.soTimeout=15000
            val input=DataInputStream(socket.getInputStream())
            val output=socket.getOutputStream()
            for(cmd in listOf("host:transport:$serial","sync:")){
                output.write(("%04x".format(cmd.length)+cmd).toByteArray());output.flush()
                val status=ByteArray(4);input.readFully(status)
                assertEquals("OKAY",String(status))
            }
            return socket
        } catch(t:Throwable) { socket.close();throw t }
    }
    @Test fun realRootMountAndBinaryFolderRoundTrip() {
        assumeTrue(System.getenv("RELAY_QA_SYNC")=="ci-emulator" && System.getenv("GITHUB_ACTIONS")=="true")
        assertEquals("1",shell("getprop ro.kernel.qemu"))
        val user=shell("am get-current-user").toInt()
        val root=SharedVolume("/","Device",user)
        val home="storage/emulated/$user"
        val folder="$home/Download/qa-${UUID.randomUUID()}"
        val name="한글 file.txt"
        shell("mkdir -p '/$folder/empty' && printf relay > '/$folder/$name'")
        val access=object:AdbReadAccess {
            override fun check() {}
            override fun list(relative:String):List<AdbNode> {
                val path=root.absolute(relative)
                assertEquals(path,shell("realpath '$path'"))
                shell("p='$path'; test -d \"\$p\" && test -r \"\$p\" && test -x \"\$p\"")
                return connect().use{AdbListProtocol.list(it.getInputStream(),it.getOutputStream(),path)}
            }
            override fun stamp(relative:String):FileStamp {
                val parts=shell("stat -c '%s:%Y:%i' '/$relative'").split(':')
                return FileStamp(parts[0].toLong(),parts[1].toLong()*1000,parts[2])
            }
            override fun open(relative:String,expected:FileStamp):InputStream {
                val connection=connect()
                return AdbSharedFileSync.openTreeFile(connection.getInputStream(),connection.getOutputStream(),
                    root,relative,expected.length){connection.close()}
            }
        }
        assertTrue(access.list("").any { it.name=="storage" && it.directory })
        assertTrue(access.list(home).any { it.name=="Download" && it.directory })
        val scan=scanAdbTree(root,mapOf(folder to true),access)
        assertTrue(scan.skips.isEmpty())
        assertTrue(scan.directories.any{it.observedEmpty==true && it.path.endsWith("/empty")})
        assertEquals("relay",scan.files.single().open().bufferedReader().use{it.readText()})
    }
}
