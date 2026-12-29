package kr.dot.relay.backup

import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import java.security.MessageDigest

// Report the *installed* signer's public fingerprints, including the debug/parallel channels.
// SHA-1 is required by Google's Android client registration form. It is not our APK trust pin.
@Suppress("DEPRECATION")
internal fun driveClientIdentity(context: Context): String {
    val name = context.packageName
    val bytes = context.packageManager.getPackageInfo(name, PackageManager.GET_SIGNING_CERTIFICATES)
        .signingInfo?.apkContentsSigners?.singleOrNull()?.toByteArray() ?: error("Missing single signer")
    fun hash(algorithm: String) = MessageDigest.getInstance(algorithm).digest(bytes)
        .joinToString(":") { "%02X".format(it.toInt() and 255) }
    return "Android · $name\nSHA-1\n" + hash("SHA-1") + "\nSHA-256\n" + hash("SHA-256")
}

@Composable internal fun DriveSetup() {
    val context = LocalContext.current
    var show by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { show = !show }) { Text(if (show) "등록 정보 닫기" else "이 앱의 OAuth 등록 정보") }
    if (show) {
        val identity = remember(context) {
            runCatching { driveClientIdentity(context) }.getOrDefault("설치 앱의 인증서 확인 실패")
        }
        SelectionContainer { Text(identity) }
        Text("같은 Google Cloud 프로젝트에서 Drive API와 Google Picker API를 켜고 위 패키지명과 SHA-1로 Android 클라이언트를 등록하세요. 정식판, 병행판과 Lab의 등록 정보는 다릅니다.")
        Text("요청 범위 · " + DriveProtocol.SCOPE + "\n직접 연결이 어려우면 파일 선택기 또는 저장한 백업 공유를 이용하세요.")
    }
}

internal fun driveFailureHint(error: Exception?): String = when (error) {
    is DriveHttpFailure -> when (error.status) {
        403 -> "Drive 접근 거부(403). API 활성화, 계정 권한과 선택 폴더의 쓰기 권한을 확인하세요."
        404 -> "선택한 항목에 접근할 수 없습니다(404). 같은 계정에서 폴더를 다시 선택하세요."
        429 -> "Drive 요청 한도에 도달했습니다(429). 잠시 후 재시도하세요."
        else -> "Drive 요청 실패(HTTP " + error.status + "). 원본은 그대로입니다."
    }
    is ApiException -> when (error.statusCode) {
        CommonStatusCodes.DEVELOPER_ERROR -> "Google 설정 오류(10). 이 앱의 OAuth 등록 정보에서 패키지명과 SHA-1, OAuth 테스트 사용자를 확인하세요."
        CommonStatusCodes.NETWORK_ERROR -> "Google 연결 오류(7). 네트워크를 확인하세요."
        CommonStatusCodes.CANCELED -> "Google 동의를 취소했습니다."
        else -> "Google 승인 실패(" + error.statusCode + "). OAuth 등록 및 계정 권한을 확인하세요."
    }
    is DriveAuthorizationRequired -> "Drive 승인이 만료되었거나 부족합니다. 같은 계정과 폴더를 다시 선택하세요."
    else -> "Drive 폴더 접근을 확인하지 못했습니다. 계정 동의와 폴더 쓰기 권한을 확인하세요."
}
