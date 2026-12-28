package kr.dot.relay.backup

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kr.dot.relay.backupSendIntent
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.net.URI

@RunWith(AndroidJUnit4::class)
class DriveShareAndroidTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val pass = "local test archive".toCharArray()
    private fun fixture() = ByteArrayOutputStream().also {
        PortableBackup.write(it, pass, listOf(PortableBackup.Source("manifest.json", 2) { "{}".byteInputStream() }))
    }.toByteArray()

    @Test fun chooserUsesReadOnlySingleTemporaryContentUri() {
        val original = fixture()
        val file = BackupShareStore(context.cacheDir).prepare(original.inputStream(), pass)
        try {
            val send = backupSendIntent(context, file)
            assertEquals(Intent.ACTION_SEND, send.action)
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, send.flags)
            assertEquals(setOf(Intent.EXTRA_STREAM), send.extras!!.keySet())
            assertEquals(1, send.clipData!!.itemCount)
            val uri = send.clipData!!.getItemAt(0).uri!!
            assertEquals("content", uri.scheme)
            assertEquals(context.packageName + ".backups", uri.authority)
            assertArrayEquals(original, context.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
            assertTrue(runCatching { context.contentResolver.openOutputStream(uri, "w")?.close() }.isFailure)
            assertTrue(file.setLastModified(System.currentTimeMillis() - BackupShareStore.TTL - 2000))
            assertTrue(runCatching { context.contentResolver.openInputStream(uri)?.close() }.isFailure)
            assertTrue(driveClientIdentity(context).contains(context.packageName))
        } finally { file.delete() }
    }

    @Test fun uploadRechecksFreshAccountParentAndContentWithSimulatedDrive() {
        val file = BackupShareStore(context.cacheDir).prepare(fixture().inputStream(), pass)
        try {
            val artifact = DriveEncryptedArtifact.verify(file) { f ->
                f.inputStream().use { PortableBackup.verify(it, pass, 1000) }
            }
            val session = DriveUploadSession(URI("https://www.googleapis.com/upload/drive/v3/files?upload_id=fixture"),
                "account", "folder", artifact.bytes, artifact.sha256)
            fun reply(obj: JSONObject) = DriveResponse(200, emptyMap(), obj.toString().toByteArray())
            val info = JSONObject().put("id","file").put("size",artifact.bytes.toString()).put("sha256Checksum",artifact.sha256)
                .put("parents",JSONArray().put("folder")).put("mimeType","application/octet-stream").put("trashed",false)
                .put("appProperties",JSONObject().put("relayBackup","1"))
            val response = reply(info)
            var account = "account"
            val http = DriveHttp { method, uri, _, _ ->
                check(method == "GET")
                when (uri.path) {
                    "/drive/v3/about" -> reply(JSONObject().put("user", JSONObject().put("permissionId",account)))
                    "/drive/v3/files/file" -> reply(info)
                    else -> error("Unexpected metadata request")
                }
            }
            val provider = DriveStorageProvider({ "fixture" }, http) { "account" }
            fun verify() = provider.verifyUpload(response, artifact, session)
            assertEquals("file", verify())
            account = "another"
            assertTrue(runCatching { verify() }.isFailure)
            account = "account"
            info.put("parents", JSONArray().put("moved"))
            assertTrue(runCatching { verify() }.isFailure)
            info.put("parents", JSONArray().put("folder")).put("sha256Checksum","0".repeat(64))
            assertTrue(runCatching { verify() }.isFailure)
        } finally { file.delete() }
    }
}
