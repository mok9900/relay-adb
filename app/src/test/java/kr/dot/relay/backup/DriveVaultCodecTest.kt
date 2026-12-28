package kr.dot.relay.backup

import java.io.File
import java.net.URI
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class DriveVaultCodecTest {
    private fun session() = DriveUploadSession(
        URI("https://www.googleapis.com/upload/drive/v3/files?upload_id=private-fixture"),
        "account-binding","folder-id",123L,"a".repeat(64))
    @Test fun roundTripAndRedaction() {
        val root = Files.createTempDirectory("vault-test").toFile()
        try {
            val bytes = DriveVaultCodec.encode(session(),"stage-123.relayenv")
            val decoded = DriveVaultCodec.decode(bytes,root)
            assertEquals(123L,decoded.session.bytes)
            assertEquals("folder-id",decoded.session.folderId)
            assertEquals("stage-123.relayenv",decoded.stage.name)
            assertEquals(session().uri,decoded.session.uri)
            assertFalse(decoded.toString().contains("private-fixture"))
            assertFalse(decoded.session.toString().contains("account-binding"))
        } finally { root.deleteRecursively() }
    }
    @Test fun rejectPathEscapeAndUnsupportedExtension() {
        for (name in listOf("../stage.relayenv","/stage.relayenv","stage.zip","a..b.relayenv","a\\stage.relayenv"))
            try { DriveVaultCodec.stageName(name); fail(name) } catch (_: IllegalArgumentException) {}
    }
    @Test fun rejectMalformedTrailingAndOversizedState() {
        val root = Files.createTempDirectory("vault-test").toFile()
        try {
            val data = DriveVaultCodec.encode(session(),"part.relaybackup")
            for (bad in listOf(data + byteArrayOf(1), ByteArray(9000),data.copyOfRange(0,4))) {
                try { DriveVaultCodec.decode(bad,root); fail() } catch (_: Exception) {}
            }
        } finally { root.deleteRecursively() }
    }
    @Test fun rejectSymbolicLinkStage() {
        val root = Files.createTempDirectory("vault-test").toFile()
        val target = File.createTempFile("elsewhere",".relayenv")
        try {
            Files.createSymbolicLink(File(root,"stage.relayenv").toPath(),target.toPath())
            try { DriveVaultCodec.resolve(root,"stage.relayenv"); fail() } catch (_: IllegalArgumentException) {}
        } finally { root.deleteRecursively(); target.delete() }
    }
}
