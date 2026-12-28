package kr.dot.relay
import org.junit.Test
import org.junit.Assert.*
class BackupFileSelectionTest {
    @Test fun ordinaryFilesAccepted() {
        assertEquals("사진.jpg", BackupFileSelection.validate("사진.jpg"))
        assertEquals("report_2026.pdf", BackupFileSelection.validate("report_2026.pdf"))
    }
    @Test fun pathAndCredentialFilesRejected() {
        for (name in listOf("../a.jpg", "fake\\data.pdf", "cookies.txt", "keystore.txt", "app.apk", "credentials.csv")) {
            assertTrue(name, runCatching { BackupFileSelection.validate(name) }.isFailure)
        }
    }
}