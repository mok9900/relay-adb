package kr.dot.relay

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kr.dot.relay.backup.*
import kotlinx.coroutines.*
import java.io.File
import java.io.IOException
import java.util.UUID

internal data class DriveBackupRow(val id: String, val name: String, val bytes: Long, val sha: String)
internal class DriveTransferModel(app: Application) : AndroidViewModel(app) {
    private var provider: DriveStorageProvider? = null
    private var destination: DriveDestination? = null
    var connected by mutableStateOf(false); private set
    var folderId by mutableStateOf(""); private set
    var folderName by mutableStateOf(""); private set
    var account by mutableStateOf(""); private set
    var status by mutableStateOf("Google Drive 연결 안 됨"); private set
    var active by mutableStateOf(false); private set
    var progress by mutableStateOf(0L); private set
    var total by mutableStateOf(0L); private set
    var rows by mutableStateOf<List<DriveBackupRow>>(emptyList()); private set
    var moreAvailable by mutableStateOf(false); private set
    private var nextPage: String? = null
    private var job: Job? = null
    private var staged: File? = null
    private var downloadStage: File? = null
    private var downloadRow: DriveBackupRow? = null
    private var downloadedVerified = false
    var artifact by mutableStateOf<DriveEncryptedArtifact?>(null); private set
    private var session: DriveUploadSession? = null
    var hasDownload by mutableStateOf(false); private set
    private val resolver get() = getApplication<Application>().contentResolver
    private fun temp() = File(getApplication<Application>().cacheDir, "relay-drive-${UUID.randomUUID()}.relayenv")
    private fun work(label: String, operation: suspend () -> Unit) {
        if (active) return
        active = true; status = label
        job = viewModelScope.launch {
            try { operation() }
            catch (e: CancellationException) { status = "중단됨. 같은 세션에서 다시 시작할 수 있습니다."; throw e }
            catch (e: DriveAuthorizationRequired) { status = "Google 승인 갱신 필요. 같은 계정과 폴더로 다시 연결하세요." }
            catch (e: Exception) { status = "작업 실패 (${e.javaClass.simpleName}). 원본을 변경하지 않았습니다." }
            finally { active = false }
        }
    }
    fun attach(d: DriveDestination) = work("선택된 폴더 검증") {
        val p=d.provider(); val id=d.folderId; val label=d.accountEmail
        val info = withContext(Dispatchers.IO) { p.folder(id) }
        // Changing account/folder invalidates the live upload session, not user files.
        if (folderId != id || account != label) { session = null; downloadRow = null; downloadStage?.delete(); downloadStage = null; hasDownload = false; rows = emptyList(); nextPage = null; moreAvailable = false }
        destination?.disconnect(); destination=d
        provider = p; connected=true; folderId = id; folderName = info.getString("name"); account = label
        status = "선택 폴더 확인 완료"
    }
    fun disconnect() {
        if (active) return
        destination?.disconnect(); destination=null; provider = null; connected=false; rows = emptyList()
        nextPage = null; moreAvailable = false; status = "앱에서 Drive 연결 정보 제거 완료"
    }
    fun stop() { job?.cancel() }
    fun loadList(next: Boolean = false) = work("백업 목록 조회") {
        val p = provider ?: throw DriveAuthorizationRequired()
        val response = withContext(Dispatchers.IO) { p.listBackups(folderId, if (next) nextPage else null) }
        val a = response.getJSONArray("files")
        val found = (0 until a.length()).mapNotNull {
            val obj = a.getJSONObject(it)
            val bytes = obj.optString("size").toLongOrNull() ?: return@mapNotNull null
            val sha = obj.optString("sha256Checksum")
            if (bytes <= 0 || !sha.matches(Regex("[a-f0-9]{64}"))) return@mapNotNull null
            DriveBackupRow(DriveProtocol.id(obj.getString("id")),obj.getString("name"),bytes,sha)
        }
        rows = if (next) (rows + found).distinctBy { it.id } else found
        nextPage = response.optString("nextPageToken").takeIf { it.isNotBlank() }
        moreAvailable = nextPage != null
        status = "검증 가능한 백업 ${rows.size}개"
    }
    fun quota() = work("용량 확인") {
        val p = provider ?: throw DriveAuthorizationRequired()
        val q = withContext(Dispatchers.IO) { p.quota().optJSONObject("storageQuota") }
        status = if (q == null) "Drive 용량 정보를 제공하지 않습니다." else "Drive 사용량 ${q.optString("usage","미확인")} B / 한도 ${q.optString("limit","미제공")} B"
    }
    fun createFolder(name: String) = work("선택 폴더 아래 새 폴더 만들기") {
        val p = provider ?: throw DriveAuthorizationRequired()
        val obj = withContext(Dispatchers.IO) { p.createFolder(folderId,name) }
        folderId = obj.getString("id"); folderName = obj.getString("name")
        session = null; rows = emptyList(); nextPage = null; moreAvailable = false
        status = "새 폴더 선택 완료"
    }
    fun prepare(uri: Uri, password: CharArray) {
        if (active) { password.fill('\u0000'); return }
        work("선택 패키지 인증") {
            val result = withContext(Dispatchers.IO) {
                val f = temp()
                try {
                    val size = resolver.query(uri,arrayOf(OpenableColumns.SIZE),null,null,null)?.use { c ->
                        if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
                    } ?: -1L
                    require(size > 0 && size < f.parentFile!!.usableSpace) { "패키지 크기 또는 여유 공간 부족" }
                    val ctx = currentCoroutineContext()
                    resolver.openInputStream(uri)?.use { input ->
                        f.outputStream().use { output ->
                            val b = ByteArray(128*1024); var read = 0L
                            while (true) { ctx.ensureActive(); val n = input.read(b); if (n < 0) break; read += n; require(read <= size); output.write(b,0,n) }
                            require(read == size)
                        }
                    } ?: throw IOException("읽기 실패")
                    DriveEncryptedArtifact.verify(f) { file ->
                        val entries = file.inputStream().use { PortableBackup.verify(it,password,file.length()) }
                        require(entries.any { it.path == "manifest.json" || it.path == "relay-incremental/index.bin" })
                    }
                } catch (e: Exception) { f.delete(); throw e }
                finally { password.fill('\u0000') }
            }
            staged?.delete(); staged = result.file; artifact = result; session = null
            status = "암호화 및 체크섬 검증 완료. 업로드 승인 대기."
        }
    }
    fun upload() = work("Drive 업로드") {
        val p = provider ?: throw DriveAuthorizationRequired()
        val a = artifact ?: throw IOException("검증 패키지 없음")
        val id = folderId
        val existing = session
        val uploadSession = withContext(Dispatchers.IO) { existing ?: p.beginUpload(id,a,UUID.randomUUID().toString()) }
        session = uploadSession
        val result = withContext(Dispatchers.IO) {
            val ctx = currentCoroutineContext()
            val response = p.upload(uploadSession,a,{ done,size -> progress=done; total=size },{ ctx.ensureActive() })
            p.verifyUpload(response,a)
        }
        session = null; artifact = null; staged?.delete(); staged=null
        status = "Drive 업로드 SHA-256 확인 완료 · 파일 ID $result"
    }
    fun download(row: DriveBackupRow,password:CharArray) {
        if (active) { password.fill('\u0000'); return }
        work("Drive 다운로드 및 무결성 확인") {
            try {
                val p = provider ?: throw DriveAuthorizationRequired()
                if (row != downloadRow) { downloadStage?.delete(); downloadStage = temp(); downloadRow = row }
                val target = requireNotNull(downloadStage)
                downloadedVerified = false; hasDownload = false
                withContext(Dispatchers.IO) {
                    require(row.bytes - target.length() < target.parentFile!!.usableSpace)
                    val ctx = currentCoroutineContext()
                    p.download(row.id,target,row.bytes,row.sha,{ done,size -> progress=done; total=size },{ ctx.ensureActive() })
                    target.inputStream().use { PortableBackup.verify(it,password,target.length()) }
                }
                downloadedVerified = true; hasDownload = true
                status = "Google Drive 체크섬 및 패키지 인증 완료. 암호화 파일로 저장하거나 복원 센터에서 열 수 있습니다."
            } finally { password.fill('\u0000') }
        }
    }
    fun saveDownload(uri:Uri) = work("암호화 파일 내보내기") {
        require(downloadedVerified)
        val file = requireNotNull(downloadStage)
        withContext(Dispatchers.IO) {
            val expected = requireNotNull(downloadRow)
            check(DriveProtocol.sha256(file) == expected.sha)
            resolver.openOutputStream(uri,"w")?.use { out -> file.inputStream().use { it.copyTo(out,128*1024) } }
                ?: throw IOException("저장 실패")
            val md = java.security.MessageDigest.getInstance("SHA-256")
            resolver.openInputStream(uri)?.use { input ->
                val b = ByteArray(128*1024); var count=0L
                while(true) { val n=input.read(b); if(n<0)break; md.update(b,0,n); count+=n }
                require(count==expected.bytes)
            } ?: throw IOException("저장 후 검증 실패")
            check(md.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == expected.sha)
        }
        status = "암호화 다운로드 파일 저장 및 재검증 완료"
    }
    fun discard() {
        if (active) return
        session = null; artifact = null; staged?.delete(); staged = null
        downloadStage?.delete(); downloadStage = null; downloadRow = null; downloadedVerified = false; hasDownload = false
        progress = 0; total = 0; status = "임시 암호화 파일 정리 완료"
    }
    override fun onCleared() { destination?.disconnect(); staged?.delete(); downloadStage?.delete(); super.onCleared() }
}

