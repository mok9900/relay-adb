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
    fun cancel() { treeCancelled.set(true); job?.cancel() }
    private fun startCheckpoint(): UUID {
        val previous=journal.read()
        if (previous!=null && previous.state !in setOf(BackupJobState.COMPLETED,BackupJobState.PARTIALLY_COMPLETED,BackupJobState.CANCELLED,BackupJobState.FAILED))
            journal.update(previous.jobId,BackupJobState.CANCELLED,previous.verifiedBytes)
        val id=UUID.randomUUID();journal.create(id,BackupJobKind.BACKUP)
        for (state in listOf(BackupJobState.SCANNING,BackupJobState.ESTIMATING,BackupJobState.AWAITING_CONFIRMATION,BackupJobState.EXPORTING)) journal.update(id,state,0)
        return id
    }
    var mode by mutableStateOf(BackupMode.CUSTOM); private set
    fun chooseMode(value:BackupMode) { if(!active)mode=value }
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
            catch (e: Exception) { stage = "실패"; status = "작업 실패: " + e.javaClass.simpleName + (e.message?.take(160)?.let { ": $it" } ?: "") }
            finally { active = false }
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
    fun createBackup(uri: Uri, password: CharArray) {
        if (active) { password.fill('\u0000'); return }
        backupVerified = false
        val chosenMode=mode
        val cut = if(chosenMode==BackupMode.APPLICATION) emptyList() else files.toList()
        val selectionExclusions = if(chosenMode==BackupMode.APPLICATION) 0 else excludedFiles
        val packages = if(chosenMode==BackupMode.QUICK) emptySet() else selectedApps.toSet()
        val scanned = inventory
        val tree = if(chosenMode==BackupMode.APPLICATION)null else treeScan
        treeCancelled.set(false)
        work("암호화·저장") {
            try {
                val result = withContext(Dispatchers.IO) {
                    val id = startCheckpoint()
                    try {
                    require(uri.scheme == "content")
                    val device = DeviceEnvironmentScanner.scan(getApplication<Application>())
                    val export = engine.prepare(packages)
                    val fullInventory = if(chosenMode==BackupMode.FULL_ACCESSIBLE) engine.scan() else scanned ?: if(chosenMode==BackupMode.QUICK || chosenMode==BackupMode.MIGRATION) engine.scan() else null
                    val eligibleFullApps=if(chosenMode==BackupMode.FULL_ACCESSIBLE) requireNotNull(fullInventory).apps.filter{it.installed && !it.system && it.apkComplete}.map{it.packageName}.toSet() else packages
                    val meta = JSONObject().apply {
                        put("format", 1); put("schema", 1); put("restoreEngine",1); put("migration",0); put("backupId", UUID.randomUUID().toString())
                        put("sourceAppVersion", BuildConfig.VERSION_NAME); put("backupType",chosenMode.name)
                        put("createdAt", java.time.Instant.now().toString())
                        put("scope", "explicitly-selected-local-user")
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
                        json("environment.json", device.toJson().toString()),
                        json("apps-index.json", export.indexJson().toString())
                    )
                    if (fullInventory != null) sources += json("local-inventory.json", fullInventory.toJson().toString())
                    if(tree!=null){sources+=json("tree-index.json",tree.manifestJson().toString());sources.addAll(tree.sources())}
                    sources += json("relay-appearance.json", JSONObject().put("theme", getApplication<Application>().getSharedPreferences("appearance",android.content.Context.MODE_PRIVATE).getString("theme","SYSTEM")).toString())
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
                    val watched = sources.map { src -> PortableBackup.Source(src.path,src.length) {
                        object : java.io.FilterInputStream(src.open()) {
                            override fun read(): Int { coroutine.ensureActive(); return super.read().also { if(it>=0) writtenBytes++ } }
                            override fun read(b:ByteArray,off:Int,len:Int): Int {
                                coroutine.ensureActive(); return super.read(b,off,len).also { if(it>0) writtenBytes+=it }
                            }
                        }
                    } }
                    val saved = resolver.openOutputStream(uri, "w")?.use {
                        PortableBackup.write(it, password, watched)
                    } ?: throw IOException("선택 저장소를 열 수 없습니다.")
                    journal.update(id,BackupJobState.VERIFYING,0)
                    val checked = resolver.openInputStream(uri)?.use {
                        PortableBackup.verify(object:java.io.FilterInputStream(it) {
                            override fun read(): Int { coroutine.ensureActive(); return super.read() }
                            override fun read(b:ByteArray,off:Int,len:Int): Int { coroutine.ensureActive(); return super.read(b,off,len) }
                        }, password, total)
                    } ?: throw IOException("저장 후 다시 읽기 실패")
                    check(saved == checked) { "저장 후 무결성 불일치" }
                    val partial = export.apps.size!=packages.size || export.icons.size!=export.apps.size || tree?.skips?.isNotEmpty()==true || selectionExclusions>0 || (chosenMode==BackupMode.FULL_ACCESSIBLE && eligibleFullApps!=packages)
                    journal.update(id,if(partial) BackupJobState.PARTIALLY_COMPLETED else BackupJobState.COMPLETED,total)
                    "${checked.size}개 항목 · $total 바이트 검증, 파일 ${cut.size}/${cut.size+selectionExclusions} · 앱 APK ${export.apps.size}/${packages.size} · 아이콘 ${export.icons.size}/${export.apps.size} · 폴더 제외 ${tree?.skips?.size?:0}건" to partial
                    } catch(e:Exception) { runCatching { journal.update(id, if(e is CancellationException) BackupJobState.CANCELLED else BackupJobState.FAILED, journal.read()?.verifiedBytes ?: 0L) }; throw e }
                }
                backupVerified = true
                stage = if(result.second) "부분 완료 · 패키지 검증됨" else "검증 완료"
                status = result.first
            } finally { password.fill('\u0000') }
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
                        val t=JSONObject(treeIndex.readText());require(t.getInt("schema")==1 && t.getString("scope")=="user-selected-saf-tree")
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
    override fun onCleared() { staging?.deleteRecursively(); super.onCleared() }
}

@Composable internal fun BackupCenter(model: BackupCenterModel, drive: DriveTransferModel, relay: RelayModel) {
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var showDrive by rememberSaveable { mutableStateOf(false) }
    var installChoice by remember { mutableStateOf<RestoreApp?>(null) }
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(Unit) { while (true) { model.refreshInstallStatus(); delay(1500) } }
    val selectTree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()){ uri -> if(uri!=null)model.scanTree(uri) }
    val selectFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { model.chooseFiles(it) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null && password.length >= 12) model.createBackup(uri, password.toCharArray())
        password = ""
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && password.isNotEmpty()) model.verifyRestore(uri, password.toCharArray())
        password = ""
    }
    val output = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) model.exportRestoredFiles(uri)
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(RelayDesign.pad),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("백업 및 마이그레이션", style = MaterialTheme.typography.titleLarge)
        Text("현재 Relay-ADB가 설치된 기기 · 사용자 선택 파일 및 APK", style = MaterialTheme.typography.bodyMedium)
        Text("앱 내부 비공개 데이터, 계정·비밀번호·인증 키는 제외됩니다. 자동 백업은 기본 OFF이며 아래에서 실제 활성화 상태를 확인할 수 있습니다.")
        RelayTag(model.stage, model.backupVerified)
        Text(model.status, style = MaterialTheme.typography.bodySmall)
        if (model.active) { if(model.plannedBytes>0) LinearProgressIndicator(progress={ (model.writtenBytes.toDouble()/model.plannedBytes).toFloat().coerceIn(0f,1f) },modifier=Modifier.fillMaxWidth()) else LinearProgressIndicator(Modifier.fillMaxWidth()); if(model.stage=="암호화·저장" || model.stage=="사용자 파일 복원" || model.stage=="선택 폴더 분석" || model.stage=="복호화·무결성 검증") TextButton(model::cancel) { Text("작업 중단") } }
        HorizontalDivider()
        Text("1. 백업 유형 및 수집 대상", style = MaterialTheme.typography.titleMedium)
        BackupMode.entries.forEach { type -> Row(Modifier.fillMaxWidth().selectable(selected=model.mode==type,onClick={model.chooseMode(type)},enabled=!model.active,role=Role.RadioButton)) { RadioButton(model.mode==type,null,enabled=!model.active); Text(type.title,Modifier.padding(top=12.dp,bottom=12.dp)) } }
        Text("빠른 백업은 환경·앱 목록 및 선택 파일, 앱 백업은 선택 APK, 이전용/사용자 선택 백업은 선택 파일과 APK를 포함합니다. 승인 범위 전체 백업에서는 현재 사용자의 읽기 가능한 사용자 APK 전체를 명시적으로 선택하고 승인한 폴더만 수집합니다. 전체 공유 저장소 강제 수집과 앱 비공개 데이터는 미지원입니다.",style=MaterialTheme.typography.bodySmall)
        OutlinedButton({ selectFiles.launch(arrayOf("image/*","video/*","audio/*","application/*","text/*")) }, enabled = !model.active && model.mode!=BackupMode.APPLICATION) { Text("파일 직접 선택") }
        Text("파일 ${model.files.size}개 · ${model.files.sumOf { it.bytes }} B")
        OutlinedButton({selectTree.launch(null)},enabled=!model.active && model.mode!=BackupMode.APPLICATION){Text("폴더 전체 선택 및 범위 분석")}
        model.treeScan?.let{t->Text("선택 폴더: ${t.files.size}개 파일 · ${t.directories.size}개 디렉터리 · ${t.files.sumOf{it.length}} B · 제외 ${t.skips.size}건");TextButton(model::clearTree,enabled=!model.active){Text("폴더 선택 취소")}}
        Text("폴더는 숨김·비공개·인증정보로 보이는 경로를 제외합니다. 선택 폴더 안에 민감한 내용이 있는지 직접 확인하세요.",style=MaterialTheme.typography.bodySmall)
        OutlinedButton(model::scan, enabled = !model.active) { Text("설치 앱 분석") }
        model.inventory?.let { inv ->
            Text("조회 앱 ${inv.apps.size}개 · 선택 ${model.selectedApps.size}개 · APK ${inv.apps.filter{it.packageName in model.selectedApps}.sumOf{it.apkBytes}} B")
            if(model.mode==BackupMode.FULL_ACCESSIBLE) OutlinedButton(model::chooseAllReadableApps,enabled=!model.active){Text("현재 사용자 읽기 가능한 앱 전체 선택")}
            OutlinedTextField(query, { query = it }, label = { Text("앱 이름 / 패키지 검색") }, modifier = Modifier.fillMaxWidth())
            val visibleApps = remember(inv,query){inv.apps.filter { it.label.contains(query,true)||it.packageName.contains(query,true) }}
            LazyColumn(Modifier.fillMaxWidth().height(320.dp)) { items(visibleApps,key={it.packageName}) { app ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    BackupAppIcon(app.packageName)
                    Column(Modifier.weight(1f).padding(start=8.dp)) { Text(app.label); Text(app.packageName, style = MaterialTheme.typography.bodySmall); Text("${app.apkBytes} B · ${if (app.system) "시스템" else "사용자"} · Android 백업 플래그 ${app.androidAllowBackup?.let{if(it)"허용 표시" else "비허용 표시"}?:"미확인"}", style = MaterialTheme.typography.labelSmall) }
                    Checkbox(app.packageName in model.selectedApps, { model.chooseApp(app.packageName, it) }, enabled = !model.active && model.mode!=BackupMode.QUICK && app.apkComplete && !app.system)
                }
            }
            }
            Text("검색 결과 ${visibleApps.size}개. 시스템 APK는 호환성 위험으로 제외합니다.", style = MaterialTheme.typography.bodySmall)
        }
        HorizontalDivider()
        Text("2. 암호화 및 저장", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(password, { password = it }, label = { Text("복구 암호") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), enabled = !model.active, modifier = Modifier.fillMaxWidth())
        Text("이 암호는 백업 만들기, 공유 및 복원에 쓰입니다. 잊으면 복원할 수 없습니다. 저장 위치 선택 시 Drive가 표시되면 바로 저장할 수 있습니다.")
        Button({ confirm = true }, enabled = !model.active && password.length >= 12 && (model.mode!=BackupMode.APPLICATION || model.selectedApps.isNotEmpty()) && (model.mode!=BackupMode.FULL_ACCESSIBLE || model.inventory!=null), modifier = Modifier.fillMaxWidth()) { Text("암호화 백업 만들기") }
        if (confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text("백업 범위 확인") },
            text = { Text("현재 기기, ${model.mode.title}, 파일 ${if(model.mode==BackupMode.APPLICATION)0 else model.files.size}개, 사용자 앱 APK ${if(model.mode==BackupMode.QUICK)0 else model.selectedApps.size}개 및 선택 폴더 ${if(model.mode==BackupMode.APPLICATION)0 else model.treeScan?.files?.size?:0}개 파일, 환경 정보, 조회한 앱 목록. 계정·인증 정보가 포함된 파일을 선택하지 않았는지 확인하세요. 선택한 저장소로 암호화하여 저장합니다.") },
            confirmButton = { TextButton({ confirm = false; save.launch("Relay-${UUID.randomUUID()}.relayenv") }) { Text("저장 위치 선택") } },
            dismissButton = { TextButton({ confirm = false }) { Text("취소") } })
        HorizontalDivider()
        BackupSharePanel(password, { password = "" }, model.active || model.installPending || drive.active)
        HorizontalDivider()
        Text("3. 복원", style = MaterialTheme.typography.titleMedium)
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
        ScheduledBackupPanel()
        IncrementalBackupPanel(model,drive.active || relay.busy || model.installPending)
        RemoteBackupPanel(relay, model.active || drive.active || model.installPending)
        HorizontalDivider()
        OutlinedButton({ showDrive = !showDrive }, modifier = Modifier.fillMaxWidth()) { Text(if (showDrive) "Drive 전송 닫기" else "Google Drive 직접 전송") }
        if (showDrive) DriveTransferPanel(drive) {
            DrivePickerConsent(onDestination = { d -> if (d == null) drive.disconnect() else drive.attach(d) }, enabled = !drive.active && !model.active)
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
