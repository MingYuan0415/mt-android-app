package com.microtech.ui.devicelink

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.microtech.R
import com.microtech.link.file.DeviceDirectory
import com.microtech.link.file.DeviceFile
import com.microtech.link.file.FileDirection
import com.microtech.session.DeviceLinkSessionState
import com.microtech.session.FileActions
import com.microtech.session.FileSessionState
import com.microtech.session.TransferPhase
import com.microtech.session.TransferStatus
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.flow.first
import kotlin.math.roundToInt

@Composable
internal fun FileTransferScreen(
    files: FileActions?,
    session: DeviceLinkSessionState,
    chooseUpload: () -> Unit,
    reconnect: () -> Unit,
) {
    val state by files?.state?.collectAsStateWithLifecycle() ?: remember { mutableStateOf(FileSessionState()) }
    if (!session.canControlDevice || !state.connected || files == null) {
        Page("files-offline", scene = Scene.TROUBLE, hero = true) {
            if (session.canControlDevice) Hint(stringResource(R.string.files_unsupported))
            else {
                Hint(stringResource(R.string.files_reconnect), centered = true)
                Primary(stringResource(R.string.files_reconnect_button), "files-connect", !session.busy, reconnect)
            }
        }
        return
    }
    LaunchedEffect(files, session.pairing.authorizationId, state.directory == null) {
        if (state.directory == null) {
            val current = files.state.first { !it.busy }
            if (current.directory == null) files.list("")
        }
    }
    FileBrowser(state, files, chooseUpload)
}

internal val FileSessionState.parentPath: String?
    get() = directory?.path?.takeIf { it.isNotEmpty() && !busy }?.substringBeforeLast('/', "")

@Composable
internal fun FileBrowser(state: FileSessionState, files: FileActions, chooseUpload: () -> Unit) {
    val directory = state.directory
    if (directory == null) {
        Page("files-screen", hero = true) {
            if (state.transfer != null) {
                TransferPanel(state.transfer, files, enabled = !state.loading)
            }
            if (state.error != null) {
                Icon(Icons.Rounded.SdCardAlert, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.error)
                Text(state.error, Modifier.testTag("file-error").semantics { liveRegion = LiveRegionMode.Polite })
                Primary(stringResource(R.string.files_refresh), "file-refresh", !state.loading) { files.list("") }
            } else if (state.transfer == null) {
                CircularProgressIndicator()
                Hint(stringResource(R.string.files_reading))
            }
        }
        return
    }
    val parent = state.parentPath
    BackHandler(parent != null) { parent?.let { files.list(it) } }
    BoxWithConstraints(Modifier.fillMaxSize().testTag("files-screen"), contentAlignment = Alignment.TopCenter) {
        val margin = if (maxWidth < 360.dp) 16.dp else 24.dp
        val split = maxWidth >= 840.dp || (maxWidth >= 680.dp && maxHeight < 420.dp)
        if (split) {
            Row(Modifier.widthIn(max = 1080.dp).fillMaxSize().padding(horizontal = margin),
                horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                Column(Modifier.weight(0.42f).verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    if (state.transfer == null) StorageSummary(directory)
                    FileControls(state, files, chooseUpload)
                    if (state.transfer != null) StorageSummary(directory)
                }
                DirectoryList(directory, state, files, showStorage = false, modifier = Modifier.weight(0.58f))
            }
        } else {
            val maxControlsHeight = maxHeight * 0.55f
            Column(Modifier.widthIn(max = 560.dp).fillMaxSize().padding(horizontal = margin)) {
                DirectoryList(directory, state, files, showStorage = true, modifier = Modifier.weight(1f))
                Column(Modifier.heightIn(max = maxControlsHeight).verticalScroll(rememberScrollState())
                    .padding(top = 8.dp, bottom = 16.dp)) {
                    FileControls(state, files, chooseUpload)
                }
            }
        }
    }
}

