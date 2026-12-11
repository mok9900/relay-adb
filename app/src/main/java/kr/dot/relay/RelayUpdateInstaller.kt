package kr.dot.relay

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.security.MessageDigest

@Suppress("DEPRECATION")
private fun certificate(info: PackageInfo): String {
    val signers = info.signingInfo?.apkContentsSigners ?: error("APK 서명 정보를 읽지 못했어요.")
    require(signers.size == 1) { "이 업데이트에서 복수 APK 서명자를 지원하지 않아요." }
    return UpdateVerifier.digest(signers.single().toByteArray())
}

@Suppress("DEPRECATION")
internal fun checkSigningIdentity(context: Context, apk: ApkOffer) {
    val self = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
    require(certificate(self) == apk.certificate) {
        "현재 앱과 새 APK 서명이 달라 덮어쓸 수 없어요. 기존 앱은 변경하지 않았어요."
    }
}

@Suppress("DEPRECATION")
internal fun checkArchive(context: Context, file: File, apk: ApkOffer) {
    val archive = context.packageManager.getPackageArchiveInfo(file.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
        ?: error("Android가 APK 파일 정보를 읽지 못했어요.")
    require(archive.packageName == context.packageName &&
        archive.longVersionCode == apk.versionCode &&
        archive.versionName == apk.versionName &&
        apk.versionCode > updateTarget(context).appCode) { "APK 패키지 또는 버전 검증에 실패했어요." }
    require(certificate(archive) == apk.certificate) { "APK 인증서가 서명된 매니페스트와 일치하지 않아요." }
    checkSigningIdentity(context, apk)
}

internal object RelayUpdateInstaller {
    private const val RESULT = "kr.dot.relay.RELAY_UPDATE_RESULT"
    internal fun ownsResult(intent: Intent) = intent.action == RESULT
    fun request(context: Context, file: File, available: UpdateRepository.Available) {
        check(context.packageManager.canRequestPackageInstalls()) { "Android에서 이 앱의 설치 요청을 허용해 주세요." }
        val verified = HotfixStore(context).verify(available.signed, available.offer.channel)
        val apk = verified.apk ?: error("APK 정보가 없어요.")
        checkArchive(context, file, apk)
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.bytes)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                val hash = MessageDigest.getInstance("SHA-256")
                var count = 0L
                session.openWrite("base.apk", 0, apk.bytes).use { out ->
                    file.inputStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            count += n
                            require(count <= apk.bytes)
                            hash.update(buffer,0,n); out.write(buffer,0,n)
                        }
                    }
                    require(count == apk.bytes && UpdateVerifier.hex(hash.digest()) == apk.sha256) { "설치 전에 APK 파일이 변경됐어요." }
                    session.fsync(out)
                }
                val intent = Intent(context, RelayUpdateResultReceiver::class.java).setAction(RESULT)
                // The installer supplies status extras via this explicit, non-exported callback.
                val outcome = PendingIntent.getBroadcast(context, id, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                UpdateCoordinator.beginInstaller(context,id,apk.versionCode)
                UpdatePolicy(context).setInstall("Android 설치 승인 대기 중")
                session.commit(outcome.intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(id) }
            if (UpdateCoordinator.recognizesSession(context,id))
                UpdateCoordinator.finishInstaller(context,PackageInstaller.STATUS_FAILURE,"Android 설치를 시작하지 못했어요.")
            throw e
        }
    }
}

class RelayUpdateResultReceiver : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        if (!RelayUpdateInstaller.ownsResult(intent)) return
        val session = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID,-1)
        if (!UpdateCoordinator.recognizesSession(context,session)) return
        val state = UpdatePolicy(context)
        when (val code = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = if (Build.VERSION.SDK_INT >= 33)
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                else intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm == null) { state.setInstall("Android 설치 승인 화면을 받지 못했어요."); return }
                runCatching { context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    .onFailure { state.setInstall("이 앱을 열어 둔 상태에서 다시 설치를 눌러 주세요.") }
            }
            PackageInstaller.STATUS_SUCCESS -> UpdateCoordinator.finishInstaller(context,code,"Android 설치 완료")
            else -> {
                val reason = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)?.take(240).orEmpty()
                UpdateCoordinator.finishInstaller(context,code,"설치가 완료되지 않았어요 ($code). $reason")
            }
        }
    }
}
