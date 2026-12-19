package com.hornstudio.diskinfer.update

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import com.hornstudio.diskinfer.i18n.Tr

/**
 * The update prompt shown once per launch. Four actions follow the product spec:
 * 取消 / 本版本不提醒 / 不再提醒更新 / 更新.
 */
@Composable
fun AppUpdateDialog(
    update: UpdateManager.AppUpdate,
    downloading: Boolean,
    onCancel: () -> Unit,
    onSkipVersion: () -> Unit,
    onNever: () -> Unit,
    onUpdate: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(Tr.ui(Tr.f("发现新版本 %s", update.versionName))) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    Tr.ui("可以从 ModelScope 直接下载并安装完整版新版本，安装前会校验文件大小和 SHA-256。"),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (update.size > 0) {
                    Text(
                        Tr.ui(Tr.f("安装包大小：%.1f MB", update.size / 1024.0 / 1024.0)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    Tr.ui("取消：下次启动再提醒；本版本不提醒：只跳过这个版本；不再提醒更新：以后都不再检查。"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (downloading) {
                    Text(
                        Tr.ui("正在后台下载，完成后会弹出安装界面…"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onUpdate, enabled = !downloading) {
                Text(Tr.ui(if (downloading) "下载中…" else "更新"))
            }
        },
        dismissButton = {
            Column {
                TextButton(onClick = onSkipVersion) { Text(Tr.ui("本版本不提醒")) }
                TextButton(onClick = onNever) { Text(Tr.ui("不再提醒更新")) }
                TextButton(onClick = onCancel) { Text(Tr.ui("取消")) }
            }
        },
    )
}
