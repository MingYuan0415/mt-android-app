package com.microtech.ui.devicelink

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.microtech.link.v1.V1DeviceCandidate
import com.microtech.link.v1.V1ScanNetwork
import com.microtech.session.DeviceConnectionPhase
import com.microtech.session.DeviceLinkSessionState
import com.microtech.ui.theme.DeviceStatusTone
import com.microtech.ui.theme.deviceStatusColors
import java.util.Locale

@Composable
fun ScreenHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
) {
    Column(modifier) {
        Text(title, style = MaterialTheme.typography.headlineSmall)
        if (subtitle != null) {
            Spacer(Modifier.height(4.dp))
            Text(
                subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
fun SectionCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    icon: ImageVector? = null,
    action: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (title != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (icon != null) {
                        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    action?.invoke()
                }
            }
            content()
        }
    }
}

@Composable
fun StatusChip(
    label: String,
    tone: DeviceStatusTone,
    modifier: Modifier = Modifier,
) {
    val colors = deviceStatusColors(tone)
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = colors.container,
        contentColor = colors.onContainer,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(colors.content),
            )
            Text(label, style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
fun SignalBars(
    rssiDbm: Int,
    modifier: Modifier = Modifier,
    activeColor: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.primary,
) {
    val bars = rssiBars(rssiDbm)
    val inactive = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.25f)
    Row(
        modifier = modifier.semantics {
            contentDescription = "信号强度 $bars/4，$rssiDbm dBm"
        },
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        repeat(4) { index ->
            val height = when (index) {
                0 -> 4.dp
                1 -> 7.dp
                2 -> 10.dp
                else -> 13.dp
            }
            Box(
                Modifier
                    .width(3.dp)
                    .height(height)
                    .clip(RoundedCornerShape(1.dp))
                    .background(if (index < bars) activeColor else inactive),
            )
        }
    }
}

@Composable
fun DeviceSignalBadge(
    tone: DeviceStatusTone,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
) {
    val colors = deviceStatusColors(tone)
    val resolvedIcon = icon ?: when (tone) {
        DeviceStatusTone.CONNECTED -> Icons.Rounded.CheckCircle
        DeviceStatusTone.WORKING -> Icons.Rounded.Sync
        DeviceStatusTone.ATTENTION -> Icons.Rounded.WarningAmber
        DeviceStatusTone.FAULT -> Icons.Rounded.ErrorOutline
        DeviceStatusTone.IDLE -> Icons.Rounded.Bluetooth
    }
    Box(
        modifier = modifier
            .size(56.dp)
            .clip(CircleShape)
            .background(colors.container)
            .border(1.dp, colors.content.copy(alpha = 0.28f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            resolvedIcon,
            contentDescription = null,
            tint = colors.onContainer,
            modifier = Modifier.size(26.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ConnectionHero(
    state: DeviceLinkSessionState,
    presentation: ConnectionPresentation,
    candidate: V1DeviceCandidate?,
    onPrimary: () -> Unit,
    onCancel: () -> Unit,
    onDisconnect: () -> Unit,
    onOpenPicker: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = deviceStatusColors(presentation.tone)
    val hasDevice = state.selectedDeviceAddress != null
    val primaryEnabled = when {
        state.busy -> false
        presentation.primaryAction == ConnectionPrimaryAction.MANAGE_WIFI -> true
        presentation.primaryAction == ConnectionPrimaryAction.FIND_DEVICE -> true
        presentation.canCancel -> false
        presentation.primaryLabel.endsWith("…") -> false
        state.connectionPhase == DeviceConnectionPhase.FAILED -> true
        !state.connected -> true
        else -> false
    }
    val secondaryLabel = when {
        presentation.canCancel -> "取消连接"
        state.connected -> "断开连接"
        state.connectionPhase == DeviceConnectionPhase.DISCONNECTING -> null
        hasDevice -> "更换设备"
        else -> null
    }
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("connection-hero"),
        shape = MaterialTheme.shapes.extraLarge,
        color = colors.container,
        contentColor = colors.onContainer,
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                DeviceSignalBadge(tone = presentation.tone)
                Spacer(Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (hasDevice) deviceDisplayName(candidate) else "连接你的 MicroTech 设备",
                        style = MaterialTheme.typography.headlineSmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(6.dp))
                    StatusChip(label = presentation.phaseLabel, tone = presentation.tone)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = when {
                            state.bondReplacementInProgress ->
                                "原设备选择已清除。请在系统蓝牙设置中取消旧绑定，然后扫描设备。"
                            !hasDevice -> "打开设备上的配对窗口，然后开始扫描。"
                            state.connected -> "设备连接正常，可以管理它的 Wi-Fi 网络。"
                            presentation.phaseLabel == "连接失败" -> "连接没有完成，请重试或更换设备。"
                            state.connectionPhase == DeviceConnectionPhase.CONNECTING ->
                                "连接并同步设备状态后即可管理 Wi-Fi。"
                            presentation.canCancel -> "请在手机和设备上完成配对确认。"
                            else -> "连接后可以查看设备状态并配置 Wi-Fi。"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onContainer.copy(alpha = 0.86f),
                    )
                }
            }
            val metrics = buildList {
                state.selectedDeviceAddress?.let { add(it) }
                candidate?.let {
                    add("${it.rssiDbm} dBm")
                    add(if (it.bonded) "已配对" else "未配对")
                }
                firmwareLabel(state.info)?.let(::add)
            }
            if (metrics.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    metrics.forEach { metric ->
                        Text(
                            metric,
                            style = MaterialTheme.typography.labelMedium,
                            fontFamily = FontFamily.Monospace,
                            color = colors.onContainer.copy(alpha = 0.8f),
                        )
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = onPrimary,
                    enabled = primaryEnabled,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("primary-action"),
                ) {
                    Text(presentation.primaryLabel)
                }
                if (secondaryLabel != null) {
                    OutlinedButton(
                        onClick = when {
                            presentation.canCancel -> onCancel
                            state.connected -> onDisconnect
                            else -> onOpenPicker
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag(if (presentation.canCancel) "cancel-action" else "secondary-action"),
                    ) {
                        Text(secondaryLabel)
                    }
                }
            }
        }
    }
}

@Composable
fun ErrorBanner(
    message: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("error-banner"),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, top = 10.dp, end = 6.dp, bottom = 10.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(Icons.Rounded.ErrorOutline, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text("操作未完成", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(2.dp))
                Text(message, style = MaterialTheme.typography.bodySmall)
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("error-dismiss"),
            ) {
                Icon(Icons.Rounded.Close, contentDescription = "关闭错误提示")
            }
        }
    }
}

@Composable
fun PairingGuidanceCard(
    presentation: PairingPresentation,
    onOpenSettings: () -> Unit,
    onRecoverBond: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = deviceStatusColors(presentation.tone)
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("pairing-guidance"),
        shape = MaterialTheme.shapes.large,
        color = colors.container,
        contentColor = colors.onContainer,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    when {
                        presentation.tone == DeviceStatusTone.FAULT -> Icons.Rounded.ErrorOutline
                        presentation.tone == DeviceStatusTone.CONNECTED -> Icons.Rounded.CheckCircle
                        else -> Icons.Rounded.Bluetooth
                    },
                    contentDescription = null,
                )
                Spacer(Modifier.width(8.dp))
                Text(presentation.title, style = MaterialTheme.typography.titleMedium)
            }
            Text(presentation.body, style = MaterialTheme.typography.bodyMedium)
            val hasSettings = presentation.settingsAction != null
            if (hasSettings || presentation.showRetry) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (hasSettings) {
                        OutlinedButton(
                            onClick = if (presentation.settingsAction == PairingSettingsAction.RECOVER_BOND) {
                                onRecoverBond
                            } else {
                                onOpenSettings
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("pairing-settings-action"),
                        ) {
                            Icon(Icons.Rounded.Bluetooth, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("打开 Bluetooth 设置")
                        }
                    }
                    if (presentation.showRetry) {
                        TextButton(onClick = onRetry) { Text("重试连接") }
                    }
                }
            }
        }
    }
}

