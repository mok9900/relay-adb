package kr.dot.relay.backup

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject

/** Tokens and session URLs are credentials: never include them in logs or UI. */
class DriveAuthorizationRequired : IOException("Google Drive authorization required")
class DriveDownloadIntegrityFailure : IOException("Downloaded package checksum mismatch")
class DriveSessionExpired : IOException("Upload session expired; reconcile selected folder before restarting")
class DriveHttpFailure(val status: Int) : IOException("Google Drive HTTP $status")
class DriveResponse(val status: Int, val headers: Map<String, String>, val body: ByteArray) {
    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, true) }?.value
    fun json(): JSONObject = JSONObject(body.toString(Charsets.UTF_8))
}
fun interface DriveHttp {
    fun request(method: String, uri: URI, headers: Map<String, String>, body: ByteArray?): DriveResponse
}
class GoogleDriveHttp : DriveHttp {
    override fun request(method: String, uri: URI, headers: Map<String, String>, body: ByteArray?): DriveResponse {
        DriveProtocol.validateUri(uri)
        val c = (uri.toURL().openConnection() as HttpsURLConnection).apply {
            requestMethod = method
            instanceFollowRedirects = false
            connectTimeout = 15000
            readTimeout = 30000
            useCaches = false
            setRequestProperty("Accept-Encoding", "identity")
            headers.forEach { (k,v) -> setRequestProperty(k,v) }
            if (body != null) {
                doOutput = true
                setFixedLengthStreamingMode(body.size)
            }
        }
        try {
            if (body != null) c.outputStream.use { it.write(body) }
            val status = c.responseCode
            val responseHeaders = c.headerFields.entries.mapNotNull { (k, v) -> if (k == null || v.isNullOrEmpty()) null else k to v.first() }.toMap()
            val data = if (status in 200..299) c.inputStream.use { input ->
                val result = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(65536)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (result.size() + n > 4 * 1024 * 1024) throw IOException("Drive response exceeds request bound")
                    result.write(buffer,0,n)
                }
                result.toByteArray()
            } else ByteArray(0)
            return DriveResponse(status,responseHeaders,data)
        } finally { c.disconnect() }
    }
}
object DriveProtocol {
    const val SCOPE = "https://www.googleapis.com/auth/drive.file"
    const val CHUNK = 1024 * 1024
    fun id(value: String): String {
        require(value.matches(Regex("[A-Za-z0-9_-]{1,512}"))) { "Invalid Drive ID" }
        return value
    }
    fun validateUri(uri: URI) {
        require(uri.scheme == "https" && uri.host == "www.googleapis.com" &&
            uri.rawUserInfo == null && uri.rawFragment == null && (uri.port == -1 || uri.port == 443) &&
            (uri.path.startsWith("/drive/v3/") || uri.path.startsWith("/upload/drive/v3/")) &&
            uri.normalize().path == uri.path) { "Invalid Drive endpoint" }
    }
    fun validateSession(uri: URI) {
        validateUri(uri)
        require(uri.path == "/upload/drive/v3/files" &&
            uri.rawQuery?.split('&')?.any { it.startsWith("upload_id=") && it.length > 10 } == true) { "Invalid upload session" }
    }
    fun acknowledged(range: String?, total: Long): Long {
        require(total > 0)
        if (range == null) return 0L
        val m = Regex("bytes=0-([0-9]+)").matchEntire(range) ?: throw IOException("Invalid upload acknowledgment")
        val n = m.groupValues[1].toLongOrNull() ?: throw IOException("Invalid upload acknowledgment")
        if (n !in 0 until total) throw IOException("Upload range outside package")
        return n + 1
    }
    fun validateDownloadRange(range: String?, start: Long, end: Long, size: Long, count: Int) {
        if (range != "bytes $start-$end/$size" || count.toLong() != end-start+1)
            throw IOException("Unexpected download range")
    }
    fun sha256(file: File): String {
        val d = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val b = ByteArray(65536)
            while (true) { val n = input.read(b); if (n < 0) break; d.update(b,0,n) }
        }
        return d.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
class DriveEncryptedArtifact private constructor(val file: File, val bytes: Long, val sha256: String) {
    companion object {
        /** verifier MUST authenticate the full encrypted package, not just its extension or magic. */
        fun verify(file: File, authenticatedVerifier: (File) -> Unit): DriveEncryptedArtifact {
            require(file.isFile && file.length() > 0)
            require(file.extension in setOf("relaybackup","relayenv"))
            val before = DriveProtocol.sha256(file)
            authenticatedVerifier(file)
            check(DriveProtocol.sha256(file) == before) { "Package changed during verification" }
            return DriveEncryptedArtifact(file, file.length(), before)
        }
    }
    fun checkUnchanged() {
        check(file.length() == bytes && DriveProtocol.sha256(file) == sha256) { "Verified package changed" }
    }
}
class DriveUploadSession(val uri: URI, val accountBinding: String, val folderId: String, val bytes: Long, val sha256: String) {
    init {
        DriveProtocol.validateSession(uri)
        DriveProtocol.id(folderId)
        require(accountBinding.isNotBlank() && bytes > 0 && sha256.matches(Regex("[0-9a-f]{64}")))
    }
    override fun toString() = "DriveUploadSession(redacted)"
}
/** Selected account binding must come from the official OAuth UI and remain stable for each session. */
class DriveStorageProvider(private val accessToken: () -> String, private val transport: DriveHttp = GoogleDriveHttp(),
                           private val accountBinding: () -> String = { throw DriveAuthorizationRequired() }) {
    private val base = "https://www.googleapis.com/drive/v3/"
    private fun request(method: String, uri: URI, headers: Map<String,String> = emptyMap(), body: ByteArray? = null): DriveResponse {
        DriveProtocol.validateUri(uri)
        val token = accessToken()
        if (token.isBlank() || token.any { it.isWhitespace() }) throw DriveAuthorizationRequired()
        val res = transport.request(method,uri,headers + ("Authorization" to "Bearer $token"),body)
        if (res.status == 401) throw DriveAuthorizationRequired()
        return res
    }
    private fun success(response: DriveResponse): DriveResponse {
        if (response.status !in 200..299) throw DriveHttpFailure(response.status)
        return response
    }
    private fun enc(value: String) = URLEncoder.encode(value,"UTF-8")
    fun folder(folderId: String): JSONObject {
        val item = success(request("GET",URI(base+"files/"+DriveProtocol.id(folderId)+"?fields=id,name,mimeType,trashed,capabilities(canAddChildren)&supportsAllDrives=true"))).json()
        require(item.getString("id") == folderId && item.getString("mimeType") == "application/vnd.google-apps.folder" && !item.optBoolean("trashed"))
        require(item.optJSONObject("capabilities")?.optBoolean("canAddChildren") == true) { "Selected folder is not writable" }
        return item
    }
    /** Only after the account owner explicitly approves creating/reusing the app folder. */
    fun homeFolder(): JSONObject {
        val mime="application/vnd.google-apps.folder"
        val query="'root' in parents and trashed = false and mimeType = '$mime' and appProperties has { key='relayHome' and value='1' }"
        val found=success(request("GET",URI(base+"files?q="+enc(query)+"&fields=nextPageToken,incompleteSearch,files(id)&spaces=drive&pageSize=2"))).json()
        val rows=found.getJSONArray("files")
        require(!found.optBoolean("incompleteSearch") && found.optString("nextPageToken").isEmpty() && rows.length()<=1) {
            "폴더를 직접 선택하세요."
        }
        val id=if(rows.length()==1) rows.getJSONObject(0).getString("id") else {
            val body=JSONObject().put("name","Relay ADB").put("mimeType",mime)
                .put("appProperties",JSONObject().put("relayHome","1")).toString().toByteArray()
            success(request("POST",URI(base+"files?fields=id"),mapOf("Content-Type" to "application/json"),body)).json().getString("id")
        }
        return folder(DriveProtocol.id(id))
    }
    fun createFolder(parentId: String, name: String): JSONObject {
        folder(parentId)
        require(name.isNotBlank() && name.length <= 200 && name.none { it.isISOControl() || it == '/' || it == '\\' })
        val body = JSONObject().put("name",name).put("mimeType","application/vnd.google-apps.folder")
            .put("parents",org.json.JSONArray().put(DriveProtocol.id(parentId))).toString().toByteArray()
        return success(request("POST",URI(base+"files?fields=id,name,mimeType&supportsAllDrives=true"),
            mapOf("Content-Type" to "application/json"),body)).json()
    }
    fun listBackups(parentId: String, pageToken: String? = null): JSONObject {
        val query = "'"+DriveProtocol.id(parentId)+"' in parents and trashed = false and mimeType = 'application/octet-stream' and appProperties has { key='relayBackup' and value='1' }"
        val suffix = pageToken?.let { "&pageToken="+enc(it) } ?: ""
        return success(request("GET",URI(base+"files?q="+enc(query)+"&fields=nextPageToken,files(id,name,size,sha256Checksum,appProperties,modifiedTime)&pageSize=100&supportsAllDrives=true&includeItemsFromAllDrives=true"+suffix))).json()
    }
    fun quota(): JSONObject = success(request("GET",URI(base+"about?fields=storageQuota"))).json()
    fun account(): JSONObject = success(request("GET",URI(base+"about?fields=user(permissionId,emailAddress)"))).json().getJSONObject("user")
    fun beginUpload(parentId: String, artifact: DriveEncryptedArtifact, backupId: String): DriveUploadSession {
        val account = accountBinding()
        require(account.isNotBlank() && backupId.matches(Regex("[A-Za-z0-9_-]{1,80}")))
        folder(parentId)
        artifact.checkUnchanged()
        val body = JSONObject().put("name","backup-$backupId."+artifact.file.extension)
            .put("mimeType","application/octet-stream").put("parents",org.json.JSONArray().put(DriveProtocol.id(parentId)))
            .put("appProperties",JSONObject().put("relayBackup","1").put("backupId",backupId)).toString().toByteArray()
        val res = success(request("POST",URI("https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&fields=id,name,size,sha256Checksum&supportsAllDrives=true"),
            mapOf("Content-Type" to "application/json", "X-Upload-Content-Type" to "application/octet-stream",
                "X-Upload-Content-Length" to artifact.bytes.toString()),body))
        return DriveUploadSession(URI(res.header("Location") ?: throw IOException("Missing upload session")),account,parentId,artifact.bytes,artifact.sha256)
    }
    /** Requery acknowledged bytes on every invocation, so interrupted chunks are not blindly retried.
     * Caller persists the session URL only in private encrypted job state, never logs it.
     * A cancellation callback may throw; invoke again with the same session after network recovery. */
    fun upload(session: DriveUploadSession, artifact: DriveEncryptedArtifact,
               progress: (Long,Long)->Unit = {_,_->}, ensureActive: ()->Unit = {}): DriveResponse {
        require(session.accountBinding == accountBinding() && session.bytes == artifact.bytes && session.sha256 == artifact.sha256)
        artifact.checkUnchanged()
        fun sent(res: DriveResponse): DriveResponse {
            artifact.checkUnchanged()
            progress(artifact.bytes,artifact.bytes)
            return success(res)
        }
        fun put(range: String, bytes: ByteArray) = request("PUT",session.uri,
            mapOf("Content-Type" to "application/octet-stream","Content-Range" to range),bytes)
        fun offset(res: DriveResponse): Long {
            if (res.status == 404 || res.status == 410) throw DriveSessionExpired()
            if (res.status != 308) throw DriveHttpFailure(res.status)
            return DriveProtocol.acknowledged(res.header("Range"),artifact.bytes)
        }
        ensureActive()
        val status = put("bytes */"+artifact.bytes,ByteArray(0))
        if (status.status in 200..299) return sent(status)
        var pos = offset(status)
        progress(pos,artifact.bytes)
        RandomAccessFile(artifact.file,"r").use { f ->
            while (pos < artifact.bytes) {
                ensureActive()
                val chunk = ByteArray(minOf(DriveProtocol.CHUNK.toLong(),artifact.bytes-pos).toInt())
                f.seek(pos); f.readFully(chunk)
                val end = pos+chunk.size-1
                val res = put("bytes $pos-$end/"+artifact.bytes,chunk)
                if (res.status in 200..299) {
                    if (end+1 != artifact.bytes) throw IOException("Drive completed before final chunk")
                    return sent(res)
                }
                val next = offset(res)
                if (next <= pos || next > end+1) throw IOException("Unexpected upload progress; re-query session")
                pos = next
                progress(pos,artifact.bytes)
            }
        }
        throw IOException("Upload requires final server confirmation")
    }
    /** Verify server's content metadata before recording completion locally. */
    fun verifyUpload(response: DriveResponse, artifact: DriveEncryptedArtifact, session: DriveUploadSession): String {
        require(session.accountBinding == accountBinding() && session.bytes == artifact.bytes && session.sha256 == artifact.sha256)
        val item = success(response).json()
        require(item.getString("size").toLong() == artifact.bytes && item.getString("sha256Checksum") == artifact.sha256) {
            "Uploaded Drive object size/checksum mismatch"
        }
        val id = DriveProtocol.id(item.getString("id"))
        verifyRemoteObject(session.accountBinding, session.folderId, id, artifact.bytes, artifact.sha256)
        return id
    }
    /** Fresh metadata must agree with the user's reselected folder and listed encrypted file. */
    fun verifyDownloadTarget(record: DriveDownloadRecord) {
        verifyRemoteObject(record.accountBinding, record.folderId, record.fileId, record.bytes, record.sha256)
    }
    private fun verifyRemoteObject(binding: String, folderId: String, fileId: String, bytes: Long, sha: String) {
        require(binding == accountBinding())
        val user = account()
        require(user.getString("permissionId") == binding) { "Account changed" }
        val item=success(request("GET",URI(base+"files/"+DriveProtocol.id(fileId)+"?fields=id,size,sha256Checksum,parents,trashed,mimeType,appProperties&supportsAllDrives=true"))).json()
        val parents=item.getJSONArray("parents")
        require(item.getString("id")==fileId && !item.getBoolean("trashed") &&
            item.getString("mimeType")=="application/octet-stream" &&
            item.getJSONObject("appProperties").getString("relayBackup")=="1" &&
            item.getString("size").toLong()==bytes && item.getString("sha256Checksum")==sha &&
            (0 until parents.length()).any { parents.getString(it)==folderId }) { "Selected Drive object changed" }
    }
    /** stage is a private per-job partial file chosen by the caller, never an existing user file.
     * Every response is bounded, and no range is appended before its length/header is checked. */
    fun download(fileId: String, stage: File, bytes: Long, sha256: String,
                 progress: (Long,Long)->Unit = {_,_->}, ensureActive: ()->Unit = {}) {
        require(bytes > 0 && sha256.matches(Regex("[0-9a-f]{64}")))
        val uri = URI(base+"files/"+DriveProtocol.id(fileId)+"?alt=media&supportsAllDrives=true")
        RandomAccessFile(stage,"rw").use { f ->
            var pos = f.length()
            require(pos in 0..bytes) { "Partial file exceeds expected size" }
            progress(pos,bytes)
            while (pos < bytes) {
                ensureActive()
                val end = pos+minOf(DriveProtocol.CHUNK.toLong(),bytes-pos)-1
                val res = request("GET",uri,mapOf("Range" to "bytes=$pos-$end"))
                if (res.status != 206) {
                    if (!(res.status == 200 && pos == 0L && end+1 == bytes && res.body.size.toLong() == bytes))
                        throw DriveHttpFailure(res.status)
                } else DriveProtocol.validateDownloadRange(res.header("Content-Range"),pos,end,bytes,res.body.size)
                f.seek(pos); f.write(res.body); f.fd.sync()
                pos = end+1
                progress(pos,bytes)
            }
        }
        if (DriveProtocol.sha256(stage) != sha256) throw DriveDownloadIntegrityFailure()
    }
}
