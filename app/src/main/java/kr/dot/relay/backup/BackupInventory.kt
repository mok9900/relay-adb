package kr.dot.relay.backup

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.UserManager
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.TimeZone
import java.util.zip.ZipFile

/** Current local Android user only. No remote-device or privileged claim. */
data class DeviceEnvironment(val values: Map<String, Any>, val exclusions: List<String>) {
    fun toJson() = JSONObject(values).put("scope", "local-current-user")
        .put("exclusions", JSONArray(exclusions))
}

object DeviceEnvironmentScanner {
    fun scan(context: Context): DeviceEnvironment {
        val values = linkedMapOf<String, Any>(
            "manufacturer" to Build.MANUFACTURER, "model" to Build.MODEL,
            "product" to Build.PRODUCT, "device" to Build.DEVICE,
            "androidVersion" to Build.VERSION.RELEASE, "apiLevel" to Build.VERSION.SDK_INT,
            "securityPatch" to Build.VERSION.SECURITY_PATCH, "buildId" to Build.ID,
            "buildType" to Build.TYPE, "abis" to JSONArray(Build.SUPPORTED_ABIS.toList()),
            "timeZone" to TimeZone.getDefault().id
        )
        val exclusions = mutableListOf<String>()
        fun capture(key: String, query: () -> Any?) {
            val value = runCatching(query).getOrNull()
            if (value == null) exclusions.add("$key: unavailable via public API") else values[key] = value
        }
        capture("ramBytes") {
            ActivityManager.MemoryInfo().apply {
                requireNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(this)
            }.totalMem
        }
        capture("internalStorage") {
            StatFs(Environment.getDataDirectory().absolutePath).let {
                JSONObject().put("totalBytes", it.totalBytes).put("availableBytes", it.availableBytes)
            }
        }
        capture("display") {
            val dm = context.resources.displayMetrics
            // Resource metrics may describe the current app window, not the physical panel.
            JSONObject().put("widthPixels", dm.widthPixels).put("heightPixels", dm.heightPixels)
                .put("densityDpi", dm.densityDpi)
                .put("metricScope", "app resource metrics")
        }
        capture("locales") { context.resources.configuration.locales.toLanguageTags() }
        capture("managedProfile") { context.getSystemService(UserManager::class.java)?.isManagedProfile }
        capture("launcherResolver") {
            context.packageManager.resolveActivity(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY
            )?.activityInfo?.packageName
        }
        capture("fontScale") { Settings.System.getString(context.contentResolver, Settings.System.FONT_SCALE) }
        capture("accelerometerRotation") {
            Settings.System.getString(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION)
        }
        capture("accessibilityEnabled") {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED)
        }
        values["backend"] = "Native Android / PackageManager / selected readable APK"
        exclusions += listOf(
            "One UI version, other Android users/profiles, default role ownership and remote ADB environment: not queried",
            "Hardware identifiers, serial, Android ID, accounts, network addresses, credentials and security keys: intentionally excluded",
            "Settings are observations, not permission grants or an automatic restore policy"
        )
        return DeviceEnvironment(values, exclusions)
    }
}

/** Archive names are generated from a validated package ID and integer index, never native paths. */
internal object ApkExportPolicy {
    private val packageId = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)*")
    private val publicRoots = listOf("/data/app/", "/system/", "/system_ext/", "/product/", "/vendor/", "/odm/", "/oem/", "/apex/")
    fun validPackage(name: String) = name.length in 1..255 && packageId.matches(name)
    fun archivePath(name: String, index: Int): String {
        require(validPackage(name) && index >= 0)
        return "apps/$name/" + if (index == 0) "base.apk" else "split-$index.apk"
    }
    fun allowedCanonicalPath(path: String) = path.endsWith(".apk") &&
        path.split('/').none { it == "." || it == ".." } && publicRoots.any { path.startsWith(it) }
    fun signerDigest(cert: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(cert).joinToString("") { "%02x".format(it.toInt() and 255) }
}

data class AppPermissionObservation(val name: String, val granted: Boolean?)

