package kr.dot.relay

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kr.dot.relay.backup.*
import kotlinx.coroutines.*

internal class SchedulePanelModel(app:Application):AndroidViewModel(app) {
    var sources by mutableStateOf<List<SelectedBackupFile>>(emptyList());private set
    var tree by mutableStateOf<Uri?>(null);private set
    var treeLabel by mutableStateOf("");private set
    var scheduleStatus by mutableStateOf(ScheduledBackupStatus(ScheduledBackupState.OFF,0));private set
    var enabled by mutableStateOf(false);private set
    var busy by mutableStateOf(false);private set
    var message by mutableStateOf("자동 백업은 처음 설치 시 꺼져 있습니다.");private set
    private val resolver get()=getApplication<Application>().contentResolver
    fun refresh() {
        if(busy)return
        viewModelScope.launch { val r=withContext(Dispatchers.IO){ScheduledBackup.isEnabled(getApplication<Application>()) to ScheduledBackup.status(getApplication<Application>())};enabled=r.first;scheduleStatus=r.second }
    }
    private fun work(label:String,body:suspend()->Unit) {
        if(busy)return
        busy=true; message=label
        viewModelScope.launch {
            try {body()} catch(e:CancellationException){throw e}
            catch(e:Exception){message="설정 실패: "+e.javaClass.simpleName+". 영구 파일 권한과 설정을 확인하세요."}
            finally{busy=false;refresh()}
        }
    }
    fun pickSources(uris:List<Uri>)=work("자동 백업 범위 검사") {
        val scanned=withContext(Dispatchers.IO) {
            uris.distinct().map{uri->
                require(DocumentsContract.isDocumentUri(getApplication<Application>(),uri))
                resolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE),null,null,null)?.use{c->
                    require(c.moveToFirst()&&!c.isNull(0)&&!c.isNull(1))
                    val length=c.getLong(1);require(length>=0)
                    SelectedBackupFile(uri,BackupFileSelection.validate(c.getString(0)),length,resolver.getType(uri).orEmpty())
                }?:error("파일 정보 없음")
            }
        }
        sources=scanned;message="승인 대상 파일 ${scanned.size}개"
    }
    fun pickTree(uri:Uri)=work("대상 폴더 확인") {
        require(DocumentsContract.isTreeUri(uri))
        val label=withContext(Dispatchers.IO) {
            val doc=DocumentsContract.buildDocumentUriUsingTree(uri,DocumentsContract.getTreeDocumentId(uri))
            resolver.query(doc,arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),null,null,null)?.use{c->if(c.moveToFirst())c.getString(0) else null}
                ?:error("폴더 이름 접근 불가")
        }
        tree=uri;treeLabel=label;message="지정된 폴더: $label. 자동 전송은 아직 활성화되지 않았습니다."
    }
    fun activate(policy:ScheduledBackupPolicy, password:CharArray) {
        if(busy){password.fill('\u0000');return}
        val files=sources.toList()
        val target=tree
        work("영구 권한 및 예약 설정 확인") {
            try {
                require(target!=null && files.isNotEmpty())
                withContext(Dispatchers.IO){
                    // Explicit opt-in only. Never request all-files access.
                    files.forEach{f->resolver.takePersistableUriPermission(f.uri,Intent.FLAG_GRANT_READ_URI_PERMISSION)}
                    resolver.takePersistableUriPermission(target,Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    ScheduledBackup.enable(getApplication<Application>(),policy,files.map{it.uri},target,password)
                }
                message="Android 예약 등록 완료. OS 조건 충족 시 실행되며, 실제 성공 여부는 상태를 확인하세요."
            }finally{password.fill('\u0000')}
        }
    }
    fun disable()=work("자동 백업 중단") {
        withContext(Dispatchers.IO){ScheduledBackup.disable(getApplication<Application>())}
        message="자동 백업 끔. 원본 파일과 기존 생성 백업은 삭제하지 않았습니다."
    }
}

