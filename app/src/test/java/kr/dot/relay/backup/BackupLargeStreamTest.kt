package kr.dot.relay.backup
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.InputStream

class BackupLargeStreamTest {
    @Test fun bounded128MiBStream() {
        val length=128L*1024*1024
        val pass="synthetic-large-fixture".toCharArray()
        val file=File.createTempFile("relay-large-",".relayenv")
        val source=PortableBackup.Source("files/stream.bin",length){
            object:InputStream(){
                private var remaining=length
                override fun read():Int=if(remaining==0L)-1 else {remaining--;15}
                override fun read(b:ByteArray,off:Int,len:Int):Int {
                    if(len==0)return 0
                    if(remaining==0L)return -1
                    val n=minOf(remaining,len.toLong()).toInt()
                    java.util.Arrays.fill(b,off,off+n,15.toByte());remaining-=n;return n
                }
            }
        }
        try {
            val expected=file.outputStream().use{PortableBackup.write(it,pass,listOf(source))}
            assertEquals(length,expected.single().length)
            assertEquals(expected,file.inputStream().use{PortableBackup.verify(it,pass,length)})
            assertTrue("Compressed synthetic stream",file.length()<length)
        }finally{pass.fill('\u0000');file.delete()}
    }
}
