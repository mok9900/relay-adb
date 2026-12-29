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

private class DriveFull: IOException()
private class WifiTransferRequired : IOException("Wi-Fi 전용 전송 설정")
internal data class DriveBackupRow(val id: String, val name: String, val bytes: Long, val sha: String)
internal class DriveTransferModel(app: Application) : AndroidViewModel(app) {
    private val stageRoot=File(app.cacheDir,"relay-drive-stage").apply{mkdirs()}
    private val vault=DriveUploadVault(app,stageRoot)
    private val downloadVault=DriveDownloadVault(app,stageRoot)
    private var pendingDownload: PendingDriveDownload?=null
    var downloadPending by mutableStateOf(false); private set
    var downloadBlocked by mutableStateOf(false); private set
    var vaultReady by mutableStateOf(false); private set
    var vaultPending by mutableStateOf(false); private set
    var wifiOnly by mutableStateOf(true); private set
    var speedBytes by mutableStateOf(0L); private set
    private var transferStart=0L
    private var firstOffset:Long?=null
    fun chooseWifiOnly(value:Boolean){if(!active)wifiOnly=value}
    private fun networkAllowed() {
        if(!wifiOnly)return
        val cm=getApplication<Application>().getSystemService(android.net.ConnectivityManager::class.java)
        val network=cm?.activeNetwork
        if(network==null||cm?.getNetworkCapabilities(network)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)!=true)throw WifiTransferRequired()
    }
    private fun moved(done:Long,size:Long) {
        if(firstOffset==null){firstOffset=done;transferStart=android.os.SystemClock.elapsedRealtime()}
        val elapsed=android.os.SystemClock.elapsedRealtime()-transferStart
        progress=done;total=size
        speedBytes=if(elapsed>0)((done-(firstOffset?:done)).coerceAtLeast(0)*1000.0/elapsed).toLong() else 0
    }
    var vaultBlocked by mutableStateOf(false); private set
    private var savedPending: PendingDriveUpload?=null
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
    init { viewModelScope.launch {
        try { val saved=withContext(Dispatchers.IO){vault.load()}; if(saved!=null) { savedPending=saved;vaultPending=true;status="중단된 업로드 발견. 복구 암호 인증 및 같은 Drive 폴더 재승인 필요." } }
        catch(_:Exception) { vaultBlocked=true;status="저장 업로드 상태를 검증할 수 없습니다. 임시 상태를 정리해야 합니다." }
        try {
            val saved=withContext(Dispatchers.IO){downloadVault.load()}
            if(saved!=null){pendingDownload=saved;downloadPending=true;downloadStage=saved.stage;status="중단된 다운로드 발견. 동일 계정·폴더·파일을 다시 선택하고 복구 암호를 입력하세요."}
        } catch(_:Exception){downloadBlocked=true;status="저장 다운로드 상태가 손상되었거나 캐시가 없습니다. 임시 다운로드를 정리하세요."}
        finally{vaultReady=true}
    } }
    fun authenticateSaved(password:CharArray) {
        if(active){password.fill('\u0000');return}
        work("저장된 암호화 패키지 재검증") {
            try {
                val pending=requireNotNull(savedPending)
                val checked=withContext(Dispatchers.IO) {
                    val a=DriveEncryptedArtifact.verify(pending.stage){file->file.inputStream().use{PortableBackup.verify(it,password,Long.MAX_VALUE)}}
                    require(a.bytes==pending.session.bytes && a.sha256==pending.session.sha256)
                    a
                }
                artifact=checked;staged=checked.file;session=pending.session
                status="저장된 세션 및 패키지 확인. 기존 계정과 폴더에서 업로드 재개 가능."
            }finally{password.fill('\u0000')}
        }
    }
    private fun temp() = File(stageRoot, "relay-drive-${UUID.randomUUID()}.relayenv")
    private fun work(label: String, operation: suspend () -> Unit) {
        if (active) return
        active = true; status = label; progress=0L;total=0L;speedBytes=0L;firstOffset=null
        job = viewModelScope.launch {
            try { operation() }
            catch (e: CancellationException) { status = "중단됨. 같은 세션에서 다시 시작할 수 있습니다."; throw e }
            catch (e: DriveFull) { status="Drive 여유 공간이 부족합니다. 저장 공간을 확보한 뒤 다시 시도하세요." }
            catch (e: WifiTransferRequired) { status = "Wi-Fi 전용 설정에 따라 전송 중단. Wi-Fi 연결 후 재개하세요." }
            catch (e: DriveHttpFailure) { status = driveFailureHint(e) }
            catch (e: DriveAuthorizationRequired) { status = "Google 승인 갱신 필요. 같은 계정과 폴더로 다시 연결하세요." }
            catch (e: Exception) { status = "작업 실패 (${e.javaClass.simpleName}). 원본을 변경하지 않았습니다." }
            finally { active = false }
        }
    }
    fun attach(d: DriveDestination) = work("선택된 폴더 검증") {
        val p=d.provider(); val id=d.folderId; val label=d.accountEmail
        val info = try { withContext(Dispatchers.IO) {
            require(p.account().getString("permissionId")==d.binding())
            p.folder(id)
        } } catch(e:Exception) { d.disconnect(); throw e }
        // Changing account/folder invalidates the live upload session, not user files.
        if (folderId != id || destination?.binding() != d.binding()) { downloadRow = null; downloadedVerified=false; hasDownload = false; rows = emptyList(); nextPage = null; moreAvailable = false }
        destination?.disconnect(); destination=d
        provider = p; connected=true; folderId = id; folderName = info.getString("name"); account = label
        status = "선택 폴더 확인 완료"
    }
    val canReceive get() = connected && !active && vaultReady && !vaultPending && !vaultBlocked && artifact==null
    fun boundTo(approved:DriveDestination?) = approved!=null && approved===destination && canReceive
    fun approvedDestination() = destination.takeIf { canReceive }
    fun disconnect() {
        if (active) return
        destination?.disconnect(); destination=null; provider = null; connected=false; rows = emptyList()
        account = ""; folderId = ""; folderName = ""
        if (!vaultPending && !vaultBlocked) {
            staged?.delete(); staged = null; artifact = null; session = null
        }
        nextPage = null; moreAvailable = false; downloadedVerified=false;hasDownload=false;downloadRow=null;status = "앱에서 Drive 연결 정보 제거 완료. 암호화된 중단 파일은 명시적 정리 전까지 유지."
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
        require(!vaultPending && !vaultBlocked)
        val obj = withContext(Dispatchers.IO) { p.createFolder(folderId,name) }
        folderId = obj.getString("id"); folderName = obj.getString("name")
        session = null; rows = emptyList(); nextPage = null; moreAvailable = false
        downloadedVerified=false;hasDownload=false;downloadRow=null
        status = "새 폴더 선택 완료"
    }
    fun prepare(uri: Uri, password: CharArray, autoUpload:Boolean=false) {
        if (active || !vaultReady || vaultPending || vaultBlocked) { password.fill('\u0000'); return }
        // A failed replacement must never leave the preceding file available to send.
        staged?.delete(); staged = null; artifact = null; session = null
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
                        val entries = file.inputStream().use { PortableBackup.verify(it,password,Long.MAX_VALUE) }
                        require(entries.any { it.path == "manifest.json" || it.path == "relay-incremental/index.bin" })
                    }
                } catch (e: Exception) { f.delete(); throw e }
                finally { password.fill('\u0000') }
            }
            staged?.delete(); staged = result.file; artifact = result; session = null
            status = "암호화 및 체크섬 검증 완료. 업로드 승인 대기."
            if(autoUpload) uploadVerified()
        }
    }
    fun upload() = work("Drive 업로드") { uploadVerified() }
    private suspend fun uploadVerified() {
        status="Drive 전송 준비 중"
        val p = provider ?: throw DriveAuthorizationRequired()
        val a = artifact ?: throw IOException("검증 패키지 없음")
        networkAllowed()
        val id = folderId
        val existing = session
        require(existing==null || existing.folderId==id) { "이전 승인 폴더를 다시 선택하세요." }
        if(existing==null) withContext(Dispatchers.IO) {
            val q=p.quota().optJSONObject("storageQuota")
            val limit=q?.optString("limit")?.toLongOrNull()
            val used=q?.optString("usage")?.toLongOrNull()
            if(limit!=null && used!=null && limit-used<a.bytes) throw DriveFull()
        }
        val uploadSession = withContext(Dispatchers.IO) { val s=existing ?: p.beginUpload(id,a,UUID.randomUUID().toString());vault.save(s,a.file);s }
        session = uploadSession;vaultPending=true;savedPending=PendingDriveUpload(uploadSession,a.file)
        val result = withContext(Dispatchers.IO) {
            val ctx = currentCoroutineContext()
            val response = p.upload(uploadSession,a,{ done,size -> moved(done,size) },{ ctx.ensureActive(); networkAllowed() })
            status="원격 파일 및 SHA-256 확인 중"
            p.verifyUpload(response,a,uploadSession)
        }
        withContext(Dispatchers.IO){vault.clear()}
        savedPending=null;vaultPending=false;session = null; artifact = null; staged?.delete(); staged=null
        status = "Drive 업로드 SHA-256 확인 완료 · 파일 ID $result"
    }
    fun download(row: DriveBackupRow,password:CharArray) {
        if (active || !vaultReady || downloadBlocked) { password.fill('\u0000'); return }
        work("Drive 다운로드 및 무결성 확인") {
            downloadedVerified=false;hasDownload=false;downloadRow=null
            try {
                val p = provider ?: throw DriveAuthorizationRequired()
                val d = destination ?: throw DriveAuthorizationRequired()
                require(rows.any { it.id==row.id && it.bytes==row.bytes && it.sha==row.sha }) { "백업 목록을 새로 조회하세요." }
                networkAllowed()
                val prior = pendingDownload
                val pending = if(prior!=null) {
                    if(!prior.record.matches(d.binding(),folderId,row.id,row.bytes,row.sha)) {
                        status="기존 다운로드의 계정·폴더·파일 또는 체크섬과 다릅니다. 같은 파일을 다시 선택하거나 임시 다운로드를 정리하세요."
                        return@work
                    }
                    prior
                } else {
                    val name="relay-download-${UUID.randomUUID()}.relayenv"
                    val record=DriveDownloadRecord(d.binding(),folderId,row.id,row.bytes,row.sha,name)
                    val target=File(stageRoot,name)
                    withContext(Dispatchers.IO){p.verifyDownloadTarget(record)}
                    withContext(NonCancellable){
                        withContext(Dispatchers.IO){
                            require(target.createNewFile())
                            try{downloadVault.save(record,target)}catch(e:Exception){target.delete();throw e}
                        }
                        PendingDriveDownload(record,target).also { pendingDownload=it;downloadPending=true }
                    }
                }
                val target=pending.stage
                downloadStage=target;downloadRow=row
                downloadedVerified=false;hasDownload=false
                try{
                    withContext(Dispatchers.IO) {
                        p.verifyDownloadTarget(pending.record)
                        require(target.length() in 0..row.bytes && row.bytes-target.length() < target.parentFile!!.usableSpace)
                        val ctx=currentCoroutineContext()
                        p.download(row.id,target,row.bytes,row.sha,{ done,size -> moved(done,size) },{ ctx.ensureActive(); networkAllowed() })
                        target.inputStream().use { PortableBackup.verify(it,password,Long.MAX_VALUE) }
                    }
                }catch(e:DriveDownloadIntegrityFailure) {
                    withContext(Dispatchers.IO){downloadVault.discard()}
                    pendingDownload=null;downloadPending=false;downloadStage=null;downloadRow=null
                    status="다운로드 체크섬 불일치. 손상된 임시 파일만 제거했습니다. 다시 선택하세요."
                    return@work
                }
                downloadedVerified=true;hasDownload=true
                status="Google Drive 체크섬 및 복구 암호 인증 완료. 암호화 파일로 저장하거나 복원 센터에서 열 수 있습니다."
            } finally {password.fill('\u0000')}
        }
    }
    fun discardDownload() = work("다운로드 임시 상태 정리") {
        withContext(Dispatchers.IO){downloadVault.discard()}
        pendingDownload=null;downloadPending=false;downloadBlocked=false;downloadStage=null;downloadRow=null
        downloadedVerified=false;hasDownload=false
        status="다운로드 임시 파일 및 세션만 정리 완료"
    }
    fun saveDownload(uri:Uri) = work("암호화 파일 내보내기") {
        require(downloadedVerified && connected && destination!=null)
        val record=requireNotNull(pendingDownload).record
        val row=requireNotNull(downloadRow)
        require(record.matches(requireNotNull(destination).binding(),folderId,row.id,row.bytes,row.sha))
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
    fun discard() = work("임시 암호화 전송 상태 정리") {
        withContext(Dispatchers.IO){vault.clear();savedPending?.stage?.delete();downloadVault.discard()}
        savedPending=null;vaultPending=false;vaultBlocked=false;session = null; artifact = null; staged?.delete(); staged = null
        pendingDownload=null;downloadPending=false;downloadBlocked=false;downloadStage=null;downloadRow=null;downloadedVerified=false;hasDownload=false
        progress = 0; total = 0; status = "임시 암호화 파일 정리 완료"
    }
    override fun onCleared() { destination?.disconnect(); if(!vaultPending)staged?.delete(); if(!downloadPending)downloadStage?.delete(); super.onCleared() }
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
        if(model.speedBytes>0 && model.total>=model.progress) Text("평균 ${model.speedBytes} B/s · 약 ${(model.total-model.progress)/model.speedBytes}초 남음",style=MaterialTheme.typography.bodySmall)
        TextButton(model::stop) { Text("전송 중단") }
    }
    if (model.connected && model.folderId.isNotBlank()) {
        Text("선택 폴더: ${model.folderName} · ${model.account}")
        Row { Checkbox(model.wifiOnly,model::chooseWifiOnly,enabled=!model.active);Text("Wi-Fi 연결에서만 전송",Modifier.padding(top=12.dp)) }
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ model.loadList() },enabled=!model.active) { Text("백업 목록") }
            OutlinedButton(model::quota,enabled=!model.active) { Text("저장 용량") }
        }
        OutlinedTextField(subfolder,{subfolder=it},label={Text("하위 폴더 이름")},enabled=!model.active,modifier=Modifier.fillMaxWidth())
        TextButton({ model.createFolder(subfolder); subfolder="" },enabled=!model.active && !model.vaultPending && !model.vaultBlocked && subfolder.isNotBlank()) { Text("선택 폴더 아래 생성") }
        OutlinedTextField(password,{password=it},label={Text("백업 복구 암호")},visualTransformation=PasswordVisualTransformation(),enabled=!model.active,modifier=Modifier.fillMaxWidth())
        if(model.vaultPending && model.artifact==null) OutlinedButton({model.authenticateSaved(password.toCharArray());password=""},enabled=!model.active&&password.length>=12){Text("이전 업로드 암호 재인증")}
        OutlinedButton({ pick.launch(arrayOf("*/*")) },enabled=!model.active && model.vaultReady && !model.vaultPending && !model.vaultBlocked && password.length>=12) { Text("암호화 백업 선택 및 검증") }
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
    if(model.downloadPending || model.downloadBlocked) {
        Text("다운로드 임시 파일은 연결 해제·앱 재시작 시에도 보존됩니다. 같은 계정, 폴더, 파일을 다시 선택하고 복구 암호를 입력해야 재개됩니다.",style=MaterialTheme.typography.bodySmall)
        TextButton(model::discardDownload,enabled=!model.active && model.vaultReady){Text("임시 다운로드만 정리")}
    }
    if(model.vaultPending || model.vaultBlocked) Text("보존된 세션은 임시 정리 전까지 유지됩니다. Drive 계정과 폴더를 변경하지 마세요.",style=MaterialTheme.typography.bodySmall)
    TextButton(model::discard,enabled=!model.active && model.vaultReady){Text("임시 암호화 파일 및 전송 세션 정리")}
}
