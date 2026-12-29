package kr.dot.relay

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.Image
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kr.dot.relay.backup.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

internal enum class BackupMode(val title:String) { QUICK("빠른 환경 백업"), APPLICATION("앱 APK 백업"), FULL_ACCESSIBLE("승인 범위 전체 백업"), CUSTOM("사용자 선택 백업"), MIGRATION("에뮬레이터 이전용") }

internal data class SelectedBackupFile(val uri: Uri, val name: String, val bytes: Long, val mime: String)

internal object BackupFileSelection {
    private val supportedExtensions = setOf("jpg","jpeg","png","webp","gif","heic","heif","dng","mp4","mov","mkv","webm",
        "bmp","tiff","m4v","avi","3gp","mp3","wav","m4a","aac","flac","ogg","opus","amr","pdf","txt","csv","doc","docx","xls","xlsx","ppt","pptx","odt","ods","odp")
    private val forbidden = Regex("(?i)(password|passwd|cookie|token|credential|secret|keystore|private.?key|session|auth|암호|비밀번호|인증|토큰|쿠키|보안키|복구키)")
    fun validate(name: String): String {
        require(name.isNotBlank() && !name.startsWith(".") && name.toByteArray(Charsets.UTF_8).size <= 220 && name.none { it.isISOControl() || it == '/' || it == '\\' }) { "지원하지 않는 파일명" }
        require(!forbidden.containsMatchIn(java.text.Normalizer.normalize(name,java.text.Normalizer.Form.NFKC))) { "인증·보안 정보로 보이는 파일은 제외됩니다." }
        require(name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) in supportedExtensions) { "지원되는 일반 문서·사진·영상·음악만 선택하세요." }
        return name.replace(Regex("[<>:\"|?*]"), "_")
    }
}

internal class BackupCenterModel(app: Application) : AndroidViewModel(app) {
    private val resolver get() = getApplication<Application>().contentResolver
    private val engine get() = ApplicationBackupEngine(getApplication<Application>())
    private val journal = BackupJobJournal(File(app.noBackupFilesDir,"backup-job-v1.bin"))
    private var job: Job? = null
    var writtenBytes by mutableStateOf(0L); private set
    var plannedBytes by mutableStateOf(0L); private set
    private var previewConnection:SharedConnection?=null
    fun cancel() {
        treeCancelled.set(true)
        val conn = previewConnection ?: adb
        conn?.cancelled = true
        job?.cancel()
        if(conn!=null) viewModelScope.launch(Dispatchers.IO) { conn.interrupt() }
    }
    var adb by mutableStateOf<SharedConnection?>(null); private set
    var volumes by mutableStateOf<List<SharedVolume>>(emptyList()); private set
    var volume by mutableStateOf<SharedVolume?>(null); private set
    var directory by mutableStateOf(""); private set
    var listing by mutableStateOf<List<AdbNode>>(emptyList()); private set
    var rules by mutableStateOf<Map<String,Boolean>>(emptyMap()); private set
    var page by mutableStateOf(0)
    var settingsIncluded by mutableStateOf(false)
    var output by mutableStateOf(0)
    var pendingShare by mutableStateOf(false)
    var attemptedPath by mutableStateOf<String?>(null); private set
    var retryScan by mutableStateOf(false); private set
    fun retryFolder(relay:RelayModel) {
        val previous=attemptedPath ?: return
        browse(relay,previous.takeIf { it.startsWith("/") }?.removePrefix("/"))
    }
    fun markVisible(items:List<AdbNode>){
        if(active)return
        val vol=volume ?: return
        val paths=items.mapNotNull { item ->
            val relative=AdbSelection.child(directory,item.name)
            relative.takeIf{item.exclusion==null && runCatching { vol.exportReason(it)==null }.getOrDefault(false)}
        }.toSet()
        val kept=rules.filterKeys { key->
            val first=key.removePrefix(if(directory.isEmpty()) "" else "$directory/").substringBefore('/')
            !AdbSelection.below(key,directory) || AdbSelection.child(directory,first) !in paths
        }
        rules=if(AdbSelection.selected(directory,kept)) kept else kept+paths.associateWith{true}
        treeScan=null
    }
    var lastVault by mutableStateOf<File?>(null); private set
    val vaultDir = File(app.filesDir,"verified-backups").apply{mkdirs()}
    var vaultFiles by mutableStateOf<List<File>>(emptyList()); private set
    fun refreshVault() {
        viewModelScope.launch {
            vaultFiles=withContext(Dispatchers.IO){vaultDir.listFiles()?.filter{it.isFile && it.extension=="relayenv"}?.sortedByDescending{it.lastModified()}.orEmpty()}
        }
    }
    fun clearSelection() {
        if(active) return
        adb = null; volume=null; volumes=emptyList(); directory=""; listing=emptyList(); rules=emptyMap()
        treeScan=null; files=emptyList(); excludedFiles=0; selectedApps=emptySet(); inventory=null
        retryScan=false; output=0; pendingShare=false; attemptedPath=null; settingsIncluded=false; mode=BackupMode.CUSTOM; backupVerified=false;lastVault=null
        stage="대기";status="원본을 선택하세요."
    }
    fun mark(path:String,selected:Boolean) {
        if(active) return
        treeScan=null
        rules=AdbSelection.change(rules,path,selected)
    }
    fun browse(relay: RelayModel, path:String?=null) = work("ADB 폴더 확인") {
        retryScan=false
        attemptedPath=path?.let { "/$it" } ?: "내부 저장소"
        val conn=if(page==1) relay.backupConnection() else adb ?: relay.backupConnection()
        previewConnection=conn
        conn.cancelled=false
        val result=withContext(Dispatchers.IO) {
            val mounted=conn.volumes()
            val vol=SharedVolume("/","Device",conn.target.user)
            val nodes=conn.access(vol).list(path ?: mounted.first().path.trimStart('/'))
            Triple(mounted,vol,nodes.sortedWith(compareBy<AdbNode> { !it.directory }.thenBy { it.name.lowercase() }))
        }
        if(adb?.target!==conn.target || adb?.current!=true || volume!=result.second || volumes!=result.first){
            val sameLocal=adb?.sameDevice==true && conn.sameDevice && volume==result.second && volumes==result.first
            if(!sameLocal)rules=emptyMap()
            treeScan=null; files=emptyList(); excludedFiles=0
            if(!conn.sameDevice) { selectedApps=emptySet(); output=0; pendingShare=false; attemptedPath=null; settingsIncluded=false; mode=BackupMode.CUSTOM; inventory=null }
        }
        adb=conn; volumes=result.first; volume=result.second; directory=path ?: result.first.first().path.trimStart('/'); listing=result.third
        attemptedPath=null
        stage="읽기 확인"; status="폴더 항목 ${listing.size}개 · 목록 조회 성공"
        if(page==1) page=2
    }
    fun analyze() {
        val conn=adb
        if(conn==null || mode==BackupMode.APPLICATION || rules.isEmpty()) { page=3; return }
        attemptedPath=null
        val vol=requireNotNull(volume)
        val snapshot=rules.toMap()
        treeScan=null
        work("선택한 폴더 분석") {
            retryScan=true
            conn.cancelled=false
            val scan=withContext(Dispatchers.IO) {
                require(volumes == conn.volumes()){"저장소가 변경됐습니다."}
                scanAdbTree(vol,snapshot,conn.access(vol),onDirectory={folder->status="조회 중  /$folder"}) { count,size -> status="확인한 파일 ${count}개 · $size B" }
                    .also { require(volumes==conn.volumes()){"저장소가 변경됐습니다."} }
            }
            treeScan=scan
            retryScan=false
            val missed=scan.skips.count { it.reason.startsWith("ADB 응답 중단") }
            stage=if(missed==0)"분석 완료" else "일부 항목 미확인"
            status="ADB 파일 ${scan.files.size}개 · 제외 ${scan.skips.size}건"
            page=3
        }
    }
    private fun startCheckpoint(): UUID {
        val previous=journal.read()
        if (previous!=null && previous.state !in setOf(BackupJobState.COMPLETED,BackupJobState.PARTIALLY_COMPLETED,BackupJobState.CANCELLED,BackupJobState.FAILED))
            journal.update(previous.jobId,BackupJobState.CANCELLED,previous.verifiedBytes)
        val id=UUID.randomUUID();journal.create(id,BackupJobKind.BACKUP)
        for (state in listOf(BackupJobState.SCANNING,BackupJobState.ESTIMATING,BackupJobState.AWAITING_CONFIRMATION,BackupJobState.EXPORTING)) journal.update(id,state,0)
        return id
    }
    var mode by mutableStateOf(BackupMode.CUSTOM); private set
    fun chooseMode(value:BackupMode) {
        if(active)return
        mode=value
        settingsIncluded=value in setOf(BackupMode.FULL_ACCESSIBLE,BackupMode.QUICK,BackupMode.MIGRATION)
        if(value==BackupMode.QUICK) selectedApps=emptySet()
        if(value==BackupMode.APPLICATION) { rules=emptyMap(); files=emptyList(); treeScan=null; excludedFiles=0 }
        if(value==BackupMode.FULL_ACCESSIBLE && adb!=null) mark(volumes.first().path.trimStart('/'),true)
    }
    var active by mutableStateOf(false); private set
    var stage by mutableStateOf("대기"); private set
    var status by mutableStateOf("사용자가 선택한 파일과 APK만 수집합니다."); private set
    var files by mutableStateOf<List<SelectedBackupFile>>(emptyList()); private set
    var excludedFiles by mutableStateOf(0); private set
    var treeScan by mutableStateOf<SafTreeScan?>(null); private set
    private val treeCancelled=java.util.concurrent.atomic.AtomicBoolean(false)
    private var restoredTreeDirs:List<String> = emptyList()
    private var restoredTreeMime:Map<String,String> = emptyMap()
    var safeSettingsMetadata by mutableStateOf<Map<String,String>>(emptyMap()); private set
    fun scanTree(uri:Uri) = work("선택 폴더 분석") {
        treeScan=null
        treeCancelled.set(false)
        val selected=withContext(Dispatchers.IO){SafTreeScanner(getApplication<Application>()).scan(uri,cancelled={treeCancelled.get()})}
        treeScan=selected;stage="대기";status="선택 폴더: 파일 ${selected.files.size}개 · 디렉터리 ${selected.directories.size}개 · 제외 ${selected.skips.size}건"
    }
    fun clearTree(){if(!active)treeScan=null}
    private var stagingIncremental = false
    var inventory by mutableStateOf<AppInventory?>(null); private set
    var selectedApps by mutableStateOf<Set<String>>(emptySet()); private set
    var backupVerified by mutableStateOf(false); private set
    var restoreSummary by mutableStateOf(""); private set
    var restorePlan by mutableStateOf<RestorePlan?>(null); private set
    var installMessage by mutableStateOf(BackupPackageInstaller.message(app)); private set
    var installPending by mutableStateOf(BackupPackageInstaller.pending(app)); private set
    fun refreshInstallStatus() { installPending = BackupPackageInstaller.pending(getApplication<Application>()); installMessage = BackupPackageInstaller.message(getApplication<Application>()) }
    fun cancelInstall() = work("설치 세션 종료") { withContext(Dispatchers.IO) { BackupPackageInstaller.cancel(getApplication<Application>()) }; refreshInstallStatus(); stage = "대기" }
    fun install(app: RestoreApp) = work("APK 설치 요청") {
        val root = staging ?: error("검증된 백업이 없습니다.")
        require(restorePlan?.items?.any { it.app == app && it.status == RestoreStatus.INSTALL_CANDIDATE } == true && restorePlan?.hasCapacity == true)
        val copies = restoredEntries.toList()
        withContext(Dispatchers.IO) { BackupPackageInstaller.request(getApplication<Application>(), app, root, copies) }
        refreshInstallStatus(); stage = "Android 설치 승인 대기"
    }
    init {
        val oldScratch=getApplication<Application>().cacheDir.listFiles()?.filter { it.isDirectory && it.name.matches(Regex("relay-(restore|incremental-scratch)-[0-9a-f-]{36}")) }.orEmpty()
        viewModelScope.launch(Dispatchers.IO){ oldScratch.forEach { it.deleteRecursively() } }
    }
    private var staging: File? = null
    private var restoredEntries: List<PortableBackup.Entry> = emptyList()
    val canExportFiles: Boolean get() = staging != null && (restoredEntries.any { it.path.startsWith("files/") } || restoredTreeDirs.isNotEmpty())
    private fun invalidateRestore():File? {
        val old=staging;staging=null;restoredEntries=emptyList();restorePlan=null;restoreSummary="";stagingIncremental=false;restoredTreeDirs=emptyList();restoredTreeMime=emptyMap();safeSettingsMetadata=emptyMap();incrementalReady=false;incrementalPoint=null
        return old
    }