data class BackupApp(
    val packageName: String, val label: String, val versionCode: Long, val versionName: String?,
    val system: Boolean, val enabled: Boolean, val signerSha256: Set<String>,
    val minimumSdk: Int, val targetSdk: Int, val apkBytes: Long, val apkComplete: Boolean,
    val updatedSystem: Boolean, val installed: Boolean, val installSource: String?,
    val updateTime: Long, val permissions: List<AppPermissionObservation>,
    val apkCount: Int, val nativeAbis: Set<String>? = null,
    val androidAllowBackup: Boolean? = null, val debuggable: Boolean? = null
) {
    fun toJson() = JSONObject().put("packageName", packageName).put("label", label)
        .put("versionCode", versionCode).put("versionName", versionName ?: JSONObject.NULL)
        .put("system", system).put("updatedSystem", updatedSystem).put("installed", installed).put("enabled", enabled)
        .put("signerSha256", JSONArray(signerSha256.sorted())).put("minSdk", minimumSdk).put("targetSdk", targetSdk)
        .put("apkBytes", apkBytes).put("apkComplete", apkComplete).put("apkCount", apkCount)
        .put("installSource", installSource ?: JSONObject.NULL).put("lastUpdateTime", updateTime)
        .put("nativeAbis", nativeAbis?.let { JSONArray(it.sorted()) } ?: JSONObject.NULL)
        .put("permissions", JSONArray(permissions.map {
            JSONObject().put("name", it.name).put("granted", it.granted ?: JSONObject.NULL)
        }))
        .put("androidAllowBackup", androidAllowBackup ?: JSONObject.NULL).put("debuggable", debuggable ?: JSONObject.NULL)
        .put("appData", if(system) "manufacturer environment / official export required (not collected)"
            else "APK only; app data not collected; official app export, system transfer or reauthentication required")
        .put("appDataRestoreVerified", false)
}

data class AppInventory(val apps: List<BackupApp>, val exclusions: List<String>) {
    fun toJson() = JSONObject().put("scope", "local-current-user-visible")
        .put("apps", JSONArray(apps.map { it.toJson() })).put("exclusions", JSONArray(exclusions))
}

data class ApkExportSource(
    val path: String, val length: Long, private val opener: () -> InputStream
) {
    fun open(): InputStream = opener()
}

data class ApplicationExport(
    val apps: List<BackupApp>, val sources: List<ApkExportSource>, val exclusions: List<String>,
    val icons: List<ApkExportSource> = emptyList()
) {
    fun indexJson() = JSONObject().put("scope", "local-current-user-selected")
        .put("apps", JSONArray(apps.map { app ->
            app.toJson().put("apkPaths", JSONArray(sources.filter {
                it.path.startsWith("apps/${app.packageName}/")
            }.map { it.path })).put("iconPath", icons.firstOrNull { it.path=="icons/${app.packageName}.png" }?.path ?: JSONObject.NULL)
        })).put("exclusions", JSONArray(exclusions))
}

/** Never reads app-private directories; APK set is atomic at preparation time. */
class ApplicationBackupEngine(context: Context) {
    private val pm = context.applicationContext.packageManager
    private val flags = PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_PERMISSIONS
    private data class Snapshot(val app: BackupApp, val files: List<File>, val complete: Boolean)
    private fun info(name: String): PackageInfo = pm.getPackageInfo(name, flags)

    private fun snapshot(p: PackageInfo): Snapshot {
        val a = requireNotNull(p.applicationInfo)
        require(ApkExportPolicy.validPackage(p.packageName))
        val paths = listOfNotNull(a.sourceDir) + a.splitSourceDirs.orEmpty()
        val countMatches = a.sourceDir != null && paths.size == 1 + p.splitNames.orEmpty().size &&
            paths.distinct().size == paths.size
        val files = paths.mapNotNull { path ->
            runCatching {
                File(path).canonicalFile.takeIf {
                    ApkExportPolicy.allowedCanonicalPath(it.path) && it.isFile && it.canRead() && it.length() > 0
                }
            }.getOrNull()
        }
        val signers = p.signingInfo?.apkContentsSigners.orEmpty().map {
            ApkExportPolicy.signerDigest(it.toByteArray())
        }.toSet()
        val complete = countMatches && files.size == paths.size && files.distinct().size == files.size && signers.isNotEmpty()
        val perms = p.requestedPermissions.orEmpty().mapIndexed { i, name ->
            AppPermissionObservation(name, p.requestedPermissionsFlags?.getOrNull(i)?.let {
                it and PackageInfo.REQUESTED_PERMISSION_GRANTED != 0
            })
        }
        val label = runCatching { pm.getApplicationLabel(a).toString() }.getOrDefault(p.packageName)
        val record = BackupApp(p.packageName, label, p.longVersionCode, p.versionName,
            a.flags and ApplicationInfo.FLAG_SYSTEM != 0, a.enabled, signers, a.minSdkVersion, a.targetSdkVersion,
            files.sumOf { it.length() }, complete, a.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0,
            a.flags and ApplicationInfo.FLAG_INSTALLED != 0,
            runCatching { pm.getInstallSourceInfo(p.packageName).installingPackageName }.getOrNull(),
            p.lastUpdateTime, perms, paths.size, androidAllowBackup = a.flags and ApplicationInfo.FLAG_ALLOW_BACKUP != 0,
            debuggable = a.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        return Snapshot(record, files, complete)
    }

    fun icon(packageName: String): Drawable? = runCatching {
        pm.getApplicationIcon(packageName)
    }.getOrNull()

    fun scan(): AppInventory {
        val exclusions = mutableListOf(
            "Scope is current Android user and PackageManager-visible packages; not a complete device inventory",
            "Private app data, credentials, AppOps of other apps, other user state, and device-specific keys not collected"
        )
        val apps = pm.getInstalledPackages(flags).mapNotNull { p ->
            runCatching { snapshot(p).app }.onFailure {
                exclusions += "${p.packageName}: metadata unavailable"
            }.getOrNull()
        }.sortedWith(compareBy({ it.label.lowercase() }, { it.packageName }))
        return AppInventory(apps, exclusions)
    }

    private data class FileStamp(val canonicalPath: String, val length: Long, val modified: Long)
    private fun stamp(f: File) = FileStamp(f.canonicalPath, f.length(), f.lastModified())
    private fun nativeAbis(files: List<File>): Set<String> = files.flatMap { f ->
        ZipFile(f).use { zip ->
            val abis = mutableSetOf<String>()
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val name = entries.nextElement().name
                if (name.startsWith("lib/") && name.endsWith(".so")) {
                    val parts = name.split('/')
                    if (parts.size == 3) abis.add(parts[1])
                }
            }
            abis.toList()
        }
    }.toSet()

