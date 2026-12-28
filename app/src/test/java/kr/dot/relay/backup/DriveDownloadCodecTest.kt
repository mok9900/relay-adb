package kr.dot.relay.backup

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DriveDownloadCodecTest {
    private fun record()=DriveDownloadRecord("acct","folder","file",42,"a".repeat(64),"relay-download-12345678-1234-1234-1234-123456789abc.relayenv")
    @Test fun roundTripAndExactMatch() {
        val root=Files.createTempDirectory("download").toFile()
        try {
            val r=record();val decoded=DriveDownloadCodec.decode(DriveDownloadCodec.encode(r),root)
            assertEquals(File(root.canonicalFile,r.stageName),decoded.stage)
            val x=decoded.record
            assertTrue(x.matches("acct","folder","file",42,"a".repeat(64)))
            assertFalse(x.matches("other","folder","file",42,"a".repeat(64)))
            assertFalse(x.matches("acct","other","file",42,"a".repeat(64)))
            assertFalse(x.matches("acct","folder","different",42,"a".repeat(64)))
            assertFalse(x.matches("acct","folder","file",43,"a".repeat(64)))
            assertFalse(x.matches("acct","folder","file",42,"b".repeat(64)))
            assertFalse(x.toString().contains("acct"))
        } finally {root.deleteRecursively()}
    }
    @Test fun rejectsNonDownloadStageAndTruncatedState() {
        try { DriveDownloadRecord("acct","folder","file",42,"a".repeat(64),"relay-drive-123.relayenv");fail() } catch(_:IllegalArgumentException){}
        val root=Files.createTempDirectory("download").toFile()
        try {
            val b=DriveDownloadCodec.encode(record())
            for(bad in listOf(ByteArray(4097),b+1.toByte(),b.copyOf(5)))
                try {DriveDownloadCodec.decode(bad,root);fail()} catch(_:Exception){}
        } finally {root.deleteRecursively()}
    }
    @Test fun refusesSymlinkedStage() {
        val root=Files.createTempDirectory("download").toFile();val outside=File.createTempFile("not-stage",".relayenv")
        try {
            Files.createSymbolicLink(File(root,record().stageName).toPath(),outside.toPath())
            try {DriveDownloadCodec.decode(DriveDownloadCodec.encode(record()),root);fail()}catch(_:IllegalArgumentException){}
        } finally {root.deleteRecursively();outside.delete()}
    }
}
