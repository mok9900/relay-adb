package kr.dot.relay

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.core.view.WindowCompat
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (!BuildConfig.DEBUG) window.setFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE, android.view.WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()
        if (state == null) {
            UpdateCoordinator.startup(applicationContext)
            UpdateAutomation.checkAtLaunch(applicationContext)
        }
        setContent {
            val appearance = remember { getSharedPreferences("appearance", MODE_PRIVATE) }
            var theme by remember { mutableStateOf(RelayTheme.entries.find { it.name == appearance.getString("theme", null) } ?: RelayTheme.SYSTEM) }
            RelayPalette(theme) {
                val showDarkSystemText = MaterialTheme.colorScheme.surface.luminance() > .5f
                SideEffect {
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = showDarkSystemText
                        isAppearanceLightNavigationBars = showDarkSystemText
                    }
                }
                Relay(viewModel(), theme) {
                    theme = it
                    appearance.edit().putString("theme", it.name).apply()
                }
            }
        }
    }
}

private enum class Screen(val label: String) {
    Overview("기기"), Session("연결"), Apps("앱"), Terminal("셸"), Logs("로그"), Updates("업데이트"), Settings("설정"), Backup("백업")
}
@Composable private fun Relay(model: RelayModel, theme: RelayTheme, onTheme: (RelayTheme) -> Unit) {
    val backup: BackupCenterModel = viewModel()
    val drive: DriveTransferModel = viewModel()
    var selected by rememberSaveable { mutableStateOf(Screen.Overview) }
    var more by remember { mutableStateOf(false) }
    val compact = listOf(Screen.Overview, Screen.Session, Screen.Apps, Screen.Terminal)
    val secondary = listOf(Screen.Logs, Screen.Updates, Screen.Settings, Screen.Backup)
    val tab = @Composable { page: Screen -> RelayNavGlyph(page.ordinal) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 720.dp
        Scaffold(
            topBar = {
                Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                    Column(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Relay ADB / ${selected.label}", style = MaterialTheme.typography.titleMedium)
                            RelayTag(if (model.expert) "전문가" else "일반", model.expert)
                        }
                        Text(model.device?.let { "${it.model} · ${if (model.needsTrust) "확인 필요" else "연결됨"}" } ?: "연결되지 않음",
                            style = MaterialTheme.typography.labelMedium)
                        if (model.status.isNotBlank()) Text(model.status, style = MaterialTheme.typography.bodySmall,
                            maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        if (model.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
            },
            bottomBar = { if (!wide) NavigationBar {
                compact.forEach { page ->
                    NavigationBarItem(selected == page, { selected = page }, icon = { tab(page) }, label = { Text(page.label) })
                }
                NavigationBarItem(selected in secondary, { more = true }, icon = {
                    Box {
                        Text("···")
                        DropdownMenu(more, { more = false }) {
                            secondary.forEach { page -> DropdownMenuItem({ Text(page.label) }, { selected = page; more = false }) }
                        }
                    }
                }, label = { Text("더보기") })
            } }
        ) { insets ->
            Row(Modifier.padding(insets).imePadding().fillMaxSize()) {
                if (wide) NavigationRail {
                    Screen.entries.forEach { page ->
                        NavigationRailItem(selected == page, { selected = page }, icon = { tab(page) }, label = { Text(page.label) })
                    }
                }
                Surface(Modifier.weight(1f).fillMaxHeight()) {
                    when (selected) {
                        Screen.Overview -> DeviceOverview(model, { selected = it })
                        Screen.Session -> ConnectionScreen(model)
                        Screen.Apps -> PackageWorkspace(model)
                        Screen.Terminal -> TerminalScreen(model)
                        Screen.Logs -> LogsScreen(model)
                        Screen.Updates -> UpdateCenter(expert = model.expert) { drive.active || backup.active || backup.installPending || model.busy || model.scanning || model.terminalOpen || model.device != null }
                        Screen.Settings -> SettingsScreen(model, theme, onTheme)
                        Screen.Backup -> BackupCenter(backup, drive, model) { selected = Screen.Session }
                    }
                }
            }
        }
    }
}

@Composable private fun DeviceOverview(model: RelayModel, open: (Screen) -> Unit) {
    val d = model.device
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(RelayDesign.pad),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("기기 개요", style = MaterialTheme.typography.titleLarge)
        Text(d?.model ?: "연결할 Android 기기", style = MaterialTheme.typography.headlineSmall)
        Text(when { d == null -> "무선 디버깅에 연결하면 실제 기기 정보를 표시합니다."
            model.needsTrust -> "대상 기기 확인이 필요합니다."
            else -> "Wireless ADB 인증 세션 활성" })
        if (d != null) {
            SelectionContainer {
                Text("엔드포인트  ${d.endpoint}\nAndroid  ${d.release} · API ${d.sdk}\n보안 패치  ${d.patch}\n사용자  ${d.user}\n셸  ${d.identity}",
                    style = MaterialTheme.typography.bodyMedium)
            }
        }
        HorizontalDivider()
        Text("작업 공간", style = MaterialTheme.typography.titleMedium)
        val actions = listOf(Screen.Session to "페어링 · 수동 연결 · 진단", Screen.Apps to "패키지 목록 · 앱 상세 · 사용자별 제거",
            Screen.Terminal to "대화형 ADB 셸", Screen.Logs to "Logcat 스냅샷",
            Screen.Updates to "버전 확인 · 서명 검증 · 업데이트", Screen.Backup to "암호화 백업 · 파일 복원")
        actions.forEach { (screen, detail) ->
            OutlinedButton({ open(screen) }, Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f).padding(vertical = 3.dp)) {
                    Text(screen.label, style = MaterialTheme.typography.titleSmall)
                    Text(detail, style = MaterialTheme.typography.bodySmall)
                }
                Text("›")
            }
        }
    }
}

