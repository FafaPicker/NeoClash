package com.neoclash.ui.common

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.neoclash.data.SubscriptionUserInfo
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val dateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")

fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "${bytes} B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return "%.1f KB".format(kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return "%.1f MB".format(mb)
    val gb = mb / 1024.0
    return "%.2f GB".format(gb)
}

fun formatRate(bytesPerSec: Long): String = "${formatBytes(bytesPerSec)}/s"

fun formatGiB(bytes: Long): String = "%.2f".format(bytes / (1024.0 * 1024.0 * 1024.0))

fun formatEpochDate(epochSec: Long): String =
    Instant.ofEpochSecond(epochSec).atZone(ZoneId.systemDefault()).format(dateFormatter)

fun formatDuration(elapsedMs: Long): String {
    val totalSec = (elapsedMs / 1000L).coerceAtLeast(0L)
    val hours = totalSec / 3600L
    val minutes = (totalSec % 3600L) / 60L
    val seconds = totalSec % 60L
    return "%02d:%02d:%02d".format(hours, minutes, seconds)
}

@Composable
fun SubscriptionUserInfoView(info: SubscriptionUserInfo, modifier: Modifier = Modifier) {
    Column(modifier = modifier.fillMaxWidth()) {
        val used = info.usedBytes
        val total = info.totalBytes
        if (used != null && total != null && total > 0) {
            val ratio = (used.toFloat() / total.toFloat()).coerceIn(0f, 1f)
            val remain = (total - used).coerceAtLeast(0L)
            LinearProgressIndicator(progress = { ratio }, modifier = Modifier.fillMaxWidth())
            Text(
                "已用 ${formatGiB(used)} / ${formatGiB(total)} GiB · 剩余 ${formatGiB(remain)} GiB",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        info.expireEpochSec?.takeIf { it > 0 }?.let { epoch ->
            Text(
                "到期时间：${formatEpochDate(epoch)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
