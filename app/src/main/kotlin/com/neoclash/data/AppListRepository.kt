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
    val isSystemApp: Boolean
)

class AppListRepository(private val context: Context) {

    suspend fun loadInstalledApps(): List<InstalledAppInfo> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val selfPkg = context.packageName
        pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0))
            .asSequence()
            // Never allow selecting NeoClash itself so per-app whitelist/blacklist cannot cause loopback.
            .filter { it.packageName != selfPkg }
            .map { info ->
                val isPureSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                    (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
                InstalledAppInfo(
                    packageName = info.packageName,
                    label = info.loadLabel(pm).toString().ifBlank { info.packageName },
                    isSystemApp = isPureSystem
                )
            }
            .sortedBy { it.label.lowercase() }
            .toList()
    }

    fun createIconCache(maxEntries: Int = 60): AppIconMemoryCache =
        AppIconMemoryCache(context.packageManager, maxEntries)
}

/**
 * Page-scoped icon cache so app icons are never retained in heap once the Per-App screen closes.
 */
class AppIconMemoryCache(
    private val pm: PackageManager,
    maxEntries: Int = 60
) {
    private val cache = LruCache<String, ImageBitmap>(maxEntries)

    fun getCached(packageName: String): ImageBitmap? = cache.get(packageName)

    suspend fun loadIcon(packageName: String): ImageBitmap? {
        cache.get(packageName)?.let { return it }
        return withContext(Dispatchers.IO) {
            runCatching {
                val drawable = pm.getApplicationIcon(packageName)
                val sizePx = 72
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
