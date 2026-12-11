package kr.dot.relay

import android.content.Context
import android.content.pm.PackageInstaller
import android.util.AtomicFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

internal object UpdateCoordinator {
    enum class Phase(val title: String) {
        CHECKING("확인 중"), AVAILABLE("서명 검증됨"), DOWNLOADING("다운로드 중"), VERIFYING("검증 중"),
        STAGED("검증된 APK 보관"), WAITING_ON_ADB("ADB 작업 종료 대기"), APPLYING("설정 적용 중"),
        AWAITING_INSTALLER("Android 설치 응답 대기"), VALIDATING("적용 검증 중"), COMMITTED("확정"),
        ROLLING_BACK("설정 복원 중"), RECOVERY("복구"), FAILED("실패")
    }
    private const val RECORDS = "coordinator-log"
    private const val SESSION = "installer-session"
    private const val INSTALL_VERSION = "installer-code"
    private val booted = AtomicBoolean(false)
    private val operations = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var exclusiveMutation = false

    private fun policy(context: Context) = UpdatePolicy(context)
    fun hasPendingApk(context: Context) = policy(context).prefs.getInt(SESSION,-1) >= 0
    fun blocksAdb(context: Context) = exclusiveMutation || hasPendingApk(context)
    fun history(context: Context) = policy(context).prefs.getString(RECORDS, "").orEmpty().lines().filter(String::isNotBlank)
    private val historyLock = Any()
    fun record(context: Context, phase: Phase, detail: String = "") = synchronized(historyLock) {
        val prefs = policy(context).prefs
        val text = detail.replace(Regex("[\r\n\u0000]")," ").take(160)
        val line = "${System.currentTimeMillis()}|${phase.title}|${text}"
        val next = (listOf(line) + history(context)).take(16).joinToString("\n")
        prefs.edit().putString(RECORDS,next).apply()
    }
    suspend fun <T> operation(
        context: Context, phase: Phase, mutation: Boolean = false, adbBusy: () -> Boolean = { false },
        action: suspend () -> T
    ): T {
        check(operations.tryLock()) { "다른 업데이트 작업이 진행 중입니다." }
        try {
            if (phase == Phase.DOWNLOADING && hasPendingApk(context)) {
                error("대기 중인 Android 설치를 먼저 끝내 주세요.")
            }
            if (mutation) {
                exclusiveMutation = true
                if (hasPendingApk(context) || adbBusy()) {
                    record(context,Phase.WAITING_ON_ADB)
                    error("ADB 연결을 끊고, 기존 Android 설치 요청을 끝낸 뒤 다시 시도하세요.")
                }
            }
            record(context,phase)
            return action()
        } finally {
            exclusiveMutation = false
            operations.unlock()
        }
    }

