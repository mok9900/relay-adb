package kr.dot.relay

import android.app.Application
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.muntashirakon.adb.AdbStream
import kotlinx.coroutines.*
import java.io.IOException
import java.io.InputStreamReader

data class Device(val endpoint: Endpoint, val model: String, val release: String, val sdk: String, val patch: String, val user: Int, val identity: String)
data class Discovery(val name: String, val type: String, val endpoint: Endpoint)
internal class RelayModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("relay", Context.MODE_PRIVATE)
    var expert by mutableStateOf(prefs.getBoolean("expert", false)); private set
    var device by mutableStateOf<Device?>(null); private set
    var needsTrust by mutableStateOf(false); private set
    var packages by mutableStateOf<List<PackageEntry>>(emptyList()); private set
    var log by mutableStateOf(""); private set
    var terminal by mutableStateOf(""); private set
    var busy by mutableStateOf(false); private set
    var status by mutableStateOf(""); private set
    var findings by mutableStateOf<List<Discovery>>(emptyList()); private set
    var scanning by mutableStateOf(false); private set
    private var generation = 0L
    private var transport: Transport? = null
    private var pty: AdbStream? = null
    var terminalOpen by mutableStateOf(false); private set
    private var writing = false

    private fun connectable() = transport ?: Transport(getApplication()).also { transport = it }
    fun changeExpertMode(value: Boolean) {
        if (busy) return
        if (!value) stopTerminal()
        expert = value
        prefs.edit().putBoolean("expert", value).apply()
    }
    fun showStatus(message: String) { status = message }
    private fun <T> task(label: String, job: () -> T, commit: (T) -> Unit) {
        if (busy) return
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
    fun pair(endpoint: Endpoint, code: String) {
        if (!code.matches(Regex("[0-9]{6}"))) { status = "6자리 코드를 입력하세요 / Enter six digits."; return }
        if (device != null) { status = "Disconnect the active device first."; return }
        task("Pairing…", {
            try {
                if (!connectable().pair(endpoint.host, endpoint.port, code)) throw IOException("Pairing rejected.")
            } catch (e: Exception) {
                // The library may echo protocol inputs in exception detail; never display the pairing code.
                throw IOException("페어링 실패 / Pairing failed (${e.javaClass.simpleName}). 포트와 코드의 유효 시간을 확인하세요.")
            }
        }) { status = "페어링 완료 / Paired. 이제 연결 포트를 사용하세요 / Now use the connection port." }
    }
    fun connect(endpoint: Endpoint) {
        if (device != null) { status = "Disconnect the active device first."; return }
        task("Connecting to $endpoint…", {
            val t = connectable()
            try {
                if (!t.connect(endpoint.host, endpoint.port)) throw IOException("ADB authentication/connection did not complete.")
                val result = t.run("id; getprop ro.product.model; getprop ro.build.version.release; getprop ro.build.version.sdk; getprop ro.build.version.security_patch; am get-current-user")
                val data = result.stdout.trimEnd().lines()
                if (result.exit != 0 || data.size != 6 || !data[0].startsWith("uid=2000(shell)"))
                    throw IOException("Authenticated shell as non-root Android shell user could not be verified.")
                val user = data[5].trim().toIntOrNull()?.takeIf { it >= 0 } ?: throw IOException("Android user ID unavailable.")
                Device(endpoint, data[1], data[2], data[3], data[4], user, data[0].take(300))
            } catch (e: Exception) { runCatching { t.disconnect() }; throw e }
        }) { device = it; needsTrust = true; status = "연결됨 / Connected: ${it.endpoint}" }
    }
    fun trust() { if (device != null) needsTrust = false }
    fun disconnect() {
        if (busy) return
        stopTerminal()
        val t = transport
        device = null; needsTrust = false; packages = emptyList(); log = ""; terminal = ""
        task("Disconnecting…", { t?.disconnect() }) { status = "연결 해제 / Disconnected" }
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
        task("Reading Logcat…", { t.run("logcat -d -t 200", 15) }) {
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
    fun discover(forPair: Boolean) {
        if (scanning) return
        scanning = true; findings = emptyList()
        val nsd = getApplication<Application>().getSystemService(NsdManager::class.java)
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
                    val ep = runCatching { Endpoint.parse(x.host.hostAddress.orEmpty(), x.port.toString()) }.getOrNull()
                    viewModelScope.launch {
                        if (active.get() && ep != null) findings = (findings + Discovery(x.serviceName.take(100), type, ep)).distinctBy { it.endpoint }.take(16)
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
            try { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener); delay(5000) }
            catch (e: SecurityException) { status = "mDNS permission unavailable; enter ports manually." }
            finally { active.set(false); if (started.get()) runCatching { nsd.stopServiceDiscovery(listener) }; scanning = false }
        }
    }
    override fun onCleared() {
        generation++
        val s = pty
        val t = transport
        Thread { runCatching { s?.close() }; runCatching { t?.disconnect() } }.start()
        super.onCleared()
    }
}
