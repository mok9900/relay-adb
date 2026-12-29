package kr.dot.relay

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import kr.dot.relay.backup.BackupShareStore
import kotlinx.coroutines.*
import java.io.File

/** Separate authority per build. The chooser receives read access to exactly one encrypted file. */
class BackupShareProvider : FileProvider() {
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw SecurityException("Read only")
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val name = uri.lastPathSegment ?: throw SecurityException()
        if (mode != "r" || !Regex("""relay-[a-f0-9-]{36}\.(relayenv|relaybackup)""").matches(name))
            throw SecurityException("Read only")
        val file = File(requireNotNull(context).cacheDir, "relay-share/$name")
        if (System.currentTimeMillis() - file.lastModified() !in 0L until BackupShareStore.TTL)
            throw SecurityException("Expired")
        return requireNotNull(super.openFile(uri, "r"))
    }
}

internal fun backupSendIntent(context: Context, file: File): Intent {
    val uri = FileProvider.getUriForFile(context, context.packageName + ".backups", file)
    return Intent(Intent.ACTION_SEND).apply {
        type = "application/octet-stream"
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri("Relay encrypted backup", uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}

@Composable
internal fun BackupSharePanel(password: String, clear: () -> Unit, blocked: Boolean) {
    val context = LocalContext.current
    val store = remember(context) { BackupShareStore(context.cacheDir) }
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf("") }
    var prepared by remember { mutableStateOf<File?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    LaunchedEffect(store) { withContext(Dispatchers.IO) { store.clean() } }
    fun discard() { prepared?.delete(); prepared = null }
    DisposableEffect(Unit) { onDispose { discard() } }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val pass = password.toCharArray()
        clear()
        if (uri == null || blocked || pass.isEmpty() || job != null) {
            pass.fill('\u0000')
            message = if (uri == null) "공유 취소됨" else "작업 종료 후 복구 암호를 입력하고 다시 선택하세요."
            return@rememberLauncherForActivityResult
        }
        message = "선택한 백업의 복구 암호와 전체 무결성을 검증하고 있습니다."
        job = scope.launch {
            var staged: File? = null
            try {
                withContext(Dispatchers.IO) {
                    val ctx = currentCoroutineContext()
                    require(uri.scheme == "content")
                    requireNotNull(context.contentResolver.openInputStream(uri)).use {
                        staged = store.prepare(it, pass) { ctx.ensureActive() }
                    }
                }
                prepared = staged
                staged = null
                message = ""
            } catch (e: CancellationException) {
                message = "검증 취소됨"
                throw e
            } catch (_: Exception) {
                message = "공유하지 않았습니다. 백업 형식, 복구 암호와 여유 공간을 확인하세요."
            } finally {
                pass.fill('\u0000')
                staged?.delete()
                job = null
            }
        }
    }
    Text("저장한 백업 공유", style = MaterialTheme.typography.titleMedium)
    Text("위에 복구 암호를 입력하고 백업을 선택하세요. 공유 화면에서 Drive 등 저장할 앱을 고릅니다. 증분 백업은 최초 백업부터 각 파일을 모두 보내세요.")
    OutlinedButton({ pick.launch(arrayOf("*/*")) }, enabled = !blocked && job == null && prepared == null && password.isNotEmpty(),
        modifier = Modifier.fillMaxWidth()) { Text("암호화 백업 선택 및 공유") }
    if (job != null) TextButton({ job?.cancel() }) { Text("검증 중단") }
    if (message.isNotEmpty()) Text(message)
    prepared?.let { file ->
        AlertDialog(onDismissRequest = { discard() }, title = { Text("검증한 백업을 공유할까요?") },
            text = { Text(file.name + " · " + file.length() + " B\n선택할 앱에 암호화된 사본 하나만 전달합니다. 복구 암호는 전달되지 않습니다.") },
            confirmButton = { TextButton(enabled = !blocked, onClick = {
                try {
                    context.startActivity(Intent.createChooser(backupSendIntent(context, file), "암호화 백업 저장"))
                    prepared = null // Retain until the recipient has had time to read it.
                    message = "공유 화면을 열었습니다. 저장한 앱에서 전송 결과와 폴더를 확인하세요."
                } catch (_: Exception) {
                    discard()
                    message = "공유 화면을 열 수 없습니다. 저장 위치 선택을 이용하세요."
                }
            }) { Text("공유 앱 선택") } },
            dismissButton = { TextButton({ discard() }) { Text("취소") } })
    }
}