    fun startup(context: Context) {
        val app = context.applicationContext
        if (!booted.compareAndSet(false,true)) return
        scope.launch {
            reconcileInstaller(app)
            discardInterruptedDownload(app)
            if (hasPendingApk(app)) return@launch
            val store = HotfixStore(app)
            val startup = runCatching { store.startupCheck() }.getOrElse {
                record(app,Phase.RECOVERY,"설정 저장 상태 점검 실패 · 내장 기본값만 사용")
                null
            }
            if (startup == null) return@launch
            if (startup.recovered) {
                record(app,Phase.RECOVERY,"시작 검증 중 알려진 양호한 설정 또는 내장 기본값으로 복원")
                return@launch
            }
            val digest = startup.provisionalDigest ?: return@launch
            record(app,Phase.VALIDATING,"시작 안정성 확인")
            delay(7_500)
            if (hasPendingApk(app)) return@launch
            runCatching { store.confirmHealthy(digest) }.onSuccess {
                if (it) record(app,Phase.COMMITTED,"서명 설정의 시작 안정성 확인")
            }.onFailure { record(app,Phase.FAILED,"설정 확정 오류") }
        }
    }
    fun beginInstaller(context: Context, session: Int, version: Long) {
        val prefs = policy(context).prefs
        check(prefs.edit().putInt(SESSION,session).putLong(INSTALL_VERSION,version).commit()) {
            "설치 대기 상태를 저장하지 못했어요."
        }
        record(context,Phase.AWAITING_INSTALLER,"Android 승인")
    }
    fun cancelInstaller(context: Context) {
        val session = policy(context).prefs.getInt(SESSION,-1)
        check(session >= 0) { "취소할 Android 설치 요청이 없어요." }
        val installer = context.packageManager.packageInstaller
        if (installer.getSessionInfo(session) != null) installer.abandonSession(session)
        finishInstaller(context,PackageInstaller.STATUS_FAILURE_ABORTED,"Android 설치 요청을 취소했어요.")
    }
    fun recognizesSession(context: Context, session: Int) =
        session >= 0 && session == policy(context).prefs.getInt(SESSION,-1)
    fun finishInstaller(context: Context, result: Int, message: String) {
        val p = policy(context)
        p.prefs.edit().remove(SESSION).remove(INSTALL_VERSION).apply()
        p.setInstall(message)
        if (result == PackageInstaller.STATUS_SUCCESS) {
            staging(context).delete()
            File(context.cacheDir,"verified-relay-apk").listFiles()?.filter {
                it.name.startsWith("relay-") && it.name.endsWith(".apk")
            }?.forEach { it.delete() }
        }
        record(context,if (result == PackageInstaller.STATUS_SUCCESS) Phase.COMMITTED else Phase.FAILED,
            if (result == PackageInstaller.STATUS_SUCCESS) "Android가 설치 성공을 보고함" else "Android 설치 결과 $result")
    }
    private fun reconcileInstaller(context: Context) {
        val prefs = policy(context).prefs
        val session = prefs.getInt(SESSION,-1)
        if (session < 0) return
        val desired = prefs.getLong(INSTALL_VERSION,-1)
        if (desired == updateTarget(context).appCode) {
            finishInstaller(context,PackageInstaller.STATUS_SUCCESS,"설치된 앱 버전을 다시 확인했어요.")
            return
        }
        val info = runCatching { context.packageManager.packageInstaller.getSessionInfo(session) }
        if (info.isSuccess && info.getOrNull() == null) {
            finishInstaller(context,PackageInstaller.STATUS_FAILURE_ABORTED,"이전 Android 설치 요청이 종료됐어요.")
        }
    }

    private fun staging(context: Context) = AtomicFile(File(context.noBackupFilesDir,"relay-staged-update-v1.bin"))
    private fun apkFile(context: Context, apk: ApkOffer) = File(
        File(context.cacheDir,"verified-relay-apk"),"relay-${apk.versionCode}-${apk.sha256}.apk"
    )
    fun persistStage(context: Context, signed: SignedOffer) {
        val file = staging(context)
        val raw = file.startWrite()
        try {
            val out = DataOutputStream(raw)
            listOf(signed.body,signed.signature).forEach { out.writeInt(it.size); out.write(it) }
            out.flush(); file.finishWrite(raw)
        } catch (ex: Exception) { file.failWrite(raw); throw ex }
        record(context,Phase.STAGED,"APK와 서명된 메타데이터를 저장함")
    }
    fun readyApk(context: Context, channel: UpdateChannel): Pair<UpdateRepository.Available,File>? {
        val file = staging(context)
        if (!file.baseFile.exists()) return null
        return try {
            val raw = DataInputStream(file.openRead()).use {
                fun part(max: Int): ByteArray {
                    val count = it.readInt(); require(count in 1..max)
                    return ByteArray(count).also(it::readFully)
                }
                SignedOffer(part(UpdateVerifier.MAX_MANIFEST), part(80)).also { bundle ->
                    require(it.read() == -1 && bundle.body.isNotEmpty())
                }
            }
            val info = HotfixStore(context).verify(raw)
            if (channel != info.channel) return null
            val apk = info.apk ?: error("No staged APK metadata.")
            val asset = apkFile(context,apk)
            val hash = MessageDigest.getInstance("SHA-256")
            require(asset.length() == apk.bytes)
            asset.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n == -1) break
                    total += n; require(total <= apk.bytes)
                    hash.update(buf,0,n)
                }
                require(total == apk.bytes)
            }
            require(UpdateVerifier.hex(hash.digest()) == apk.sha256)
            checkArchive(context,asset,apk)
            UpdateRepository.Available(raw,info) to asset
        } catch (e: Exception) {
            file.delete()
            record(context,Phase.RECOVERY,"중단되었거나 유효하지 않은 APK 보관 기록 폐기")
            null
        }
    }
    private fun discardInterruptedDownload(context: Context) {
        File(context.cacheDir,"verified-relay-apk").listFiles()?.filter {
            it.name.startsWith("download-") && System.currentTimeMillis() - it.lastModified() > 600_000
        }?.forEach { it.delete() }
    }
}
