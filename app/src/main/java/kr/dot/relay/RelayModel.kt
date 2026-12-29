package kr.dot.relay

import android.app.Application
import android.content.Context
import android.os.Build
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.muntashirakon.adb.AdbStream
import kotlinx.coroutines.*
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLException

data class Device(val endpoint: Endpoint, val model: String, val release: String, val sdk: String, val patch: String, val user: Int, val identity: String)
data class Discovery(val name: String, val type: String, val endpoint: Endpoint)
data class Probe(val endpoint: Endpoint, val reachable: Boolean, val detail: String)
data class ConnectionDiagnosis(
    val input: String = "", val addresses: List<InterfaceAddress> = emptyList(),
    val iface: String = "—", val pairingPort: Int? = null, val connectPort: Int? = null,
    val tcp: String = "미측정", val tls: String = "미측정", val pairing: String = "미시도",
    val pairingTls: String = "미측정", val keyPrefix: String = "—", val needsPairing: Boolean = false,
    val auth: String = "미측정", val protocol: String = "미측정",
    val stage: String = "대기", val raw: String = "",
    val pairAttemptId: String = "—", val linkAttemptId: String = "—",
    val pairHost: String = "—", val linkHost: String = "—", val route: String = "—",
    val pairState: String = "미시도", val linkState: String = "미시도",
    val pairError: String = "", val connectError: String = "", val lastPairedFingerprint: String = "—",
    val androidFingerprint: String = "—", val tlsKeyPrefix: String = "—", val keyMatch: String = "미측정",
    val keyStoredAt: String = "—", val keyStorage: String = "미측정", val shellEvidence: String = "",
    val pairTrace: List<String> = emptyList(), val connectionTrace: List<String> = emptyList()
)
private class StageError(val stage: String, cause: Exception) : IOException(cause.message, cause)
private fun safeError(error: Throwable, code: String? = null): String =
    generateSequence(error) { it.cause?.takeIf { x -> x !== it } }.take(4).joinToString(" → ") {
        val msg = it.message.orEmpty().replace(Regex("[\\p{Cntrl}]"), " ")
        val redacted = if (code == null) msg else msg.replace(code, "[redacted]")
            .replace(Regex("(?<![0-9])[0-9]{6}(?![0-9])"), "[redacted]")
        it.javaClass.simpleName + if (redacted.isBlank()) "" else ": " + redacted.take(320)
    }

