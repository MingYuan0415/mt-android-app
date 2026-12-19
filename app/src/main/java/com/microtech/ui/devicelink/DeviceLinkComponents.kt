package com.microtech.ui.devicelink

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.microtech.R

@Composable
internal fun Page(
    tag: String,
    scene: Scene? = null,
    title: String? = null,
    detail: String? = null,
    hero: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize().testTag(tag), contentAlignment = Alignment.TopCenter) {
        val wide = maxWidth >= 840.dp
        val margin = if (maxWidth < 360.dp) 16.dp else 24.dp
        val header: @Composable () -> Unit = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                if (scene != null) {
                    DeviceArtwork(scene, Modifier.widthIn(max = if (hero || wide) 380.dp else 212.dp))
                }
                if (title != null) {
                    Text(title, Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                }
                if (detail != null) Hint(detail, Modifier.padding(top = 10.dp), centered = true)
            }
        }
        val split = wide && scene != null
        Row(Modifier.widthIn(max = if (split) 1080.dp else 560.dp).fillMaxSize().padding(horizontal = margin),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(40.dp)) {
            if (split) {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 20.dp)) { header() }
            }
            Column(
                Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp, if (hero || split) Alignment.CenterVertically else Alignment.Top),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (!split && (scene != null || title != null)) header()
                content()
            }
        }
    }
}

@Composable
internal fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface) {
        Column(content = content)
    }
}

@Composable
internal fun Item(
    label: String,
    icon: ImageVector,
    detail: String? = null,
    tag: String = "",
    enabled: Boolean = true,
    danger: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val tint = when {
        !enabled -> colors.onSurfaceVariant.copy(alpha = .55f)
        danger -> colors.error
        else -> colors.primary
    }
    val action = if (onClick != null) Modifier.clickable(enabled, role = Role.Button, onClick = onClick) else Modifier
    Row(Modifier.fillMaxWidth().testTag(tag).then(action).heightIn(min = 64.dp).padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = tint)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, color = if (enabled && !danger) colors.onSurface else tint, style = MaterialTheme.typography.bodyLarge)
            if (!detail.isNullOrEmpty()) Hint(detail)
        }
        if (trailing != null) trailing()
        else if (onClick != null) Icon(Icons.Rounded.ChevronRight, null, tint = colors.onSurfaceVariant)
    }
}

@Composable
internal fun ToggleRow(label: String, checked: Boolean, tag: String, enabled: Boolean = true,
    detail: String? = null, change: (Boolean) -> Unit) {
    Column(Modifier.fillMaxWidth().testTag(tag).toggleable(checked, enabled, Role.Switch, onValueChange = change)
        .padding(horizontal = 16.dp, vertical = 10.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Switch(checked, null, enabled = enabled)
        }
        if (detail != null) Hint(detail, Modifier.padding(bottom = 6.dp))
    }
}

@Composable
internal fun GroupTitle(label: String) {
    Text(label, Modifier.fillMaxWidth().semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@Composable
internal fun Hint(text: String, modifier: Modifier = Modifier, centered: Boolean = false) {
    Text(text, modifier, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = if (centered) TextAlign.Center else TextAlign.Start)
}

@Composable
internal fun Primary(label: String, tag: String, enabled: Boolean = true, onClick: () -> Unit) {
    Button(onClick, Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag(tag), enabled = enabled,
        shape = RoundedCornerShape(18.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.Center)
    }
}

@Composable
internal fun Link(label: String, tag: String, enabled: Boolean = true, onClick: () -> Unit) {
    TextButton(onClick, Modifier.heightIn(min = 48.dp).testTag(tag), enabled = enabled) {
        Text(label, textAlign = TextAlign.Center)
    }
}

@Composable
internal fun MessageDialog(
    title: String,
    message: String,
    onDismiss: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.padding(horizontal = 20.dp).width(560.dp),
        properties = DialogProperties(usePlatformDefaultWidth = false),
        title = { Text(title) },
        text = { Text(message, Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = confirmButton,
        dismissButton = dismissButton,
    )
}

@Composable
internal fun ConfirmDialog(title: String, message: String, confirmLabel: String, onDismiss: () -> Unit,
    destructive: Boolean = true, onConfirm: () -> Unit) {
    MessageDialog(title, message, onDismiss,
        confirmButton = {
            TextButton({ onDismiss(); onConfirm() }, Modifier.testTag("confirm")) {
                Text(confirmLabel, color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            }
        }, dismissButton = { Link(stringResource(R.string.cancel), "cancel", onClick = onDismiss) })
}

@Composable
internal fun Signal(rssi: Int) {
    val count = rssiBars(rssi)
    val label = stringResource(R.string.signal, count)
    Row(Modifier.semantics { contentDescription = label }, verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        repeat(4) { index ->
            Box(Modifier.size(3.dp, (5 + 4 * index).dp).background(
                if (index < count) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                RoundedCornerShape(2.dp)))
        }
    }
}

@Composable
internal fun PairingHelp() {
    var open by rememberSaveable { mutableStateOf(false) }
    Link(stringResource(R.string.pair_help), "pair-help") { open = true }
    if (open) MessageDialog(stringResource(R.string.pair_setup), stringResource(R.string.pair_steps),
        onDismiss = { open = false },
        confirmButton = { Link(stringResource(R.string.understood), "help-close") { open = false } })
}
