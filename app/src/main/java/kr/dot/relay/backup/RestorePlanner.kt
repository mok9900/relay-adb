package kr.dot.relay.backup

import java.io.File
import java.security.MessageDigest

data class RestoreApp(
    val packageName: String,
    val versionCode: Long,
    val minSdk: Int,
    val abis: Set<String>,
    val signerSha256: Set<String>,
    val apkBytes: Long,
    val vendorSystem: Boolean = false,
    val splitsComplete: Boolean = true
)
data class InstalledRestoreApp(val versionCode: Long, val signerSha256: Set<String>)
data class RestoreTarget(
    val apiLevel: Int,
    val abis: Set<String>,
    val installed: Map<String, InstalledRestoreApp> = emptyMap()
)
enum class RestoreStatus {
    INSTALL_CANDIDATE, ALREADY_INSTALLED, MANUFACTURER_REQUIRED, SIGNER_MISMATCH,
    DOWNGRADE_BLOCKED, API_INCOMPATIBLE, ABI_INCOMPATIBLE, INCOMPLETE_SPLITS, REVIEW_REQUIRED
}
data class RestoreDecision(val app: RestoreApp,val status: RestoreStatus,val reason:String)
data class RestorePlan(
    val items: List<RestoreDecision>,val requiredBytes:Long,val availableBytes:Long,val hasCapacity:Boolean
)
object RestorePlanner {
    private val packagePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
    private val shaPattern = Regex("[a-fA-F0-9]{64}")
    private fun validSigners(signers:Set<String>) = signers.isNotEmpty() && signers.all { shaPattern.matches(it) }
    private fun normalized(signers:Set<String>) = signers.map { it.lowercase(java.util.Locale.ROOT) }.toSet()
    fun plan(source:List<RestoreApp>, target:RestoreTarget, availableBytes:Long, fileBytes:Long):RestorePlan {
        require(availableBytes >= 0 && fileBytes >= 0)
        require(target.apiLevel > 0)
        require(source.map { it.packageName }.distinct().size == source.size) { "Duplicate package in plan" }
        val decisions = source.map { app ->
            require(app.apkBytes >= 0)
            val installed = target.installed[app.packageName]
            fun d(status:RestoreStatus, reason:String) = RestoreDecision(app,status,reason)
            when {
                !packagePattern.matches(app.packageName) || app.versionCode < 0 || app.minSdk <= 0 || !validSigners(app.signerSha256) ->
                    d(RestoreStatus.REVIEW_REQUIRED,"Package metadata or signer missing/invalid")
                app.vendorSystem -> d(RestoreStatus.MANUFACTURER_REQUIRED,"System/vendor APK requires compatible official system image")
                !app.splitsComplete -> d(RestoreStatus.INCOMPLETE_SPLITS,"Complete split set is required")
                app.minSdk > target.apiLevel -> d(RestoreStatus.API_INCOMPATIBLE,"Target API below minimum")
                app.abis.isNotEmpty() && target.abis.isEmpty() -> d(RestoreStatus.REVIEW_REQUIRED,"Target ABI unknown")
                app.abis.isNotEmpty() && app.abis.intersect(target.abis).isEmpty() -> d(RestoreStatus.ABI_INCOMPATIBLE,"No verified supported ABI; translation not assumed")
                installed != null && !validSigners(installed.signerSha256) -> d(RestoreStatus.REVIEW_REQUIRED,"Installed signer unavailable")
                installed != null && normalized(installed.signerSha256) != normalized(app.signerSha256) ->
                    d(RestoreStatus.SIGNER_MISMATCH,"Signer differs; no uninstall or key bypass")
                installed != null && installed.versionCode > app.versionCode -> d(RestoreStatus.DOWNGRADE_BLOCKED,"Newer version already installed")
                installed != null && installed.versionCode == app.versionCode -> d(RestoreStatus.ALREADY_INSTALLED,"Version and signer match; app data not verified")
                else -> d(RestoreStatus.INSTALL_CANDIDATE,"Compatible metadata; installation still requires user approval and OS validation")
            }
        }
        val required = decisions.filter { it.status == RestoreStatus.INSTALL_CANDIDATE }.fold(fileBytes) { total, item ->
            Math.addExact(total, item.app.apkBytes)
        }
        return RestorePlan(decisions,required,availableBytes,required <= availableBytes)
    }
}
data class RestoreFileExpectation(val relativePath:String,val bytes:Long,val sha256:String)
data class RestoreFileResult(val relativePath:String,val verified:Boolean,val reason:String)
object RestoreVerification {
    private val shaPattern=Regex("[a-fA-F0-9]{64}")
    fun verify(root:File, entries:List<RestoreFileExpectation>):List<RestoreFileResult> {
        val base=root.canonicalFile
        require(base.isDirectory)
        require(entries.map { it.relativePath }.distinct().size==entries.size)
        return entries.map { item ->
            fun result(ok:Boolean,reason:String)=RestoreFileResult(item.relativePath,ok,reason)
            val path=item.relativePath
            if (item.bytes<0 || !shaPattern.matches(item.sha256) || path.isEmpty() || path.startsWith("/") ||
                path.contains('\\') || path.contains(':') || path.any { it.code < 32 } ||
                path.split('/').any { it.isEmpty() || it == "." || it == ".." }) {
                result(false,"Invalid manifest entry")
            } else try {
                val file=File(base,path)
                val canonical=file.canonicalFile
                // Refuse links and escapes, including symlinked intermediate directories.
                if (canonical != file.absoluteFile || !canonical.path.startsWith(base.path + File.separator) || !canonical.isFile)
                    result(false,"Missing, linked or outside root")
                else if (canonical.length()!=item.bytes) result(false,"Size mismatch")
                else {
                    val md=MessageDigest.getInstance("SHA-256")
                    canonical.inputStream().buffered().use { input ->
                        val buffer=ByteArray(64*1024)
                        while(true) { val n=input.read(buffer); if(n<0) break; md.update(buffer,0,n) }
                    }
                    val hex=md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                    if(hex.equals(item.sha256,true)) result(true,"Verified") else result(false,"Hash mismatch")
                }
            } catch(e:Exception) { result(false,"Read failed: ${e.javaClass.simpleName}") }
        }
    }
}
