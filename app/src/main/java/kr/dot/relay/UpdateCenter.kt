package kr.dot.relay

import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
internal fun UpdateCenter(expert: Boolean, adbBusy: Boolean) = UpdateCenter(expert) { adbBusy }

@Composable
internal fun UpdateCenter(expert: Boolean, adbStatus: () -> Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val latestAdbBusy by rememberUpdatedState(adbStatus)
    val store = remember(context) { HotfixStore(context) }
    val policy = remember(context) { UpdatePolicy(context) }
    val api = remember(context) { UpdateRepository(context,store) }
    val target = remember(context) { updateTarget(context) }
    val appName = remember(context) { context.packageManager.getPackageInfo(context.packageName,0).versionName.orEmpty() }
    val pinned = remember(context) { store.hasTrustPin() }
    var revision by remember { mutableIntStateOf(0) }
    var channel by remember { mutableStateOf(if (expert) policy.channel else UpdateChannel.STABLE) }
    val effectiveChannel = if(expert) channel else UpdateChannel.STABLE
    val hotfix by produceState<Result<HotfixStore.Status>?>(null, store, revision) {
        value = withContext(Dispatchers.IO) { runCatching { store.status() } }
    }
    var available by remember { mutableStateOf<UpdateRepository.Available?>(null) }
    var apk by remember { mutableStateOf<File?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var status by remember { mutableStateOf("") }
    var progress by remember { mutableIntStateOf(-1) }
    var chooseChannel by remember { mutableStateOf(false) }
    var choosePeriod by remember { mutableStateOf(false) }
    var approval by remember { mutableStateOf("") }
    val pendingInstaller = remember(revision) { UpdateCoordinator.hasPendingApk(context) }
    val adbBusy = adbStatus() || pendingInstaller
    LaunchedEffect(effectiveChannel) {
        available = null; apk = null
        val restored = withContext(Dispatchers.IO) { UpdateCoordinator.readyApk(context,effectiveChannel) }
        if (restored != null && job == null) {
            available = restored.first
            apk = restored.second
            status = "이전에 내려받은 APK의 체크섬과 인증서를 다시 확인했어요."
        }
    }
    DisposableEffect(policy) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> revision++ }
        policy.prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { policy.prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun execute(phase: UpdateCoordinator.Phase, mutation: Boolean = false, work: suspend () -> Unit) {
        if (job?.isActive == true) return
        scope.launch(start = CoroutineStart.LAZY) {
            try { UpdateCoordinator.operation(context,phase,mutation,{ latestAdbBusy() },work) }
            catch (e: CancellationException) { status = "요청을 취소했어요."; throw e }
            catch (e: Exception) { status = e.message?.take(320) ?: e.javaClass.simpleName; UpdateCoordinator.record(context,UpdateCoordinator.Phase.FAILED,e.javaClass.simpleName) }
            finally { progress = -1; job = null }
        }.also { task -> job = task; task.start() }
    }
    fun local(phase: UpdateCoordinator.Phase, action: () -> Unit, success: String) =
        execute(phase,mutation = true) {
            withContext(Dispatchers.IO) { action() }
            revision++; status = success
        }
    fun updateSetting(action: () -> Unit) {
        action()
        revision++
        runCatching { UpdateAutomation.reschedule(context) }.onFailure { status = "정기 확인 등록 실패: ${it.javaClass.simpleName}" }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("업데이트 센터", style = MaterialTheme.typography.titleLarge)
        val effective = hotfix?.getOrNull()?.current
        Text("적용 중: $appName (${target.appCode}) · " +
            (effective?.let { "HF.${it.generation}.${it.revision} · ${it.id}" } ?: "내장 기본값"))
        Text("최근 확인 ${displayUpdateDate(policy.prefs.getLong("last",0L))} · 최근 적용 ${displayUpdateDate(hotfix?.getOrNull()?.appliedAtMs ?: 0L)}",
            style = MaterialTheme.typography.bodySmall)
        Text(if (pinned) "앱 내장 서명 검증 키 사용" else "앱 내장 신뢰 키 없음 · 다운로드 비활성",
            style = MaterialTheme.typography.bodySmall)
        hotfix?.exceptionOrNull()?.let { Text("저장 상태 복구 필요 · 내장 기본값만 사용", color = MaterialTheme.colorScheme.error) }
        policy.prefs.getString("result","")?.takeIf(String::isNotBlank)?.let { Text(it) }
        policy.prefs.getString("install","")?.takeIf(String::isNotBlank)?.let { Text(it) }
        if (status.isNotBlank()) Text(status)
        if (progress >= 0) {
            LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
            Text("APK 다운로드 $progress%")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button({
                val chosen = effectiveChannel
                execute(UpdateCoordinator.Phase.CHECKING) {
                    require(policy.networkAllowed()) { "업데이트를 확인할 네트워크가 없거나 Wi-Fi 전용으로 설정돼 있어요." }
                    status = "서명된 업데이트 확인 중"; apk = null; available = null
                    try {
                        available = api.check(chosen)
                        status = "매니페스트 서명과 체크섬 확인 완료"
                        UpdateCoordinator.record(context,UpdateCoordinator.Phase.AVAILABLE,available?.offer?.id.orEmpty())
                        policy.setCheck(status)
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { policy.setCheck(e.message ?: e.javaClass.simpleName); throw e }
                }
            }, enabled = pinned && job == null) { Text("업데이트 확인") }
            if (job != null) OutlinedButton({ job?.cancel() }) { Text("취소") }
        }

        available?.let { candidate ->
            val o = candidate.offer
            HorizontalDivider()
            Text("서명 검증 완료 · ${o.channel.label}", style = MaterialTheme.typography.titleMedium)
            Text("배포 ${o.id} #${o.sequence} · 만료 ${displayUpdateDate(o.expires.toEpochMilli())}")
            Text("변경 사항: ${o.changes}")
            if (o.fixes.isNotEmpty()) Text("수정 내역: ${o.fixes.joinToString("; ")}")
            if (o.requiresReconnect) Text("ADB 연결을 다시 열 때 적용되는 설정입니다.")
            o.settings?.let { s ->
                Text("연결 ${s.connectTimeoutSeconds}초 · 탐색 ${s.discoveryMillis}ms · IPv6 우선 ${s.preferIpv6} · 로그 ${s.logLines}줄")
                Button({ approval = "apply" }, enabled = !adbBusy && job == null) { Text("핫픽스 적용") }
            }
            o.apk?.let { offer ->
                Text("APK ${offer.versionName} · 빌드 ${offer.versionCode}")
                if (offer.versionCode <= target.appCode) Text("현재 설치 버전보다 새롭지 않습니다.")
                else {
                    Text("SHA-256", style = MaterialTheme.typography.labelMedium)
                    SelectionContainer { Text(offer.sha256, style = MaterialTheme.typography.bodySmall) }
                    Button({
                        execute(UpdateCoordinator.Phase.DOWNLOADING) {
                            require(policy.networkAllowed()) { "APK를 받을 네트워크가 없거나 Wi-Fi 전용으로 설정돼 있어요." }
                            status = "APK 크기·체크섬·서명 확인 중"
                            apk = api.download(candidate) { position ->
                                withContext(Dispatchers.Main) { progress = position }
                            }
                            status = "APK 검증 완료. Android 설치는 별도로 승인해야 해요."
                        }
                    }, enabled = job == null) { Text("검증 후 APK 받기") }
                    if (apk != null) OutlinedButton({
                        if (!context.packageManager.canRequestPackageInstalls()) {
                            runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:${context.packageName}"))) }
                                .onFailure { status = "Android 설정에서 설치 요청 권한을 확인해 주세요." }
                        } else approval = "install"
                    }, enabled = !adbBusy && job == null) { Text("Android 설치 요청") }
                }
            }
        }
        HorizontalDivider()
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton({ approval = "rollback" }, enabled = !adbBusy && hotfix?.getOrNull()?.hasRollback == true) {
                Text("이전 설정")
            }
            OutlinedButton({ approval = "defaults" }, enabled = !adbBusy && hotfix?.getOrNull()?.current != null) { Text("내장 설정") }
        }
        if (adbBusy) Text("ADB 작업 중에는 적용·복원·설치를 시작하지 않아요.")
        if (pendingInstaller) OutlinedButton({
            execute(UpdateCoordinator.Phase.RECOVERY) {
                withContext(Dispatchers.IO) { UpdateCoordinator.cancelInstaller(context) }
                revision++
            }
        }, enabled = job == null) { Text("대기 중인 내 Android 설치 요청 취소") }
        HorizontalDivider()
        Text("업데이트 환경 설정", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = remember(revision) { policy.auto }, onCheckedChange = { enabled -> updateSetting { policy.auto = enabled } })
            Text("시작 시 및 정기 확인")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = remember(revision) { policy.wifi }, onCheckedChange = { enabled -> updateSetting { policy.wifi = enabled } })
            Text("Wi-Fi에서만 확인 및 다운로드")
        }
        Column {
            OutlinedButton({ choosePeriod = true }) { Text("확인 간격: ${remember(revision) { policy.minutes }}분") }
            DropdownMenu(choosePeriod, { choosePeriod = false }) {
                UpdatePolicy.intervals.forEach { m ->
                    DropdownMenuItem(text = { Text("$m 분") }, onClick = { choosePeriod = false; updateSetting { policy.minutes = m } })
                }
            }
        }
        Column {
            OutlinedButton({ chooseChannel = true }, enabled = expert && job == null) { Text("채널: ${effectiveChannel.label}") }
            DropdownMenu(chooseChannel,{ chooseChannel = false }) {
                UpdateChannel.entries.forEach { value ->
                    DropdownMenuItem(text = { Text(value.label + if (value != UpdateChannel.STABLE) " · 테스트 채널" else "") },
                        onClick = { chooseChannel = false; channel = value; policy.channel = value; available = null; apk = null })
                }
            }
        }
        Text("자동 확인은 설정 변경이나 APK 설치를 하지 않아요. 네트워크가 없어도 내장 설정으로 ADB를 쓸 수 있어요.",
            style = MaterialTheme.typography.bodySmall)
        val history = remember(revision) { UpdateCoordinator.history(context) }
        if (history.isNotEmpty()) {
            HorizontalDivider()
            Text("최근 업데이트 기록",style = MaterialTheme.typography.titleMedium)
            history.take(8).forEach { row ->
                val parts = row.split('|',limit=3)
                Text("${displayUpdateDate(parts.firstOrNull()?.toLongOrNull() ?: 0L)} · ${parts.drop(1).joinToString(" ")}",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    if (approval.isNotEmpty()) {
        val action = approval
        AlertDialog(
            onDismissRequest = { approval = "" },
            title = { Text(if (action == "install") "Android에 APK 설치를 요청할까요?" else "검증된 설정을 변경할까요?") },
            text = { Text(if (action == "install") "이후 Android 설치 화면에서 직접 승인해야 해요."
                else "다음 연결 작업부터 새 설정을 읽어요. 이전 설정 또는 내장 설정으로 복원할 수 있어요.") },
            dismissButton = { TextButton({ approval = "" }) { Text("취소") } },
            confirmButton = {
                Button({
                    approval = ""
                    when(action) {
                        "apply" -> available?.let { offered ->
                            local(UpdateCoordinator.Phase.APPLYING,{ store.apply(offered.signed, effectiveChannel) },
                                "핫픽스를 원자적으로 적용했어요. 다음 시작에서 안정성을 다시 확인해요.")
                        }
                        "rollback" -> local(UpdateCoordinator.Phase.ROLLING_BACK,{ store.restorePrevious() },"이전 서명 설정으로 복원했어요.")
                        "defaults" -> local(UpdateCoordinator.Phase.ROLLING_BACK,{ store.restoreDefaults() },"내장 설정으로 복원했어요.")
                        "install" -> {
                            val selected = available
                            val file = apk
                            if (selected != null && file != null && !latestAdbBusy()) execute(UpdateCoordinator.Phase.AWAITING_INSTALLER,mutation = true) {
                                withContext(Dispatchers.IO) { RelayUpdateInstaller.request(context, file, selected) }
                                status = "Android 설치 승인을 기다리고 있어요."
                            }
                        }
                    }
                }, enabled = !adbBusy && job == null) { Text("계속") }
            }
        )
    }
}

private fun displayUpdateDate(time: Long): String = if (time <= 0) "기록 없음" else
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(time))
