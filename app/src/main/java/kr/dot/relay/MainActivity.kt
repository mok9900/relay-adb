package kr.dot.relay

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.setFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE, android.view.WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()
        if (state == null) {
            UpdateCoordinator.startup(applicationContext)
            UpdateAutomation.checkAtLaunch(applicationContext)
        }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                primary = Color(0xff83e0bc), onPrimary = Color(0xff04382a),
                background = Color(0xff10151a), surface = Color(0xff161e26),
                onSurface = Color(0xffe8eff5), onSurfaceVariant = Color(0xffb4c2d0),
                outline = Color(0xff748393)
            )) { Relay(viewModel()) }
        }
    }
}

private enum class Screen(val label: String) {
    Session("연결"), Apps("앱"), Terminal("셸"), Logs("로그"), Updates("업데이트"), Settings("설정")
}
@Composable private fun Relay(model: RelayModel) {
    var selected by rememberSaveable { mutableStateOf(Screen.Session) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 680.dp
        Scaffold(
            topBar = {
                Column(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 18.dp, vertical = 12.dp)) {
                    Text("Relay ADB", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        (if (model.expert) "EXPERT" else "STANDARD") + "   /   " +
                            (model.device?.let { "${it.model} · ${it.endpoint}" } ?: "DISCONNECTED"),
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary
                    )
                    if (model.status.isNotBlank()) Text(model.status, style = MaterialTheme.typography.bodySmall)
                    if (model.busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 5.dp))
                }
            },
            bottomBar = { if (!wide) NavigationBar {
                Screen.entries.forEach { page ->
                    NavigationBarItem(selected == page, { selected = page }, { Text(page.label) })
                }
            } }
        ) { insets ->
            Row(Modifier.padding(insets).imePadding().fillMaxSize()) {
                if (wide) NavigationRail {
                    Screen.entries.forEach { page ->
                        NavigationRailItem(selected == page, { selected = page }, { Text(page.label) })
                    }
                }
                Surface(Modifier.weight(1f).fillMaxHeight()) {
                    when (selected) {
                        Screen.Session -> ConnectionScreen(model)
                        Screen.Apps -> PackagesScreen(model)
                        Screen.Terminal -> TerminalScreen(model)
                        Screen.Logs -> LogsScreen(model)
                        Screen.Updates -> UpdateCenter(expert = model.expert) { model.busy || model.scanning || model.terminalOpen || model.device != null }
                        Screen.Settings -> SettingsScreen(model)
                    }
                }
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

@Composable private fun PackagesScreen(model: RelayModel) {
    val d = model.device?.takeUnless { model.needsTrust }
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(0) }
    var menu by remember { mutableStateOf(false) }
    var filters by remember { mutableStateOf(false) }
    var pending by remember(d, model.packageUser, model.expert) { mutableStateOf<Pair<PackageEntry, PackageAction>?>(null) }
    var keep by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf(false) }
    val filtersText = listOf("설치됨", "시스템", "사용자 앱", "비활성화", "사용자에서 제거됨")
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("앱 관리자 / App manager", style = MaterialTheme.typography.titleLarge)
        Text("일반 모드는 조회 전용. 제거·복원은 전문가 모드에서 실행합니다.", style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Button({ model.refreshPackages() }, enabled = d != null && !model.busy) { Text("목록 갱신") }
            Box {
                OutlinedButton({ menu = true }, enabled = !model.busy && model.packageUsers.isNotEmpty()) {
                    Text("사용자 ${model.packageUser ?: d?.user ?: "—"}")
                }
                DropdownMenu(menu, { menu = false }) {
                    model.packageUsers.forEach { u -> DropdownMenuItem(text = { Text("Android 사용자 $u") },
                        onClick = { menu = false; model.refreshPackages(u) }) }
                }
            }
        }
        Field("패키지 검색", query, { query = it.take(255) })
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box {
                OutlinedButton({ filters = true }) { Text(filtersText[filter]) }
                DropdownMenu(filters, { filters = false }) {
                    filtersText.forEachIndexed { index, name -> DropdownMenuItem(text = { Text(name) },
                        onClick = { filter = index; filters = false }) }
                }
            }
            if (model.packageResult.isNotBlank()) TextButton({ result = true }) { Text("작업 결과") }
        }
        val entries = model.packages.filter { p -> p.name.contains(query, true) && when (filter) {
            1 -> p.installed && p.system
            2 -> p.installed && !p.system
            3 -> p.installed && p.disabled
            4 -> !p.installed && p.system
            else -> p.installed
        } }
        LazyColumn(Modifier.weight(1f)) {
            items(entries, key = { it.name }) { p ->
                Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                    Text(p.name, fontFamily = FontFamily.Monospace)
                    Text((if (p.system) "시스템" else "사용자 앱") + " / " +
                        (if (!p.installed) "사용자에서 제거됨" else if (p.disabled) "비활성" else "활성"),
                        style = MaterialTheme.typography.labelSmall)
                    if (model.expert) Row {
                        if (p.installed) TextButton({ pending = p to PackageAction.TOGGLE }, enabled = d != null && !model.busy) {
                            Text(if (p.disabled) "활성화" else "비활성화")
                        }
                        TextButton({ keep = false; pending = p to if (p.installed) PackageAction.REMOVE else PackageAction.RESTORE },
                            enabled = d != null && !model.busy) {
                            Text(if (p.installed) "제거" else "복원")
                        }
                    }
                    HorizontalDivider()
                }
            }
        }
    }
    val user = model.packageUser
    val request = pending
    if (request != null && d != null && user != null) {
        val (p, action) = request
        val retainData = action == PackageAction.REMOVE && keep
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(when (action) {
                PackageAction.REMOVE -> "선택한 사용자에서 제거"
                PackageAction.RESTORE -> "기존 시스템 패키지 복원"
                PackageAction.TOGGLE -> "활성 상태 변경"
            }) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("${d.endpoint} · Android 사용자 $user\n${p.name}")
                    Text(PackageLifecycle.command(user, p.name, action, retainData, p.disabled), fontFamily = FontFamily.Monospace)
                    if (action == PackageAction.REMOVE) {
                        Row { Checkbox(keep, { keep = it }); Text("데이터 보존 요청") }
                        Text(if (p.system) "시스템 파티션의 APK는 삭제하지 않습니다." else
                            "일반 앱은 APK를 다시 설치해야 할 수 있습니다.")
                    }
                    Text("핵심 앱 변경으로 화면, 입력 또는 ADB 연결이 끊길 수 있습니다. 데이터와 기존 설정 복구는 보장되지 않습니다.")
                }
            },
            confirmButton = { Button({
                pending = null; model.managePackage(d, user, p, action, retainData)
            }, enabled = model.expert && !model.busy) { Text("대상 확인 후 실행") } },
            dismissButton = { TextButton({ pending = null }) { Text("취소") } }
        )
    }
    if (result && model.packageResult.isNotBlank()) AlertDialog(
        onDismissRequest = { result = false }, title = { Text("작업 결과") },
        text = { SelectionContainer { Text(model.packageResult, Modifier.verticalScroll(rememberScrollState())) } },
        confirmButton = { TextButton({ result = false }) { Text("닫기") } }
    )
}
@Composable private fun TerminalScreen(model: RelayModel) {
    var entry by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    val scroll = rememberScrollState()
    LaunchedEffect(model.terminal) { scroll.scrollTo(scroll.maxValue) }
    Column(Modifier.fillMaxSize().padding(18.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Text("대화형 셸 / Interactive shell", style = MaterialTheme.typography.titleLarge)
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
        Text("최근 최대 200개. 로그는 저장하거나 전송하지 않습니다.")
        Button(model::logs, enabled = model.device != null && !model.needsTrust && !model.busy) { Text("읽기") }
        Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
            SelectionContainer { Text(model.log, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
@Composable private fun SettingsScreen(model: RelayModel) {
    var confirm by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val identity by produceState<BuildIdentity?>(null, context) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { currentBuildIdentity(context) }.getOrNull()
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("실행 정책 / Run policy", style = MaterialTheme.typography.titleLarge)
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
