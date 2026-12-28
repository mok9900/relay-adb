package kr.dot.relay

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kr.dot.relay.backup.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Metadata must be supplied only after whole-package authentication and schema validation. */
@Composable internal fun SafeSettingRestorePanel(metadata:Map<String,String>,blocked:Boolean) {
    if(metadata.isEmpty())return
    val context=LocalContext.current
    val backend=remember(context){NativeCurrentUserSettings(context)}
    val scope=rememberCoroutineScope()
    var plans by remember(metadata){mutableStateOf<List<SafeSettingPlan>>(emptyList())}
    var selected by remember(metadata){mutableStateOf<SafeSettingPlan?>(null)}
    var result by remember(metadata){mutableStateOf("")}
    var running by remember{mutableStateOf(false)}
    var rollback by remember(metadata){mutableStateOf<SafeSettingPlan?>(null)}
    suspend fun refresh(){plans=withContext(Dispatchers.IO){SafeSettingRestorer.plan(backend,metadata)}}
    LaunchedEffect(metadata){runCatching{refresh()}.onFailure{result="지원 설정 조회 실패: "+it.javaClass.simpleName}}
    HorizontalDivider()
    Text("현재 기기의 지원 환경 설정",style=MaterialTheme.typography.titleMedium)
    Text("검증된 백업에서 글자 크기(제한 범위)와 자동 회전만 비교·복원합니다. 접근성, 보안, 계정, 식별자, 권한 및 제조사 정책은 적용하지 않습니다. 원래 값을 확인할 수 없으면 수정하지 않습니다.")
    if(plans.isEmpty())Text("직접 복원 가능한 설정 없음. 필요하면 시스템 설정에서 수동으로 변경하세요.")
    plans.forEach{p->
        Text("${p.setting.title}: 현재 ${p.observed} · 백업 ${p.desired}")
        OutlinedButton({selected=p},enabled=!blocked&&!running&&p.observed!=p.desired){Text("이 설정 복원")}
    }
    OutlinedButton({
        runCatching{context.startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,Uri.parse("package:"+context.packageName)))}
            .onFailure{result="Android 설정 화면을 열 수 없습니다."}
    },enabled=!blocked&&!running&&plans.isNotEmpty()){Text("Android에서 시스템 설정 수정 권한 확인")}
    OutlinedButton({scope.launch{running=true;try{refresh()}catch(e:Exception){result="새로고침 실패: "+e.javaClass.simpleName}finally{running=false}}},enabled=!blocked&&!running){Text("현재 값 다시 조회")}
    if(result.isNotBlank())Text(result)
    rollback?.let{p->OutlinedButton({selected=p},enabled=!blocked&&!running){Text("직전 확인된 값으로 되돌리기")}}
    selected?.let{p->
        AlertDialog(onDismissRequest={selected=null},title={Text("현재 사용자 설정 변경 승인")},
            text={Text("${p.setting.title}: ${p.observed} → ${p.desired}. 이 기기의 현재 사용자에게만 적용하고 실제 값을 다시 조회합니다. 다른 설정은 바꾸지 않습니다.")},
            confirmButton={TextButton({selected=null;scope.launch{running=true;try{
                val r=withContext(Dispatchers.IO){SafeSettingRestorer.apply(backend,p,true)}
                result="${p.setting.title}: ${r.state} · 이전 ${r.previous?:"미확인"} · 조회 ${r.observed?:"미확인"}"
                if(r.state==SettingRestoreStatus.VERIFIED&&r.previous!=null&&r.observed!=null)rollback=SafeSettingPlan(p.setting,r.previous,r.observed)
                refresh()
            }catch(e:Exception){result="변경 또는 조회 실패: "+e.javaClass.simpleName+". 현재 상태를 다시 확인하세요."}finally{running=false}}},enabled=!blocked&&!running){Text("승인 및 적용")}},
            dismissButton={TextButton({selected=null}){Text("취소")}})
    }
}