    private fun work(label: String, operation: suspend () -> Unit) {
        if (active) return
        active = true
        plannedBytes=0L;writtenBytes=0L
        stage = label
        job = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { operation() }
            catch (e: CancellationException) { stage = "취소"; status = "작업 중단. 미완성 결과를 사용하지 마세요. 새 폴더의 검증된 파일 외에 남은 파일을 확인하세요."; throw e }
            catch (e: AdbQueryInterrupted) { stage="실패"; status=e.message.orEmpty() }
            catch (e: SourceChanged) { stage="실패"; status="연결 상태가 바뀌었습니다. 무선 ADB를 확인하고 원본 기기를 다시 선택하세요." }
            catch (e: java.io.EOFException) {
                stage="실패"
                status=if(label=="암호화·저장") "원본 또는 검증 데이터가 중간에 끊겨 백업을 완료하지 못했습니다. 선택 확인 후 다시 시도하세요."
                    else "데이터가 끝까지 도착하지 않았습니다. 연결과 원본을 확인하고 다시 시도하세요."
            }
            catch (e: Exception) { stage = "실패"; status = "작업 실패: " + e.javaClass.simpleName + (e.message?.take(160)?.let { ": $it" } ?: "") }
            finally { previewConnection=null; active = false }
        }
    }

    fun scan() = work("기기 분석") {
        val found = withContext(Dispatchers.IO) { engine.scan() }
        inventory = found
        selectedApps = selectedApps.intersect(found.apps.map { it.packageName }.toSet())
        stage = "대기"
        status = "현재 사용자에서 조회 가능한 앱 ${found.apps.size}개. 앱 내부 데이터는 수집하지 않습니다."
    }
    fun chooseAllReadableApps() {
        if(active || mode!=BackupMode.FULL_ACCESSIBLE)return
        val found=inventory?:return
        selectedApps=found.apps.filter{it.installed && !it.system && it.apkComplete}.map{it.packageName}.toSet()
        status="현재 사용자에서 확인된 읽기 가능한 사용자 앱 ${selectedApps.size}개 선택. 저장 전 범위를 다시 승인하세요."
    }
    fun chooseApp(id: String, checked: Boolean) {
        if (!active) selectedApps = if (checked) selectedApps + id else selectedApps - id
    }
    fun chooseFiles(uris: List<Uri>) = work("파일 검사") {
        files=emptyList();excludedFiles=0
        val (chosen, skipped) = withContext(Dispatchers.IO) {
            var excluded = 0
            val list = uris.distinct().mapNotNull { uri ->
                runCatching {
                    require(uri.scheme == "content")
                    val row = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                        require(c.moveToFirst() && !c.isNull(0) && !c.isNull(1))
                        val size = c.getLong(1)
                        require(size >= 0)
                        SelectedBackupFile(uri, BackupFileSelection.validate(c.getString(0)), size, resolver.getType(uri) ?: "application/octet-stream")
                    } ?: throw IOException("파일 정보를 읽지 못했습니다.")
                    row
                }.getOrElse { excluded++; null }
            }
            list to excluded
        }
        files = chosen; excludedFiles = skipped
        stage = "대기"
        status = "선택 파일 ${chosen.size}개 · 제외 ${skipped}개 (유형, 접근 또는 크기 제한)."
    }
    fun createBackup(uri: Uri?, password: CharArray, afterSave: ((File,CharArray)->Unit)? = null) {
        if (active) { password.fill('\u0000'); return }
        backupVerified = false
        val chosenMode=mode
        val cut = if(chosenMode==BackupMode.APPLICATION) emptyList() else files.toList()
        val selectionExclusions = if(chosenMode==BackupMode.APPLICATION) 0 else excludedFiles
        val packages = if(chosenMode==BackupMode.QUICK) emptySet() else selectedApps.toSet()
        val includeSettings = settingsIncluded && chosenMode!=BackupMode.APPLICATION
        val scanned = if(includeSettings) inventory else null
        val conn = adb
        val internal = if(uri==null) File(vaultDir,"Relay-"+UUID.randomUUID()+".relayenv") else null
        val tmp = internal?.let{File(vaultDir,it.name+".part")}
        lastVault=null
        val tree = if(chosenMode==BackupMode.APPLICATION)null else treeScan
        treeCancelled.set(false)
        work("암호화·저장") {
            try {
                val result = withContext(Dispatchers.IO) {
                    val id = startCheckpoint()
                    try {
                    if(uri!=null) require(uri.scheme == "content")
                    if(conn!=null) {
                        conn.cancelled=false
                        conn.check()
                        require(volumes==conn.volumes()){"저장소가 변경됐습니다."}
                        require(conn.sameDevice || (!includeSettings && packages.isEmpty() && chosenMode==BackupMode.CUSTOM))
                    }
                    val device = if(includeSettings) DeviceEnvironmentScanner.scan(getApplication<Application>()) else null
                    val export = engine.prepare(packages)
                    val fullInventory = if(chosenMode==BackupMode.FULL_ACCESSIBLE || includeSettings) scanned ?: engine.scan() else null
                    val eligibleFullApps=if(chosenMode==BackupMode.FULL_ACCESSIBLE) requireNotNull(fullInventory).apps.filter{it.installed && !it.system && it.apkComplete}.map{it.packageName}.toSet() else packages
                    val meta = JSONObject().apply {
                        put("format", 1); put("schema", 1); put("restoreEngine",1); put("migration",0); put("backupId", UUID.randomUUID().toString())
                        put("sourceAppVersion", BuildConfig.VERSION_NAME); put("backupType",chosenMode.name)
                        put("createdAt", java.time.Instant.now().toString())
                        put("scope", if(conn?.sameDevice==false) "approved-adb-files" else "explicitly-selected-local-user")
                        put("appPrivateData", "excluded")
                        put("credentials", "excluded")
                        put("explicitFileSelection", JSONObject().put("requested", cut.size+selectionExclusions).put("included",cut.size).put("excluded",selectionExclusions))
                        if(chosenMode==BackupMode.FULL_ACCESSIBLE) put("fullScope",JSONObject().put("scope","current user, selected SAF files/folders; non-system readable APKs").put("visibleApps",requireNotNull(fullInventory).apps.size).put("eligibleApks",eligibleFullApps.size).put("selectedApks",packages.size).put("notSelectedOrUnavailable",requireNotNull(fullInventory).apps.count{it.packageName !in packages}))
                        put("files", JSONArray(cut.mapIndexed { index, f -> JSONObject().put("path", "files/$index-${f.name}").put("length", f.bytes).put("mime", f.mime) }))
                    }
                    fun json(path: String, value: String): PortableBackup.Source {
                        val b = value.toByteArray(Charsets.UTF_8)
                        return PortableBackup.Source(path, b.size.toLong()) { b.inputStream() }
                    }
                    val sources = mutableListOf(
                        json("manifest.json", meta.toString()),
                        json("environment.json", device?.toJson()?.toString() ?: "{}"),
                        json("apps-index.json", export.indexJson().toString())
                    )
                    if (includeSettings && fullInventory != null) sources += json("local-inventory.json", fullInventory.toJson().toString())
                    if(tree!=null){
                        val index=tree.manifestJson().toString()
                        require(index.toByteArray().size<=32_000_000){"목록이 너무 큽니다. 폴더별로 나누어 선택하세요."}
                        sources+=json("tree-index.json",index); sources.addAll(tree.sources())
                    }
                    if(includeSettings) sources += json("relay-appearance.json", JSONObject().put("theme", getApplication<Application>().getSharedPreferences("appearance",android.content.Context.MODE_PRIVATE).getString("theme","SYSTEM")).toString())
                    cut.forEachIndexed { i, f ->
                        sources += PortableBackup.Source("files/$i-${f.name}", f.bytes) {
                            resolver.openInputStream(f.uri) ?: throw IOException("선택 파일 열기 실패")
                        }
                    }
                    (export.sources+export.icons).forEach { f ->
                        sources += PortableBackup.Source(f.path, f.length) { f.open() }
                    }
                    val total = sources.fold(0L) { n, f -> Math.addExact(n, f.length) }
                    journal.update(id,BackupJobState.PACKAGING,0)
                    journal.update(id,BackupJobState.ENCRYPTING,0)
                    val coroutine = currentCoroutineContext()
                    plannedBytes = total; writtenBytes = 0L
                    val watched = sources.mapIndexed { index,src -> PortableBackup.Source(src.path,src.length) {
                        status="원본 읽기 및 암호화  ${index+1} / ${sources.size}  ·  ${src.length} B"
                        object : java.io.FilterInputStream(src.open()) {
                            override fun read(): Int { coroutine.ensureActive(); return super.read().also { if(it>=0) writtenBytes++ } }
                            override fun read(b:ByteArray,off:Int,len:Int): Int {
                                coroutine.ensureActive(); return super.read(b,off,len).also { if(it>0) writtenBytes+=it }
                            }
                        }
                    } }
                    if(tmp!=null) require(tmp.parentFile!!.usableSpace > total + 32L*1024*1024) { "임시 저장 공간이 부족합니다." }
                    val saved = (tmp?.outputStream() ?: resolver.openOutputStream(requireNotNull(uri),"w"))?.use {
                        PortableBackup.write(it, password, watched)
                    } ?: throw IOException("선택 저장소를 열 수 없습니다.")
                    journal.update(id,BackupJobState.VERIFYING,0)
                    stage="암호화 파일 검증"
                    status="저장한 패키지 전체를 다시 읽어 원본 해시와 대조합니다."
                    val checked = (tmp?.inputStream() ?: resolver.openInputStream(requireNotNull(uri)))?.use {
                        PortableBackup.verify(object:java.io.FilterInputStream(it) {
                            override fun read(): Int { coroutine.ensureActive(); return super.read() }
                            override fun read(b:ByteArray,off:Int,len:Int): Int { coroutine.ensureActive(); return super.read(b,off,len) }
                        }, password, total)
                    } ?: throw IOException("저장 후 다시 읽기 실패")
                    if(conn!=null) require(volumes==conn.volumes()){"저장소가 변경됐습니다."}
                    check(saved == checked) { "저장 후 무결성 불일치" }
                    coroutine.ensureActive()
                    if(tmp!=null) check(tmp.renameTo(requireNotNull(internal))) { "보관함 저장 실패" }
                    val partial = export.apps.size!=packages.size || export.icons.size!=export.apps.size || tree?.skips?.isNotEmpty()==true || selectionExclusions>0 || (chosenMode==BackupMode.FULL_ACCESSIBLE && eligibleFullApps!=packages)
                    journal.update(id,if(partial) BackupJobState.PARTIALLY_COMPLETED else BackupJobState.COMPLETED,total)
                    "${checked.size}개 항목 · $total 바이트 검증, 파일 ${cut.size+(tree?.files?.size?:0)}개 · 개별 제외 ${selectionExclusions}건 · 앱 APK ${export.apps.size}/${packages.size} · 아이콘 ${export.icons.size}/${export.apps.size} · 폴더 제외 ${tree?.skips?.size?:0}건" to partial
                    } catch(e:Exception) { runCatching { journal.update(id, if(e is CancellationException) BackupJobState.CANCELLED else BackupJobState.FAILED, journal.read()?.verifiedBytes ?: 0L) }; throw e }
                }
                backupVerified = true
                stage = if(result.second) "부분 완료 · 패키지 검증됨" else "검증 완료"
                status = result.first
                if(internal!=null) {
                    lastVault=internal
                    refreshVault()
                    afterSave?.invoke(internal,password)
                }
            } finally { tmp?.delete(); password.fill('\u0000') }
        }
    }
    fun verifyRestore(uri: Uri, password: CharArray) {
        if (active || installPending) { password.fill('\u0000'); return }
        val old=invalidateRestore()
        work("복호화·무결성 검증") {
            val pendingRoot=File(getApplication<Application>().cacheDir,"relay-restore-${UUID.randomUUID()}")
            try {
            val next = withContext(Dispatchers.IO) {
                old?.deleteRecursively()
                val root = pendingRoot
                check(root.mkdir())
                try {
                    val capacity = (root.usableSpace - 32L*1024*1024).coerceAtLeast(0)
                    val ioContext=currentCoroutineContext()
                    val records = resolver.openInputStream(uri)?.use { raw -> PortableBackup.restore(object:java.io.FilterInputStream(raw){
                        override fun read():Int{ioContext.ensureActive();return super.read()}
                        override fun read(b:ByteArray,off:Int,len:Int):Int{ioContext.ensureActive();return super.read(b,off,len)}
                    }, password, root, capacity) }
                        ?: throw IOException("백업 파일 열기 실패")
                    require(records.any { it.path == "manifest.json" }) { "Relay 환경 매니페스트가 없습니다." }
                    require(File(root, "manifest.json").length() in 1..8_000_000)
                    val manifest = JSONObject(File(root, "manifest.json").readText())
                    require(BackupFormatCompatibility.supports(BackupFormatIdentity(manifest.getInt("format"),manifest.getInt("schema"),manifest.optInt("restoreEngine",1),manifest.optInt("migration",0))))
                    val appIndex = File(root, "apps-index.json")
                    require(appIndex.isFile && appIndex.length() in 1..16_000_000)
                    val array = JSONObject(appIndex.readText()).getJSONArray("apps")
                    fun strings(a: JSONArray?) = (0 until (a?.length() ?: 0)).map { a!!.getString(it) }.toSet()
                    val pm = getApplication<Application>().packageManager
                    val apps = (0 until array.length()).map { i ->
                        val a = array.getJSONObject(i)
                        val name = a.getString("packageName")
                        val paths = strings(a.optJSONArray("apkPaths"))
                        val apkRecords = records.filter { it.path.startsWith("apps/$name/") && it.path.endsWith(".apk") }
                        val reported = strings(a.optJSONArray("signerSha256"))
                        val base = apkRecords.firstOrNull { it.path == "apps/$name/base.apk" }
                        val archive = base?.let { pm.getPackageArchiveInfo(File(root,it.path).absolutePath,
                            android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES) }
                        val certs = archive?.signingInfo?.apkContentsSigners.orEmpty().map {
                            MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { b -> "%02x".format(b.toInt() and 255) }
                        }.toSet()
                        val complete = base != null && archive != null && archive.packageName == name && archive.longVersionCode == a.getLong("versionCode") &&
                            reported.isNotEmpty() && reported == certs && paths == apkRecords.map { it.path }.toSet() &&
                            apkRecords.size == a.getInt("apkCount") && a.optBoolean("apkComplete") && !a.isNull("nativeAbis")
                        RestoreApp(name, a.getLong("versionCode"), a.getInt("minSdk"), strings(a.optJSONArray("nativeAbis")),
                            certs, apkRecords.sumOf { it.length }, a.optBoolean("system") || name == getApplication<Application>().packageName || name == "kr.dot.relay", complete)
                    }
                    val installed = engine.scan().apps.associate { it.packageName to InstalledRestoreApp(it.versionCode, it.signerSha256) }
                    val plan = RestorePlanner.plan(apps, RestoreTarget(android.os.Build.VERSION.SDK_INT,
                        android.os.Build.SUPPORTED_ABIS.toSet(), installed), root.usableSpace,
                        records.filter { it.path.startsWith("files/") }.sumOf { it.length })
                    val treeIndex = File(root,"tree-index.json")
                    val treeResult = if(treeIndex.isFile){
                        require(treeIndex.length() in 1..32_000_000)
                        val t=JSONObject(treeIndex.readText());require(t.getInt("schema")==1 && t.getString("scope") in setOf("user-selected-saf-tree","user-selected-adb-tree"))
                        val arr=t.getJSONArray("directories")
                        val directories=(0 until arr.length()).map{ k ->
                            val row=arr.getJSONObject(k)
                            TreeRestoreDirectory(row.getString("path"), if(row.isNull("observedEmpty")) null else row.getBoolean("observedEmpty"))
                        }
                        val fs=t.getJSONArray("files")
                        val declared=(0 until fs.length()).map{ k ->
                            val row=fs.getJSONObject(k)
                            TreeRestoreFile(row.getString("path"),row.getLong("size"),row.getString("mime"))
                        }
                        TreeRestoreManifest.validate(declared,directories,records)
                        directories.map{it.path.removePrefix("files/")} to declared.associate{it.path to it.mime}
                    } else {
                        require(records.none { it.path=="files/tree" || it.path.startsWith("files/tree/") }) {"선택 폴더 매니페스트 누락"}
                        emptyList<String>() to emptyMap<String,String>()
                    }
                    val settingsMeta=if(manifest.optString("scope")=="explicitly-selected-local-user"){
                        val env=File(root,"environment.json")
                        if(env.isFile && env.length() in 1..8_000_000 && records.any{it.path=="environment.json"}) runCatching {
                            val e=JSONObject(env.readText())
                            if(e.optString("scope")!="local-current-user") emptyMap<String,String>()
                            else listOf("fontScale","accelerometerRotation").mapNotNull{k ->
                                (e.opt(k) as? String)?.takeIf{it.length<=32}?.let{k to it}
                            }.toMap()
                        }.getOrDefault(emptyMap()) else emptyMap()
                    }else emptyMap()
                    Triple(root, records, plan to Triple(treeResult.first,treeResult.second,settingsMeta))
                } catch (e: Exception) { root.deleteRecursively(); throw e }
                finally { password.fill('\u0000') }
            }
            staging?.deleteRecursively()
            staging = next.first
            stagingIncremental = false
            restoredEntries = next.second
            restorePlan = next.third.first
            restoredTreeDirs=next.third.second.first
            restoredTreeMime=next.third.second.second
            safeSettingsMetadata=next.third.second.third
            val docs = restoredEntries.count { it.path.startsWith("files/") }
            val apk = restoredEntries.count { it.path.startsWith("apps/") && it.path.endsWith(".apk") }
            stage = "복원 계획 대기"
            restoreSummary = "검증된 항목 ${restoredEntries.size}개, 사용자 파일 ${docs}개, APK ${apk}개. 호환 APK는 개별 승인 후 설치 요청 가능합니다. 앱 데이터·설정 자동 적용은 미지원입니다."
            status = "원본이나 대상 기기의 데이터를 변경하지 않았습니다."
            } finally {
                password.fill('\u0000')
                if(staging!=pendingRoot) withContext(NonCancellable+Dispatchers.IO){pendingRoot.deleteRecursively()}
            }
        }
    }

    fun exportRestoredFiles(tree: Uri) = work("사용자 파일 복원") {
        require(!installPending)
        val input = staging ?: throw IOException("검증된 백업이 없습니다.")
        val expected = restoredEntries.filter { it.path.startsWith("files/") }
        val (ok, failed, cleanupFailed, directoryCount) = withContext(Dispatchers.IO) {
            val ctx=currentCoroutineContext()
            ctx.ensureActive()
            val destination=SafRestoreDestination(getApplication<Application>(),tree)
            val dir=destination.create(destination.root,DocumentsContract.Document.MIME_TYPE_DIR,"Relay-Restore-${UUID.randomUUID()}",rootFolder=true)
            val createdFolders=mutableMapOf("" to dir)
            fun ensureFolder(relative:String):Uri {
                if(relative.isEmpty())return dir
                createdFolders[relative]?.let{return it}
                val name=relative.substringAfterLast('/');require(SafTreePolicy.safeName(name))
                val folder=destination.create(ensureFolder(relative.substringBeforeLast('/',"")),DocumentsContract.Document.MIME_TYPE_DIR,name)
                createdFolders[relative]=folder;return folder
            }
            for(relative in restoredTreeDirs.sortedBy{it.count{c->c=='/'}}){ctx.ensureActive();ensureFolder(relative)}
            var verified = 0
            var failures = 0
            var cleanup = 0
            for (entry in expected) {
                ctx.ensureActive()
                var created:Uri?=null
                fun cleanIncomplete() {
                    created?.let { doc -> if (!destination.deleteIncomplete(doc)) cleanup++ }
                }
                try {
                    val source = File(input, entry.path)
                    val relative=entry.path.removePrefix("files/");val folder=relative.substringBeforeLast('/',"")
                    val originalName = if (stagingIncremental || folder.isNotEmpty()) source.name else source.name.replaceFirst(Regex("^[0-9]+-"),"")
                    val knownTreeMime=restoredTreeMime[entry.path]
                    val name = if(knownTreeMime!=null){require(SafTreePolicy.safeFile(originalName,knownTreeMime));originalName}else BackupFileSelection.validate(originalName)
                    val out = destination.create(ensureFolder(folder), knownTreeMime ?: java.net.URLConnection.guessContentTypeFromName(name) ?: "application/octet-stream",name)
                    created=out
                    resolver.openOutputStream(out, "w")?.use { dest -> source.inputStream().use { from ->
                        val buf=ByteArray(128 * 1024)
                        while(true){ctx.ensureActive();val n=from.read(buf);if(n<0)break;dest.write(buf,0,n)}
                    } } ?: throw IOException("파일 저장 실패")
                    val hash = MessageDigest.getInstance("SHA-256")
                    var length = 0L
                    resolver.openInputStream(out)?.use { stream ->
                        val buf = ByteArray(128 * 1024)
                        while (true) {
                            ctx.ensureActive()
                            val n = stream.read(buf); if (n < 0) break
                            hash.update(buf, 0, n); length += n
                        }
                    } ?: throw IOException("복원 파일 읽기 실패")
                    val actual = hash.digest().joinToString("") { "%02x".format(it) }
                    check(actual.equals(entry.sha256, ignoreCase = true) && length == entry.length && destination.matchesCreated(out))
                    created=null
                    verified++
                } catch (e:CancellationException) {
                    cleanIncomplete()
                    throw e
                } catch (_: Exception) { failures++;cleanIncomplete() }
            }
            listOf(verified, failures,cleanup,createdFolders.size-1)
        }
        stage = if (failed == 0) "파일 복원 완료" else "부분 복원"
        status = "체크섬 확인 $ok/${expected.size}개, 실패 ${failed}개 (미완성 파일 정리 실패 $cleanupFailed 건). 하위 폴더 ${directoryCount}개 확인. 수정 시각 복원은 지원되지 않습니다. 기존 파일은 변경하지 않았습니다."
    }

    var chain by mutableStateOf<List<Uri>>(emptyList()); private set
    var incrementalReady by mutableStateOf(false); private set
    private var incrementalPoint: IncrementalArchive.RestorePoint? = null
    fun addChainPart(uri:Uri) {
        if(active || installPending || uri.scheme!="content" || uri in chain) return
        val old=invalidateRestore();viewModelScope.launch(Dispatchers.IO){old?.deleteRecursively()}
        chain=chain+uri
    }
    fun resetChain() {
        if(active || installPending) return
        if(stagingIncremental) { val old=invalidateRestore();viewModelScope.launch(Dispatchers.IO){old?.deleteRecursively()} }
        chain=emptyList(); incrementalReady=false; incrementalPoint=null
        status="증분 백업 목록 초기화. 원본 백업 파일은 변경하지 않았습니다."
    }
    private fun chainRestore(parts:List<Uri>,password:CharArray):Pair<File,IncrementalArchive.RestorePoint> {
        val cache=getApplication<Application>().cacheDir
        val scratch=File(cache,"relay-incremental-scratch-${UUID.randomUUID()}")
        val out=File(cache,"relay-restore-${UUID.randomUUID()}")
        check(scratch.mkdir())
        try {
            check(out.mkdir())
            val point=IncrementalArchive.restoreChain(parts.map { u -> { resolver.openInputStream(u) ?: throw IOException("백업 구성 요소 열기 실패") } },
                password,scratch,out,(cache.usableSpace-32L*1024*1024).coerceAtLeast(0))
            require(point.index.entries.all {
                it.path.startsWith("files/") && SafTreePolicy.validPath(it.path) && it.path.split('/').dropLast(1).all(SafTreePolicy::safeName) && runCatching { BackupFileSelection.validate(it.path.substringAfterLast('/')) }.isSuccess
            }) { "선택 파일 전용 증분 패키지 형식이 아닙니다." }
            return out to point
        } catch(e:Exception) { out.deleteRecursively(); throw e }
        finally { scratch.deleteRecursively() }
    }
    private fun acceptChain(result:Pair<File,IncrementalArchive.RestorePoint>) {
        staging?.deleteRecursively()
        staging=result.first
        stagingIncremental=true
        incrementalPoint=result.second
        val entries=result.second.index.entries
        restoredEntries=entries.map { PortableBackup.Entry(it.path,it.size,it.sha256) }
        incrementalReady=true
        restorePlan=null
        restoreSummary="증분 연쇄 인증 완료 · 파일 ${entries.size}개 · ${entries.sumOf{it.size}} B. 기존 대상 파일은 아직 변경하지 않았습니다."
        stage="증분 복원 준비"
    }
    fun verifyChain(password:CharArray) {
        if(active || installPending) {password.fill('\u0000'); return}
        val parts=chain.toList()
        val old=invalidateRestore()
        work("증분 연쇄 검증") {
            try { val result=withContext(Dispatchers.IO){old?.deleteRecursively();require(parts.isNotEmpty());chainRestore(parts,password)}
                acceptChain(result);status="전체 증분 연쇄 검증 완료. 새 폴더에 복원하거나 다음 증분을 만들 수 있습니다."
            } finally {password.fill('\u0000')}
        }
    }
    fun createIncremental(uri:Uri,password:CharArray,complete:Boolean) {
        if(active || installPending){password.fill('\u0000');return}
        val sourceFiles=files.toList()
        val tree=treeScan
        treeCancelled.set(false)
        val parts=chain.toList()
        val base=incrementalPoint
        val wasReady=incrementalReady
        val old=invalidateRestore()
        work("선택 파일 증분 백업") {
            try {
                withContext(Dispatchers.IO){old?.deleteRecursively()}
                require(complete && excludedFiles==0 && tree?.completeForIncremental!=false && (parts.isEmpty() || (wasReady && base!=null)))
                require(sourceFiles.map{it.name}.distinct().size==sourceFiles.size) {"동일 파일 이름은 구분할 수 없습니다."}
                val result=withContext(Dispatchers.IO) {
                    old?.deleteRecursively()
                    val sources=sourceFiles.map{f ->
                        IncrementalArchive.ApprovedSource(PortableBackup.Source("files/"+f.name,f.bytes) {
                            resolver.openInputStream(f.uri)?:throw IOException("원본 열기 실패")
                        },0L)
                    }
                    val allSources=sources+(tree?.files?.map{f->IncrementalArchive.ApprovedSource(PortableBackup.Source(f.path,f.length,f::open),f.modifiedMillis?:0L)}?:emptyList())
                    val scope=base?.index?.scopeId?:UUID.randomUUID()
                    val index=resolver.openOutputStream(uri,"w")?.use{IncrementalArchive.write(it,password,scope,allSources,true,base)}
                        ?:throw IOException("출력 파일 열기 실패")
                    val restored=chainRestore(parts+uri,password)
                    if(restored.second.index.id!=index.id || restored.second.index.digest()!=index.digest()) {
                        restored.first.deleteRecursively();error("증분 재검증 실패")
                    }
                    restored
                }
                chain=parts+uri
                acceptChain(result)
                status="새 증분 패키지 저장 후 전체 연쇄 체크섬 재검증 완료."
            } finally { password.fill('\u0000') }
        }
    }

    fun discard() {
        if (active || installPending) return
        val old=invalidateRestore();viewModelScope.launch(Dispatchers.IO){old?.deleteRecursively()}
    }
    override fun onCleared() { adb?.cancelled=true; adb?.interrupt(); staging?.deleteRecursively(); super.onCleared() }
}

