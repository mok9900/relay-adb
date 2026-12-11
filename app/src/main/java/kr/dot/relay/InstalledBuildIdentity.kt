package kr.dot.relay

import android.content.Context
import android.content.pm.PackageManager
import java.io.File
import java.security.MessageDigest

/** Derive from the running APK, never accept installed identity from a remote manifest. */
internal object InstalledBuildIdentity {
    private data class Cache(val path: String, val size: Long, val modified: Long,
        val packageUpdated: Long, val cert: String, val value: BuildIdentity)
    private var cached: Cache? = null

    @Suppress("DEPRECATION")
    @Synchronized
    fun read(context: Context): BuildIdentity {
        require(BuildConfig.RELAY_GIT_SHA.matches(Regex("[0-9a-f]{40}"))
            && BuildConfig.RELAY_GIT_SHA.any { it != '0' }) { "This build lacks release source identity." }
        val app = context.applicationContext
        val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val path = File(requireNotNull(info.applicationInfo?.sourceDir))
        require(info.applicationInfo?.splitSourceDirs.isNullOrEmpty()) { "Split APK identity is not supported by this release." }
        val cert = info.signingInfo?.apkContentsSigners?.singleOrNull()
            ?: error("Unable to establish the current APK signer.")
        val certificate = UpdateVerifier.digest(cert.toByteArray())
        val size = path.length()
        val modified = path.lastModified()
        require(size > 0L) { "Installed APK is not readable." }
        cached?.takeIf {
            it.path == path.path && it.size == size && it.modified == modified &&
                it.packageUpdated == info.lastUpdateTime && it.cert == certificate
        }?.let { return it.value }
        val hash = MessageDigest.getInstance("SHA-256")
        path.inputStream().buffered().use { input ->
            val buffer = ByteArray(65536)
            var total = 0L
            while (true) {
                val n = input.read(buffer)
                if (n == -1) break
                total += n
                require(total <= size) { "APK changed during identity validation." }
                hash.update(buffer, 0, n)
            }
            require(total == size && path.lastModified() == modified) { "APK changed during identity validation." }
        }
        return BuildIdentity(BuildConfig.RELAY_BUILD_ID, BuildConfig.RELAY_GIT_SHA, UpdateVerifier.hex(hash.digest()),
            certificate, BuildConfig.RELAY_ADB_ENGINE, BuildConfig.RELAY_HOTFIX_ENGINE,
            BuildConfig.RELAY_CONFIG_SCHEMA, BuildConfig.RELAY_DB_SCHEMA, BuildConfig.RELAY_MIGRATION,
            HotfixSettings().defaultsDigest(), app.packageName).also {
            cached = Cache(path.path, size, modified, info.lastUpdateTime, certificate, it)
        }
    }

    /** Prepared from reviewed fixes built into the APK, not from the remote manifest. */
    fun integratedFixes(): Set<String> {
        val ids = BuildConfig.RELAY_INCLUDED_FIXES.split(',').map(String::trim).filter(String::isNotEmpty)
        require(ids.size <= 64 && ids.size == ids.toSet().size &&
            ids.all { id -> id.matches(Regex("[a-z0-9][a-z0-9._-]{0,79}")) })
        return ids.toSet()
    }
}

internal fun currentBuildIdentity(context: Context): BuildIdentity = InstalledBuildIdentity.read(context)