    /** Render an actual package resource only; never replace an unavailable icon with a fabricated one. */
    private fun renderIcon(name:String):ByteArray? {
        val info=pm.getApplicationInfo(name,0)
        if(info.icon==0)return null
        val resources=pm.getResourcesForApplication(info)
        val drawable=resources.getDrawable(info.icon,null).mutate()
        val bitmap=android.graphics.Bitmap.createBitmap(96,96,android.graphics.Bitmap.Config.ARGB_8888)
        return try {
            drawable.setBounds(0,0,96,96);drawable.draw(android.graphics.Canvas(bitmap))
            val out=java.io.ByteArrayOutputStream()
            if(!bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,out))null
            else out.toByteArray().takeIf{it.isNotEmpty()&&it.size<=128*1024}
        } finally {bitmap.recycle()}
    }

    /** User-selected packages only. Unreadable split and unknown signer reject whole APK set. */
    fun prepare(selected: Set<String>): ApplicationExport {
        val apps = mutableListOf<BackupApp>()
        val sources = mutableListOf<ApkExportSource>()
        val icons = mutableListOf<ApkExportSource>()
        val exclusions = mutableListOf("Private app data and authentication material are excluded; use official app export.")
        selected.sorted().forEach { name ->
            if (!ApkExportPolicy.validPackage(name)) {
                exclusions += "Invalid package ID excluded"
                return@forEach
            }
            runCatching {
                val s = snapshot(info(name))
                require(s.complete && s.app.installed) { "APK set not readable or signing identity unknown" }
                val stamps = s.files.map(::stamp)
                val abis = nativeAbis(s.files)
                val current = snapshot(info(name))
                require(current.app.versionCode == s.app.versionCode &&
                    current.app.signerSha256 == s.app.signerSha256 &&
                    current.app.updateTime == s.app.updateTime &&
                    current.files.map(::stamp) == stamps && current.complete) { "Package changed during inspection" }
                val entries = s.files.mapIndexed { index, _ ->
                    ApkExportSource(ApkExportPolicy.archivePath(name, index), stamps[index].length) {
                        val fresh = snapshot(info(name))
                        require(fresh.complete && fresh.app.versionCode == s.app.versionCode &&
                            fresh.app.signerSha256 == s.app.signerSha256 && fresh.app.updateTime == s.app.updateTime &&
                            fresh.files.map(::stamp) == stamps) { "APK changed; rescan and retry" }
                        fresh.files[index].inputStream()
                    }
                }
                apps += s.app.copy(nativeAbis = abis)
                sources += entries
                // Re-read the resource just-in-time; do not retain all selected icon pixels in RAM.
                val png=runCatching{renderIcon(name)}.getOrNull()
                if(png==null)exclusions += "$name: package icon resource unavailable"
                else {
                    val bytes=png.size.toLong();val hash=ApkExportPolicy.signerDigest(png)
                    icons += ApkExportSource("icons/$name.png",bytes){
                        val fresh=requireNotNull(renderIcon(name)){"Package icon unavailable; rescan"}
                        require(fresh.size.toLong()==bytes && ApkExportPolicy.signerDigest(fresh)==hash){"Package icon changed; rescan"}
                        fresh.inputStream()
                    }
                }
            }.onFailure { exclusions += "$name: complete APK set unavailable or changed" }
        }
        return ApplicationExport(apps, sources, exclusions, icons)
    }
}
