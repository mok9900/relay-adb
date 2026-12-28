package kr.dot.relay

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import kr.dot.relay.backup.PortableBackup
import kr.dot.relay.backup.RestoreApp
import java.io.File
import java.security.MessageDigest

/** Non-exported result callback, one explicitly approved package per session. */
internal object BackupPackageInstaller {
    private const val ACTION = "kr.dot.relay.BACKUP_INSTALL_RESULT"
    private fun prefs(c: Context) = c.getSharedPreferences("backup-install-result", Context.MODE_PRIVATE)
    fun message(c: Context): String = prefs(c).getString("message", "").orEmpty()
    fun pending(c: Context): Boolean = prefs(c).getInt("session", -1) >= 0
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it.toInt() and 255) }
    @Suppress("DEPRECATION")
    private fun signers(p: PackageInfo): Set<String> = p.signingInfo?.apkContentsSigners.orEmpty().map {
        hex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray()))
    }.toSet()

    @Suppress("DEPRECATION")
    @Synchronized fun request(c: Context, app: RestoreApp, root: File, records: List<PortableBackup.Entry>) {
        require(!pending(c)) { "이전 설치 작업을 먼저 완료하세요." }
        require(!UpdateCoordinator.blocksAdb(c)) { "앱 업데이트 작업을 먼저 끝내세요." }
        require(app.packageName != c.packageName && app.packageName != "kr.dot.relay" && !app.vendorSystem && app.splitsComplete)
        require(app.packageName.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")))
        require(c.packageManager.canRequestPackageInstalls()) { "Android 설정에서 Relay-ADB의 앱 설치 요청을 허용해야 합니다." }
        val prefix = "apps/${app.packageName}/"
        val entries = records.filter { it.path.startsWith(prefix) }
        require(entries.isNotEmpty() && entries.map { it.path }.distinct().size == entries.size)
        require(entries.all { it.path.removePrefix(prefix).matches(Regex("base\\.apk|split-[1-9][0-9]*\\.apk")) })
        val base = entries.single { it.path == prefix + "base.apk" }
        val pm = c.packageManager
        val archive = pm.getPackageArchiveInfo(File(root, base.path).absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
            ?: error("APK 기본 정보를 검증할 수 없습니다.")
        require(archive.packageName == app.packageName && archive.longVersionCode == app.versionCode &&
            signers(archive) == app.signerSha256 && app.signerSha256.isNotEmpty()) { "APK 정보 또는 공개 서명 불일치" }
        val ai = requireNotNull(archive.applicationInfo)
        require(ai.minSdkVersion <= Build.VERSION.SDK_INT && (app.abis.isEmpty() || app.abis.intersect(Build.SUPPORTED_ABIS.toSet()).isNotEmpty()))
        val existing = try { pm.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES) }
            catch (_: PackageManager.NameNotFoundException) { null }
        if (existing != null) {
            require((existing.applicationInfo?.flags ?: 0) and android.content.pm.ApplicationInfo.FLAG_SYSTEM == 0) { "기존 시스템 앱은 설치하지 않습니다." }
            require(signers(existing) == app.signerSha256 && existing.longVersionCode < app.versionCode) { "서명이 다르거나 신규 버전이 아닙니다." }
        }
        val total = entries.fold(0L) { sum, e -> Math.addExact(sum, e.length) }
        require(total == app.apkBytes)
        val installer = pm.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName); setSize(total)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                for (entry in entries) {
                    val file = File(root, entry.path).canonicalFile
                    require(file.path.startsWith(root.canonicalPath + File.separator) && file.isFile && file.length() == entry.length)
                    val md = MessageDigest.getInstance("SHA-256")
                    var size = 0L
                    session.openWrite(entry.path.removePrefix(prefix), 0, entry.length).use { dest ->
                        file.inputStream().use { source ->
                            val buffer = ByteArray(128 * 1024)
                            while (true) {
                                val n = source.read(buffer); if (n < 0) break
                                size += n; require(size <= entry.length)
                                md.update(buffer, 0, n); dest.write(buffer, 0, n)
                            }
                        }
                        require(size == entry.length && hex(md.digest()) == entry.sha256) { "APK 변경 감지" }
                        session.fsync(dest)
                    }
                }
                val state = prefs(c)
                check(state.edit().putInt("session", id).putString("package", app.packageName)
                    .putLong("version",app.versionCode).putStringSet("signers",app.signerSha256)
                    .putString("message","Android 설치 승인 대기").commit())
                val intent = Intent(c, BackupInstallResultReceiver::class.java).setAction(ACTION)
                val callback = PendingIntent.getBroadcast(c, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                session.commit(callback.intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(id) }
            prefs(c).edit().remove("session").putString("message", "설치 요청 실패").commit()
            throw e
        }
    }
    @Suppress("DEPRECATION")
    fun result(c: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val state = prefs(c)
        val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (id < 0 || id != state.getInt("session", -1)) return
        when (val code = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmation = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    else intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirmation != null) runCatching { c.startActivity(confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    .onFailure { state.edit().putString("message", "Android 승인 화면을 시작하지 못했습니다. 설치 상태를 확인하세요.").apply() }
                else state.edit().putString("message", "Android 승인 화면을 받지 못했습니다.").apply()
            }
            PackageInstaller.STATUS_SUCCESS -> {
                val name = state.getString("package", "").orEmpty()
                val verified = runCatching {
                    val p = c.packageManager.getPackageInfo(name,PackageManager.GET_SIGNING_CERTIFICATES)
                    p.longVersionCode == state.getLong("version",-1) && signers(p) == state.getStringSet("signers",emptySet())
                }.getOrDefault(false)
                state.edit().remove("session").putString("message", if (verified) "APK 설치 및 패키지·버전·공개 서명 확인 완료. 앱 데이터와 실행은 미검증." else "설치 응답 성공, 설치 상태 재검증 실패").commit()
            }
            else -> state.edit().remove("session").putString("message", "설치 실패 또는 취소 ($code): " + intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty().take(180)).commit()
        }
    }
    fun cancel(c: Context) {
        val state = prefs(c); val id = state.getInt("session", -1)
        if (id < 0) return
        // Only abandon the session created by this module, never uninstall an application.
        runCatching { c.packageManager.packageInstaller.abandonSession(id) }
        if (c.packageManager.packageInstaller.getSessionInfo(id) == null)
            state.edit().remove("session").putString("message", "설치 세션 종료. 설치 여부는 앱 목록에서 다시 확인하세요.").commit()
    }
}
class BackupInstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = BackupPackageInstaller.result(context, intent)
}
