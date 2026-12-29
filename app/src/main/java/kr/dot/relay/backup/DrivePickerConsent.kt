package kr.dot.relay.backup

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class FolderApproval(val consent: DriveConsent, val id:String, val email:String)
internal fun pickedFolderId(value:String?):String? {
    val ids=value?.split(',')?.map { it.trim() }?.filter(String::isNotEmpty).orEmpty()
    return ids.singleOrNull()?.let{ runCatching{DriveProtocol.id(it)}.getOrNull() }
}

/** Separate account authorization, folder permission and destination approval. */
@Composable
fun DrivePickerConsent(onDestination: (DriveDestination?) -> Unit, enabled: Boolean = true) {
    val context = LocalContext.current
    DriveSetup()
    val gms = remember(context) { com.google.android.gms.common.GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) }
    if (gms != com.google.android.gms.common.ConnectionResult.SUCCESS) {
        Text("Google Play 서비스가 없어 직접 Drive 연결을 이용할 수 없습니다. Android 파일 선택기 또는 PC를 사용하세요.")
        return
    }
    val client = remember(context) { Identity.getAuthorizationClient(context) }
    val scope = rememberCoroutineScope()
    val callback by rememberUpdatedState(onDestination)
    var busy by remember { mutableStateOf(false) }
    var alive by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf("연결할 계정과 저장 폴더를 확인하세요. 파일은 자동으로 전송되지 않습니다.") }
    var selection by remember { mutableStateOf<DriveDestination?>(null) }
    var create by remember { mutableStateOf<FolderApproval?>(null) }
    var useHome by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var diagnostic by remember { mutableStateOf("권한 미확인") }
    var step by remember { mutableStateOf("Google Play 서비스 확인됨") }
    fun clearPending() {
        selection?.disconnect()
        selection = null
        create?.consent?.disconnect()
        create = null
    }
    DisposableEffect(Unit) { onDispose { alive=false; clearPending() } }
    fun failure(e: Exception? = null) {
        if (!alive) return
        busy = false
        message = when(e){
            is java.net.SocketTimeoutException -> "응답 시간 초과. 네트워크 확인 후 다시 연결하세요."
            is java.net.UnknownHostException -> "Drive 서버에 연결할 수 없습니다. 네트워크를 확인하세요."
            else -> driveFailureHint(e)
        }
    }
    fun verifyFolder(auth:FolderApproval,id:String?) {
        busy=true
        step=if(id==null) "내 드라이브 전용 폴더 확인 중" else "폴더 쓰기 권한 확인 중"
        message="Drive에서 계정과 폴더 권한을 확인하고 있습니다."
        scope.launch {
            try {
                val selected=withContext(Dispatchers.IO) {
                    val provider=DriveStorageProvider({auth.consent.accessToken()})
                    val folder=if(id==null)provider.homeFolder() else provider.folder(id)
                    DriveDestination(auth.consent,auth.id,auth.email,folder.getString("id"),folder.getString("name"))
                }
                if(!alive) {auth.consent.disconnect();return@launch}
                selection=selected
                step="계정 및 폴더 쓰기 권한 확인됨"
                message="아래 저장 위치를 확인한 뒤 승인하세요."
                busy=false
            } catch(e:CancellationException) {auth.consent.disconnect();throw e}
            catch(e:Exception){auth.consent.disconnect();failure(e)}
        }
    }
    fun readResult(result:AuthorizationResult) {
        if(!alive)return
        busy=true
        step="계정 선택 후 Drive 권한 확인"
        val rawPicker=result.tokenResponseParams?.getString("picked_file_ids")
        val returned=rawPicker?.split(',')?.count { it.isNotBlank() }
        diagnostic="drive.file "+(if(result.grantedScopes.orEmpty().contains(DriveProtocol.SCOPE))"확인" else "미확인")+
            " · 접근 토큰 "+(if(result.accessToken.isNullOrBlank())"없음" else "수신")+
            " · 폴더 선택 결과 "+(if(useHome)"전용 폴더" else returned?.toString() ?: "반환 없음")
        val consent=try { DriveConsent.accept(result.accessToken,result.grantedScopes.orEmpty()) }
        catch(e:Exception) {
            busy=false
            message=if(result.accessToken.isNullOrBlank()) "계정은 선택됐지만 Drive 접근 권한을 받지 못했습니다. OAuth 등록 정보를 확인하세요."
                else "필요한 drive.file 권한이 확인되지 않았습니다. 계정 동의를 다시 진행하세요."
            return
        }
        val picked=pickedFolderId(rawPicker)
        step="Drive 권한 확인됨 · 계정 조회 중"
        message="Drive API의 실제 응답을 확인하고 있습니다."
        scope.launch {
            try {
                val auth=withContext(Dispatchers.IO) {
                    val account=DriveStorageProvider({consent.accessToken()}).account()
                    val id=account.getString("permissionId").also { require(it.isNotBlank()) }
                    FolderApproval(consent,id,account.optString("emailAddress").ifBlank{"계정 …"+id.takeLast(4)})
                }
                if(!alive){consent.disconnect();return@launch}
                if(!useHome && picked!=null) verifyFolder(auth,picked)
                else {
                    create=auth
                    busy=false
                    step="계정 및 Drive 권한 확인됨 · 폴더 미지정"
                    message=if(useHome)"전용 폴더를 사용하려면 아래에서 승인하세요."
                        else "계정 선택은 됐지만 Google에서 폴더 한 개를 반환하지 않았습니다. 선택기를 다시 열거나 전용 폴더를 사용하세요."
                }
            } catch(e:CancellationException){consent.disconnect();throw e}
            catch(e:Exception){consent.disconnect();failure(e)}
        }
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { activityResult ->
        if (activityResult.resultCode != Activity.RESULT_OK || activityResult.data == null) {
            busy = false
            message = "Google Drive 동의 또는 폴더 선택이 취소됐어요."
        } else {
            try { readResult(client.getAuthorizationResultFromIntent(activityResult.data!!)) }
            catch (e: Exception) { failure(e) }
        }
    }
    fun authorize(home:Boolean) {
        clearPending()
        callback(null)
        useHome=home
        diagnostic="권한 확인 대기"
        busy=true
        step="Google 계정 및 Drive 동의 요청"
        message=if(home)"계정을 확인한 후 폴더 생성을 승인할 수 있습니다." else "Google 공식 폴더 선택기를 요청했습니다."
        try {
            val builder=AuthorizationRequest.builder()
                .setRequestedScopes(listOf(Scope(DriveProtocol.SCOPE)))
                .setOptOutIncludingGrantedScopes(true)
                .setPrompt(AuthorizationRequest.Prompt.CONSENT or AuthorizationRequest.Prompt.SELECT_ACCOUNT)
            if(!home)builder
                .addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_OAUTH_TRIGGER,"true")
                .addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_ALLOW_FOLDER_SELECTION,"true")
                .addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_ALLOW_MULTIPLE,"false")
                .addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_MIMETYPES,"application/vnd.google-apps.folder")
            client.authorize(builder.build()).addOnSuccessListener { result ->
                if(!alive) return@addOnSuccessListener
                if(result.hasResolution()) {
                    val pending=result.pendingIntent
                    if(pending==null)failure() else try {
                        launcher.launch(IntentSenderRequest.Builder(pending.intentSender).build())
                    } catch(e:Exception){failure(e)}
                } else readResult(result)
            }.addOnFailureListener { failure(it) }.addOnCanceledListener { failure() }
        } catch(e:Exception){ failure(e) }
    }
    Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Text(step)
        Text(message)
        if(!busy) {
            Text(diagnostic,style=androidx.compose.material3.MaterialTheme.typography.bodySmall)
            androidx.compose.material3.TextButton(onClick={
                val clipboard=context.getSystemService(android.content.ClipboardManager::class.java)
                clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("Drive 진단",listOf(context.packageName,step,diagnostic,message).joinToString("\n")))
            }) { Text("민감 정보 제외하고 진단 복사") }
        }
        create?.let { auth->
            Text("${auth.email}  /  내 드라이브  /  Relay ADB")
            Button(enabled=enabled && !busy,onClick={create=null;verifyFolder(auth,null)}) { Text("전용 폴더 사용 · 없으면 만들기") }
        }
        selection?.let { destination->
            Text("${destination.accountEmail}  /  ${destination.folderName}")
            Button(enabled=enabled && !busy,onClick={
                selection=null
                step="저장 위치 승인됨"
                message="선택 폴더를 다시 확인하고 있습니다."
                callback(destination)
            }) { Text("이 폴더 사용 승인") }
        }
        Button(enabled=enabled && !busy,onClick={authorize(false)}) {Text(if(create!=null)"폴더 다시 선택" else "Google 계정 및 폴더 선택")}
        OutlinedButton(enabled=enabled && !busy,onClick={authorize(true)}) {Text("내 드라이브 전용 폴더 사용")}
        if(create!=null || selection!=null) OutlinedButton(enabled=enabled && !busy,onClick={
            clearPending();step="선택 취소";message="앱에 저장 위치를 연결하지 않았습니다."
        }) {Text("선택 취소")}
    }
}