@Composable
fun OperationActivityRow(
    activity: OperationActivity,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("operation-activity"),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (activity.waitingForDevice) Icons.Rounded.Sync else Icons.Rounded.Bluetooth,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.secondary,
            )
            Spacer(Modifier.width(8.dp))
            Text(activity.label, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
fun InfoRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    monospace: Boolean = false,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Text(
            value,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = if (monospace) FontFamily.Monospace else null,
            modifier = Modifier.weight(1.2f),
        )
    }
}

@Composable
fun EmptyState(
    icon: ImageVector,
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(12.dp))
        Text(title, style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(4.dp))
        Text(
            body,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (action != null) {
            Spacer(Modifier.height(12.dp))
            action()
        }
    }
}

@Composable
fun ConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    destructive: Boolean = true,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("confirm-dialog"),
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                colors = if (destructive) {
                    ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                } else {
                    ButtonDefaults.textButtonColors()
                },
                modifier = Modifier.testTag("confirm-action"),
            ) { Text(confirmLabel) }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("dialog-cancel"),
            ) { Text("取消") }
        },
    )
}

@Composable
fun DeviceRow(
    candidate: V1DeviceCandidate,
    selected: Boolean,
    connected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    lastSeenAtMillis: Long? = null,
    stale: Boolean = false,
) {
    val normalized = candidate.address.uppercase(Locale.US)
    val statusLabel = when {
        connected -> "已连接"
        selected -> "已选择"
        candidate.bonded -> "已配对"
        else -> "可连接"
    }
    val tone = when {
        connected -> DeviceStatusTone.CONNECTED
        selected -> DeviceStatusTone.WORKING
        candidate.bonded -> DeviceStatusTone.IDLE
        else -> DeviceStatusTone.IDLE
    }
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("device-candidate-$normalized")
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Rounded.Bluetooth,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    deviceDisplayName(candidate),
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    candidate.address.uppercase(Locale.US),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (lastSeenAtMillis != null) {
                    Text(
                        "最后发现：${formatSeenTime(lastSeenAtMillis)}" +
                            if (stale) " · RSSI 可能已过期" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    SignalBars(candidate.rssiDbm)
                    Text(
                        "${candidate.rssiDbm}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                StatusChip(statusLabel, tone)
            }
        }
    }
}

@Composable
fun WifiNetworkRow(
    network: V1ScanNetwork,
    selected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ssid = network.ssid.decodeToString()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onSelect,
            )
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Column(Modifier.weight(1f)) {
            Text(ssid, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                "${wifiSecurityLabel(network.security)} · ${network.rssiDbm} dBm",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        SignalBars(network.rssiDbm)
    }
}

@Composable
fun BusyBar(visible: Boolean) {
    if (visible) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(2.dp)
                .testTag("busy-indicator")
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)),
        ) {
            androidx.compose.material3.LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp),
            )
        }
    }
}

@Composable
fun SectionHint(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
