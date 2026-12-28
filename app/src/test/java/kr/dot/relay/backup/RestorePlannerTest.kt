package kr.dot.relay.backup

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.io.File
import java.security.MessageDigest

class RestorePlannerTest {
    private val signer = setOf("ab".repeat(32))
    private val app = RestoreApp("org.example.fixture",2,24,setOf("arm64-v8a"),signer,100)
    private val target = RestoreTarget(34,setOf("arm64-v8a"))
    private fun decision(a:RestoreApp=app,t:RestoreTarget=target)=RestorePlanner.plan(listOf(a),t,1000,0).items.single().status
    @Test fun compatibility() {
        assertEquals(RestoreStatus.INSTALL_CANDIDATE,decision())
        assertEquals(RestoreStatus.API_INCOMPATIBLE,decision(app.copy(minSdk=35)))
        assertEquals(RestoreStatus.ABI_INCOMPATIBLE,decision(t=target.copy(abis=setOf("x86_64"))))
        assertEquals(RestoreStatus.REVIEW_REQUIRED,decision(t=target.copy(abis=emptySet())))
        assertEquals(RestoreStatus.MANUFACTURER_REQUIRED,decision(app.copy(vendorSystem=true)))
        assertEquals(RestoreStatus.INCOMPLETE_SPLITS,decision(app.copy(splitsComplete=false)))
        assertEquals(RestoreStatus.REVIEW_REQUIRED,decision(app.copy(signerSha256=emptySet())))
    }
    @Test fun installedPolicy() {
        fun installed(v:Long,s:Set<String>)=target.copy(installed=mapOf(app.packageName to InstalledRestoreApp(v,s)))
        assertEquals(RestoreStatus.DOWNGRADE_BLOCKED,decision(t=installed(3,signer)))
        assertEquals(RestoreStatus.ALREADY_INSTALLED,decision(t=installed(2,signer)))
        assertEquals(RestoreStatus.SIGNER_MISMATCH,decision(t=installed(2,setOf("cd".repeat(32)))))
        assertEquals(RestoreStatus.INSTALL_CANDIDATE,decision(t=installed(1,signer)))
    }
    @Test fun capacity() {
        val plan=RestorePlanner.plan(listOf(app),target,199,100)
        assertEquals(200L,plan.requiredBytes)
        assertFalse(plan.hasCapacity)
        assertTrue(RestorePlanner.plan(listOf(app),target,200,100).hasCapacity)
    }
    @Test(expected=IllegalArgumentException::class) fun duplicateRejected() {
        RestorePlanner.plan(listOf(app,app),target,1000,0)
    }
    @Test fun verifiedAndTamperedAndTraversal() {
        val root=Files.createTempDirectory("relay-restore-fixture").toFile()
        try {
            val f=File(root,"a.txt");f.writeText("abc")
            val hash=MessageDigest.getInstance("SHA-256").digest("abc".toByteArray()).joinToString(""){"%02x".format(it.toInt() and 255)}
            val entry=RestoreFileExpectation("a.txt",3,hash)
            assertTrue(RestoreVerification.verify(root,listOf(entry)).single().verified)
            f.writeText("abd")
            assertFalse(RestoreVerification.verify(root,listOf(entry)).single().verified)
            assertFalse(RestoreVerification.verify(root,listOf(entry.copy(relativePath="../a.txt"))).single().verified)
        } finally {root.deleteRecursively()}
    }
}