@Composable internal fun BackupCenter(model: BackupCenterModel, drive: DriveTransferModel, relay: RelayModel, connect:()->Unit) {
    val page=model.page
    var password by remember(page){ mutableStateOf("") }
    var repeat by remember(page){ mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var details by rememberSaveable(page){ mutableStateOf(false) }
    var installChoice by remember { mutableStateOf<RestoreApp?>(null) }
    val context=androidx.compose.ui.platform.LocalContext.current
    val ready=!model.active && !drive.active && !model.installPending
    val local=model.adb?.sameDevice!=false
    val live=model.adb?.current!=false
    val tree=model.treeScan
    val apps=model.inventory?.apps.orEmpty().filter { it.packageName in model.selectedApps }
    val sourceBytes=model.files.sumOf { it.bytes } + (tree?.files?.sumOf{it.length}?:0L) + apps.sumOf{it.apkBytes}
    val skipped=(tree?.skips?.size?:0)+model.excludedFiles
    val count=model.files.size+(tree?.files?.size?:0)
    val hasSelection=model.rules.isNotEmpty() || model.files.isNotEmpty() || tree!=null || apps.isNotEmpty() || model.settingsIncluded
    val targets=listOf("이 앱의 암호화 보관함","Google Drive 직접 저장","저장할 위치 직접 지정","Drive 앱으로 저장","암호화 후 다른 앱에 공유")
    val stages=listOf("백업 및 마이그레이션","원본 기기 확인","백업할 항목","범위와 용량","저장 위치","암호화 및 최종 확인","백업 진행","결과","복원","백업 기록","Google Drive 연결 관리","예약 및 증분 백업","고급 전송")
    val scroll=rememberScrollState()
    LaunchedEffect(page) {
        scroll.scrollTo(0)
        if(page==9) model.refreshVault()
        if(page==8) while (true) { model.refreshInstallStatus(); delay(1500) }
    }
    LaunchedEffect(page,model.active,drive.active) {
        if(page==6 && !model.active && !drive.active) model.page=7
        if(page==7 && model.pendingShare) {
            model.pendingShare=false
            model.lastVault?.let { shareVault(context,it,model.output==3) }
        }
    }
    fun back(){
        if(page==2 && tab==0 && model.adb!=null && model.directory.isNotEmpty() && live)
            model.browse(relay,model.directory.substringBeforeLast('/',""))
        else model.page=if(page in 2..5) page-1 else 0
    }
    androidx.activity.compose.BackHandler(enabled=page!=0) {if(!model.active && !drive.active) back()}
    val selectTree=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()){ if(it!=null && model.adb==null)model.scanTree(it) }
    val selectFiles=rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { if(it.isNotEmpty() && model.adb==null)model.chooseFiles(it) }
    val save=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if(uri!=null && password.length>=12 && password==repeat && model.page==5 && model.output==2){
            model.page=6
            model.createBackup(uri,password.toCharArray())
        }
        password="";repeat=""
    }
    val open=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->
        if(uri!=null && password.isNotEmpty()) model.verifyRestore(uri,password.toCharArray())
        password=""
    }
    val output=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()){ if(it!=null)model.exportRestoredFiles(it) }
    @Composable fun secret(label:String,value:String,write:(String)->Unit) {
        OutlinedTextField(value,write,label={Text(label)},singleLine=true,visualTransformation=PasswordVisualTransformation(),
            enabled=ready,modifier=Modifier.fillMaxWidth())
    }
    @Composable fun destination() {
        if(drive.connected) {
            Text("Drive  ·  ${drive.account}  /  ${drive.folderName}",color=MaterialTheme.colorScheme.primary)
            OutlinedButton({drive.disconnect()},enabled=ready){Text("연결 해제 및 다시 선택")}
        } else DrivePickerConsent({ d -> if(d==null) drive.disconnect() else drive.attach(d) },ready)
    }
    @Composable fun option(title:String,chosen:Boolean,action:()->Unit){
        Row(Modifier.fillMaxWidth().selectable(chosen,enabled=ready,role=Role.RadioButton,onClick=action),
            verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){
            RadioButton(chosen,null,Modifier.padding(10.dp));Text(title)
        }
    }
    @Composable fun summary(){
        ElevatedCard(Modifier.fillMaxWidth()){
            Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(7.dp)) {
                Text(model.adb?.target?.model ?: android.os.Build.MODEL,style=MaterialTheme.typography.titleMedium)
                Text("파일 ${count}개   ·   APK ${apps.size}개   ·   원본 "+sizeLabel(sourceBytes))
                Text("폴더 ${tree?.directories?.count{it.path!="files/tree"}?:0}개   ·   빈 폴더 ${tree?.directories?.count{it.observedEmpty==true}?:0}개   ·   제외 ${skipped}건")
                Text("기기 설정 및 앱 목록 "+if(model.settingsIncluded)"포함" else "제외")
                if(page>=4) Text(targets[model.output]+if(model.output==1)"  ·  ${drive.account} / ${drive.folderName}" else "")
            }
        }
    }
    val canStart=ready && live && hasSelection && password.length>=12 && password==repeat && (model.output!=1 || drive.canReceive)
    Column(Modifier.fillMaxSize().padding(RelayDesign.pad)) {
        if(page in 1..7) {
            Text("새 백업   $page / 7",style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary)
            LinearProgressIndicator(progress={page/7f},modifier=Modifier.fillMaxWidth().padding(vertical=6.dp))
        }
        Text(stages[page],style=MaterialTheme.typography.titleLarge)
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll).padding(vertical=8.dp),
            verticalArrangement=Arrangement.spacedBy(10.dp)) {
            if(page!=0 && page!=10) {
                if(model.active || model.stage=="실패" || page in listOf(2,6,7,8,11,12)){
                    Text(model.stage+"  ·  "+model.status,style=MaterialTheme.typography.bodySmall,
                        color=if(model.stage=="실패")MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if(model.active) {
                    if(model.plannedBytes>0) {
                        LinearProgressIndicator(progress={ (model.writtenBytes.toDouble()/model.plannedBytes).toFloat().coerceIn(0f,1f) },modifier=Modifier.fillMaxWidth())
                        Text(sizeLabel(model.writtenBytes)+" / "+sizeLabel(model.plannedBytes))
                    } else LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            when(page){
                0 -> {
                    Text("파일과 앱을 선택해 암호화하고 다른 기기에서 복원하세요.")
                    Button({model.clearSelection();tab=0;model.page=1},enabled=ready,modifier=Modifier.fillMaxWidth()){Text("새 백업")}
                    listOf(8,9,10,11,12).forEach { n->
                        OutlinedButton({model.page=n},modifier=Modifier.fillMaxWidth()){ Text(stages[n]) }
                    }
                    if(model.installPending) Text("설치 승인 대기 중입니다. 복원에서 상태를 확인하세요.")
                    if(drive.vaultPending || drive.downloadPending) Text("중단된 전송이 있습니다. Google Drive 연결 관리에서 재개하세요.")
                }
                1 -> {
                    val d=relay.device
                    Text(d?.let{"${it.model}  ·  Android ${it.release}  ·  사용자 ${it.user}"}?:"인증된 ADB 기기 없음")
                    val diag=relay.diagnosis
                    Text("페어링  ${diag.pairing}   ·   TCP  ${diag.tcp}   ·   인증  ${diag.auth}")
                    Text(if(d!=null && !relay.needsTrust)"셸 연결됨 · 저장소를 열어 읽기 권한을 확인하세요." else "무선 디버깅을 연결한 뒤 기기를 확인하세요.")
                    Button({model.browse(relay)},enabled=ready && d!=null && !relay.needsTrust && !relay.busy,modifier=Modifier.fillMaxWidth()){Text("ADB로 저장소 열기")}
                    OutlinedButton({model.browse(relay,"")},enabled=ready && d!=null && !relay.needsTrust && !relay.busy){ Text("최상위 폴더 / 바로 열기") }
                    OutlinedButton(connect,enabled=ready){ Text("무선 ADB 연결") }
                    HorizontalDivider()
                    Text("이 기기에서 Android가 허용한 일부 파일만 선택하거나 앱만 백업할 때")
                    OutlinedButton({model.clearSelection();tab=0;model.page=2},enabled=ready){Text("기본 파일 선택기 사용")}
                }
                2 -> {
                    if(local) {
                        OutlinedButton({details=!details},enabled=ready){Text("백업 유형  ·  ${model.mode.title}  ▾")}
                        if(details) BackupMode.entries.forEach { type->
                            option(type.title,model.mode==type){
                                model.chooseMode(type); details=false
                                tab=if(type==BackupMode.APPLICATION)1 else 0
                            }
                        }
                        Row(Modifier.fillMaxWidth()) {
                            listOf("파일·폴더","앱 APK","설정").forEachIndexed {i,t->
                                FilterChip(tab==i,{tab=i},{Text(t)},enabled=ready && (model.mode!=BackupMode.APPLICATION || i==1),
                                    modifier=Modifier.padding(end=6.dp))
                            }
                        }
                    } else Text("연결한 기기의 파일만 백업합니다.")
                    if(tab==0 || !local){
                        if(model.adb!=null) AdbBrowser(model,relay)
                        else {
                            Text("Android 기본 선택기  ·  저장소 최상단은 ADB로 열 수 있어요.")
                            OutlinedButton({selectFiles.launch(arrayOf("*/*"))},enabled=ready){Text("파일 직접 선택")}
                            Text("파일 ${model.files.size}개")
                            OutlinedButton({selectTree.launch(null)},enabled=ready){Text("폴더 전체 선택 및 범위 분석")}
                            model.treeScan?.let {Text("폴더에서 파일 ${it.files.size}개 확인");TextButton(model::clearTree,enabled=ready){Text("폴더 선택 취소")}}
                        }
                    } else if(tab==1) {
                        if(model.mode==BackupMode.QUICK) Text("빠른 백업은 앱 목록만 포함합니다. APK는 사용자 선택 유형에서 고르세요.")
                        OutlinedButton(model::scan, enabled = !model.active) { Text("설치 앱 분석") }
                        model.inventory?.let { inv ->
                            Text("조회 앱 ${inv.apps.size}개 · 선택 ${model.selectedApps.size}개 · APK ${inv.apps.filter{it.packageName in model.selectedApps}.sumOf{it.apkBytes}} B")
                            if(model.mode==BackupMode.FULL_ACCESSIBLE) OutlinedButton(model::chooseAllReadableApps,enabled=!model.active){Text("현재 사용자 읽기 가능한 앱 전체 선택")}
                            OutlinedTextField(query, { query = it }, label = { Text("앱 이름 / 패키지 검색") }, modifier = Modifier.fillMaxWidth())
                            val visibleApps = remember(inv,query){inv.apps.filter { it.label.contains(query,true)||it.packageName.contains(query,true) }}
                            LazyColumn(Modifier.fillMaxWidth().height(320.dp)) { items(visibleApps,key={it.packageName}) { app ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    BackupAppIcon(app.packageName)
                                    Column(Modifier.weight(1f).padding(start=8.dp)) { Text(app.label); Text(app.packageName+"  ·  "+(app.versionName ?: app.versionCode.toString()), style = MaterialTheme.typography.bodySmall); Text("${app.apkBytes} B · ${if (app.system) "시스템" else "사용자"} · Android 백업 플래그 ${app.androidAllowBackup?.let{if(it)"허용 표시" else "비허용 표시"}?:"미확인"}", style = MaterialTheme.typography.labelSmall) }
                                    Checkbox(app.packageName in model.selectedApps, { model.chooseApp(app.packageName, it) }, enabled = !model.active && model.mode!=BackupMode.QUICK && app.apkComplete && !app.system)
                                }
                            }
                            }
                            Text("검색 결과 ${visibleApps.size}개. 시스템 APK는 호환성 위험으로 제외합니다.", style = MaterialTheme.typography.bodySmall)
                        }

                    } else {
                        Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                            Checkbox(model.settingsIncluded,{model.settingsIncluded=it},enabled=ready)
                            Text("기기 환경과 지원 설정, 설치 앱 목록 포함")
                        }
                        Text("계정, 인증 키, 앱 내부 데이터는 수집하지 않습니다. 복원 시 지원 설정을 확인하고 적용할 수 있습니다.")
                    }
                    if(model.mode==BackupMode.FULL_ACCESSIBLE && model.inventory==null) Text("앱 APK에서 설치 앱 분석을 실행하세요. 앱 파일은 직접 체크한 것만 포함합니다.")
                }
                3 -> {
                    summary()
                    Text("암호화 후 크기는 원본과 다를 수 있습니다. 압축, 목록 및 검증 정보가 포함됩니다.")
                    val interrupted=tree?.skips?.count { it.reason.startsWith("ADB 응답 중단") }?:0
                    if(interrupted>0) Text("ADB 응답 중단으로 ${interrupted}개 항목을 확인하지 못했습니다. 다시 분석하거나 해당 항목을 제외하고 진행하세요.",color=MaterialTheme.colorScheme.error)
                    if(skipped>0) {
                        TextButton({details=!details}){Text(if(details)"제외 내역 접기" else "제외 내역 보기")}
                        if(details){
                            if(model.excludedFiles>0) Text("기본 선택기에서 형식 또는 읽기 불가 ${model.excludedFiles}개")
                            tree?.skips?.groupingBy { it.reason }?.eachCount()?.forEach{(reason,n)->Text("$reason  ${n}건")}
                            if(!tree?.skips.isNullOrEmpty()) LazyColumn(Modifier.height(180.dp)){
                                items(tree!!.skips){Text(it.parentPath+" · "+it.reason,style=MaterialTheme.typography.bodySmall)}
                            }
                        }
                        if(model.adb!=null) TextButton(model::analyze,enabled=ready && live){Text("다시 분석")}
                    }
                    if(tree!=null && tree.files.isNotEmpty()) LazyColumn(Modifier.height(220.dp)){
                        items(tree.files){Text(it.path.removePrefix("files/tree/")+"  ·  "+sizeLabel(it.length),style=MaterialTheme.typography.bodySmall)}
                    }
                }
                4 -> {
                    targets.forEachIndexed { i,name -> option(name,model.output==i){model.output=i} }
                    if(model.output==3) Text("설치된 Google Drive 앱에서 계정과 저장 폴더를 직접 선택합니다. Relay의 OAuth 등록 없이 사용할 수 있습니다. 업로드 결과는 Drive 앱에서 확인하세요.")
                    if(model.output!=2) Text("앱을 삭제하면 보관함도 사라집니다. 중요한 백업은 다른 위치에도 저장하세요.")
                    Text("기기 여유 공간  "+sizeLabel(model.vaultDir.usableSpace))
                    if(model.output==1 && model.vaultDir.usableSpace<sourceBytes*2+32L*1024*1024)
                        Text("전송 중 암호화 사본 두 개를 보관할 공간이 부족할 수 있습니다. Drive 앱으로 저장하면 사본 하나만 사용합니다.")
                    if(model.output==1) {
                        destination()
                        Text(drive.status)
                        if(drive.connected) {
                            Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){
                                Checkbox(drive.wifiOnly,drive::chooseWifiOnly,enabled=ready);Text("Wi-Fi에서만 업로드")
                            }
                            OutlinedButton(drive::quota,enabled=ready){Text("Drive 용량 확인")}
                        }
                        if(!drive.canReceive && drive.connected && !drive.active) Text("이전 전송이 남아 있습니다. 연결 관리에서 재개 또는 정리하세요.")
                        Text("계정 선택 후 진행되지 않으면 ‘Drive 앱으로 저장’을 선택하세요.")
                    }
                }
                5 -> {
                    summary()
                    secret("복구 암호 · 12자 이상",password){password=it}
                    secret("복구 암호 확인",repeat){repeat=it}
                    if(repeat.isNotEmpty() && password!=repeat)Text("암호가 다릅니다.",color=MaterialTheme.colorScheme.error)
                    Text("암호를 잊으면 복원할 수 없습니다. 포함된 파일에 민감한 내용이 없는지 확인하세요.")
                    if(model.output==1)Text("시작하면 보관함에 검증된 백업을 만든 뒤 선택한 Drive 폴더로 업로드합니다.")
                }
                6,7 -> {
                    Text(if(model.backupVerified)"암호화 백업 검증 완료" else "백업 검증 미완료")
                    model.lastVault?.let{ f->
                        Text("보관함  ·  ${f.name}  ·  "+sizeLabel(f.length()))
                        if(page==7) {
                            if(model.output>=3)Text("외부 앱에서 저장을 마치고 업로드를 확인하세요. 이 앱에서는 보관함 파일만 검증했습니다.")
                            Button({shareVault(context,f,true)},enabled=ready){Text("Drive 앱으로 저장")}
                            OutlinedButton({shareVault(context,f)},enabled=ready){Text("다른 앱에 공유")}
                            OutlinedButton({model.page=9},enabled=ready){Text("복원 테스트 열기")}
                        }
                    }
                    if(model.output==1 && model.backupVerified) {
                        Text(drive.status)
                        if(drive.active && drive.total>0) {
                            LinearProgressIndicator(progress={(drive.progress.toDouble()/drive.total).toFloat().coerceIn(0f,1f)},modifier=Modifier.fillMaxWidth())
                            Text(sizeLabel(drive.progress)+" / "+sizeLabel(drive.total)+"  ·  "+sizeLabel(drive.speedBytes)+"/s")
                        }
                        if(page==7) OutlinedButton({model.page=10}){Text("Drive 상태 확인 및 재개")}
                    }
                    if(page==7 && !model.backupVerified) OutlinedButton({model.page=2}){Text("선택 확인 및 재시도")}
                }
                8 -> {
                    secret("복구 암호",password){password=it}
                    TextButton({model.page=9},enabled=ready){Text("보관함에서 복원")}
                    OutlinedButton({ open.launch(arrayOf("*/*")) }, enabled = !model.active && !model.installPending && password.isNotEmpty(), modifier = Modifier.fillMaxWidth()) { Text("백업 열기 및 전체 검증") }
                    if (model.restoreSummary.isNotBlank()) Text(model.restoreSummary)
                    if (model.installMessage.isNotBlank()) Text(model.installMessage)
                    if (model.installPending) OutlinedButton(model::cancelInstall, enabled = !model.active) { Text("설치 세션 취소") }
                    if (!context.packageManager.canRequestPackageInstalls()) OutlinedButton({ runCatching { context.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + context.packageName))) } }) { Text("Android 앱 설치 요청 설정") }
                    model.restorePlan?.let { plan ->
                        Text("호환성 검사 · 필요 ${plan.requiredBytes} B / 여유 ${plan.availableBytes} B")
                        plan.items.forEach { decision ->
                            Text("${decision.app.packageName}: ${decision.status} · ${decision.reason}", style = MaterialTheme.typography.bodySmall)
                            if (decision.status == RestoreStatus.INSTALL_CANDIDATE) OutlinedButton({ installChoice = decision.app }, enabled = plan.hasCapacity && !model.active && !model.installPending) { Text("APK 설치 요청") }
                        }
                    }
                    installChoice?.let { app -> AlertDialog(onDismissRequest = { installChoice = null }, title = { Text("APK 설치 확인") }, text = { Text("${app.packageName} · 버전 ${app.versionCode}. Android 설치 화면의 승인이 필요합니다. 앱 내부 데이터는 복원하지 않으며 시스템 앱 및 Relay-ADB 자체는 제외합니다.") }, confirmButton = { TextButton({ installChoice = null; model.install(app) }) { Text("설치 요청") } }, dismissButton = { TextButton({ installChoice = null }) { Text("취소") } }) }
                    if (model.canExportFiles) {
                        Button({ output.launch(null) }, enabled = !model.active) { Text("새 폴더에 파일 복원") }
                        OutlinedButton(model::discard, enabled = !model.active) { Text("임시 복원 데이터 지우기") }
                    }
                    SafeSettingRestorePanel(model.safeSettingsMetadata,model.active || model.installPending || drive.active || relay.busy)

                }
                9 -> {
                    Text("이 앱에서 검증한 보관함 파일입니다. 복원하려면 암호를 입력하세요.")
                    secret("복구 암호",password){password=it}
                    if(model.vaultFiles.isEmpty()) Text("아직 보관된 백업이 없습니다.")
                    model.vaultFiles.forEach { f->
                        Text(java.text.DateFormat.getDateTimeInstance().format(java.util.Date(f.lastModified()))+"  ·  "+sizeLabel(f.length()))
                        Text(f.name,style=MaterialTheme.typography.bodySmall)
                        Row {
                            TextButton({model.verifyRestore(vaultUri(context,f),password.toCharArray());password="";model.page=8},enabled=ready && password.isNotEmpty()){Text("검증 및 복원")}
                            TextButton({shareVault(context,f)},enabled=ready){Text("공유")}
                        }
                        if(drive.canReceive)TextButton({
                            drive.prepare(vaultUri(context,f),password.toCharArray())
                            password=""; model.page=10
                        },enabled=ready && password.length>=12){Text("Drive 전송 준비 · 검증 후 별도 승인")}
                        HorizontalDivider()
                    }
                    BackupSharePanel(password,{password=""},!ready)
                }
                10 -> DriveTransferPanel(drive){destination()}
                11 -> {ScheduledBackupPanel(); IncrementalBackupPanel(model,drive.active || relay.busy || model.installPending)}
                12 -> RemoteBackupPanel(relay,model.active || drive.active || model.installPending)
            }
        }
        if(page!=0) {
            HorizontalDivider()
            if(page==2 && model.adb!=null) {
                if(model.active) Text(model.stage+"  ·  "+model.status,style=MaterialTheme.typography.bodySmall,maxLines=2)
                if(model.stage=="실패" && live) {
                    val failed=model.attemptedPath
                    Text((failed?.let { "$it 열기 실패 · " } ?: "")+model.status,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall,maxLines=3)
                    if(failed!=null)TextButton({ model.retryFolder(relay) },enabled=ready){Text("폴더 다시 열기")}
                }
            }
            if(page in 2..5 && !live) {
                Text("연결이 바뀌었습니다. 원본 기기를 다시 확인하세요.",color=MaterialTheme.colorScheme.error)
                TextButton({model.page=1},enabled=ready){Text("원본 기기 다시 확인")}
            }
            Row(Modifier.fillMaxWidth(),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceBetween) {
                if(model.active || drive.active){
                    TextButton({if(model.active)model.cancel() else drive.stop()}){Text("작업 중단")}
                } else {
                    TextButton({model.page=if(page in 2..5) page-1 else 0}){Text(if(page in 2..5)"이전" else "백업 홈")}
                    when(page){
                        2-> Button({model.analyze()},enabled=ready && live && hasSelection && (model.mode!=BackupMode.FULL_ACCESSIBLE || model.inventory!=null)){ Text(if(model.retryScan && model.stage=="실패")"선택 유지 · 다시 분석" else "선택 완료 · 분석") }
                        3-> Button({model.page=4},enabled=ready && live){Text("저장 위치 선택")}
                        4-> Button({model.page=5},enabled=ready && live && (model.output!=1 || drive.canReceive)){Text("암호 설정")}
                        5-> Button({
                            if(model.output==2)save.launch("Relay-${UUID.randomUUID()}.relayenv")
                            else {
                                val target=model.output
                                val remote=drive.approvedDestination()
                                val folder=drive.folderId
                                model.page=6
                                model.createBackup(null,password.toCharArray()){f,chars->
                                    if(target==1 && drive.boundTo(remote) && folder==drive.folderId)
                                        drive.prepare(vaultUri(context,f),chars.copyOf(),true)
                                    if(target>=3) model.pendingShare=true
                                }
                                password="";repeat=""
                            }
                        },enabled=canStart){Text("백업 시작")}
                    }
                }
            }
        }
    }
}