internal class RelayModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("relay", Context.MODE_PRIVATE)
    var expert by mutableStateOf(prefs.getBoolean("expert", false)); private set
    var device by mutableStateOf<Device?>(null); private set
    var needsTrust by mutableStateOf(false); private set
    var pairingCode by mutableStateOf(""); private set
    fun updatePairingCode(value: String) {
        pairingCode = value.filter { it in '0'..'9' }.take(6)
    }
    var packageUser by mutableStateOf<Int?>(null); private set
    var packageUsers by mutableStateOf<List<Int>>(emptyList()); private set
    var packageResult by mutableStateOf(""); private set
    var packages by mutableStateOf<List<PackageEntry>>(emptyList()); private set
    var log by mutableStateOf(""); private set
    var terminal by mutableStateOf(""); private set
    var busy by mutableStateOf(false); private set
    var status by mutableStateOf(""); private set
    var findings by mutableStateOf<List<Discovery>>(emptyList()); private set
    var scanning by mutableStateOf(false); private set
    private val networks = LocalNetworks(app)
    private val compatibility = HotfixStore(app)
    private var connectionFailures = 0
    private var pairingEndpoint: Endpoint? = null
    private var pairedPublicKey: String? = null
    private var pairedAtElapsed: Long? = null
    private fun readPairRecord(): PairRecord? {
        val key = prefs.getString("pair-key-v2", null)?.takeIf { it.matches(Regex("[0-9a-f]{64}")) } ?: return null
        val host = prefs.getString("pair-host-v2",null) ?: return null
        val port = prefs.getInt("last-pair-port",0).takeIf { it in 1..65535 } ?: return null
        return PairRecord(prefs.getString("pair-id-v2",null) ?: "—",host,port,key,
            prefs.getString("pair-md5-v2","—") ?: "—",prefs.getString("pair-tls-v2","—") ?: "—",prefs.getLong("pair-time-v2",0))
    }
    private var pairRecord = readPairRecord()
    private fun savePair(record: PairRecord): Boolean = prefs.edit()
        .putString("pair-key-v2",record.fullKey).putString("pair-host-v2",record.host).putInt("last-pair-port",record.port)
        .putString("pair-id-v2",record.id).putString("pair-md5-v2",record.systemFingerprint)
        .putString("pair-tls-v2",record.tls).putLong("pair-time-v2",record.recordedAt).commit()
    private fun event(text: String): String = java.time.Instant.now().toString() + "  " + text
    private fun attempt() = java.util.UUID.randomUUID().toString().take(8)
    var addresses by mutableStateOf<List<InterfaceAddress>>(emptyList()); private set
    var probes by mutableStateOf<List<Probe>>(emptyList()); private set
    var diagnosis by mutableStateOf(pairRecord?.let {
        ConnectionDiagnosis(pairingPort = it.port, pairing = PairPhase.PREVIOUSLY_PAIRED.label,
            pairState = PairPhase.PREVIOUSLY_PAIRED.label, pairAttemptId = it.id, pairHost = it.host,
            pairingTls = it.tls, lastPairedFingerprint = it.systemFingerprint)
    } ?: ConnectionDiagnosis()); private set
    var autoEndpoint by mutableStateOf<Endpoint?>(null); private set
    private var discoveryEpoch = 0L
    private var discoveryJob: Job? = null
    init { clearQrFiles(app) }
    fun hotfixId(): String = runCatching { compatibility.status().current?.id }.getOrNull() ?: "내장 기본값"
    private var qrSession: AdbQrSession? = null
    var qrPayload by mutableStateOf<String?>(null); private set
    var qrExpiresElapsed by mutableStateOf(0L); private set
    fun startQr() {
        if (scanning || busy || device != null || UpdateCoordinator.blocksAdb(getApplication())) return
        val now = android.os.SystemClock::elapsedRealtime
        val candidate = AdbQrSession.create(nowMs = now)
        qrSession?.cancel()
        qrSession = candidate
        qrPayload = candidate.payload()
        qrExpiresElapsed = now() + AdbQrSession.DEFAULT_TTL_MS
        status = "외부 화면에 표시한 QR을 Android 무선 디버깅에서 직접 스캔하세요."
        discover(true, qr = candidate)
    }
    fun cancelQr() {
        if (qrSession == null) return
        qrSession?.cancel(); qrSession = null; qrPayload = null
        discoveryJob?.cancel()
        clearQrFiles(getApplication())
    }
    private var generation = 0L
    @Volatile private var transport: Transport? = null
    internal fun backupConnection(): SharedConnection {
        val d = requireNotNull(device) { "무선 ADB를 먼저 연결하세요." }
        val t = requireNotNull(transport)
        check(!needsTrust && !busy && !terminalOpen && !UpdateCoordinator.blocksAdb(getApplication())) {
            "기기 확인을 마치고 셸 또는 다른 작업을 종료하세요."
        }
        // Do not block Compose on the manager monitor while OPEN is pending on I/O.
        val wire = requireNotNull(t.adbConnection) { "무선 ADB를 다시 연결하세요." }
        return SharedConnection(d, t) {
            transport === t && device === d && !needsTrust && !busy && !terminalOpen &&
                wire.isConnected && wire.isConnectionEstablished
        }
    }
    private var pty: AdbStream? = null
    var terminalOpen by mutableStateOf(false); private set
    private var writing = false

    private fun freshIdentitySession() = Transport(getApplication())
    fun changeExpertMode(value: Boolean) {
        if (busy) return
        if (!value) stopTerminal()
        expert = value
        prefs.edit().putBoolean("expert", value).apply()
    }
    fun showStatus(message: String) { status = message }
    private fun <T> task(label: String, job: () -> T, commit: (T) -> Unit) {
        if (busy) return
        if (UpdateCoordinator.blocksAdb(getApplication())) {
            status = "업데이트 적용 또는 Android 설치 요청을 먼저 끝내세요."
            return
        }
        busy = true
        status = label
        val ticket = generation
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { job() }
                if (ticket == generation) commit(result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (ticket == generation) {
                    val active = transport?.let { runCatching { it.isConnected }.getOrDefault(false) } == true
                    if (!active) { device = null; clearPackages(); log = ""; needsTrust = false }
                    status = (e.message ?: e.javaClass.simpleName).take(300)
                }
            } finally { if (ticket == generation) busy = false }
        }
    }

    /** Requirement 70: user-selected read-only shared file on the already-approved ADB target.
     * Existing pairing and transport identity are reused; no permission change or private app data. */
    var remoteBackupActive by mutableStateOf(false); private set
    private val remoteBackupCancelled = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var remoteBackupStream: AdbStream? = null
    fun cancelSharedBackup() {
        if (!remoteBackupActive) return
        remoteBackupCancelled.set(true)
        val current = remoteBackupStream
        viewModelScope.launch(Dispatchers.IO) { runCatching { current?.close() } }
    }
    fun exportSharedBackup(path: String, uri: android.net.Uri, password: CharArray) {
        val target = device
        val session = transport
        if (target == null || session == null || needsTrust || busy || terminalOpen ||
            UpdateCoordinator.blocksAdb(getApplication())) {
            password.fill('\u0000')
            showStatus("확인된 ADB 연결과 유휴 셸이 필요합니다.")
            return
        }
        if (path.toByteArray(Charsets.UTF_8).size > 1024 || uri.scheme != "content") {
            password.fill('\u0000'); showStatus("지원되는 공유 파일 경로와 저장 위치를 선택하세요."); return
        }
        remoteBackupCancelled.set(false)
        remoteBackupActive = true
        task("ADB 공유 파일 읽기 및 암호화 중…", {
            try {
                kr.dot.relay.backup.SharedFilePathPolicy.requireAllowed(path,target.user)
                fun quote(s:String) = "'" + s.replace("'","'\\''") + "'"
                fun shell(command:String):String {
                    check(!remoteBackupCancelled.get()) { "ADB 백업 취소" }
                    val result=session.run(command)
                    check(result.exit == 0 && !result.truncated) { "ADB 읽기 요청 거부 또는 응답 누락" }
                    return result.stdout.trim()
                }
                val canonical=shell("realpath " + quote(path))
                kr.dot.relay.backup.SharedFilePathPolicy.requireAllowed(canonical,target.user)
                val qp=quote(canonical)
                fun stamp() = shell("test -f $qp && stat -c '%s:%Y' $qp")
                val before=stamp()
                val length=before.substringBefore(':').toLong()
                require(length>=0)
                val fileName=BackupFileSelection.validate(canonical.substringAfterLast('/'))
                val name="files/0-$fileName"
                val meta=org.json.JSONObject().put("format",1).put("schema",1).put("restoreEngine",1).put("migration",0)
                    .put("scope","adb-explicit-single-file").put("backupId",java.util.UUID.randomUUID().toString())
                    .put("sourceAppVersion", BuildConfig.VERSION_NAME).put("createdAt",java.time.Instant.now().toString())
                    .put("credentials","excluded").put("appPrivateData","excluded")
                    .put("files",org.json.JSONArray().put(org.json.JSONObject().put("path",name).put("length",length)))
                val environment=org.json.JSONObject().put("scope","trusted-adb-target").put("model",target.model)
                    .put("androidVersion",target.release).put("apiLevel",target.sdk).put("securityPatch",target.patch)
                    .put("user",target.user)
                for (key in listOf("ro.product.manufacturer","ro.product.device","ro.product.cpu.abilist","ro.build.id")) {
                    environment.put(key,runCatching { shell("getprop $key") }.getOrDefault("unavailable"))
                    check(session.isConnected) { "ADB 연결이 종료됐습니다." }
                }
                val listing=session.run("pm list packages --user ${target.user}")
                val packageIndex=org.json.JSONObject().put("scope","ADB package names only; APK/data not collected")
                    .put("apps",org.json.JSONArray()).put("packages",org.json.JSONArray(
                        if(listing.exit==0) listing.stdout.lineSequence().filter{it.startsWith("package:")}.map{it.removePrefix("package:").trim()}.toList() else emptyList<String>()))
                    .put("packagesTruncated",listing.truncated).put("packagesRead",listing.exit==0)
                fun json(p:String, obj:org.json.JSONObject):kr.dot.relay.backup.PortableBackup.Source {
                    val bytes=obj.toString().toByteArray(Charsets.UTF_8)
                    return kr.dot.relay.backup.PortableBackup.Source(p,bytes.size.toLong()) { bytes.inputStream() }
                }
                val source=kr.dot.relay.backup.PortableBackup.Source(name,length) {
                    check(stamp()==before && shell("realpath " + qp)==canonical) { "원본 파일 변경 감지" }
                    check(!remoteBackupCancelled.get()) { "ADB 백업 취소" }
                    val stream=session.openStream("sync:")
                    remoteBackupStream=stream
                    try {
                        kr.dot.relay.backup.AdbSharedFileSync.openReceive(stream.openInputStream(),stream.openOutputStream(),canonical,target.user,length) { try { stream.close() } finally { remoteBackupStream=null } }
                    } catch(e:Exception) { runCatching { stream.close() }; throw e }
                }
                val sources=listOf(json("manifest.json",meta),json("environment.json",environment),json("apps-index.json",packageIndex),source)
                val total=sources.fold(0L){n,f->Math.addExact(n,f.length)}
                val resolver=getApplication<Application>().contentResolver
                val saved=resolver.openOutputStream(uri,"w")?.use { kr.dot.relay.backup.PortableBackup.write(it,password,sources) }
                    ?: throw IOException("저장 위치 열기 실패")
                check(stamp()==before) { "원본 파일이 읽는 동안 변경됐습니다." }
                val verified=resolver.openInputStream(uri)?.use { kr.dot.relay.backup.PortableBackup.verify(it,password,total) }
                    ?: throw IOException("저장 데이터 재검증 실패")
                check(saved==verified)
                "ADB 공유 파일 1개 · $length B · 암호화 및 저장 후 체크섬 확인 완료"
            } finally { remoteBackupStream=null; remoteBackupActive=false; password.fill('\u0000') }
        }) { result -> status=result }
        if (!busy) { remoteBackupActive=false; password.fill('\u0000') }
    }

    fun readAddresses() {
        viewModelScope.launch { addresses = withContext(Dispatchers.IO) { networks.snapshot() } }
    }
    fun resolve(host: String, port: String): Endpoint = networks.check(host, port)
    fun reportInputError(host: String, pairingInput: String, connectInput: String, e: Exception) {
        diagnosis = diagnosis.copy(input = host, addresses = networks.snapshot(),
            pairingPort = pairingInput.toIntOrNull() ?: diagnosis.pairingPort,
            connectPort = connectInput.toIntOrNull() ?: diagnosis.connectPort, stage = "입력값 누락 또는 주소 검증", raw = safeError(e))
        showStatus(e.message.orEmpty())
    }
    private fun recheck(endpoint: Endpoint): Endpoint =
        networks.check(endpoint.host, endpoint.port.toString(), endpoint.scope == AddressScope.MANUAL_LAN)

    private fun probe(endpoint: Endpoint, timeoutMillis: Int = 850) {
        val checked = recheck(endpoint)
        require(checked.scope != AddressScope.MANUAL_LAN) { "Own-device checks only." }
        Socket().use { it.connect(InetSocketAddress(checked.socketAddress(), checked.port), timeoutMillis) }
    }

    fun checkCandidates(input: String, pairInput: String, rawPort: String) {
        val n = rawPort.toIntOrNull()
        if (n == null || n !in 1..65535 || n == pairingEndpoint?.port || n == pairInput.toIntOrNull()) {
            showStatus("페어링 포트와 다른 ADB 연결 포트를 입력하세요.")
            return
        }
        task("같은 기기 주소의 TCP 연결 확인 중…", {
            val own = networks.snapshot()
            val hosts = listOf("127.0.0.1", "::1") + own.filter { it.wifi || it.iface == "wlan0" }.map { it.host.substringBefore('%') +
                if (it.host.substringBefore('%').startsWith("fe80:", true)) "%${it.iface}" else "" }
            val preferV6 = compatibility.settings().preferIpv6
            val checks = hosts.mapNotNull { h ->
                runCatching { Endpoint.parse(h, n.toString(), own, false) }.getOrNull()
            }.distinctBy { it.host }.sortedBy {
                if (preferV6) ':' !in it.host else ':' in it.host
            }.take(8).map { e ->
                val result = runCatching { probe(e) }
                Probe(e, result.isSuccess, result.exceptionOrNull()?.let { safeError(it) } ?: "TCP만 응답 (ADB 인증 미확인)")
            }
            own to checks
        }) { (own, checks) ->
            addresses = own; probes = checks
            diagnosis = diagnosis.copy(input = input, addresses = own,
                pairingPort = pairInput.toIntOrNull() ?: diagnosis.pairingPort, connectPort = n,
                tcp = "${checks.count { it.reachable }}/${checks.size} 응답", stage = "동일 기기 TCP 확인")
            status = "TCP 응답은 무선 ADB 인증 성공을 뜻하지 않습니다."
        }
    }

    fun pair(endpoint: Endpoint, code: String, autoConnect: Boolean) {
        val request = try { PairingRequest(endpoint, code) } catch (error: IllegalArgumentException) {
            diagnosis = diagnosis.copy(pairingPort = endpoint.port, stage = "입력값 누락", raw = safeError(error, code))
            status = "6자리 페어링 코드를 입력하세요."
            return
        }
        runPairing(request.endpoint, request.code, autoConnect, "6자리 코드")
    }
    private data class PairedResult(val identity: AdbIdentityFingerprint?, val tls: String, val error: String,
        val record: PairRecord?, val committed: Boolean, val trace: List<String>)

    private fun runPairing(endpoint: Endpoint, secret: String, autoConnect: Boolean, route: String) {
        if (device != null || busy || UpdateCoordinator.blocksAdb(getApplication())) return
        val id = attempt()
        val begin = event("페어링 시작 ($route)")
        diagnosis = diagnosis.copy(input = endpoint.host, addresses = networks.snapshot(), iface = endpoint.iface ?: "—",
            pairingPort = endpoint.port, pairHost = endpoint.host, pairAttemptId = id, pairTrace = listOf(begin),
            route = route, pairing = PairPhase.IN_PROGRESS.label, pairState = PairPhase.IN_PROGRESS.label,
            pairingTls = "협상 대기", pairError = "", raw = "", stage = "페어링 준비")
        task("페어링 진행 중…", {
            var t: Transport? = null
            val trace = mutableListOf(begin)
            try {
                val checked = recheck(endpoint)
                t = freshIdentitySession()
                trace += event("저장된 RSA와 인증서 일치")
                if (!t.pair(checked.host, checked.port, secret)) throw IOException("Pairing rejected.")
                trace += event("정상 AOSP Device GUID 응답 수신")
                val protocol = t.pairingTlsProtocol ?: "미확인"
                val saved = PairRecord(id,checked.host,checked.port,t.fingerprint.adbPublicKeySha256,
                    t.fingerprint.androidSettingsFingerprint,protocol,System.currentTimeMillis())
                val committed = runCatching { savePair(saved) }.getOrDefault(false)
                trace += event(if (committed) "페어링 기록 저장" else "페어링은 성공했으나 기록 저장 실패")
                PairedResult(t.fingerprint,protocol,"",saved,committed,trace)
            } catch (e: Exception) {
                val error = safeError(e,secret)
                PairedResult(t?.fingerprint,t?.pairingTlsProtocol ?: "미확인",error,null,false,trace+event("페어링 실패"))
            }
        }) { result ->
            val key = result.identity
            if (result.record == null) {
                diagnosis = diagnosis.copy(pairing = PairPhase.FAILED.label, pairState = PairPhase.FAILED.label,
                    pairingTls = result.tls, keyPrefix = key?.adbPublicKeySha256?.take(12) ?: "—",
                    androidFingerprint = key?.androidSettingsFingerprint ?: "—", stage = "페어링 응답 실패",
                    pairError = result.error, raw = result.error, pairTrace = result.trace)
                status = if (pairRecord == null) "페어링 응답을 완료하지 못했어요. Android 설정에 이미 등록됐다면 기존 페어링으로 연결해 보세요."
                    else "이번 페어링 시도만 실패했어요. 이전 기록은 유지됩니다."
            } else {
                pairingEndpoint = endpoint; pairRecord = result.record
                pairedPublicKey = result.record.fullKey
                pairedAtElapsed = android.os.SystemClock.elapsedRealtime()
                val phase = if (result.committed) PairPhase.PERSISTED else PairPhase.PROTOCOL_COMPLETE
                diagnosis = diagnosis.copy(pairingTls = result.tls, pairing = "SPAKE2 페어링 성공", pairState = phase.label,
                    needsPairing = false, keyPrefix = key?.adbPublicKeySha256?.take(12) ?: "—",
                    androidFingerprint = result.record.systemFingerprint, lastPairedFingerprint = result.record.systemFingerprint,
                    keyStorage = if (result.committed) "기존 RSA / 페어링 기록 저장됨" else "기존 RSA / 기록 저장 실패",
                    pairTrace = result.trace, stage = "별도 연결 포트 탐색")
                status = "페어링 성공. 연결에는 무선 디버깅 메인 화면의 연결 포트를 사용하세요."
                discover(false, if (autoConnect && endpoint.scope != AddressScope.MANUAL_LAN) endpoint else null)
            }
        }
    }

    fun connect(endpoint: Endpoint, enteredPairPort: Int? = null, route: String = "기존 페어링으로 직접 연결") {
        if (device != null) { status = "Disconnect the active device first."; return }
        if (busy || UpdateCoordinator.blocksAdb(getApplication())) return
        if (qrSession != null) cancelQr()
        if (enteredPairPort == endpoint.port || !ConnectionPlan(pairingEndpoint, endpoint).eligible(endpoint)) {
            status = "페어링 포트는 연결에 사용할 수 없습니다."
            diagnosis = diagnosis.copy(connectPort = endpoint.port, stage = "연결 포트 검증", raw = status)
            return
        }
        val initial = diagnosis.copy(input = endpoint.host, addresses = networks.snapshot(),
            iface = endpoint.iface ?: "—", pairingPort = pairingEndpoint?.port ?: diagnosis.pairingPort ?: enteredPairPort,
            connectPort = endpoint.port, linkHost = endpoint.host, route = route, linkAttemptId = attempt(),
            linkState = LinkPhase.CONNECTING.label, tcp = "미측정", tls = "미측정", auth = "미측정", protocol = "미측정",
            connectError = "", raw = "", stage = "연결 시도 중", shellEvidence = "", connectionTrace = listOf(event("연결 시도")))
        diagnosis = initial
        task("Connecting to $endpoint…", {
            var d = initial
            val trace = initial.connectionTrace.toMutableList()
            var t: Transport? = null
            val timeout = compatibility.settings().connectTimeoutSeconds
            val historical = pairRecord
            try {
                val checked = recheck(endpoint)
                if (checked.scope != AddressScope.MANUAL_LAN) {
                    try {
                        probe(checked, (timeout * 1000).coerceAtMost(3500))
                        d = d.copy(tcp = "응답", linkState = LinkPhase.TCP.label)
                        trace += event("TCP 응답")
                    } catch (e: Exception) { throw StageError("TCP 연결",e) }
                }
                var retry = false
                while (true) {
                    val live = recheck(checked)
                    t = freshIdentitySession()
                    val fp = t.fingerprint
                    d = d.copy(keyPrefix = fp.adbPublicKeySha256.take(12), androidFingerprint = fp.androidSettingsFingerprint,
                        keyMatch = when {
                            historical == null -> "앱의 성공 기록 없음 (저장 키로 연결 시도)"
                            fp.adbPublicKeySha256 == historical.fullKey -> "이전 페어링 공개키와 일치"
                            else -> "이전 페어링 공개키와 다름"
                        }, keyStorage = "암호화 키를 읽고 RSA 일치 확인",
                        keyStoredAt = t.savedIdentityAtMillis.takeIf { it > 0 }?.let { java.time.Instant.ofEpochMilli(it).toString() } ?: "—",
                        tls = "협상 중", linkState = LinkPhase.TLS_NEGOTIATING.label)
                    if (pairedPublicKey != null && fp.adbPublicKeySha256 != pairedPublicKey)
                        throw StageError("인증 키 일치 검사",IOException("Recent pairing and current TLS identity differ."))
                    trace += event("TLS 협상 (공개키 ${d.keyPrefix})")
                    t.setTimeout(timeout.toLong(), java.util.concurrent.TimeUnit.SECONDS)
                    try {
                        if (!t.connect(live.host, live.port)) throw IOException("ADB connection timed out before CNXN.")
                        break
                    } catch (e: Exception) {
                        val failure = AdbRecovery.classify(e)
                        val negotiated = t.connectionTls
                        if (negotiated != null) {
                            d = d.copy(tls = "$negotiated / 클라이언트 RSA 확인", tlsKeyPrefix = fp.subjectPublicKeySha256.take(12))
                            trace += event("TLS 확인 후 CNXN 실패")
                        }
                        trace += event("연결 응답: " + failure.name)
                        val recent = pairedAtElapsed?.let { android.os.SystemClock.elapsedRealtime()-it }
                        val local = live.scope != AddressScope.MANUAL_LAN && pairingEndpoint?.scope?.let {
                            it != AddressScope.MANUAL_LAN
                        } == true && pairedPublicKey == fp.adbPublicKeySha256
                        if (PostPairRetry.allowed(failure,recent,local,retry)) {
                            retry = true
                            runCatching { t?.disconnect() }
                            t = null
                            trace += event("방금 확인한 같은 기기 페어링: 동일 키로 연결 1회 재시도")
                            Thread.sleep(650)
                            continue
                        }
                        val stage = when (failure) {
                            AuthFailure.PAIRING_REQUIRED -> "TLS 인증 거절"
                            AuthFailure.TLS_FAILURE -> "연결 TLS"
                            else -> "연결 또는 CNXN"
                        }
                        throw StageError(stage,e)
                    }
                }
                val active = requireNotNull(t)
                val protocol = active.connectionTls ?: throw StageError("연결 TLS",IOException("Negotiated TLS is not available."))
                trace += event("TLS $protocol / 클라이언트 인증서 공개키 확인")
                trace += event("ADB CNXN 수신")
                d = d.copy(tcp = "응답", tls = "$protocol / 클라이언트 RSA 확인", tlsKeyPrefix = active.fingerprint.subjectPublicKeySha256.take(12),
                    auth = "ADB 인증·CNXN 성공", protocol = "ADB 연결 성공", linkState = LinkPhase.SHELL_OPENING.label)
                trace += event("읽기 전용 Shell 요청")
                val result = try {
                    active.run("id; whoami; getprop ro.product.model; getprop ro.build.version.release; getprop ro.build.version.sdk; getprop ro.build.version.security_patch; am get-current-user; echo RELAY_ADB_SHELL_OK")
                } catch (e: Exception) { throw StageError("ADB 셸 초기화",e) }
                val data = result.stdout.trimEnd().lines()
                d = d.copy(shellEvidence = result.stdout.take(950))
                if (result.exit != 0 || data.size != 8 || !data[0].startsWith("uid=2000(shell)") ||
                    data[1].trim() != "shell" || data[2].isBlank() || data[4].toIntOrNull() == null || data[7] != "RELAY_ADB_SHELL_OK")
                    throw StageError("ADB 셸 검증",IOException("Shell output or marker could not be verified (exit=${result.exit})."))
                val user = data[6].trim().toIntOrNull()?.takeIf { it >= 0 }
                    ?: throw StageError("ADB 사용자 확인",IOException("Android user ID unavailable."))
                val device = Device(checked,data[2],data[3],data[4],data[5],user,data[0].take(300))
                trace += event("Shell 응답 및 종료 상태 확인")
                transport = active
                device to d.copy(protocol = "Shell 검증 성공", linkState = LinkPhase.SHELL_READY.label, stage = "연결 성공", connectionTrace = trace)
            } catch (e: Exception) {
                runCatching { t?.disconnect() }
                val stage = (e as? StageError)?.stage ?: "주소·키 준비"
                val authRejected = stage == "TLS 인증 거절"
                val error = safeError(e)
                null to d.copy(stage = stage, tcp = if (stage == "TCP 연결") "실패" else d.tcp,
                    tls = when {
                        stage == "연결 TLS" || authRejected -> "TLS 인증 실패"
                        d.tls == "협상 중" -> "미확인"
                        else -> d.tls
                    },
                    linkState = if (authRejected) LinkPhase.AUTH_REJECTED.label else LinkPhase.CONNECTION_FAILED.label,
                    needsPairing = authRejected, raw = error, connectError = error, connectionTrace = trace+event(stage))
            }
        }) { (connected, details) ->
            diagnosis = details
            device = connected
            if (connected != null) {
                connectionFailures = 0
                needsTrust = true
                status = "연결됨 / Connected: ${connected.endpoint}"
            } else {
                connectionFailures++
                status = if (details.needsPairing) "시스템이 현재 ADB 키를 거절했어요. 시스템과 앱의 지문을 먼저 비교하고, 일치하지 않거나 등록되지 않았다면 다시 페어링하세요."
                    else "${details.stage} 실패. 진단을 확인하세요."
                if (connectionFailures >= 2) UpdateAutomation.checkAtLaunch(getApplication())
            }
        }
    }
    fun trust() { if (device != null) needsTrust = false }
    fun disconnect() {
        if (busy) return
        stopTerminal()
        val t = transport
        device = null; needsTrust = false; clearPackages(); log = ""; terminal = ""
        task("Disconnecting…", { t?.disconnect(); transport = null }) {
            diagnosis = diagnosis.copy(linkState = LinkPhase.CONNECTION_LOST.label)
            status = "연결 해제 / Disconnected"
        }
    }
    private fun clearPackages() {
        packages = emptyList(); packageUser = null; packageUsers = emptyList(); packageResult = ""
    }
    private fun rows(s: PackageSnapshot) = (s.installed + s.system).sorted().map {
        PackageEntry(it, it in s.system, it in s.disabled, it in s.installed)
    }
    fun refreshPackages(selected: Int? = null) {
        val d = device ?: return
        val t = transport ?: return
        if (needsTrust) return
        val user = selected ?: packageUser ?: d.user
        if (user != d.user && user !in packageUsers) return
        task("Reading packages…", {
            val result = t.run("pm list users")
            val users = if (result.exit == 0 && !result.truncated && result.stderr.isBlank()) {
                PackageLifecycle.users(result.stdout)
            } else emptySet()
            check(user == d.user || user in users) { "선택한 Android 사용자를 확인할 수 없습니다." }
            (users + d.user).sorted() to rows(PackageLifecycle.snapshot(user) { t.run(it) })
        }) { (users, data) ->
            packageUser = user; packageUsers = users; packages = data
            status = "${data.count { it.installed }} packages · User $user"
        }
    }
    fun managePackage(d: Device, user: Int, p: PackageEntry, action: PackageAction, keep: Boolean) {
        val t = transport ?: return
        if (device != d || needsTrust || !expert || busy || packageUser != user ||
            packages.find { it.name == p.name } != p) return
        task("Running package operation…", {
            val cmd = PackageLifecycle.command(user, p.name, action, keep, p.disabled)
            val before = PackageLifecycle.snapshot(user) { t.run(it) }
            check(PackageLifecycle.isEligible(before, p.name, action, p.disabled)) {
                "패키지 상태가 바뀌었습니다. 목록을 새로 읽어 주세요."
            }
            val result = t.run(cmd, 30)
            val details = "$cmd\nexit=${result.exit} · ${if (result.truncated) "출력 잘림" else ""}" +
                "\nstdout: ${result.stdout.trim().take(750)}\nstderr: ${result.stderr.trim().take(750)}"
            val after = try {
                PackageLifecycle.snapshot(user) { t.run(it) }
            } catch (e: Exception) {
                return@task Pair(null, "명령 이후 상태 재조회 실패 · 성공 미확인: ${safeError(e)}\n$details")
            }
            val verified = PackageLifecycle.acknowledged(result, action, p.name, user) &&
                after.verification(p.name, action, p.disabled)
            rows(after) to "${if (verified) "변경 확인 / Verified" else "변경 미확인 / Not verified"}\n$details"
        }) { (data, details) ->
            packages = data.orEmpty()
            packageResult = details
            status = details.substringBefore('\n')
        }
    }
    fun logs() {
        val t = transport ?: return
        if (needsTrust) return
        task("Reading Logcat…", { t.run("logcat -d -t ${compatibility.settings().logLines}", 15) }) {
            log = (it.stdout + if (it.stderr.isNotBlank()) "\n[stderr]\n" + it.stderr else "").takeLast(50000)
            status = "Logcat exit=${it.exit}" + if (it.truncated) " · truncated" else ""
        }
    }
    fun startTerminal() {
        if (needsTrust || !expert || terminalOpen || busy || device == null) return
        val t = transport ?: return
        task("Opening interactive shell…", { t.openPty() }) { stream ->
            pty = stream; terminalOpen = true; terminal = ""; status = "Interactive shell"
            viewModelScope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val reader = InputStreamReader(stream.openInputStream(), Charsets.UTF_8)
                        val buffer = CharArray(2048)
                        while (true) {
                            val n = reader.read(buffer)
                            if (n < 0) break
                            val raw = String(buffer, 0, n)
                            withContext(Dispatchers.Main) {
                                if (pty === stream) terminal = (terminal + raw).takeLast(32000)
                            }
                        }
                    }
                } catch (e: IOException) {
                    if (pty === stream) status = e.message ?: "Terminal disconnected."
                } finally { if (pty === stream) stopTerminal() }
            }
        }
    }
    fun writeTerminal(command: String, interrupt: Boolean = false) {
        val stream = pty ?: return
        if (!expert || writing || command.length > 2048 || (!interrupt && (command.isBlank() || command.any { it == '\n' || it == '\r' || it == '\u0000' }))) return
        writing = true
        viewModelScope.launch {
            try { withContext(Dispatchers.IO) {
                stream.openOutputStream().write((if (interrupt) "\u0003" else "$command\n").toByteArray())
            } }
            catch (e: IOException) { if (pty === stream) { status = e.message ?: "Terminal disconnected."; stopTerminal() } }
            finally { writing = false }
        }
    }
    fun stopTerminal() {
        val stream = pty ?: return
        pty = null; terminalOpen = false
        viewModelScope.launch(Dispatchers.IO) { runCatching { stream.close() } }
    }
    @Suppress("DEPRECATION")
    fun discover(forPair: Boolean, afterPair: Endpoint? = null, qr: AdbQrSession? = null) {
        if (UpdateCoordinator.blocksAdb(getApplication())) return
        if (scanning) {
            if (afterPair != null) {
                viewModelScope.launch { while (scanning) delay(200); discover(false, afterPair) }
            }
            return
        }
        val epoch = ++discoveryEpoch
        scanning = true; findings = emptyList()
        autoEndpoint = null
        val nsd = getApplication<Application>().getSystemService(NsdManager::class.java)
        if (nsd == null) { scanning = false; cancelQr(); return }
        val type = if (forPair) "_adb-tls-pairing._tcp." else "_adb-tls-connect._tcp."
        val awaiting = java.util.concurrent.ConcurrentLinkedQueue<NsdServiceInfo>()
        val active = java.util.concurrent.atomic.AtomicBoolean(true)
        val resolving = java.util.concurrent.atomic.AtomicBoolean(false)
        val started = java.util.concurrent.atomic.AtomicBoolean(false)
        fun next() {
            if (!active.get() || !resolving.compareAndSet(false, true)) return
            val item = awaiting.poll()
            if (item == null) { resolving.set(false); return }
            runCatching { nsd.resolveService(item, object : NsdManager.ResolveListener {
                override fun onResolveFailed(x: NsdServiceInfo, errorCode: Int) { resolving.set(false); next() }
                override fun onServiceResolved(x: NsdServiceInfo) {
                    val sources = if (Build.VERSION.SDK_INT >= 34) x.hostAddresses else listOfNotNull(x.host)
                    val current = networks.snapshot()
                    val resolved = sources.mapNotNull { ip ->
                        val bare = ip.hostAddress.orEmpty().substringBefore('%')
                        val scoped = if (ip.isLinkLocalAddress && ip is java.net.Inet6Address)
                            ip.scopedInterface?.name?.let { "$bare%$it" } ?: bare else bare
                        runCatching { Endpoint.parse(scoped, x.port.toString(), current, false) }.getOrNull()
                    }.filter { forPair || it.port != pairingEndpoint?.port }
                    viewModelScope.launch {
                        if (!active.get() || epoch != discoveryEpoch) return@launch
                        if (qr == null) {
                            findings = (findings + resolved.map { Discovery(x.serviceName.take(100), type, it) })
                                .distinctBy { it.endpoint }.take(16)
                        } else {
                            if (qrSession !== qr || busy) return@launch
                            val exact = resolved.firstOrNull { candidate ->
                                qr.matches(type,x.serviceName,candidate.scope != AddressScope.MANUAL_LAN)
                            } ?: return@launch
                            val target = qr.consume(type,x.serviceName,true,exact.host,exact.port) ?: return@launch
                            qrSession = null; qrPayload = null
                            discoveryJob?.cancel()
                            clearQrFiles(getApplication())
                            val accepted = target.usePassword { password ->
                                runPairing(exact,password,true,"Android 공식 QR")
                                true
                            }
                            if (!accepted) status = "QR 코드가 만료됐어요. 새 QR을 만들어 주세요."
                        }
                    }
                    resolving.set(false); next()
                }
            }) }.onFailure { resolving.set(false) }
        }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                started.set(true)
                if (!active.get()) runCatching { nsd.stopServiceDiscovery(this) }
            }
            override fun onDiscoveryStopped(serviceType: String) { started.set(false) }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                viewModelScope.launch { status = "mDNS $errorCode · 수동 입력 / Enter manually" }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (active.get() && awaiting.size < 24) { awaiting.add(serviceInfo); next() }
            }
        }
        discoveryJob = viewModelScope.launch {
            try {
                val limit = if (qr != null) AdbQrSession.DEFAULT_TTL_MS else withContext(Dispatchers.IO) {
                    compatibility.settings().discoveryMillis.toLong()
                }
                nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
                delay(limit)
                if (qr != null && qrSession === qr) {
                    qrSession?.cancel(); qrSession = null; qrPayload = null
                    clearQrFiles(getApplication())
                    status = "QR 코드가 만료됐어요. 새 QR을 만들어 주세요."
                }
            }
            catch (e: SecurityException) { status = "mDNS permission unavailable; enter ports manually." }
            finally {
                active.set(false)
                if (started.get()) runCatching { nsd.stopServiceDiscovery(listener) }
                scanning = false
            }
            if (epoch == discoveryEpoch && afterPair != null && device == null && !busy) {
                // The library does not expose the paired GUID. Restrict automatic use to the exact same owned
                // address and an unambiguous official connect service with a distinct port.
                val matches = findings.map { it.endpoint }.filter {
                    it.host == afterPair.host && it.scope != AddressScope.MANUAL_LAN &&
                        ConnectionPlan(afterPair, it).eligible(it)
                }.distinctBy { it.port }
                if (matches.size == 1) {
                    autoEndpoint = matches.single()
                    connect(matches.single(), route = "페어링 후 mDNS")
                } else status = "페어링 완료. 자동 연결 포트를 확정할 수 없어 설정의 연결 포트를 직접 입력하세요."
            }
        }
    }
    override fun onCleared() {
        generation++
        val s = pty
        val t = transport
        Thread { runCatching { s?.close() }; runCatching { t?.disconnect() } }.start()
        pairingCode = ""; qrSession?.cancel(); qrPayload = null
        clearQrFiles(getApplication())
        super.onCleared()
    }
}
