package kr.dot.relay

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.core.content.FileProvider
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.delay
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.io.File

internal fun renderPairQr(payload: String): Bitmap {
    val side = 512
    val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, side, side)
    return Bitmap.createBitmap(side,side,Bitmap.Config.ARGB_8888).apply {
        setPixels(IntArray(side*side) { idx ->
            if (matrix[idx%side,idx/side]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
        },0,side,0,0,side,side)
    }
}

internal fun clearQrFiles(context: Context) {
    File(context.cacheDir,"relay-qr").listFiles()?.forEach { it.delete() }
}

internal fun sharePairQr(context: Context, bitmap: Bitmap) {
    val dir = File(context.cacheDir,"relay-qr").apply { mkdirs() }
    clearQrFiles(context)
    val temp = File.createTempFile("relay-pair-", ".png", dir)
    temp.outputStream().use { out -> check(bitmap.compress(Bitmap.CompressFormat.PNG,100,out)) }
    val uri = FileProvider.getUriForFile(context,context.packageName+".qr",temp)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "image/png"
        putExtra(Intent.EXTRA_STREAM,uri)
        clipData = ClipData.newUri(context.contentResolver,"Relay one-time pairing QR",uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(send,"신뢰하는 다른 화면에 일회용 QR 표시"))
}

@Composable
internal fun QrPairUi(model: RelayModel) {
    val ctx = LocalContext.current
    val payload = model.qrPayload
    var full by remember(payload) { mutableStateOf(false) }
    var remaining by remember(payload) { mutableStateOf(0L) }
    LaunchedEffect(payload) {
        if (payload != null) while (true) {
            remaining = ((model.qrExpiresElapsed - android.os.SystemClock.elapsedRealtime() + 999L) / 1000L).coerceAtLeast(0L)
            if (remaining == 0L) break
            delay(250L)
        }
    }
    Text("신뢰하는 다른 화면에 QR을 표시한 뒤, 이 기기의 무선 디버깅 설정에서 ‘QR 코드로 기기 페어링’을 직접 실행하세요.")
    Text("시스템 스캐너용 가상 카메라와 Shizuku는 지원하지 않습니다.", style = MaterialTheme.typography.bodySmall)
    if (payload == null) {
        Button(model::startQr, enabled = !model.busy && !model.scanning) { Text("일회용 QR 생성") }
    } else {
        val bitmap = remember(payload) { renderPairQr(payload) }
        Text("남은 시간: ${remaining}초")
        Image(bitmap.asImageBitmap(), "일회용 무선 ADB 페어링 QR", Modifier.size(180.dp))
        OutlinedButton({ full = true }) { Text("크게 보기") }
        OutlinedButton({
            runCatching { sharePairQr(ctx, bitmap) }.onFailure { model.showStatus("QR 이미지를 공유할 수 없습니다.") }
        }) { Text("신뢰하는 다른 화면으로 공유") }
        TextButton(model::cancelQr) { Text("QR 취소") }
        if (full) Dialog(onDismissRequest = { full = false }, properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn)) {
            Surface {
                Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Image(bitmap.asImageBitmap(), "일회용 무선 ADB 페어링 QR", Modifier.fillMaxWidth().aspectRatio(1f))
                    Text("남은 시간: ${remaining}초")
                    TextButton({ full = false }) { Text("닫기") }
                }
            }
        }
    }
}
