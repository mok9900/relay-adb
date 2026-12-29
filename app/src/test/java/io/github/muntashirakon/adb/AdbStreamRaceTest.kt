package io.github.muntashirakon.adb

import kr.dot.relay.ShellResult
import kr.dot.relay.ShellV2
import kr.dot.relay.backup.AdbListProtocol
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.FilterInputStream
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Incoming packet paths only. No socket or pairing material is needed. */
class AdbStreamRaceTest {
    private fun stream()=AdbStream(null,1)
    private fun le(n:Int)=ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()
    private fun packet(id:Int,data:ByteArray)=byteArrayOf(id.toByte())+le(data.size)+data

    private fun closeDuringRead(stream:AdbStream,at:Int)=object:FilterInputStream(stream.openInputStream()) {
        var remaining=at
        fun after(n:Int) {
            if(n>0 && remaining>0) {
                remaining-=n
                if(remaining==0)stream.notifyClose(true)
            }
        }
        override fun read()=super.read().also{if(it>=0)after(1)}
        override fun read(b:ByteArray,o:Int,n:Int):Int {
            return super.read(b,o,if(remaining>0) minOf(remaining,n) else n).also(::after)
        }
    }

    @Test(timeout=5000) fun shellCloseAtEveryBytePreservesCompleteReply() {
        val data=packet(1,"한글 파일 0\n".toByteArray())+packet(2,"warn".toByteArray())+packet(3,byteArrayOf(-1))
        for(at in 1..data.size) {
            val s=stream()
            s.addPayload(data)
            val input=closeDuringRead(s,at)
            assertEquals(ShellResult("한글 파일 0\n","warn",255,false),ShellV2.read(input))
            assertEquals(-1,input.read())
        }
    }

    @Test(timeout=5000) fun peerCloseDoesNotDiscardSyncTrailer() {
        val name="사진 1.jpg".toByteArray()
        val data="DENT".toByteArray()+le(0x81a4)+le(700)+le(1)+le(name.size)+name+"DONE".toByteArray()+ByteArray(16)
        for(at in 1..data.size) {
            val s=stream()
            s.addPayload(data)
            val input=closeDuringRead(s,at)
            val row=AdbListProtocol.list(input,ByteArrayOutputStream(),"/").single()
            assertEquals("사진 1.jpg",row.name)
            assertEquals(700L,row.size)
            assertEquals(-1,input.read())
        }
    }

    @Test(timeout=3000) fun pendingCloseDrainsAllPacketsThenReturnsEofWithoutWaiting() {
        val s=stream()
        s.addPayload(byteArrayOf())
        s.addPayload(byteArrayOf(-1,0,1))
        s.addPayload(byteArrayOf(2,3))
        s.notifyClose(true)
        val input=s.openInputStream()
        assertFalse(s.isClosed)
        assertEquals(255,input.read())
        assertArrayEquals(byteArrayOf(0,1,2,3),input.readBytes())
        assertEquals(-1,input.read())
        assertEquals(0,input.read(ByteArray(0)))
        assertTrue(s.isClosed)
    }

    @Test(timeout=3000) fun truncatedShellFailsEvenWithQueuedBytes() {
        val s=stream()
        s.addPayload(packet(1,"partial".toByteArray())+byteArrayOf(3,1,0))
        s.notifyClose(true)
        assertThrows(EOFException::class.java){ShellV2.read(s.openInputStream())}
    }

    @Test(timeout=3000) fun earlyOpenReplyAndCloseCannotLoseWakeup() {
        val s=stream()
        s.readyForWrite()
        s.addPayload(byteArrayOf(12))
        s.notifyClose(true)
        s.awaitOpen(50)
        assertEquals(12,s.openInputStream().read())
        val rejected=stream()
        rejected.notifyClose(true)
        assertThrows(ConnectException::class.java){rejected.awaitOpen(50)}
    }

    @Test(timeout=3000) fun stalledOpenAndSyncReadAreBounded() {
        val s=stream()
        assertThrows(SocketTimeoutException::class.java){s.awaitOpen(20)}
        s.setIoTimeoutMillis(20)
        assertThrows(SocketTimeoutException::class.java){s.openInputStream().read()}
    }
}