@Composable private fun ConnectionScreen(model: RelayModel) {
    var pairHost by rememberSaveable { mutableStateOf("") }
    var connectHost by rememberSaveable { mutableStateOf("") }
    var autoPairConnect by rememberSaveable { mutableStateOf(true) }
    var showDiagnosis by rememberSaveable { mutableStateOf(false) }
    var pairPort by rememberSaveable { mutableStateOf("") }
    var connectPort by rememberSaveable { mutableStateOf("") }
    val code = model.pairingCode
    val ctx = LocalContext.current
    val reference = model.device
    var route by rememberSaveable { mutableStateOf(0) }
    LaunchedEffect(Unit) { model.readAddresses() }
    LaunchedEffect(model.autoEndpoint) { model.autoEndpoint?.let { connectHost = it.host; connectPort = it.port.toString() } }
    fun endpoint(host: String, port: String, act: (Endpoint) -> Unit) {
        try { act(model.resolve(host, port)) }
        catch (e: IllegalArgumentException) {
            model.reportInputError(host, pairPort, connectPort, e)
            showDiagnosis = true
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (reference != null) {
            Text("세션 / Session", style = MaterialTheme.typography.titleLarge)
            Text("${reference.model} · Android ${reference.release} (API ${reference.sdk})")
            Text("보안 패치 ${reference.patch} · User ${reference.user}")
            Text(reference.identity, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            if (model.needsTrust) {
                Text("이 기기가 작업 대상인지 확인하세요. / Verify this is the intended device.")
                Button(model::trust) { Text("대상 확인 / Confirm device") }
            }
            OutlinedButton(model::disconnect, enabled = !model.busy) { Text("연결 해제 / Disconnect") }
        } else {
            Text("무선 디버깅 / Wireless debugging", style = MaterialTheme.typography.titleLarge)
            Text("같은 기기에서는 분할 화면으로 설정의 페어링 창을 열어 두세요. 설정에 표시된 기기의 IP와 각 화면의 포트를 그대로 사용하세요.")
            if (model.addresses.isNotEmpty()) Text("이 기기에서 확인한 주소: " +
                model.addresses.filter { it.wifi }.ifEmpty { model.addresses }.take(4)
                    .joinToString { "${it.host} (${it.iface})" }, style = MaterialTheme.typography.bodySmall)
            TextButton({
                model.addresses.firstOrNull { it.wifi && ':' !in it.host }?.let { pairHost = it.host; connectHost = it.host }
                model.readAddresses()
            }, enabled = !model.busy) { Text("현재 Wi-Fi IPv4 사용 / 주소 새로고침") }
            OutlinedButton({ runCatching { ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
                .onFailure { model.showStatus("기기 설정에서 개발자 옵션을 열어주세요.") } }) { Text("개발자 옵션 열기") }
            HorizontalDivider()
            Text("연결 경로", style = MaterialTheme.typography.titleMedium)
            listOf("기존 페어링", "6자리 코드", "QR 페어링").forEachIndexed { i, label ->
                if (route == i) Text("선택됨 · $label", color = MaterialTheme.colorScheme.primary)
                else TextButton({ if (route == 2) model.cancelQr(); route = i }, enabled = !model.busy) { Text(label) }
            }
            if (route == 2) QrPairUi(model)
            if (route == 1) {
            Text("페어링 / Pair", style = MaterialTheme.typography.titleMedium)
            if (model.diagnosis.needsPairing) Text("Android 무선 디버깅 → 페어링 코드로 기기 페어링. 새 팝업의 포트와 코드를 아래에 입력하세요.",
                color = MaterialTheme.colorScheme.primary)
            Text("‘페어링 코드로 기기 페어링’ 팝업의 포트와 코드를 입력하세요.", style = MaterialTheme.typography.bodySmall)
            Field("페어링 IP (IPv4 / IPv6)", pairHost, { pairHost = it.take(80) }, enabled = !model.busy)
            Field("페어링 포트", pairPort, { pairPort = it.filter(Char::isDigit).take(5) }, true, !model.busy)
            OutlinedTextField(code, model::updatePairingCode,
                label = { Text("6자리 페어링 코드") }, singleLine = true, enabled = !model.busy,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({
                    if (pairPort.toIntOrNull() != null && pairPort.toIntOrNull() == connectPort.toIntOrNull()) {
                        model.reportInputError(pairHost, pairPort, connectPort, IllegalArgumentException("페어링과 연결 포트는 달라야 합니다."))
                        showDiagnosis = true
                    } else endpoint(pairHost, pairPort) { model.pair(it, code, autoPairConnect); model.updatePairingCode("") }
                }, enabled = !model.busy && code.length == 6) { Text("페어링") }
                OutlinedButton({ model.discover(true) }, enabled = !model.scanning && !model.busy) { Text("페어링 포트 찾기") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Checkbox(autoPairConnect, { autoPairConnect = it }, enabled = !model.busy)
                Text("페어링 후 같은 기기의 별도 연결 포트가 확인되면 자동 연결", Modifier.padding(top = 11.dp), style = MaterialTheme.typography.bodySmall)
            }
            HorizontalDivider()
            }
            Text("기존 페어링으로 연결 / Connect using existing pairing", style = MaterialTheme.typography.titleMedium)
            Text("무선 디버깅 메인 화면의 ‘IP 주소 및 포트’를 사용하세요. 페어링 포트와 다릅니다.", style = MaterialTheme.typography.bodySmall)
            Field("연결 IP (IPv4 / IPv6)", connectHost, { connectHost = it.take(80) }, enabled = !model.busy)
            Field("연결 포트", connectPort, { connectPort = it.filter(Char::isDigit).take(5) }, true, !model.busy)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({
                    endpoint(connectHost, connectPort) { model.connect(it, if (route == 1) pairPort.toIntOrNull() else null) }
                }, enabled = !model.busy && connectPort.isNotBlank()) { Text("연결") }
                OutlinedButton({ model.discover(false) }, enabled = !model.scanning && !model.busy) { Text("연결 포트 찾기") }
            }
            if (model.scanning) Text("로컬 mDNS 검색 중…")
            model.findings.filter { route == 1 || !it.type.contains("pairing") }.forEach { item ->
                OutlinedButton({
                    if (item.type.contains("pairing")) {
                        pairHost = item.endpoint.host
                        pairPort = item.endpoint.port.toString()
                    } else {
                        connectHost = item.endpoint.host
                        connectPort = item.endpoint.port.toString()
                    }
                }, enabled = !model.busy) { Text("${item.endpoint} · ${item.name}") }
            }
            OutlinedButton({ model.checkCandidates(connectHost, if (route == 1) pairPort else "", connectPort); showDiagnosis = true }, enabled = !model.busy && connectPort.isNotBlank()) {
                Text("같은 기기 IPv4·IPv6 TCP 검사")
            }
        }
        TextButton({ showDiagnosis = !showDiagnosis }) { Text(if (showDiagnosis) "연결 진단 닫기" else "연결 진단 열기") }
        if (showDiagnosis) ConnectionDiagnostics(model)
    }
}

@Composable private fun ConnectionDiagnostics(model: RelayModel) {
    val d = model.diagnosis
    HorizontalDivider()
    Text("연결 진단 · 페어링 코드는 기록하지 않음", style = MaterialTheme.typography.titleMedium)
    val report = buildString {
        appendLine("버전: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        appendLine("Build ID: ${BuildConfig.RELAY_BUILD_ID} · 핫픽스: ${model.hotfixId()}")
        appendLine("경로: ${d.route}")
        appendLine("페어링: ${d.pairState} · 시도 ${d.pairAttemptId} · ${d.pairHost}")
        appendLine("연결: ${d.linkState} · 시도 ${d.linkAttemptId} · ${d.linkHost}")
        appendLine("Android 설정 비교용 공개키 지문: ${d.androidFingerprint}")
        appendLine("등록 당시 공개키 지문: ${d.lastPairedFingerprint}")
        appendLine("TLS 인증서 공개키 지문 일부: ${d.tlsKeyPrefix} · 키 비교 ${d.keyMatch}")
        appendLine("인증 키 저장: ${d.keyStorage} · 저장 파일 시각 ${d.keyStoredAt}")
        if (d.pairError.isNotBlank()) appendLine("페어링 원본 오류: ${d.pairError}")
        if (d.connectError.isNotBlank()) appendLine("연결 원본 오류: ${d.connectError}")
        if (d.shellEvidence.isNotBlank()) appendLine("Shell 확인 응답: ${d.shellEvidence}")
        (d.pairTrace + d.connectionTrace).forEach { appendLine("  $it") }
        appendLine("입력 주소: ${d.input.ifBlank { "—" }} | 인터페이스: ${d.iface}")
        appendLine("페어링 포트: ${d.pairingPort ?: "—"} | 연결 포트: ${d.connectPort ?: "—"}")
        appendLine("TCP: ${d.tcp} | TLS: ${d.tls}")
        appendLine("페어링: ${d.pairing} | 페어링 TLS: ${d.pairingTls}")
        appendLine("ADB 인증: ${d.auth} | ADB 공개키 지문: ${d.keyPrefix}")
        appendLine("프로토콜: ${d.protocol}")
        appendLine("단계: ${d.stage}")
        if (d.raw.isNotBlank()) appendLine("원본 오류 (민감값 제외): ${d.raw}")
        appendLine("기기에 할당된 주소:")
        (d.addresses.ifEmpty { model.addresses }).forEach { appendLine("  ${it.iface} ${if (it.wifi) "Wi-Fi " else ""}${it.host}") }
        if (model.probes.isNotEmpty()) appendLine("후보 결과 (TCP 검사만):")
        model.probes.forEach { appendLine("  ${it.endpoint}: ${it.detail}") }
    }
    SelectionContainer { Text(report, style = MaterialTheme.typography.bodySmall) }
}

@Composable private fun TerminalScreen(model: RelayModel) {
    var entry by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    val scroll = rememberScrollState()
    LaunchedEffect(model.terminal) { scroll.scrollTo(scroll.maxValue) }
    Column(Modifier.fillMaxSize().padding(18.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Text("터미널", style = MaterialTheme.typography.titleLarge)
        Text(model.device?.let { "${it.model} · 사용자 ${it.user} · ${if (model.terminalOpen) "세션 열림" else "세션 닫힘"}" }
            ?: "연결된 기기가 없습니다.", style = MaterialTheme.typography.labelMedium)
        Text("전문가 모드 전용 · 텍스트 출력. 전체화면 TUI를 지원하지 않습니다.")
        if (!model.terminalOpen) Button({ confirm = true }, enabled = model.expert && !model.needsTrust && model.device != null && !model.busy) {
            Text("셸 열기")
        }
        else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(model::stopTerminal) { Text("셸 닫기") }
                OutlinedButton({ model.writeTerminal("", interrupt = true) }) { Text("Ctrl+C") }
            }
            Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll)) {
                SelectionContainer { Text(model.terminal, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
            }
            Field("명령 입력", entry, { entry = it.take(2048) })
            Button({ model.writeTerminal(entry); entry = "" }, enabled = entry.isNotBlank()) { Text("보내기") }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false }, title = { Text("셸을 열까요?") },
        text = { Text("${model.device?.endpoint} · 대상 기기에서 입력한 명령이 실행됩니다. 신뢰하지 않는 명령을 붙여넣지 마세요.") },
        confirmButton = { Button({ confirm = false; model.startTerminal() }) { Text("열기") } },
        dismissButton = { TextButton({ confirm = false }) { Text("취소") } }
    )
}
@Composable private fun LogsScreen(model: RelayModel) {
    Column(Modifier.fillMaxSize().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Logcat 스냅샷", style = MaterialTheme.typography.titleLarge)
        Text("최근 로그 스냅샷. 저장하거나 전송하지 않습니다.")
        Button(model::logs, enabled = model.device != null && !model.needsTrust && !model.busy) { Text("읽기") }
        Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
            SelectionContainer { Text(model.log, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
@Composable private fun SettingsScreen(model: RelayModel, theme: RelayTheme, onTheme: (RelayTheme) -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val identity by produceState<BuildIdentity?>(null, context) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { currentBuildIdentity(context) }.getOrNull()
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("설정", style = MaterialTheme.typography.titleLarge)
        var themeMenu by remember { mutableStateOf(false) }
        Box {
            OutlinedButton({ themeMenu = true }) { Text("테마 · ${theme.title}") }
            DropdownMenu(themeMenu, { themeMenu = false }) {
                RelayTheme.entries.filter { it != RelayTheme.DYNAMIC || android.os.Build.VERSION.SDK_INT >= 31 }.forEach { t ->
                    DropdownMenuItem({ Text(t.title) }, { onTheme(t); themeMenu = false })
                }
            }
        }
        HorizontalDivider()
        Text("실행 정책", style = MaterialTheme.typography.titleMedium)
        SelectionContainer {
            Text("앱 ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n빌드 ${BuildConfig.RELAY_BUILD_ID}\n" +
                "Git ${BuildConfig.RELAY_GIT_SHA}\nADB ${BuildConfig.RELAY_ADB_ENGINE} · Update ${BuildConfig.RELAY_HOTFIX_ENGINE}\n" +
                "설정 ${BuildConfig.RELAY_CONFIG_SCHEMA} · DB ${BuildConfig.RELAY_DB_SCHEMA} · 마이그레이션 ${BuildConfig.RELAY_MIGRATION}\n" +
                "배포 채널 ${BuildConfig.RELAY_RELEASE_CHANNEL} · 릴리스 순번 ${BuildConfig.RELAY_RELEASE_SEQUENCE}\n" +
                "APK SHA-256 ${identity?.apkSha256 ?: "미확인"}\n서명 SHA-256 ${identity?.certificateSha256 ?: "미확인"}",
                style = MaterialTheme.typography.bodySmall)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Switch(model.expert, { if (it) confirm = true else model.changeExpertMode(false) }, enabled = !model.busy)
            Text("전문가 모드 / Expert")
        }
        Text("일반 모드는 읽기 전용입니다. 전문가 모드는 Android Shell에 허용된 작업을 요청하며 루트·기기 관리자 권한을 부여하지 않습니다.")
        Text("사용을 마치면 앱에서 연결을 끊고, Android 설정에서 무선 디버깅을 끄거나 페어링된 기기를 삭제하세요.")
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false }, title = { Text("전문가 모드를 활성화할까요?") },
        text = { Text("시스템 앱에 대한 앱 자체 보호 목록을 적용하지 않습니다. 변경 시 앱, 화면, 기기 기능을 잃을 수 있습니다.") },
        confirmButton = { Button({ confirm = false; model.changeExpertMode(true) }) { Text("활성화") } },
        dismissButton = { TextButton({ confirm = false }) { Text("취소") } }
    )
}
@Composable private fun Field(label: String, value: String, change: (String) -> Unit, number: Boolean = false, enabled: Boolean = true) {
    OutlinedTextField(value, change, Modifier.fillMaxWidth(), enabled = enabled,
        label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = if (number) KeyboardType.Number else KeyboardType.Text))
}
