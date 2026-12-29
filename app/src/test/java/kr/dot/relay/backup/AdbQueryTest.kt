package kr.dot.relay.backup

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException

class AdbQueryTest {
    @Test fun retryStartsANewListWithoutLeakingPartialRows() {
        fun le(n:Int)=ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()
        fun entry(name:String)="DENT".toByteArray()+le(0x81a4)+le(1)+le(2)+le(name.length)+name.toByteArray()
        var tries=0
        val rows=readAdbQuery("list",{}) {
            val response=when(++tries){
                1 -> entry("discard.txt")+"DO".toByteArray()
                2 -> throw SocketTimeoutException()
                else -> entry("verified.txt")+"DONE".toByteArray()+ByteArray(16)
            }
            AdbListProtocol.list(response.inputStream(),ByteArrayOutputStream(),"/")
        }
        assertEquals(3,tries)
        assertEquals("verified.txt",rows.single().name)
    }
    @Test fun retryDoesNotCrossSessionOrCancellation() {
        var tries=0
        assertThrows(SourceChanged::class.java) {
            readAdbQuery("query",{if(tries>0)throw SourceChanged()}){tries++;throw EOFException()}
        }
        assertEquals(1,tries)
        assertThrows(CancellationException::class.java) {
            readAdbQuery("query",{throw CancellationException()}){tries++;1}
        }
        assertEquals(1,tries)
        assertThrows(SourceDenied::class.java) {
            readAdbQuery("query",{}){tries++;throw SourceDenied()}
        }
        assertEquals(2,tries)
    }
    @Test fun persistentFolderErrorIsReportedAndSiblingsSurvive() {
        var attempts=0
        val source=object:AdbReadAccess {
            override fun check() {}
            override fun list(relative:String):List<AdbNode> = when(relative) {
                ""->listOf(AdbNode("bad",0x41ed,0,0),AdbNode("good",0x41ed,0,0))
                "good"->listOf(AdbNode("keep.txt",0x81a4,0,0))
                else ->readAdbQuery("list",{}){attempts++;throw EOFException()}
            }
            override fun stamp(relative:String)=FileStamp(0,0,"1")
            override fun open(relative:String,expected:FileStamp)=byteArrayOf().inputStream()
        }
        val vol=SharedVolume("/","Device",0)
        val selection=mapOf("" to true)
        val result=scanAdbTree(vol,selection,source)
        assertEquals(3,attempts)
        assertEquals("files/tree/Device/good/keep.txt",result.files.single().path)
        assertTrue(result.skips.single().reason.contains("응답 중단"))
        assertFalse(result.completeForIncremental)
        assertFalse(result.directories.any{it.path.endsWith("/bad")})
        assertThrows(AdbQueryInterrupted::class.java){scanAdbTree(vol,mapOf("bad" to true),source)}
    }
}
