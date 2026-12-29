package kr.dot.relay.backup

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream

class AdbTreeTest {
    private val root = SharedVolume("/", "Device", 10)
    private fun dir(name:String)=AdbNode(name,0x41ed,0,0)
    private fun file(name:String)=AdbNode(name,0x81a4,5,0)
    private open class Access(val source:Map<String,List<AdbNode>>):AdbReadAccess {
        override fun list(relative:String)=source[relative] ?: throw SourceDenied()
        override fun stamp(relative:String)=FileStamp(if(relative.endsWith("large.mp4")) 4294967301L else 0L,1234L,"24")
        override fun open(relative:String,expected:FileStamp):InputStream=byteArrayOf().inputStream()
        override fun check() {}
    }
    @Test fun binaryListingUsesExactNamesAndRejectsTruncation() {
        val bytes=ByteArrayOutputStream()
        val data=DataOutputStream(bytes)
        val name="내 사진  😀.png"
        fun n(x:Int)=data.writeInt(Integer.reverseBytes(x))
        for(s in listOf(".","..",name)){
            data.writeBytes("DENT");n(0x81a4);n(-1);n(31);n(s.toByteArray().size);data.write(s.toByteArray())
        }
        data.writeBytes("DONE");data.write(ByteArray(16))
        val out=ByteArrayOutputStream()
        val split=object:java.io.FilterInputStream(bytes.toByteArray().inputStream()){
            override fun read():Int=error("single-byte read is not portable")
            override fun read(b:ByteArray,off:Int,len:Int)=super.read(b,off,minOf(3,len))
        }
        val node=AdbListProtocol.list(split,out,"/").single()
        assertTrue(node.regular);assertEquals(4294967295L,node.size);assertEquals(name,node.name)
        assertEquals(9,out.size())
        assertThrows(EOFException::class.java) {
            AdbListProtocol.list(bytes.toByteArray().dropLast(1).toByteArray().inputStream(),out,"/")
        }
    }
    @Test fun nestedSelectionAndUncheck() {
        var rules=mapOf("" to true)
        rules=AdbSelection.change(rules,"DCIM",false)
        rules=AdbSelection.change(rules,"DCIM/Camera",true)
        assertTrue(AdbSelection.selected("DCIM/Camera/a.jpg",rules))
        assertFalse(AdbSelection.selected("DCIM/test.png",rules))
        assertTrue(AdbSelection.selected("DCIM2/a.jpg",rules))
        assertEquals(mapOf("" to true),AdbSelection.change(rules,"DCIM",true))
        assertTrue(AdbSelection.change(rules,"",false).isEmpty())
    }
    @Test fun parentRootMixedContentDeniedAndEmpty() {
        val access=Access(mapOf(
            "" to listOf(dir("system"),dir("data"),dir("sys"),dir("storage"),dir("denied"),AdbNode("alias",0xa000,0,0)),
            "system" to listOf(file("readme.txt")),
            "storage" to listOf(dir("emulated")),
            "storage/emulated" to listOf(dir("10"),dir("0")),
            "storage/emulated/10" to listOf(dir("내 문서"),dir("Android"),file("large.mp4"),file("cookie.txt")),
            "storage/emulated/10/내 문서" to emptyList(),
            "storage/emulated/10/Android" to listOf(dir("media"),dir("data"),dir("obb")),
            "storage/emulated/10/Android/media" to listOf(file("readme.txt"))
        ))
        val result=scanAdbTree(root,mapOf("" to true),access)
        assertEquals(3,result.files.size)
        assertEquals(4294967301L,result.files.sumOf{it.length})
        assertFalse(result.completeForIncremental)
        assertTrue(result.skips.any{it.reason=="폴더 읽기 거부"})
        assertTrue(result.directories.any{it.path.endsWith("내 문서") && it.observedEmpty==true})
        assertTrue(result.files.any{it.path.contains("Android (ADB)/media")})
        TreeRestoreManifest.validate(result.files.map{TreeRestoreFile(it.path,it.length,it.mimeType)},
            result.directories.map{TreeRestoreDirectory(it.path,it.observedEmpty)},
            result.files.map{PortableBackup.Entry(it.path,it.length,"00")})
    }
    @Test fun directMountDoesNotRequireReadableAncestors() {
        val parent="storage/emulated/10"
        val scan=scanAdbTree(root,mapOf("$parent/a.txt" to true),Access(mapOf(parent to listOf(file("a.txt"),file("other.txt")))))
        assertEquals("files/tree/Device/$parent/a.txt",scan.files.single().path)
    }
    @Test fun pathBoundary() {
        assertEquals("/",root.absolute(""))
        assertEquals("",root.location("/"))
        assertEquals("storage/emulated/10/DCIM",root.location("/sdcard/DCIM/"))
        assertThrows(IllegalArgumentException::class.java){root.location("/../etc")}
        assertThrows(IllegalArgumentException::class.java){root.location("/storage/emulated/0/")}
        assertEquals("/system",root.absolute("system"))
        for(value in listOf("../data","a/..","/data","a//b","x\u0000y","x\ny","dir\\x"))
            assertThrows(IllegalArgumentException::class.java){root.absolute(value)}
        assertNotNull(root.browseReason("storage/emulated/0/DCIM"))
        assertNull(root.browseReason("storage/emulated/10/DCIM"))
        assertNotNull(root.exportReason("proc/1"))
        assertNotNull(root.exportReason("storage/emulated/10/Android/data/x"))
    }
    @Test fun cancelStopsBeforeAnotherList() {
        assertThrows(java.util.concurrent.CancellationException::class.java){
            scanAdbTree(root,mapOf("" to true),object:Access(emptyMap()) {
                override fun check() {throw java.util.concurrent.CancellationException()}
            })
        }
    }
    @Test fun accountOnlyIsNotAFolder() {
        assertNull(pickedFolderId(null));assertNull(pickedFolderId("one,two"))
        assertNull(pickedFolderId("../a"));assertEquals("folder_1",pickedFolderId(" folder_1 "))
    }
}
