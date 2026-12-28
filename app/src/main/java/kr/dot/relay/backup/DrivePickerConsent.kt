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

/** Asks for exactly drive.file, opens official Google Picker, checks selected folder/account, then
 * displays a local confirmation. No uploads or folder creation happen here. */
@Composable
fun DrivePickerConsent(onDestination: (DriveDestination?) -> Unit, enabled: Boolean = true) {
    val context = LocalContext.current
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
    var message by remember { mutableStateOf("Google Drive 파일 단위 접근 · 실제 Google 계정 동의 필요") }
    var selection by remember { mutableStateOf<DriveDestination?>(null) }
    var accepted by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        onDispose {
            alive = false
            // A confirmed destination is owned by the caller; an unconfirmed one cannot escape.
            if (!accepted) selection?.disconnect()
        }
    }
    fun failure() {
        if (!alive) return
        busy = false
        message = "Drive 폴더 접근을 확인하지 못했어요. Google Play 서비스, OAuth 클라이언트 등록 또는 권한을 확인하세요."
    }
    fun readResult(result: AuthorizationResult) {
        if (!alive) return
        val picked = result.tokenResponseParams?.getString("picked_file_ids")
            ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        if (picked.size != 1) {
            busy = false
            message = "선택된 폴더가 없거나 여러 항목이 선택됐어요. 공식 선택기에서 폴더 하나를 선택하세요."
            return
        }
        val consent = try { DriveConsent.accept(result.accessToken,result.grantedScopes.orEmpty()) }
        catch (_: Exception) { failure(); return }
        scope.launch {
            try {
                val selected = withContext(Dispatchers.IO) {
                    val provider = DriveStorageProvider({ consent.accessToken() })
                    val account = provider.account()
                    val id = account.getString("permissionId")
                    val email = account.getString("emailAddress")
                    val folder = provider.folder(DriveProtocol.id(picked.single()))
                    require(folder.getString("id") == picked.single())
                    DriveDestination(consent,id,email,picked.single(),folder.getString("name"))
                }
                if (!alive) { consent.disconnect(); return@launch }
                selection = selected
                message = "계정 및 폴더 접근 확인됨. 대상 정보를 확인하고 사용을 승인하세요."
                busy = false
            } catch (e: CancellationException) {
                consent.disconnect(); throw e
            } catch (_: Exception) {
                consent.disconnect(); failure()
            }
        }
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { activityResult ->
        if (activityResult.resultCode != Activity.RESULT_OK || activityResult.data == null) {
            busy = false
            message = "Google Drive 동의 또는 폴더 선택이 취소됐어요."
        } else {
            try { readResult(client.getAuthorizationResultFromIntent(activityResult.data!!)) }
            catch (_: Exception) { failure() }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(message)
        Button(enabled = enabled && !busy, onClick = {
            selection?.disconnect()
            selection = null
            accepted = false
            callback(null)
            busy = true
            message = "Google 공식 동의 및 폴더 선택기를 열고 있어요."
            try {
                val request = AuthorizationRequest.builder()
                    .setRequestedScopes(listOf(Scope(DriveProtocol.SCOPE)))
                    .setOptOutIncludingGrantedScopes(true)
                    .setPrompt(AuthorizationRequest.Prompt.CONSENT or AuthorizationRequest.Prompt.SELECT_ACCOUNT)
                    .addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_OAUTH_TRIGGER,"true")
                    .addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_ALLOW_FOLDER_SELECTION,"true")
                    .addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_ALLOW_MULTIPLE,"false")
                    .addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_MIMETYPES,"application/vnd.google-apps.folder")
                    .build()
                client.authorize(request).addOnSuccessListener { result ->
                    if (!alive) return@addOnSuccessListener
                    if (result.hasResolution()) {
                        val pending = result.pendingIntent
                        if (pending == null) failure() else try {
                            launcher.launch(IntentSenderRequest.Builder(pending.intentSender).build())
                        } catch (_: Exception) { failure() }
                    } else readResult(result)
                }.addOnFailureListener { failure() }.addOnCanceledListener { failure() }
            } catch (_: Exception) { failure() }
        }) { Text(if (busy) "확인 중…" else "Google 계정 및 폴더 선택") }
        selection?.let { destination ->
            Text("계정: ${destination.accountEmail}")
            Text("폴더: ${destination.folderName}")
            Button(enabled = enabled && !busy && !accepted,onClick = {
                accepted = true
                callback(destination)
                message = "Drive 대상 승인됨. 백업 데이터 전송은 별도 승인 후 시작돼요."
            }) { Text("이 폴더 사용 승인") }
            OutlinedButton(enabled = enabled && !busy,onClick = {
                destination.disconnect()
                selection = null
                accepted = false
                callback(null)
                message = "앱 연결 해제됨. Google 계정에서 기존 동의를 철회할 수 있어요."
            }) { Text("연결 해제") }
        }
    }
}
