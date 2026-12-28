package kr.dot.relay.backup

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class DriveDownloadVaultDeviceTest {
    @Test fun encryptedRecordPersistedAndDiscarded() {
        val inst=InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("relayDownloadFixture")=="1")
        val qemu=android.os.ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand("getprop ro.kernel.qemu")).bufferedReader().use{it.readText().trim()}
        assumeTrue(qemu=="1")
        val ctx=inst.targetContext
        val root=File(ctx.cacheDir,"download-vault-fixture-"+UUID.randomUUID()).apply{check(mkdir())}
        val vault=DriveDownloadVault(ctx,root)
        assertNull("Disposable fixture must start without existing download state",vault.load())
        val stage=File(root,"relay-download-"+UUID.randomUUID()+".relayenv")
        val bytes="encrypted synthetic segment".toByteArray()
        stage.writeBytes(bytes)
        val record=DriveDownloadRecord("synthetic-account-binding","fixture-folder","fixture-file",1024L,"a".repeat(64),stage.name)
        try{
            vault.save(record,stage)
            val state=File(ctx.noBackupFilesDir,"drive-download-session.v1").readBytes()
            assertFalse(state.toString(Charsets.ISO_8859_1).contains("synthetic-account-binding"))
            assertFalse(state.toString(Charsets.ISO_8859_1).contains("fixture-file"))
            val reloaded=requireNotNull(DriveDownloadVault(ctx,root).load())
            assertTrue(reloaded.record.matches("synthetic-account-binding","fixture-folder","fixture-file",1024L,"a".repeat(64)))
            assertFalse(reloaded.record.matches("other","fixture-folder","fixture-file",1024L,"a".repeat(64)))
            assertArrayEquals(bytes,reloaded.stage.readBytes())
            vault.discard()
            assertNull(vault.load());assertFalse(stage.exists())
        }finally {vault.discard();root.deleteRecursively()}
    }
}
