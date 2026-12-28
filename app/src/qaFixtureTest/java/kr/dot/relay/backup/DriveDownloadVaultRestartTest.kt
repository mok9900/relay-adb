package kr.dot.relay.backup
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class DriveDownloadVaultRestartTest {
    @Test fun persistOrReloadInSeparateInstrumentationProcess(){
        val inst=InstrumentationRegistry.getInstrumentation()
        val phase=InstrumentationRegistry.getArguments().getString("relayDownloadRestart")
        assumeTrue(phase in setOf("write","read"))
        val qemu=android.os.ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand("getprop ro.kernel.qemu")).bufferedReader().use{it.readText().trim()}
        assumeTrue(qemu=="1")
        val ctx=inst.targetContext
        val root=File(ctx.cacheDir,"download-vault-restart-fixture")
        val name="relay-download-01234567-89ab-cdef-0123-456789abcdef.relayenv"
        val data="synthetic ciphertext from process one".toByteArray()
        val record=DriveDownloadRecord("restart-fixture","fixture-folder","fixture-file",4096L,"b".repeat(64),name)
        if(phase=="write"){
            check(!root.exists() && root.mkdir())
            val v=DriveDownloadVault(ctx,root)
            assertNull(v.load())
            val file=File(root,name);file.writeBytes(data)
            v.save(record,file)
            assertTrue(file.isFile)
        }else{
            val v=DriveDownloadVault(ctx,root)
            try{
                val pending=requireNotNull(v.load()){"Missing process-one encrypted record"}
                assertTrue(pending.record.matches("restart-fixture","fixture-folder","fixture-file",4096L,"b".repeat(64)))
                assertArrayEquals(data,pending.stage.readBytes())
                v.discard();assertNull(v.load());assertFalse(pending.stage.exists())
            }finally{v.discard();root.deleteRecursively()}
        }
    }
}
