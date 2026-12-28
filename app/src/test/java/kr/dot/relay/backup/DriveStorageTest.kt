package kr.dot.relay.backup

import java.io.File
import java.net.URI
import org.junit.Assert.*
import org.junit.Test

class DriveStorageTest {
    @Test fun strictEndpointAndIds() {
        DriveProtocol.validateUri(URI("https://www.googleapis.com/drive/v3/files"))
        for (u in listOf("http://www.googleapis.com/drive/v3/files","https://evil.test/drive/v3/files","https://www.googleapis.com@evil.test/drive/v3/files","https://www.googleapis.com/drive/v3/../../x"))
            try { DriveProtocol.validateUri(URI(u)); fail(u) } catch (_: IllegalArgumentException) {}
        try { DriveProtocol.id("../unsafe"); fail() } catch (_: IllegalArgumentException) {}
    }
    @Test fun rangesAreBounded() {
        assertEquals(0L,DriveProtocol.acknowledged(null,100))
        assertEquals(50L,DriveProtocol.acknowledged("bytes=0-49",100))
        try { DriveProtocol.acknowledged("bytes=0-100",100); fail() } catch (_: java.io.IOException) {}
        try { DriveProtocol.validateDownloadRange("bytes 1-3/10",0,2,10,3); fail() } catch (_: java.io.IOException) {}
    }
    @Test fun uploadResumesServerOffset() {
        val file = File.createTempFile("fixture",".relaybackup")
        try {
            file.writeBytes(ByteArray(DriveProtocol.CHUNK+12) { (it%251).toByte() })
            val a = DriveEncryptedArtifact.verify(file) { assertEquals(DriveProtocol.CHUNK+12L,it.length()) }
            val session = DriveUploadSession(URI("https://www.googleapis.com/upload/drive/v3/files?upload_id=fixture"),"acct","folder",a.bytes,a.sha256)
            val stages = mutableListOf<String>()
            val http = DriveHttp { method, _, headers, body ->
                assertEquals("PUT",method)
                val range = headers.getValue("Content-Range"); stages += range
                when(stages.size) {
                    1 -> { assertEquals(0,body!!.size); DriveResponse(308,mapOf("Range" to "bytes=0-"+(DriveProtocol.CHUNK-1)),ByteArray(0)) }
                    else -> { assertEquals(12,body!!.size); DriveResponse(200,emptyMap(),ByteArray(0)) }
                }
            }
            assertEquals(200,DriveStorageProvider({"synthetic-token"},http,{"acct"}).upload(session,a).status)
            assertEquals(listOf("bytes */"+a.bytes,"bytes "+DriveProtocol.CHUNK+"-"+(a.bytes-1)+"/"+a.bytes),stages)
        } finally { file.delete() }
    }
    @Test fun downloadResumesAndVerifiesHash() {
        val src = File.createTempFile("source",".relaybackup")
        val stage = File.createTempFile("partial",".relaybackup")
        try {
            val data = ByteArray(12) { it.toByte() }; src.writeBytes(data); stage.writeBytes(data.copyOfRange(0,4))
            val p = DriveStorageProvider({"fake"},DriveHttp { method,uri,headers,_ ->
                assertEquals("GET",method); assertTrue(uri.toString().contains("alt=media"))
                assertEquals("bytes=4-11",headers["Range"])
                DriveResponse(206,mapOf("Content-Range" to "bytes 4-11/12"),data.copyOfRange(4,12))
            })
            p.download("fixture",stage,12,DriveProtocol.sha256(src))
            assertArrayEquals(data,stage.readBytes())
            try { p.download("fixture",stage,12,"0".repeat(64)); fail() } catch (_: java.io.IOException) {}
        } finally { src.delete();stage.delete() }
    }
    @Test fun expiredAuthorizationAndIntegrityReject() {
        val file = File.createTempFile("fixture",".relayenv")
        try {
            file.writeBytes(byteArrayOf(1,2,3))
            val a = DriveEncryptedArtifact.verify(file) {}
            file.writeBytes(byteArrayOf(1,2,4))
            try { a.checkUnchanged(); fail() } catch (_: IllegalStateException) {}
            val stage = File.createTempFile("partial",".relayenv")
            try {
                val p = DriveStorageProvider({"fake"},DriveHttp { _,_,_,_ -> DriveResponse(401,emptyMap(),ByteArray(0)) })
                try { p.download("fixture",stage,3,a.sha256); fail() } catch (_: DriveAuthorizationRequired) {}
                assertEquals(0L,stage.length())
            } finally { stage.delete() }
        } finally { file.delete() }
    }
}