@Composable private fun BackupAppIcon(packageName: String) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val image by produceState<android.graphics.Bitmap?>(null,packageName) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val icon = ApplicationBackupEngine(context).icon(packageName) ?: return@runCatching null
                val b = android.graphics.Bitmap.createBitmap(72,72,android.graphics.Bitmap.Config.ARGB_8888)
                icon.setBounds(0,0,72,72); icon.draw(android.graphics.Canvas(b)); b
            }.getOrNull()
        }
    }
    image?.let { Image(it.asImageBitmap(),contentDescription=null,modifier=Modifier.size(40.dp)) }
}

@Composable internal fun RemoteBackupPanel(model: RelayModel, blocked: Boolean) {
    var path by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    val d = model.device
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null && pass.length >= 12 && !blocked) model.exportSharedBackup(path,uri,pass.toCharArray())
        pass=""
    }
    HorizontalDivider()
    Text("ADB 연결 기기의 공유 파일", style=MaterialTheme.typography.titleMedium)
    if (d == null || model.needsTrust) {
        Text("먼저 무선 ADB에 연결하고 대상 기기를 확인하세요.")
        return
    }
    Text("${d.model} · Android 사용자 ${d.user}")
    if(model.remoteBackupActive) TextButton(model::cancelSharedBackup) { Text("ADB 파일 읽기 중단") }
    Text("공유 경로의 명시한 파일 하나를 ADB Sync로 읽고 직접 암호화합니다. 앱 비공개 데이터, 숨김 폴더, 보안 정보 및 전체 디렉터리 수집은 지원하지 않습니다.")
    OutlinedTextField(path,{path=it},label={Text("실제 파일 절대 경로")},placeholder={Text("/storage/emulated/${d.user}/Download/example.pdf")},modifier=Modifier.fillMaxWidth(),enabled=!model.busy&&!blocked)
    OutlinedTextField(pass,{pass=it},label={Text("복구 암호")},visualTransformation=PasswordVisualTransformation(),modifier=Modifier.fillMaxWidth(),enabled=!model.busy&&!blocked,singleLine=true)
    Button({confirm=true},enabled=!model.busy&&!model.terminalOpen&&!blocked&&pass.length>=12&&runCatching{kr.dot.relay.backup.SharedFilePathPolicy.requireAllowed(path,d.user)}.isSuccess) {Text("ADB 파일 백업")}
    if(confirm) AlertDialog(onDismissRequest={confirm=false},title={Text("대상 및 데이터 범위 확인")},
        text={Text("${d.model} · 사용자 ${d.user}\n$path\n이 파일과 비식별 환경/앱 목록 메타데이터만 암호화하여 선택 위치에 저장합니다. 인증 정보가 포함된 파일은 제외하세요.")},
        confirmButton={TextButton({confirm=false;save.launch("Relay-ADB-${UUID.randomUUID()}.relayenv")}){Text("저장 위치 선택")}},
        dismissButton={TextButton({confirm=false}){Text("취소")}})
}

