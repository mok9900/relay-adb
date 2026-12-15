package kr.dot.relay

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Process
import android.os.UserHandle
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal object MetadataScope {
    const val PER_USER_UID_RANGE = 100_000 // AOSP UserHandle.PER_USER_RANGE
    fun probeUid(user: Int): Int? =
        user.takeIf { it in 0..Int.MAX_VALUE / PER_USER_UID_RANGE }?.times(PER_USER_UID_RANGE)

    fun canReadDevice(endpoint: Endpoint, owned: List<InterfaceAddress>): Boolean =
        endpoint.scope != AddressScope.MANUAL_LAN && runCatching {
            val now = Endpoint.parse(endpoint.host, endpoint.port.toString(), owned, allowManualLan = false)
            now.scope == endpoint.scope && now.iface == endpoint.iface
        }.getOrDefault(false)
}

internal data class AppMetadata(
    val label: String?,
    val launcherLabel: String?,
    val version: String?,
    val code: Long,
    val installedAt: Long,
    val updatedAt: Long,
    val category: String?,
    val installer: String?,
    val updatedSystem: Boolean,
    val hasLauncher: Boolean
)

internal class AppMetadataResolver(context: Context) {
    private val context = context.applicationContext
    private val pm = this.context.packageManager
    private val networks = LocalNetworks(this.context)
    private val lock = Semaphore(2)
    private val cache = object : LruCache<IconKey, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: IconKey, value: Bitmap) = value.allocationByteCount
    }
    private data class IconKey(val name: String, val code: Long, val updated: Long, val config: String,
        val px: Int, val original: Boolean, val epoch: Int)

    private fun deviceMatches(endpoint: Endpoint, user: Int): Boolean {
        val uid = MetadataScope.probeUid(user) ?: return false
        return UserHandle.getUserHandleForUid(uid) == Process.myUserHandle() &&
            MetadataScope.canReadDevice(endpoint, if (endpoint.scope == AddressScope.THIS_DEVICE) networks.snapshot() else emptyList())
    }

    @Suppress("DEPRECATION")
    suspend fun resolve(endpoint: Endpoint, user: Int, installed: Set<String>): Map<String, AppMetadata> =
        withContext(Dispatchers.IO) {
            if (!deviceMatches(endpoint, user)) return@withContext emptyMap()
            val launchers = runCatching {
                context.getSystemService(LauncherApps::class.java)
                    ?.getActivityList(null, Process.myUserHandle()).orEmpty()
                    .groupBy { it.componentName.packageName }
            }.getOrDefault(emptyMap())
            buildMap {
                val visible = if (Build.VERSION.SDK_INT >= 33)
                    pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L)) else pm.getInstalledPackages(0)
                visible.forEach { pkg ->
                    if (pkg.packageName !in installed) return@forEach
                    val info = pkg.applicationInfo ?: return@forEach
                    val activities = launchers[pkg.packageName].orEmpty().sortedBy { it.componentName.className }
                    val launch = activities.firstOrNull { it.label.isNotBlank() }?.label?.toString()
                    val label = runCatching { pm.getApplicationLabel(info).toString() }.getOrNull()
                        ?.takeIf { it.isNotBlank() && it != pkg.packageName }
                    val installer = runCatching { pm.getInstallSourceInfo(pkg.packageName).installingPackageName }.getOrNull()
                    put(pkg.packageName, AppMetadata(label, launch?.takeUnless { it == pkg.packageName },
                        pkg.versionName, pkg.longVersionCode, pkg.firstInstallTime, pkg.lastUpdateTime,
                        ApplicationInfo.getCategoryTitle(context, info.category)?.toString(), installer,
                        info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0, activities.isNotEmpty()))
                }
            }.takeIf { deviceMatches(endpoint, user) }.orEmpty()
        }

    @Suppress("DEPRECATION")
    suspend fun icon(endpoint: Endpoint, user: Int, name: String, data: AppMetadata, config: String,
        px: Int, original: Boolean, epoch: Int): Bitmap? = withContext(Dispatchers.IO) {
        lock.withPermit {
            if (!deviceMatches(endpoint, user)) return@withPermit null
            val key = IconKey(name, data.code, data.updatedAt, config, px, original, epoch)
            cache.get(key)?.let { return@withPermit it }
            val icon = runCatching {
                val app = if (Build.VERSION.SDK_INT >= 33)
                    pm.getApplicationInfo(name, PackageManager.ApplicationInfoFlags.of(0L)) else pm.getApplicationInfo(name, 0)
                val declared: Drawable = pm.getApplicationIcon(app)
                if (app.icon == 0 && declared !is AdaptiveIconDrawable) return@runCatching null
                val drawable = if (original) declared else pm.getUserBadgedIcon(declared, Process.myUserHandle())
                // Preserve masks/layers and alpha; letterbox drawables that are not square.
                val w = drawable.intrinsicWidth.coerceAtLeast(1)
                val h = drawable.intrinsicHeight.coerceAtLeast(1)
                val scale = px.toFloat() / maxOf(w, h)
                val dw = (w * scale).toInt().coerceAtLeast(1)
                val dh = (h * scale).toInt().coerceAtLeast(1)
                Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888).also {
                    val x = (px - dw) / 2; val y = (px - dh) / 2
                    drawable.setBounds(x, y, x + dw, y + dh)
                    drawable.draw(Canvas(it))
                }
            }.getOrNull()
            icon?.also { cache.put(key, it) }
        }
    }
}
