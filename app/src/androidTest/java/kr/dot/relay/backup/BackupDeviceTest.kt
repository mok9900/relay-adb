package kr.dot.relay.backup

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.File
import org.json.JSONObject
import org.json.JSONArray

@RunWith(AndroidJUnit4::class)
class BackupDeviceTest {
    @Test fun actualApkAndSyntheticFileRoundTrip() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val engine = ApplicationBackupEngine(context)
        val scan = engine.scan()
        val own = scan.apps.single { it.packageName == context.packageName }
        assertTrue(own.apkComplete)
        val export = engine.prepare(setOf(own.packageName))
        assertEquals(1, export.apps.size)
        assertTrue(export.sources.isNotEmpty())
        assertEquals(own.apkCount, export.sources.size)
        assertEquals(1,export.icons.size)
        val png=export.icons.single().open().use{it.readBytes()}
        assertTrue(png.size>8 && png.copyOfRange(0,8).contentEquals(byteArrayOf(0x89.toByte(),0x50,0x4e,0x47,0x0d,0x0a,0x1a,0x0a)))
        assertNotNull(own.androidAllowBackup)
        val fixture = "Relay-ADB isolated emulator fixture only\n".toByteArray()
        val sourceFile=File(context.cacheDir,"relay-source-fixture.txt").apply{writeBytes(fixture)}
        val originalHash=DriveProtocol.sha256(sourceFile)
        fun source(path: String, data: ByteArray) = PortableBackup.Source(path, data.size.toLong()) { data.inputStream() }
        val manifest = JSONObject().put("format", 1).put("schema", 1).put("scope","synthetic-emulator-fixture")
        val sources = listOf(
            source("manifest.json", manifest.toString().toByteArray()),
            source("environment.json", DeviceEnvironmentScanner.scan(context).toJson().toString().toByteArray()),
            source("apps-index.json", export.indexJson().toString().toByteArray()),
            PortableBackup.Source("files/0-fixture.txt",sourceFile.length()){sourceFile.inputStream()}
        ) + (export.sources+export.icons).map { PortableBackup.Source(it.path,it.length,it::open) }
        val password = "synthetic-fixture-only".toCharArray()
        val packageFile = File(context.cacheDir,"relay-fixture.relayenv")
        val staging = File(context.cacheDir,"test-fixture-restore")
        staging.deleteRecursively(); assertTrue(staging.mkdir())
        try {
            val written = packageFile.outputStream().use { PortableBackup.write(it,password,sources) }
            val max = sources.sumOf { it.length }
            assertEquals(written, packageFile.inputStream().use { PortableBackup.verify(it,password,max) })
            assertEquals(written, packageFile.inputStream().use { PortableBackup.restore(it,password,staging,max) })
            assertArrayEquals(fixture,File(staging,"files/0-fixture.txt").readBytes())
            assertEquals(originalHash,DriveProtocol.sha256(sourceFile))
            assertTrue(RestoreVerification.verify(staging,written.map { RestoreFileExpectation(it.path,it.length,it.sha256) }).all { it.verified })
            assertTrue(runCatching { packageFile.inputStream().use { PortableBackup.verify(it,"wrong-fixture-password".toCharArray(),max) } }.isFailure)
            if (InstrumentationRegistry.getArguments().getString("relayExportFixture")=="1") publishSyntheticFixture(context,packageFile)
        } finally { staging.deleteRecursively(); sourceFile.delete(); password.fill('\u0000') }
    }

    @Test fun incrementalChainOnAndroid() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val dir=File(context.cacheDir,"delta-fixture")
        dir.deleteRecursively();check(dir.mkdir())
        val scratch=File(dir,"scratch").apply{check(mkdir())};val out=File(dir,"out").apply{check(mkdir())}
        val first=File(dir,"first.relaybackup");val second=File(dir,"second.relaybackup")
        val password="synthetic-fixture-only".toCharArray()
        val scope=java.util.UUID.randomUUID()
        fun src(name:String,value:String)=IncrementalArchive.ApprovedSource(PortableBackup.Source(name,value.toByteArray().size.toLong()){value.byteInputStream()},1000L)
        try{
            first.outputStream().use{IncrementalArchive.write(it,password,scope,listOf(src("files/old.txt","old"),src("files/same.txt","same")),true)}
            val base=IncrementalArchive.restoreChain(listOf({first.inputStream()}),password,scratch,out,1024*1024)
            out.listFiles()?.forEach{it.deleteRecursively()}
            second.outputStream().use{IncrementalArchive.write(it,password,scope,listOf(src("files/new.txt","new"),src("files/same.txt","same")),true,base)}
            val result=IncrementalArchive.restoreChain(listOf({first.inputStream()},{second.inputStream()}),password,scratch,out,1024*1024)
            assertEquals(setOf("files/new.txt","files/same.txt"),result.index.entries.map{it.path}.toSet())
            assertEquals("new",File(out,"files/new.txt").readText())
            assertFalse(File(out,"files/old.txt").exists())
        }finally{password.fill('\u0000');dir.deleteRecursively()}
    }

    /** Separate isolated emulator run installs a fixture APK using the real confirmation UI. */
    @Test fun fixtureInstallRequest() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("relayInstallFixture")=="1")
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(context.cacheDir,"install-fixture-stage").apply { deleteRecursively();check(mkdir()) }
        val source=File(context.cacheDir,"install-fixture.apk")
        val pm=context.packageManager
        val info=requireNotNull(pm.getPackageArchiveInfo(source.absolutePath,android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES))
        assertEquals("kr.dot.relay.parallel",info.packageName)
        val path="apps/"+info.packageName+"/base.apk"
        val file=File(root,path);check(file.parentFile!!.mkdirs());source.copyTo(file)
        val hashes=info.signingInfo?.apkContentsSigners.orEmpty().map{ sig->
            java.security.MessageDigest.getInstance("SHA-256").digest(sig.toByteArray()).joinToString(""){"%02x".format(it.toInt() and 255)}
        }.toSet()
        val digest=DriveProtocol.sha256(file)
        val app=RestoreApp(info.packageName,info.longVersionCode,requireNotNull(info.applicationInfo).minSdkVersion,emptySet(),hashes,file.length())
        try{
            kr.dot.relay.BackupPackageInstaller.request(context,app,root,listOf(PortableBackup.Entry(path,file.length(),digest)))
            val end=android.os.SystemClock.elapsedRealtime()+120_000
            while(kr.dot.relay.BackupPackageInstaller.pending(context)&&android.os.SystemClock.elapsedRealtime()<end) Thread.sleep(500)
            assertFalse("Installer still pending",kr.dot.relay.BackupPackageInstaller.pending(context))
            val installed=pm.getPackageInfo(info.packageName,android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES)
            assertEquals(info.longVersionCode,installed.longVersionCode)
            assertEquals("APK 설치 및 패키지·버전·공개 서명 확인 완료. 앱 데이터와 실행은 미검증.",kr.dot.relay.BackupPackageInstaller.message(context))
        }finally{root.deleteRecursively()}
    }

    @Test fun keystoreVaultRoundTrip() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val stage=File(context.cacheDir,"vault-test").apply{mkdirs()}
        val file=File(stage,"fixture.relayenv")
        val pass="synthetic-vault-fixture".toCharArray()
        val data="test-vault-only".toByteArray()
        val vault=DriveUploadVault(context,stage)
        try{
            file.outputStream().use{PortableBackup.write(it,pass,listOf(PortableBackup.Source("fixture.txt",data.size.toLong()){data.inputStream()}))}
            val session=DriveUploadSession(java.net.URI("https://www.googleapis.com/upload/drive/v3/files?upload_id=synthetic-fixture"),"fixture-account","fixture-folder",file.length(),DriveProtocol.sha256(file))
            vault.save(session,file)
            val loaded=requireNotNull(DriveUploadVault(context,stage).load())
            assertEquals(session.sha256,loaded.session.sha256)
            assertEquals(session.uri,loaded.session.uri)
            assertEquals(file.canonicalFile,loaded.stage)
            vault.clear()
            assertNull(vault.load())
            assertTrue(file.isFile)
        }finally{vault.clear();stage.deleteRecursively();pass.fill('\u0000')}
    }

    private fun publishSyntheticFixture(context:android.content.Context, file:File) {
        // Explicit CI argument only. Publish solely an encrypted synthetic test archive; never user data.
        val resolver=context.contentResolver
        val values=android.content.ContentValues().apply{
            put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,"relay-fixture-${java.util.UUID.randomUUID()}.relayenv")
            put(android.provider.MediaStore.MediaColumns.MIME_TYPE,"application/octet-stream")
            put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,"Download/RelayTestFixtures/")
            put(android.provider.MediaStore.MediaColumns.IS_PENDING,1)
        }
        val uri=requireNotNull(resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,values))
        try{
            resolver.openOutputStream(uri,"w")!!.use{out->file.inputStream().use{it.copyTo(out,128*1024)}}
            val hash=java.security.MessageDigest.getInstance("SHA-256")
            resolver.openInputStream(uri)!!.use{input->
                val buf=ByteArray(128*1024);while(true){val n=input.read(buf);if(n<0)break;hash.update(buf,0,n)}
            }
            assertEquals(DriveProtocol.sha256(file),hash.digest().joinToString(""){"%02x".format(it.toInt() and 255)})
            assertEquals(1,resolver.update(uri,android.content.ContentValues().apply{put(android.provider.MediaStore.MediaColumns.IS_PENDING,0)},null,null))
        }catch(e:Exception){runCatching{resolver.delete(uri,null,null)};throw e}
    }
}