@Composable internal fun ScheduledBackupPanel(model:SchedulePanelModel=viewModel()) {
    var expand by rememberSaveable{mutableStateOf(false)}
    var frequency by remember{mutableStateOf(ScheduledFrequency.DAILY)}
    var wifi by remember{mutableStateOf(true)}
    var charging by remember{mutableStateOf(true)}
    var limit by remember{mutableStateOf("")}
    var password by remember{mutableStateOf("")}
    var confirm by remember{mutableStateOf(false)}
    val pick=rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()){model.pickSources(it)}
    val tree=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()){it?.let(model::pickTree)}
    LaunchedEffect(expand){if(expand)while(true){model.refresh();delay(3000)}}
    LaunchedEffect(model.sources){val bytes=model.sources.sumOf{it.bytes};if(bytes>0)limit=((bytes/1048576L)+1L).toString()}
    HorizontalDivider()
    OutlinedButton({expand=!expand},modifier=Modifier.fillMaxWidth()){Text(if(expand)"자동 백업 접기" else "자동 백업 · 기본 OFF")}
    if(!expand)return
    Text(if(model.enabled)"예약 활성화" else "예약 비활성화",style=MaterialTheme.typography.titleMedium)
    Text("상태: ${model.scheduleStatus.state} · ${model.scheduleStatus.updatedMillis.takeIf{it>0}?.let{java.time.Instant.ofEpochMilli(it).toString()}?:"기록 없음"}")
    Text(model.message)
    Text("선택한 파일과 환경 메타데이터만 지정 폴더에 저장합니다. 실제 실행 시각은 Android의 충전·네트워크·백그라운드 작업 정책에 따릅니다. 기존 백업 자동 삭제는 지원하지 않습니다.")
    if(model.busy)LinearProgressIndicator(Modifier.fillMaxWidth())
    if(model.enabled)OutlinedButton(model::disable,enabled=!model.busy){Text("자동 백업 중지 및 암호화 예약 설정 제거")}
    OutlinedButton({pick.launch(arrayOf("image/*","video/*","audio/*","application/pdf","text/*","application/*"))},enabled=!model.busy){Text("자동 백업할 파일 직접 선택")}
    Text("${model.sources.size}개 · ${model.sources.sumOf{it.bytes}} B")
    if(model.sources.isNotEmpty()) LazyColumn(Modifier.fillMaxWidth().height(140.dp)){items(model.sources,key={it.uri.toString()}){Text(it.name,style=MaterialTheme.typography.bodySmall)}}
    OutlinedButton({tree.launch(null)},enabled=!model.busy){Text("자동 저장 폴더 선택")}
    if(model.tree!=null)Text(model.treeLabel)
    ScheduledFrequency.entries.forEach{f->Row{RadioButton(frequency==f,{frequency=f},enabled=!model.busy);Text(if(f==ScheduledFrequency.DAILY)"일일" else "주간",Modifier.padding(top=12.dp))}}
    Row{Checkbox(wifi,{wifi=it},enabled=!model.busy);Text("비종량제 Wi-Fi 연결에서만 실행",Modifier.padding(top=12.dp))}
    Row{Checkbox(charging,{charging=it},enabled=!model.busy);Text("충전 중 실행",Modifier.padding(top=12.dp))}
    OutlinedTextField(limit,{limit=it.filter(Char::isDigit)},label={Text("사용자가 승인할 1회 데이터 최대 MiB")},singleLine=true,modifier=Modifier.fillMaxWidth(),enabled=!model.busy)
    OutlinedTextField(password,{password=it},label={Text("예약 백업 복구 암호 (12자 이상)")},singleLine=true,visualTransformation=PasswordVisualTransformation(),modifier=Modifier.fillMaxWidth(),enabled=!model.busy)
    val max=limit.toLongOrNull()?.takeIf{it>0&&it<=Long.MAX_VALUE/1048576L}?.times(1048576L)
    Button({confirm=true},enabled=!model.busy&&model.sources.isNotEmpty()&&model.tree!=null&&max!=null&&password.length in 12..256){Text("범위 확인 후 자동 백업 활성화")}
    if(confirm)AlertDialog(onDismissRequest={confirm=false},title={Text("자동 백업 최종 승인")},
        text={Text("선택한 ${model.sources.size}개 파일과 기본 환경 정보를 현재 파일 선택기에서 승인한 계정/폴더(${model.treeLabel})에 암호화 저장합니다. 암호는 자동 실행을 위해 이 기기의 Keystore로 암호화해 보관됩니다. 복구 암호를 별도로 보관하고 민감한 내용을 담은 파일을 제외하세요. 이전 백업은 삭제하지 않습니다.")},
        confirmButton={TextButton({confirm=false;max?.let{model.activate(ScheduledBackupPolicy(frequency,wifi,charging,it),password.toCharArray())};password=""}){Text("동의 및 예약 활성화")}},
        dismissButton={TextButton({confirm=false}){Text("취소")}})
}
