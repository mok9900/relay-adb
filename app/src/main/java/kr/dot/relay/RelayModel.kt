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
    val stage: String = "대기", val raw: String = ""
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
    var addresses by mutableStateOf<List<InterfaceAddress>>(emptyList()); private set
    var probes by mutableStateOf<List<Probe>>(emptyList()); private set
    var diagnosis by mutableStateOf(ConnectionDiagnosis()); private set
    var autoEndpoint by mutableStateOf<Endpoint?>(null); private set
    private var discoveryEpoch = 0L
    private var generation = 0L
    private var transport: Transport? = null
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
                    if (!active) { device = null; packages = emptyList(); log = ""; needsTrust = false }
                    status = (e.message ?: e.javaClass.simpleName).take(300)
                }
            } finally { if (ticket == generation) busy = false }
        }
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
            diagnosis = ConnectionDiagnosis(input, own, pairingPort = pairInput.toIntOrNull(), connectPort = n,
                tcp = "${checks.count { it.reachable }}/${checks.size} 응답", stage = "동일 기기 TCP 확인",
                pairing = diagnosis.pairing, pairingTls = diagnosis.pairingTls, keyPrefix = diagnosis.keyPrefix,
                needsPairing = diagnosis.needsPairing)
            status = "TCP 응답은 무선 ADB 인증 성공을 뜻하지 않습니다."
        }
    }

    fun pair(endpoint: Endpoint, code: String, autoConnect: Boolean) {
        if (device != null || busy) return
        val request = try { PairingRequest(endpoint, code) } catch (error: IllegalArgumentException) {
            diagnosis = diagnosis.copy(pairingPort = endpoint.port, stage = "입력값 누락", raw = safeError(error, code))
            status = "6자리 페어링 코드를 입력하세요."
            return
        }
        diagnosis = diagnosis.copy(input = endpoint.host, addresses = networks.snapshot(), iface = endpoint.iface ?: "—",
            pairingPort = endpoint.port, pairing = "페어링 진행 중", pairingTls = "협상 대기", raw = "", stage = "페어링 준비")
        task("페어링 진행 중…", {
            var t: Transport? = null
            try {
                val checked = recheck(endpoint)
                t = freshIdentitySession()
                if (!t.pairWireless(PairingRequest(checked, request.code))) throw IOException("Pairing rejected.")
                Triple(t.fingerprint.adbPublicKeySha256, t.pairingTlsProtocol ?: "미확인", "")
            } catch (e: Exception) {
                Triple(t?.fingerprint?.adbPublicKeySha256, t?.pairingTlsProtocol ?: "미확인", safeError(e, request.code))
            }
        }) { (key, tlsVersion, error) ->
            val short = key?.take(12) ?: "—"
            if (error.isNotEmpty()) {
                diagnosis = diagnosis.copy(pairing = "페어링 실패", pairingTls = tlsVersion, keyPrefix = short,
                    stage = "페어링 실패", raw = error)
                status = "시스템 페어링 창을 다시 열어 새 코드로 시도하세요. 잘못된 코드와 만료는 기기 응답만으로 구분되지 않을 수 있어요."
            } else {
                pairingEndpoint = endpoint
                pairedPublicKey = key
                prefs.edit().putInt("last-pair-port", endpoint.port).apply()
                diagnosis = diagnosis.copy(pairingTls = tlsVersion, pairing = "SPAKE2 페어링 성공",
                    needsPairing = false, keyPrefix = short, stage = "별도 연결 포트 탐색")
                status = "페어링 성공. 무선 디버깅 메인 화면의 연결 포트를 확인하세요."
                discover(false, if (autoConnect && endpoint.scope != AddressScope.MANUAL_LAN) endpoint else null)
            }
        }
    }

    fun connect(endpoint: Endpoint, enteredPairPort: Int? = null) {
        if (device != null) { status = "Disconnect the active device first."; return }
        if (enteredPairPort == endpoint.port || !ConnectionPlan(pairingEndpoint, endpoint).eligible(endpoint)) {
            status = "페어링 포트는 연결에 사용할 수 없습니다."
            diagnosis = diagnosis.copy(connectPort = endpoint.port, stage = "연결 포트 검증", raw = status)
            return
        }
        val initial = ConnectionDiagnosis(endpoint.host, networks.snapshot(), endpoint.iface ?: "—",
            pairingEndpoint?.port ?: diagnosis.pairingPort ?: enteredPairPort
                ?: prefs.getInt("last-pair-port",0).takeIf { it > 0 },
            endpoint.port, pairing = diagnosis.pairing, pairingTls = diagnosis.pairingTls,
            keyPrefix = diagnosis.keyPrefix, stage = "연결 시도 중")
        diagnosis = initial
        task("Connecting to $endpoint…", {
            var d = initial
            var t: Transport? = null
            val timeout = compatibility.settings().connectTimeoutSeconds
            try {
                val checked = recheck(endpoint)
                if (checked.scope != AddressScope.MANUAL_LAN) {
                    try { probe(checked, (timeout * 1000).coerceAtMost(3500)); d = d.copy(tcp = "응답") }
                    catch (e: Exception) { throw StageError("TCP 연결", e) }
                }
                val live = recheck(checked)
                t = freshIdentitySession()
                val fullKey = t.fingerprint.adbPublicKeySha256
                d = d.copy(keyPrefix = fullKey.take(12), tls = "TLS 협상 중")
                if (pairedPublicKey != null && fullKey != pairedPublicKey)
                    throw StageError("인증 키 일치 검사", IOException("Pairing and current TLS identity do not match."))
                t.setTimeout(timeout.toLong(), java.util.concurrent.TimeUnit.SECONDS)
                try {
                    if (!t.connect(live.host, live.port)) throw IOException("ADB authentication/connection did not complete.")
                } catch (e: Exception) {
                    val state = AdbRecovery.classify(e)
                    val stage = when (state) {
                        AuthFailure.PAIRING_REQUIRED -> "페어링 필요"
                        AuthFailure.TLS_FAILURE -> "연결 TLS"
                        else -> "연결 또는 CNXN"
                    }
                    val negotiated = t.connectionTls
                    if (negotiated != null) d = d.copy(tls = negotiated + " / 클라이언트 RSA 확인")
                    throw StageError(stage,e)
                }
                val protocol = t.connectionTls ?: throw StageError("연결 TLS", IOException("Negotiated TLS is not available."))
                d = d.copy(tcp = "응답", tls = "$protocol / 클라이언트 RSA 확인",
                    auth = "ADB 인증·CNXN 성공", protocol = "ADB 연결 성공")
                val result = try {
                    t.run("id; getprop ro.product.model; getprop ro.build.version.release; getprop ro.build.version.sdk; getprop ro.build.version.security_patch; am get-current-user")
                } catch (e: Exception) { throw StageError("ADB 셸 초기화", e) }
                val data = result.stdout.trimEnd().lines()
                if (result.exit != 0 || data.size != 6 || !data[0].startsWith("uid=2000(shell)"))
                    throw StageError("ADB 셸 초기화", IOException("Non-root shell UID could not be verified (exit=${result.exit})."))
                val user = data[5].trim().toIntOrNull()?.takeIf { it >= 0 }
                    ?: throw StageError("ADB 사용자 확인", IOException("Android user ID unavailable."))
                val device = Device(live, data[1], data[2], data[3], data[4], user, data[0].take(300))
                transport = t
                device to d.copy(protocol = "Shell 검증 성공 (shell,v2 / id / 모델 / SDK)", stage = "연결 성공")
            } catch (e: Exception) {
                runCatching { t?.disconnect() }
                null to d.copy(stage = (e as? StageError)?.stage ?: "주소·키 준비",
                    tcp = if (e is StageError && e.stage == "TCP 연결") "실패" else d.tcp,
                    tls = when ((e as? StageError)?.stage) {
                        "연결 TLS", "페어링 필요" -> "TLS 인증 실패"
                        else -> if (d.tls == "TLS 협상 중") "미확인" else d.tls
                    },
                    needsPairing = e is StageError && e.stage == "페어링 필요",
                    raw = safeError(e))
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
                status = if (details.needsPairing) "이 ADB 키의 페어링이 필요해요. 시스템 페어링 창에서 새 포트와 코드를 열어 주세요."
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
        device = null; needsTrust = false; packages = emptyList(); log = ""; terminal = ""
        task("Disconnecting…", { t?.disconnect(); transport = null }) { status = "연결 해제 / Disconnected" }
    }
    private fun readPackages(t: Transport, user: Int): List<PackageEntry> {
        fun get(flag: String): Set<String> {
            val r = t.run("pm list packages $flag --user $user")
            if (r.exit != 0 || r.truncated) throw IOException(r.stderr.ifBlank { "Package list unavailable." })
            return PackageOps.parse(r.stdout)
        }
        val all = get(""); val sys = get("-s"); val disabled = get("-d")
        if (all.isEmpty()) throw IOException("No package listing returned.")
        return all.sorted().map { PackageEntry(it, it in sys, it in disabled) }
    }
    fun refreshPackages() {
        val d = device ?: return
        val t = transport ?: return
        if (needsTrust) return
        task("Reading packages…", { readPackages(t, d.user) }) {
            packages = it; status = "${it.size} packages · User ${d.user}"
        }
    }
    fun toggle(d: Device, p: PackageEntry) {
        val t = transport ?: return
        if (device != d || needsTrust || !expert || packages.find { it.name == p.name } != p) return
        task("Running package operation…", {
            val cmd = PackageOps.setEnabled(d.user, p.name, p.disabled)
            val r = t.run(cmd)
            val after = readPackages(t, d.user)
            val matches = after.any { it.name == p.name && it.disabled != p.disabled }
            Triple(after, matches && r.exit == 0, "exit=${r.exit} · ${(r.stdout + r.stderr).trim().take(300)}")
        }) { (data, ok, details) ->
            packages = data
            status = "${if (ok) "변경 확인 / Verified" else "변경 미확인 / Not verified"} · $details"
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
    fun discover(forPair: Boolean, afterPair: Endpoint? = null) {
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
        if (nsd == null) { scanning = false; return }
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
                        if (active.get() && epoch == discoveryEpoch) findings = (findings +
                            resolved.map { Discovery(x.serviceName.take(100), type, it) }).distinctBy { it.endpoint }.take(16)
                    }
                    resolving.set(false); next()
                }
            }) }.onFailure { resolving.set(false) }
        }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) { started.set(true) }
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
        viewModelScope.launch {
            try {
                val limit = withContext(Dispatchers.IO) { compatibility.settings().discoveryMillis }
                nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
                delay(limit.toLong())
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
                    connect(matches.single())
                } else status = "페어링 완료. 자동 연결 포트를 확정할 수 없어 설정의 연결 포트를 직접 입력하세요."
            }
        }
    }
    override fun onCleared() {
        generation++
        val s = pty
        val t = transport
        Thread { runCatching { s?.close() }; runCatching { t?.disconnect() } }.start()
        pairingCode = ""
        super.onCleared()
    }
}
