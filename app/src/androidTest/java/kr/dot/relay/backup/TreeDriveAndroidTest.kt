package kr.dot.relay.backup

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kr.dot.relay.vaultUri
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class TreeDriveAndroidTest {
    @Test fun driveHomeCreationReuseAndWriteAccessWithSimulatedHttp() {
        var creates=0
        var writable=true
        val fake=DriveHttp { method,uri,_,body ->
            val json=when {
                method=="POST" -> {
                    assertTrue(body!!.decodeToString().contains("relayHome"))
                    creates++
                    """{"id":"folderA"}"""
                }
                uri.path.endsWith("/folderA") ->
                    """{"id":"folderA","name":"Relay ADB","mimeType":"application/vnd.google-apps.folder","trashed":false,"capabilities":{"canAddChildren":$writable}}"""
                creates==0 -> """{"files":[]}"""
                else -> """{"files":[{"id":"folderA"}]}"""
            }
            DriveResponse(200,emptyMap(),json.toByteArray())
        }
        val provider=DriveStorageProvider({"fixture"},fake)
        assertEquals("folderA",provider.homeFolder().getString("id"))
        assertEquals("folderA",provider.homeFolder().getString("id"))
        assertEquals(1,creates)
        writable=false
        assertTrue(runCatching { provider.homeFolder() }.isFailure)
        assertEquals(1,creates)
    }
    @Test fun selectedTreeArchiveVaultAndRestoreWithFakeSource() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val dir=File(context.filesDir,"verified-backups").apply { mkdirs() }
        val archive=File(dir,"${UUID.randomUUID()}.relayenv")
        val restore=File(context.cacheDir,UUID.randomUUID().toString()).apply { mkdirs() }
        val pass="synthetic test password".toCharArray()
        val bytes="휴대폰 파일".toByteArray()
        val source=object:AdbReadAccess {
            override fun check() {}
            override fun list(relative:String)=when(relative) {
                "storage/emulated/0" -> listOf(AdbNode("공유 폴더",0x41ff,0,0))
                "storage/emulated/0/공유 폴더" -> listOf(AdbNode("자료.txt",0x81a4,1,0),AdbNode("빈 폴더",0x41ff,0,0))
                else -> emptyList()
            }
            override fun stamp(relative:String)=FileStamp(bytes.size.toLong(),0,"1")
            override fun open(relative:String,expected:FileStamp)=bytes.inputStream()
        }
        try {
            val tree=scanAdbTree(SharedVolume("/","Device",0),mapOf("storage/emulated/0" to true),source)
            val index=tree.manifestJson().toString().toByteArray()
            val files=tree.sources()+PortableBackup.Source("tree-index.json",index.size.toLong()){index.inputStream()}
            val saved=archive.outputStream().use { PortableBackup.write(it,pass,files) }
            val uri=vaultUri(context,archive)
            val verified=context.contentResolver.openInputStream(uri)!!.use { PortableBackup.restore(it,pass,restore,1_000_000) }
            assertEquals(saved,verified)
            assertTrue(runCatching { context.contentResolver.openOutputStream(uri,"w")!!.close() }.isFailure)
            assertArrayEquals(bytes,File(restore,tree.files.single().path).readBytes())
            assertEquals(1,tree.directories.count{it.observedEmpty==true})
            assertTrue(File(restore,"tree-index.json").readText().contains("user-selected-adb-tree"))
        } finally {
            archive.delete();restore.deleteRecursively();pass.fill('\u0000')
        }
    }
}
