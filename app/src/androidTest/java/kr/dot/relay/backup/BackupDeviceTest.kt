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
        val fixture = "Relay-ADB isolated emulator fixture only\n".toByteArray()
        fun source(path: String, data: ByteArray) = PortableBackup.Source(path, data.size.toLong()) { data.inputStream() }
        val manifest = JSONObject().put("format", 1).put("schema", 1).put("scope","synthetic-emulator-fixture")
        val sources = listOf(
            source("manifest.json", manifest.toString().toByteArray()),
            source("environment.json", DeviceEnvironmentScanner.scan(context).toJson().toString().toByteArray()),
            source("apps-index.json", export.indexJson().toString().toByteArray()),
            source("files/0-fixture.txt", fixture)
        ) + export.sources.map { PortableBackup.Source(it.path,it.length,it::open) }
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
            assertTrue(RestoreVerification.verify(staging,written.map { RestoreFileExpectation(it.path,it.length,it.sha256) }).all { it.verified })
            assertTrue(runCatching { packageFile.inputStream().use { PortableBackup.verify(it,"wrong-fixture-password".toCharArray(),max) } }.isFailure)
        } finally { staging.deleteRecursively(); password.fill('\u0000') }
    }
}