@Composable internal fun DriveTransferPanel(model: DriveTransferModel, connect: @Composable ()->Unit) {
    var password by remember { mutableStateOf("") }
    var subfolder by remember { mutableStateOf("") }
    var uploadConfirm by remember { mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && password.length >= 12) model.prepare(uri,password.toCharArray())
        password = ""
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) model.saveDownload(uri)
    }
    HorizontalDivider()
    Text("Google Drive 직접 연동", style = MaterialTheme.typography.titleMedium)
    connect()
    Text(model.status,style=MaterialTheme.typography.bodySmall)
    if (model.active) {
        if (model.total>0) LinearProgressIndicator(progress={ (model.progress.toDouble()/model.total).toFloat().coerceIn(0f,1f) },modifier=Modifier.fillMaxWidth())
        else LinearProgressIndicator(Modifier.fillMaxWidth())
        TextButton(model::stop) { Text("전송 중단") }
    }
    if (model.connected && model.folderId.isNotBlank()) {
        Text("선택 폴더: ${model.folderName} · ${model.account}")
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ model.loadList() },enabled=!model.active) { Text("백업 목록") }
            OutlinedButton(model::quota,enabled=!model.active) { Text("저장 용량") }
        }
        OutlinedTextField(subfolder,{subfolder=it},label={Text("하위 폴더 이름")},enabled=!model.active,modifier=Modifier.fillMaxWidth())
        TextButton({ model.createFolder(subfolder); subfolder="" },enabled=!model.active && subfolder.isNotBlank()) { Text("선택 폴더 아래 생성") }
        OutlinedTextField(password,{password=it},label={Text("백업 복구 암호")},visualTransformation=PasswordVisualTransformation(),enabled=!model.active,modifier=Modifier.fillMaxWidth())
        OutlinedButton({ pick.launch(arrayOf("*/*")) },enabled=!model.active && password.length>=12) { Text("암호화 백업 선택 및 검증") }
        if(model.artifact!=null) {
            Button({ uploadConfirm=true },enabled=!model.active) { Text("선택 폴더에 업로드 / 재개") }
        }
        if (uploadConfirm) AlertDialog(onDismissRequest={uploadConfirm=false},title={Text("Drive 전송 승인")},
            text={Text("검증된 암호화 백업 ${model.artifact?.bytes} B를 ${model.account}의 ${model.folderName}에 저장합니다.")},
            confirmButton={TextButton({uploadConfirm=false;model.upload()}){Text("업로드")}},
            dismissButton={TextButton({uploadConfirm=false}){Text("취소")}})
        model.rows.forEach { item ->
            Text("${item.name} · ${item.bytes} B")
            TextButton({model.download(item,password.toCharArray());password=""},enabled=!model.active && password.length>=12) { Text("다운로드 / 재개 및 인증") }
        }
        if(model.moreAvailable) TextButton({model.loadList(true)},enabled=!model.active){Text("다음 페이지")}
        if(model.hasDownload) OutlinedButton({save.launch("Relay-${UUID.randomUUID()}.relayenv")},enabled=!model.active){Text("검증된 다운로드 파일 저장")}
        TextButton(model::disconnect,enabled=!model.active){Text("앱 내 Drive 연결 해제")}
    }
    TextButton(model::discard,enabled=!model.active){Text("임시 암호화 파일 정리")}
}