@Composable
private fun StorageSummary(directory: DeviceDirectory) {
    val colors = MaterialTheme.colorScheme
    val known = directory.total > 0
    val used = if (known) (1f - directory.free.toFloat() / directory.total).coerceIn(0f, 1f) else 0f
    Surface(Modifier.fillMaxWidth().testTag("file-storage"), shape = MaterialTheme.shapes.large,
        color = colors.primaryContainer) {
        Row(Modifier.padding(18.dp), horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(56.dp), contentAlignment = Alignment.Center) {
                if (known) {
                    CircularProgressIndicator(progress = { used }, modifier = Modifier.fillMaxSize(),
                        trackColor = colors.primary.copy(alpha = 0.14f), strokeWidth = 5.dp)
                }
                Icon(Icons.Rounded.SdCard, null, Modifier.size(26.dp), tint = colors.primary)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    itemVerticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.files_sd), style = MaterialTheme.typography.titleMedium)
                    if (known) Text(stringResource(R.string.files_used, (used * 100).roundToInt()),
                        style = MaterialTheme.typography.titleSmall, color = colors.primary)
                }
                if (known) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(R.string.files_free, fileSize(directory.free)),
                            style = MaterialTheme.typography.bodyMedium)
                        Text(stringResource(R.string.files_total, fileSize(directory.total)),
                            style = MaterialTheme.typography.bodyMedium)
                    }
                } else Hint(stringResource(R.string.files_capacity_unknown))
            }
        }
    }
}

@Composable
private fun DirectoryList(
    directory: DeviceDirectory,
    state: FileSessionState,
    files: FileActions,
    showStorage: Boolean,
    modifier: Modifier,
) {
    val path = directory.path
    val list = rememberLazyListState()
    var priorPath by rememberSaveable { mutableStateOf(path) }
    LaunchedEffect(path) {
        if (path != priorPath) list.requestScrollToItem(0)
        priorPath = path
    }
    LazyColumn(state = list, modifier = modifier.fillMaxSize()
        .clip(RoundedCornerShape(bottomStart = 24.dp, bottomEnd = 24.dp)).testTag("file-list"),
        contentPadding = PaddingValues(bottom = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        if (showStorage) item {
            Spacer(Modifier.height(12.dp))
            StorageSummary(directory)
        }
        stickyHeader {
            DirectoryBar(path, state, files)
        }
        itemsIndexed(directory.entries, key = { _, entry -> entry.name }) { index, entry ->
            val enabled = !state.busy && (entry.directory || state.transfer == null)
            FileRow(entry, enabled, first = index == 0, last = index == directory.entries.lastIndex) {
                if (entry.directory) files.list(directory.child(entry.name)) else files.download(entry)
            }
        }
        if (directory.cursor.hasMore) item {
            Link(stringResource(R.string.files_more), "file-more", !state.busy) {
                files.list(path, append = true)
            }
        }
        if (state.loading) item {
            Hint(stringResource(R.string.files_reading), Modifier.padding(vertical = 12.dp))
        } else if (directory.entries.isEmpty() && !directory.cursor.hasMore) item {
            Column(Modifier.fillParentMaxHeight(0.5f), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
                Icon(Icons.Rounded.FolderOpen, null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.tertiary)
                Hint(stringResource(R.string.files_empty))
            }
        }
    }
}

@Composable
private fun DirectoryBar(path: String, state: FileSessionState, files: FileActions) {
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.background) {
        Row(Modifier.fillMaxWidth().heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
            if (path.isNotEmpty()) {
                IconButton({ state.parentPath?.let { files.list(it) } }, Modifier.testTag("file-up"),
                    enabled = !state.busy) {
                    Icon(Icons.Rounded.ArrowUpward, stringResource(R.string.files_parent))
                }
            }
            key(path) { Breadcrumbs(path, !state.busy, Modifier.weight(1f)) { files.list(it) } }
            IconButton({ files.list(path) }, Modifier.testTag("file-refresh"), enabled = !state.busy) {
                if (state.loading) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                else Icon(Icons.Rounded.Refresh, stringResource(R.string.files_refresh))
            }
        }
    }
}