@Composable private fun IncrementalBackupPanel(model: BackupCenterModel, blocked:Boolean) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var complete by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    val open=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if(uri!=null)model.addChainPart(uri) }
    val write=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")){uri->
        if(uri!=null && password.length>=12 && !blocked)model.createIncremental(uri,password.toCharArray(),complete)
        password="";complete=false
    }
    HorizontalDivider()
    OutlinedButton({expanded=!expanded},modifier=Modifier.fillMaxWidth()) {Text(if(expanded)"증분 백업 접기" else "증분 백업 및 연쇄 복원")}
    if(!expanded)return
    Text("직접 선택한 파일 집합만 지원. 동일 이름의 파일은 구분하지 못하며, APK/환경 설정의 증분은 아직 미지원입니다. 연쇄 검증에는 로컬 임시 공간이 필요합니다.")
    Text("부모 백업 → 다음 증분 순서대로 추가하세요. 연쇄 파일을 빠뜨리면 복원할 수 없습니다.")
    OutlinedButton({open.launch(arrayOf("*/*"))},enabled=!model.active&&!blocked){Text("기존 체인 구성 추가")}
    model.chain.forEachIndexed { index, uri -> Text("${index+1}. ${uri.lastPathSegment.orEmpty().takeLast(72)}",style=MaterialTheme.typography.bodySmall) }
    TextButton(model::resetChain,enabled=!model.active&&!blocked){Text("체인 선택 초기화")}
    OutlinedTextField(password,{password=it},label={Text("체인 공통 복구 암호")},visualTransformation=PasswordVisualTransformation(),modifier=Modifier.fillMaxWidth(),enabled=!model.active&&!blocked)
    OutlinedButton({model.verifyChain(password.toCharArray());password=""},enabled=!model.active&&!blocked&&model.chain.isNotEmpty()&&password.length>=12){Text("선택 체인 전체 검증 및 복원 준비")}
    Text("상단에서 선택한 사용자 파일 ${model.files.size+(model.treeScan?.files?.size?:0)}개가 이번 스냅샷 전체입니다. 제외 ${model.excludedFiles+(model.treeScan?.skips?.size?:0)}개.")
    Row {Checkbox(complete,{complete=it},enabled=!model.active&&!blocked);Text("이 목록이 이번 스냅샷의 전체 범위이며, 누락 파일은 다음 복원 지점에서만 제외됨을 확인합니다.") }
    Button({write.launch("Relay-Incremental-${UUID.randomUUID()}.relaybackup")},enabled=!model.active&&!blocked&&complete&&model.excludedFiles==0&&model.treeScan?.completeForIncremental!=false&&password.length>=12&&(model.chain.isEmpty()||model.incrementalReady)){Text(if(model.chain.isEmpty())"첫 완전 백업 만들기" else "변경된 파일만 증분 저장")}
}
