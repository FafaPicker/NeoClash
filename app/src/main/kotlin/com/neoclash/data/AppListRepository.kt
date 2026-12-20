package com.neoclash.data

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class InstalledAppInfo(
    val packageName: String,
    val label: String,
    val isSystemApp: Boolean,
    val labelLower: String = label.lowercase(),
    val packageLower: String = packageName.lowercase()
)

class AppListRepository(private val context: Context) {

    suspend fun loadInstalledApps(
        includeSystemApps: Boolean = true,
        pinnedPackages: Set<String> = emptySet()
    ): List<InstalledAppInfo> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val selfPkg = context.packageName
        pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0))
            .asSequence()
            // Never allow selecting NeoClash itself so per-app whitelist/blacklist cannot cause loopback.
            .filter { it.packageName != selfPkg }
            .mapNotNull { info ->
                val isPureSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                    (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
                // Skip expensive cross-process loadLabel() calls for hidden system packages until toggled on.
                if (!includeSystemApps && isPureSystem && info.packageName !in pinnedPackages) {
                    return@mapNotNull null
                }
                InstalledAppInfo(
                    packageName = info.packageName,
                    label = info.loadLabel(pm).toString().ifBlank { info.packageName },
                    isSystemApp = isPureSystem
                )
            }
            .sortedBy { it.labelLower }
            .toList()
    }

    fun createIconCache(maxEntries: Int = 80, iconSizePx: Int = 108): AppIconMemoryCache =
        AppIconMemoryCache(context.packageManager, maxEntries, iconSizePx)
}

/**
 * Page-scoped icon cache so app icons are never retained in heap once the Per-App screen closes.
 */
class AppIconMemoryCache(
    private val pm: PackageManager,
    maxEntries: Int = 80,
    private val iconSizePx: Int = 108
) {
    private val cache = LruCache<String, ImageBitmap>(maxEntries)

    fun getCached(packageName: String): ImageBitmap? = cache.get(packageName)

    suspend fun loadIcon(packageName: String): ImageBitmap? {
        cache.get(packageName)?.let { return it }
        return withContext(Dispatchers.IO) {
            runCatching {
                val drawable = pm.getApplicationIcon(packageName)
                val sizePx = iconSizePx.coerceIn(72, 168)
                val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                drawable.setBounds(0, 0, sizePx, sizePx)
                drawable.draw(canvas)
                bitmap.asImageBitmap().also { cache.put(packageName, it) }
            }.getOrNull()
        }
    }

    fun clear() {
        cache.evictAll()
    }
}