@Composable
private fun Breadcrumbs(path: String, enabled: Boolean, modifier: Modifier, open: (String) -> Unit) {
    val root = stringResource(R.string.files_root)
    val colors = MaterialTheme.colorScheme
    val ancestors = remember(path) {
        buildList {
            if (path.isNotEmpty()) add("")
            path.forEachIndexed { i, c -> if (c == '/') add(path.take(i)) }
        }
    }
    Row(modifier.horizontalScroll(rememberScrollState(), reverseScrolling = true).testTag("file-path"),
        verticalAlignment = Alignment.CenterVertically) {
        for (target in ancestors) {
            Text(if (target.isEmpty()) root else target.substringAfterLast('/'),
                Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .clickable(enabled = enabled, role = Role.Button) { open(target) }
                    .wrapContentSize().padding(horizontal = 4.dp),
                color = if (enabled) colors.primary else colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodyLarge)
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
        }
        Text(if (path.isEmpty()) root else path.substringAfterLast('/'),
            Modifier.padding(horizontal = 4.dp).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun FileRow(entry: DeviceFile, enabled: Boolean, first: Boolean, last: Boolean, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val top = if (first) 24.dp else 0.dp
    val bottom = if (last) 24.dp else 0.dp
    val directory = entry.directory
    val tag = if (directory) "file-folder" else "file-entry"
    val action = if (directory) null else stringResource(R.string.files_download_name, entry.name)
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(top, top, bottom, bottom)) {
        Column {
            Row(Modifier.fillMaxWidth().testTag(tag).clickable(
                enabled = enabled, onClickLabel = action, role = Role.Button, onClick = open,
            ).heightIn(min = 72.dp).padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                FileIcon(entry)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(entry.name, style = MaterialTheme.typography.bodyLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Hint(if (directory) stringResource(R.string.files_folder) else fileSize(entry.size))
                        if (entry.modifiedSeconds > 0) {
                            Hint(timestamp.format(Instant.ofEpochSecond(entry.modifiedSeconds).atZone(ZoneId.systemDefault())))
                        }
                    }
                }
                val tint = if (directory) colors.onSurfaceVariant else colors.primary
                Icon(if (directory) Icons.AutoMirrored.Rounded.KeyboardArrowRight else Icons.Rounded.Download,
                    null, tint = if (enabled) tint else colors.outlineVariant)
            }
            if (!last) HorizontalDivider(Modifier.padding(start = 68.dp, end = 16.dp),
                color = colors.outlineVariant.copy(alpha = 0.5f))
        }
    }
}

@Composable
private fun FileIcon(entry: DeviceFile) {
    val colors = MaterialTheme.colorScheme
    val extension = entry.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    val icon = if (entry.directory) Icons.Rounded.Folder else when (extension) {
        "aac", "flac", "m4a", "mp3", "ogg", "opus", "wav" -> Icons.Rounded.MusicNote
        "bmp", "gif", "heic", "jpeg", "jpg", "png", "webp" -> Icons.Rounded.Image
        "avi", "mkv", "mov", "mp4", "webm" -> Icons.Rounded.Movie
        "7z", "gz", "rar", "tar", "zip" -> Icons.Rounded.FolderZip
        "csv", "json", "log", "md", "pdf", "txt", "xml" -> Icons.Rounded.Description
        else -> Icons.AutoMirrored.Rounded.InsertDriveFile
    }
    val type = when {
        entry.directory -> null
        extension.length in 1..8 && extension.all(Char::isLetterOrDigit) ->
            stringResource(R.string.files_type, extension.uppercase(Locale.ROOT))
        else -> stringResource(R.string.files_generic)
    }
    Surface(Modifier.size(40.dp), shape = RoundedCornerShape(13.dp),
        color = if (entry.directory) colors.tertiaryContainer else colors.primaryContainer) {
        Icon(icon, type, Modifier.padding(8.dp), tint = if (entry.directory) colors.tertiary else colors.primary)
    }
}

@Composable
private fun FileControls(state: FileSessionState, files: FileActions, chooseUpload: () -> Unit) {
    val message = state.error ?: state.notice
    if (message != null) {
        val error = state.error != null
        var dismissed by rememberSaveable(message) { mutableStateOf(false) }
        if (!dismissed) {
            val colors = MaterialTheme.colorScheme
            Surface(Modifier.fillMaxWidth().padding(bottom = 10.dp).testTag(if (error) "file-error" else "file-notice"),
                shape = MaterialTheme.shapes.medium, color = if (error) colors.errorContainer else colors.primaryContainer) {
                Row(Modifier.padding(start = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (error) Icons.Rounded.ErrorOutline else Icons.Rounded.CheckCircle, null,
                        tint = if (error) colors.error else colors.primary)
                    Text(message, Modifier.weight(1f).padding(10.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodyMedium)
                    IconButton({ dismissed = true }, Modifier.testTag("file-dismiss")) {
                        Icon(Icons.Rounded.Close, stringResource(R.string.dismiss))
                    }
                }
            }
        }
    }
    if (state.transfer != null) {
        TransferPanel(state.transfer, files, enabled = !state.loading)
    } else {
        Button(chooseUpload, Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("file-upload"),
            enabled = !state.loading, shape = RoundedCornerShape(18.dp)) {
            Icon(Icons.Rounded.Upload, null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.files_upload), style = MaterialTheme.typography.bodyLarge)
        }
    }
}

@Composable
internal fun TransferPanel(status: TransferStatus, files: FileActions, enabled: Boolean) {
    var confirm by rememberSaveable(status.name, status.direction) { mutableStateOf(false) }
    val phase = status.phase
    val uploading = status.direction == FileDirection.UPLOAD
    val ratio = when {
        phase == TransferPhase.PREPARING -> null
        status.size > 0 -> status.position.toDouble() / status.size
        else -> 1.0
    }
    val label = when (phase) {
        TransferPhase.PREPARING -> R.string.files_preparing
        TransferPhase.RUNNING -> if (uploading) R.string.files_uploading else R.string.files_downloading
        TransferPhase.VERIFYING -> R.string.files_verifying
        TransferPhase.APPLYING -> R.string.wallpaper_applying
        TransferPhase.PAUSING -> R.string.files_pausing
        TransferPhase.PAUSED -> if (status.applyOnly) R.string.wallpaper_pending else R.string.files_paused
        TransferPhase.CANCELLING -> R.string.files_cancelling
        TransferPhase.CANCEL_PENDING -> R.string.files_cancel_pending
    }
    Panel {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp).testTag("file-task"),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                itemVerticalAlignment = Alignment.CenterVertically) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(if (uploading) Icons.Rounded.Upload else Icons.Rounded.Download, null,
                        tint = MaterialTheme.colorScheme.primary)
                    Text(stringResource(label), style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
                if (ratio != null) {
                    Text(stringResource(R.string.files_percent, (ratio * 100).toInt()),
                        style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                }
            }
            if (status.name.isNotEmpty()) Text(status.name, style = MaterialTheme.typography.bodyLarge,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (ratio == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(progress = { ratio.toFloat() }, modifier = Modifier.fillMaxWidth().height(7.dp),
                    gapSize = 0.dp, drawStopIndicator = {})
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Hint(stringResource(R.string.files_progress, fileSize(status.position), fileSize(status.size)))
                    if (status.bytesPerSecond > 0 && phase == TransferPhase.RUNNING) {
                        Text(stringResource(R.string.files_speed, fileSize(status.bytesPerSecond)),
                            style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                if (phase == TransferPhase.RUNNING || phase == TransferPhase.PAUSED) {
                    val paused = phase == TransferPhase.PAUSED
                    FilledTonalButton(if (paused) files::resume else files::pause,
                        Modifier.testTag(if (paused) "file-resume" else "file-pause").heightIn(min = 48.dp),
                        enabled = enabled) {
                        Icon(if (paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause, null, Modifier.size(20.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(when {
                            status.applyOnly -> R.string.wallpaper_retry_apply
                            paused -> R.string.files_continue
                            else -> R.string.files_pause
                        }))
                    }
                }
                if (phase == TransferPhase.CANCEL_PENDING) {
                    Link(stringResource(R.string.files_retry_cancel), "file-cancel", enabled, files::cancel)
                } else if (phase != TransferPhase.CANCELLING && phase != TransferPhase.PAUSING &&
                    phase != TransferPhase.APPLYING) {
                    TextButton({ confirm = true }, Modifier.testTag("file-cancel").heightIn(min = 48.dp),
                        enabled = enabled, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                        Text(stringResource(R.string.files_cancel))
                    }
                }
            }
        }
    }
    if (confirm) ConfirmDialog(stringResource(R.string.files_cancel), stringResource(R.string.files_cancel_message),
        stringResource(R.string.files_cancel), { confirm = false }, onConfirm = files::cancel)
}

private val timestamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)

internal fun fileSize(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    var value = bytes.toDouble()
    for (unit in listOf("KiB", "MiB", "GiB", "TiB", "PiB", "EiB")) {
        value /= 1024.0
        if (value < 1024) return String.format(Locale.ROOT, "%.1f %s", value, unit)
    }
    return "$bytes B"
}
